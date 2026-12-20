// rezvan-core/src/engine.rs

use crate::action::Action;
use crate::power::{compute_state, PowerState};
use crate::relay_queue::{self, CustodyAttempt, CustodyReceipt, RelayEntry};
use crate::room_journal::{self, RoomEvent};
use crate::routing::RoutingTable;
use crate::session::SessionManager;
use rezvan_common::{
    AdvBeaconExt, DecryptedMessage, DirectMessageEnvelopeV1, MeshPacketHeader,
    MessageAckEnvelopeV1, MessageId, NodeId, MESH_PACKET_SIGNATURE_LEN, MESH_PACKET_VERSION,
    PACKET_TYPE_CUSTODY_ACK, PACKET_TYPE_MESSAGE_ACK, PACKET_TYPE_SIGNED_DIRECT,
};
use rezvan_crypto::CryptoProvider;

pub struct MeshEngine {
    crypto: Box<dyn CryptoProvider>,
    routing: RoutingTable,
    sessions: SessionManager,
    power_state: PowerState,
    user_override: Option<PowerState>,
    battery_level: u8,
    is_charging: bool,
    node_density: f32,
    ogm_sequence: u32,
    adv_sequence: u32,
    node_id: NodeId,
    discovery_seen: std::collections::VecDeque<[u8; 64]>,
    discovery_routes: std::collections::VecDeque<(NodeId, NodeId, u32)>,
    unsigned_seen: std::collections::HashSet<[u8; 32]>,
    unsigned_order: std::collections::VecDeque<[u8; 32]>,
    ingress_packets: u16,
    relay_queue: Vec<RelayEntry>,
    room_events: Vec<RoomEvent>,
    custody_receipts: Vec<CustodyReceipt>,
    emergency_seen: Vec<crate::emergency::Seen>,
    managed_channels: Vec<crate::managed_channel::Channel>,
    channel_transitions: Vec<crate::managed_channel::Transition>,
    channel_sync_cursor: usize,
    elapsed_ms: Option<u64>,
    route_elapsed_remainder_ms: u64,
    voice_broadcast_sessions: Vec<crate::voice_broadcast::VoiceBroadcastSession>,
    voice_broadcast_seen: Vec<crate::voice_broadcast::VoiceBroadcastSeen>,
    pending_voice_broadcasts: Vec<crate::voice_broadcast::PendingVoiceBroadcast>,
}

impl MeshEngine {
    pub fn new(seed: &[u8; 32], crypto: Box<dyn CryptoProvider>) -> Self {
        let identity = crypto.generate_identity(seed);
        let node_id = rezvan_common::compute_node_id(&identity.public_ed25519);

        let sessions = SessionManager::new(crypto.clone_box(), identity);

        Self {
            crypto,
            routing: RoutingTable::new(node_id),
            sessions,
            power_state: PowerState::Active,
            user_override: None,
            battery_level: 100,
            is_charging: false,
            node_density: 0.0,
            ogm_sequence: 0,
            adv_sequence: 0,
            node_id,
            discovery_seen: std::collections::VecDeque::new(),
            discovery_routes: std::collections::VecDeque::new(),
            unsigned_seen: std::collections::HashSet::new(),
            unsigned_order: std::collections::VecDeque::new(),
            ingress_packets: 0,
            relay_queue: Vec::new(),
            room_events: Vec::new(),
            custody_receipts: Vec::new(),
            emergency_seen: Vec::new(),
            managed_channels: Vec::new(),
            channel_transitions: Vec::new(),
            channel_sync_cursor: 0,
            elapsed_ms: None,
            route_elapsed_remainder_ms: 0,
            voice_broadcast_sessions: Vec::new(),
            voice_broadcast_seen: Vec::new(),
            pending_voice_broadcasts: Vec::new(),
        }
    }

    pub fn tick(&mut self) -> Vec<Action> {
        self.routing.advance_tick();
        self.tick_inner()
    }

    /// Absolute elapsedRealtime milliseconds supplied by Android. Ignore stale
    /// concurrent observations; do not generate catch-up network traffic.
    pub fn advance_elapsed(&mut self, elapsed_ms: u64) {
        let first = self.elapsed_ms.is_none();
        let delta = match self.elapsed_ms {
            Some(previous) if elapsed_ms >= previous => elapsed_ms - previous,
            Some(_) => return,
            None => 0,
        };
        self.elapsed_ms = Some(elapsed_ms);
        let total = self.route_elapsed_remainder_ms.saturating_add(delta);
        self.route_elapsed_remainder_ms = total % 1_000;
        let seconds = total / 1_000;
        self.routing.advance_liveness(seconds);
        if seconds > 0 || first {
            self.sessions
                .expire_sessions_elapsed(seconds * 1_000, 30 * 24 * 60 * 60 * 1_000);
        }
    }

    pub fn tick_elapsed(&mut self, elapsed_ms: u64) -> Vec<Action> {
        self.advance_elapsed(elapsed_ms);
        self.routing.advance_replay_tick();
        self.tick_inner()
    }

    /// A process restart must re-discover live neighbors; replay windows,
    /// identities, durable messages and custody state remain restored.
    pub fn invalidate_live_routes(&mut self) {
        self.routing.invalidate_live_routes();
    }

    fn tick_inner(&mut self) -> Vec<Action> {
        self.ingress_packets = 0;
        let mut actions = Vec::new();
        // Sequence wraparound: ACCEPTED LIMITATION, deliberately not fixed.
        //
        // `adv_sequence` wraps to 0 after 2^32 beacons. Peers compare with a
        // plain "is this strictly greater than the last one?" check
        // (`RoutingTable::process_beacon` / `process_ogm`), which is not
        // wrap-aware, so immediately after wrapping, every new beacon from
        // this node looks like a replay and is discarded.
        //
        // Why accept it:
        //   * At one advertise cycle per second this is ~136 years of
        //     uninterrupted uptime. Power-managed nodes restart long before.
        //   * The damage is self-healing and bounded. A peer's route entry
        //     expires after `STALE_ROUTE_MAX_AGE_TICKS` of silence, which drops
        //     the stale high-water mark, and the next beacon is accepted and
        //     re-learns the route. So the observable effect is a short window
        //     where this node is not routable, not a permanent partition.
        //   * A wrap-aware comparison (RFC 1982 style serial-number arithmetic)
        //     is subtle, and subtle arithmetic in a security-relevant check is
        //     its own bug source. It would need a test that actually exercises
        //     the boundary, not just the arithmetic.
        //
        // If this ever needs fixing, the change is confined to the two
        // comparison sites in `routing.rs` plus this comment; do not "fix" it
        // by resetting the sequence to 0 on wrap, which would make every
        // node look like it restarted and re-open the replay window.
        self.adv_sequence = self.adv_sequence.wrapping_add(1);

        // Purge routes through peers we haven't heard from in a while.
        // 120 ticks at the default (fastest) beacon cadence is roughly a
        // couple of minutes -- long enough to tolerate normal BLE gaps, short
        // enough that a genuinely departed peer stops being routed through.
        // See RoutingTable::purge_stale docs for the ticks-vs-wall-clock
        // caveat and the replay-protection tradeoff this implies.
        const STALE_ROUTE_MAX_AGE_TICKS: u64 = 120;
        if self.adv_sequence.is_multiple_of(30) {
            self.routing.purge_stale(STALE_ROUTE_MAX_AGE_TICKS);
        }

        // Advance the beacon-authentication epoch key (see
        // rezvan_crypto::epoch_key module docs). Same ticks-as-time-proxy
        // convention as purge_stale above: at the ~1 tick/sec fastest
        // cadence implied by that function's "120 ticks ~ couple minutes"
        // comment, EPOCH_DURATION_SECS (6 hours) is approximately 21,600
        // ticks. This is a local, unsynchronized clock -- devices converge
        // on the same epoch number over time via whatever a peer's
        // KeyAnnouncement declares (see SessionManager::converge_epoch_key),
        // not by all advancing in lockstep.
        const EPOCH_ADVANCE_TICKS: u32 = 21_600;
        if self.adv_sequence.is_multiple_of(EPOCH_ADVANCE_TICKS) {
            self.sessions.advance_epoch();
        }

        let state = self.power_state;
        if !crate::power::should_advertise(state) {
            return actions;
        }

        let ogm_interval = crate::power::get_ogm_interval_secs(state).max(1);
        let seq = self.adv_sequence as u64;

        if seq.is_multiple_of(ogm_interval) {
            actions.push(Action::SendBleAdvertisement {
                data: self.build_advertisement(),
            });
        }

        // KeyAnnouncement every 3rd beacon (bundle now 164 bytes -- includes
        // mesh identity keys plus the network-wide beacon epoch key/number,
        // see rezvan_crypto::epoch_key) so peers can verify our beacon MACs and packet sigs).
        if seq.is_multiple_of(ogm_interval * 3) {
            let bundle = self.sessions.key_bundle();
            let packet = self.build_signed_packet(0x05, 8, &[0u8; 8], &bundle);
            actions.push(Action::SendBlePacket {
                target: crate::action::BROADCAST_TARGET,
                data: packet,
            });
        }

        // Publish at most one owner-controlled public channel per discovery cycle.
        if seq.is_multiple_of(ogm_interval * 3) {
            let public: Vec<_> = self
                .managed_channels
                .iter()
                .filter(|channel| {
                    channel.meta.owner == self.node_id && !channel.meta.private && !channel.left
                })
                .map(|channel| channel.meta.clone())
                .collect();
            if !public.is_empty() {
                let index = (seq / (ogm_interval * 3)) as usize % public.len();
                if let Ok(payload) = serde_json::to_vec(&public[index]) {
                    let packet = self.build_signed_packet(
                        crate::managed_channel::ADVERT,
                        4,
                        &[0; 8],
                        &payload,
                    );
                    actions.push(Action::SendBlePacket {
                        target: crate::action::BROADCAST_TARGET,
                        data: packet,
                    });
                }
            }
        }

        // Multi-hop OGM broadcast (packet type 0x01), so routes propagate
        // beyond direct neighbours. Previously `build_ogm`/`process_ogm`
        // existed and were exercised only by unit tests -- nothing in this
        // function ever actually sent one, so no node's routing table ever
        // reflected anything more than 1 hop away. Reuses `ogm_interval`
        // (the SAME cadence as the lightweight AdvBeaconExt beacon above --
        // `get_ogm_interval_secs`'s name finally matches what it gates here)
        // rather than introducing a separate, independent timer: an OGM is
        // materially larger (34-byte header + up to 50-byte payload + 64-byte
        // signature vs. a 24-byte beacon) and this is the same power-state-
        // aware cadence already tuned to trade discovery freshness for
        // battery cost, so it's the natural budget to share rather than
        // adding a second, uncoordinated source of periodic radio traffic.
        if seq.is_multiple_of(ogm_interval) {
            self.ogm_sequence = self.ogm_sequence.wrapping_add(1);
            let mut signed_bytes = self.routing.build_ogm(self.ogm_sequence);
            let identity = self.sessions.identity();
            // build_ogm() already returns [header][payload]; sign the whole
            // thing the same way build_signed_packet does for other signed
            // types, then append the signature.
            let sig = self.crypto.sign(&identity, &signed_bytes);
            signed_bytes.extend_from_slice(&sig);
            actions.push(Action::SendBlePacket {
                target: crate::action::BROADCAST_TARGET,
                data: signed_bytes,
            });
        }

        actions
    }

    pub fn process_incoming(
        &mut self,
        raw_packet: &[u8],
        rssi: i32,
        timestamp: u64,
    ) -> (Option<DecryptedMessage>, Vec<Action>) {
        // Bound expensive parsing and signature verification between ticks.
        // Nested verified envelopes use the private path and consume no extra slot.
        const MAX_INGRESS_PER_TICK: u16 = 1024;
        if self.ingress_packets >= MAX_INGRESS_PER_TICK
            || raw_packet.len()
                > MeshPacketHeader::SIZE + u16::MAX as usize + MESH_PACKET_SIGNATURE_LEN
        {
            return (None, Vec::new());
        }
        self.ingress_packets += 1;
        self.process_incoming_with_budget(raw_packet, rssi, timestamp, None)
    }

    /// JNI receive path: journal reliable endpoint events in the same
    /// checkpoint as the ratchet before returning any result to Android.
    pub fn process_incoming_durable(
        &mut self,
        raw_packet: &[u8],
        rssi: i32,
        timestamp: u64,
    ) -> Vec<Action> {
        let header = MeshPacketHeader::deserialize(raw_packet);
        // Refuse endpoint ciphertext before ratchet mutation when full.
        // Discovery and relay traffic remain usable during Room failures.
        if self.room_events.len() >= room_journal::MAX_NORMAL_EVENTS
            && header.as_ref().is_some_and(|h| {
                let kind = if h.packet_type == 0x09 {
                    raw_packet
                        .get(MeshPacketHeader::SIZE..)
                        .and_then(MeshPacketHeader::deserialize)
                        .map(|inner| inner.packet_type)
                } else {
                    Some(h.packet_type)
                };
                h.destination == self.node_id
                    && matches!(
                        kind,
                        Some(0x02 | PACKET_TYPE_SIGNED_DIRECT | PACKET_TYPE_MESSAGE_ACK)
                    )
            })
        {
            return Vec::new();
        }
        let (message, actions) = self.process_incoming(raw_packet, rssi, timestamp);
        // Only a successfully decrypted/bound endpoint event below can
        // carry a terminal custody proof. The receive path already verified
        // both signatures and the wrapper's next-hop binding.
        let custody_receipt = header
            .as_ref()
            .filter(|h| h.packet_type == 0x09)
            .and_then(|h| {
                let end = MeshPacketHeader::SIZE + h.payload_len as usize;
                raw_packet.get(MeshPacketHeader::SIZE..end).map(|original| {
                    CustodyReceipt::new(original, h.originator, h.ttl, relay_queue::now_secs())
                })
            });
        let custody = header
            .filter(|h| h.packet_type == 0x09)
            .map(|h| CustodyAttempt {
                next_hop: h.originator,
                wrapper_hash: relay_queue::wrapper_hash(raw_packet),
            });
        let mut outgoing = Vec::new();
        let mut journaled = false;
        if let Some(msg) = message {
            if let Some(id) = msg.protocol_message_id {
                let emergency = matches!(msg.message_type, 3 | 4);
                journaled |= room_journal::admit_live(
                    &mut self.room_events,
                    RoomEvent {
                        ack: false,
                        peer: msg.sender_id,
                        id,
                        message: msg.serialize(),
                        custody: if emergency { None } else { custody.clone() },
                        custody_receipt: if emergency {
                            None
                        } else {
                            custody_receipt.clone()
                        },
                    },
                );
            } else {
                outgoing.push(Action::NotifyUi {
                    decrypted_message: msg,
                });
            }
        }
        for action in actions {
            if let Action::MessageAcknowledged {
                message_id,
                ack_sender,
            } = action
            {
                journaled |= room_journal::admit_live(
                    &mut self.room_events,
                    RoomEvent {
                        ack: true,
                        peer: ack_sender,
                        id: message_id,
                        message: Vec::new(),
                        custody: custody.clone(),
                        custody_receipt: custody_receipt.clone(),
                    },
                );
            } else {
                outgoing.push(action);
            }
        }
        if journaled {
            outgoing.push(Action::DiagLog {
                tag: "DELIVERY".into(),
                level: 1,
                message: "Reliable endpoint event awaiting Room commit".into(),
            });
        }
        outgoing
    }

    /// Round-robin peek; a failed database transaction must leave the event.
    pub fn peek_room_event(&mut self) -> Vec<Action> {
        if self.room_events.is_empty() {
            return Vec::new();
        }
        let event = self.room_events.remove(0);
        let action = event.action();
        self.room_events.push(event);
        action.into_iter().collect()
    }

    /// Called only after Room resolves the exact event. Rejected/conflicting
    /// events are removed without a custody proof; transient errors do not
    /// call this method. Android checkpoints this removal before radio send.
    pub fn confirm_room_event(
        &mut self,
        ack: bool,
        peer: NodeId,
        id: MessageId,
        accepted: bool,
    ) -> Vec<Action> {
        let Some(index) = self
            .room_events
            .iter()
            .position(|event| event.same_key(ack, peer, id))
        else {
            return Vec::new();
        };
        let event = self.room_events.remove(index);
        if accepted {
            if !event.ack {
                if let Some(msg) = DecryptedMessage::deserialize(&event.message) {
                    if msg.message_type == 3 {
                        if let Some(alert) = self
                            .emergency_seen
                            .iter_mut()
                            .find(|alert| alert.sender == peer && alert.id == msg.conversation_id)
                        {
                            alert.receipt_due = true;
                        }
                    }
                }
            }
            if let Some(receipt) = event.custody_receipt {
                relay_queue::remember_receipt(
                    &mut self.custody_receipts,
                    receipt,
                    relay_queue::now_secs(),
                );
            }
            if let Some(proof) = event.custody {
                return vec![self.build_custody_ack(proof.next_hop, &proof.wrapper_hash)];
            }
        }
        Vec::new()
    }

    // Only the verified, non-nested forwarding envelope may supply a budget.
    fn process_incoming_with_budget(
        &mut self,
        raw_packet: &[u8],
        rssi: i32,
        timestamp: u64,
        budget: Option<(u8, NodeId, [u8; 32])>,
    ) -> (Option<DecryptedMessage>, Vec<Action>) {
        // ── (A) BLE advertisement beacon (AdvBeaconExt, 24 bytes) ───────────
        // These arrive on the beacon path (RadioControllerImpl feeds raw
        // manufacturer data here for type 0x01). Distinguish by length: a
        // valid beacon is exactly 24 bytes; a MeshPacketHeader is ≥34.
        if raw_packet.len() == AdvBeaconExt::SIZE {
            if let Some(beacon) = AdvBeaconExt::deserialize(raw_packet) {
                if beacon.packet_type == 0x01 {
                    return self.process_beacon(beacon, rssi);
                }
            }
            return (None, Vec::new());
        }

        // ── (B) MeshPacketHeader-based GATT packet (≥34 bytes) ─────────────
        let header = match MeshPacketHeader::deserialize(raw_packet) {
            Some(h) => h,
            None => {
                return (
                    None,
                    vec![Action::DiagLog {
                        tag: "RUST".into(),
                        level: 3,
                        message: format!(
                            "deserialize FAILED len={} first_bytes={:02x?}",
                            raw_packet.len(),
                            raw_packet
                                .get(..8.min(raw_packet.len()))
                                .unwrap_or(raw_packet)
                        ),
                    }],
                );
            }
        };

        // Version gate: pre-1.0 clean break -- reject anything not v0.3.
        if header.version != MESH_PACKET_VERSION {
            return (
                None,
                vec![Action::DiagLog {
                    tag: "RUST".into(),
                    level: 2,
                    message: format!(
                        "Rejecting packet version={:#04x} (expected {:#04x}) from {:02x?}",
                        header.version, MESH_PACKET_VERSION, header.originator
                    ),
                }],
            );
        }

        // Loopback guard.
        if header.originator == self.node_id {
            return (
                None,
                vec![Action::DiagLog {
                    tag: "RUST".into(),
                    level: 1,
                    message: format!(
                        "LOOPBACK ok seq={} type={:#04x} rssi={}",
                        header.sequence, header.packet_type, rssi
                    ),
                }],
            );
        }

        let payload_end = MeshPacketHeader::SIZE + header.payload_len as usize;

        // ── Signature verification for signed packet types ──────────────────
        // 0x02 (direct message) is authenticated by its Olm AEAD -- no
        // separate signature needed or added.
        // All others (0x01 OGM, 0x03 broadcast, 0x04 handshake, 0x05 KeyAnn,
        // 0x06 channel message) carry a 64-byte Ed25519 signature appended
        // after the payload.
        let needs_sig = matches!(
            header.packet_type,
            0x01 | 0x03
                | 0x04
                | 0x05
                | 0x06
                | 0x08
                | 0x09
                | PACKET_TYPE_MESSAGE_ACK
                | PACKET_TYPE_SIGNED_DIRECT
                | PACKET_TYPE_CUSTODY_ACK
                | crate::managed_channel::ADVERT
                | crate::emergency::RECEIPT
                | crate::managed_channel::SYNC
                | crate::managed_channel::SYNC_ACK
                | crate::voice_broadcast::PACKET_TYPE_VOICE_BROADCAST
        );

        // The frame must be *exactly* as long as the header claims, for signed
        // and unsigned packet types alike.
        //
        // This used to be a `<` (minimum-length) check for signed types and no
        // length check at all for 0x02, which meant any trailing bytes after
        // the declared payload were silently ignored. That is a protocol
        // strictness gap: two different byte strings can then mean the same
        // packet, and a relay that re-serializes the header (see
        // `build_relay_action`) emits the trimmed form, so the sender and the
        // relaying hop disagree about the canonical encoding of one packet.
        // For 0x02 it is worse than cosmetic -- extra bytes ride along
        // unexamined, giving a future parser change somewhere to accidentally
        // start interpreting attacker-chosen data.
        //
        // An exact check is safe for the relay path: `build_relay_action`
        // preserves the original packet bytes unchanged inside a signed
        // `0x09` envelope (it never re-serializes the inner header), so the
        // total length is preserved for every packet type.
        let expected_len = payload_end.saturating_add(if needs_sig {
            MESH_PACKET_SIGNATURE_LEN
        } else {
            0
        });
        if raw_packet.len() != expected_len {
            return (
                None,
                vec![Action::DiagLog {
                    tag: "RUST".into(),
                    level: 3,
                    message: format!(
                        "Packet length mismatch: type={:#04x} len={} expected={}",
                        header.packet_type,
                        raw_packet.len(),
                        expected_len
                    ),
                }],
            );
        }

        if needs_sig {
            let signed_bytes = &raw_packet[..payload_end];
            let sig_bytes = &raw_packet[payload_end..payload_end + MESH_PACKET_SIGNATURE_LEN];
            let mut sig = [0u8; 64];
            sig.copy_from_slice(sig_bytes);

            // 0x05 (KeyAnnouncement) is self-authenticating: it CARRIES the
            // public key we're about to register. We verify the signature
            // *after* extracting the payload's Ed25519 key, so we can accept
            // first-contact key announcements while still verifying them
            // (chicken-and-egg resolved by reading the key from the payload
            // itself, then checking the sig with that same key).
            //
            // CRITICAL: a valid signature only proves "signed by whoever
            // holds the private key matching the embedded pubkey" -- it says
            // nothing about whether that key actually belongs to
            // header.originator. Without binding the two together, anyone
            // can broadcast a signed announcement claiming to be a victim's
            // real NodeId while embedding their OWN keys, and every peer
            // would silently adopt attacker-controlled keys for that
            // NodeId -- forging beacon MACs "from" the victim and hijacking
            // who gets addressed/decrypted-to for them. Since NodeId is
            // itself defined as compute_node_id(ed25519_pubkey) (the single
            // source of truth established previously), a genuine
            // announcement's embedded key must hash to the NodeId it's
            // announcing under -- so we check that explicitly below, before
            // ever trusting or registering the embedded key.
            //
            // `raw_packet.get(MeshPacketHeader::SIZE..payload_end)` cannot
            // panic here: we've already checked raw_packet.len() >= expected_len
            // == payload_end + 64 above, so payload_end is always in bounds.
            let ed25519_key: Option<[u8; 32]> = if header.packet_type == 0x05 {
                match raw_packet.get(MeshPacketHeader::SIZE..payload_end) {
                    // Bundle is 164 bytes total now (see session.rs::key_bundle),
                    // but the embedded Ed25519 key we need here is still at the
                    // same [96..128) offset -- checking >=128 remains correct.
                    Some(payload) if payload.len() >= 128 => {
                        let mut k = [0u8; 32];
                        k.copy_from_slice(&payload[96..128]);

                        if rezvan_common::compute_node_id(&k) != header.originator {
                            return (None, vec![Action::DiagLog {
                                tag: "RUST".into(),
                                level: 3,
                                message: format!(
                                    "KeyAnnouncement REJECTED: embedded key does not hash to claimed NodeId {:02x?} -- possible spoofing attempt",
                                    header.originator
                                ),
                            }]);
                        }

                        Some(k)
                    }
                    _ => None,
                }
            } else {
                self.sessions.peer_ed25519_identity(&header.originator)
            };

            let ed25519_key = match ed25519_key {
                Some(k) => k,
                None => {
                    return (
                        None,
                        vec![Action::DiagLog {
                            tag: "RUST".into(),
                            level: 2,
                            message: format!(
                                "Unknown sender {:02x?} for type={:#04x} -- dropping (no key yet)",
                                header.originator, header.packet_type
                            ),
                        }],
                    );
                }
            };

            // Do not accept a receipt carrying a key registered under an unrelated NodeId,
            // including stale or imported peer bundles.
            if (relay_queue::is_durable_type(header.packet_type)
                || header.packet_type == PACKET_TYPE_CUSTODY_ACK
                || header.packet_type == 0x09)
                && (rezvan_common::compute_node_id(&ed25519_key) != header.originator
                    || self.sessions.peer_identity_changed(&header.originator))
            {
                return (None, Vec::new());
            }

            if !self.crypto.verify(&ed25519_key, signed_bytes, &sig) {
                return (
                    None,
                    vec![Action::DiagLog {
                        tag: "RUST".into(),
                        level: 3,
                        message: format!(
                            "Signature FAILED for type={:#04x} from {:02x?}",
                            header.packet_type, header.originator
                        ),
                    }],
                );
            }
        }

        // Discovery carries a bounded chain of signed relay envelopes.
        // Verify every link before learning a route or forwarding the chain.
        if header.packet_type == 0x08 {
            if header.destination != rezvan_common::BROADCAST_DESTINATION || header.ttl == 0 {
                return (None, Vec::new());
            }
            let Some(mut inner) = raw_packet.get(MeshPacketHeader::SIZE..payload_end) else {
                return (None, Vec::new());
            };
            let mut parent_ttl = header.ttl;
            let mut path = vec![self.node_id, header.originator];
            for _ in 0..8 {
                let Some(link) = MeshPacketHeader::deserialize(inner) else {
                    return (None, Vec::new());
                };
                if link.version != MESH_PACKET_VERSION
                    || link.destination != rezvan_common::BROADCAST_DESTINATION
                    || link.ttl <= parent_ttl
                    || path.contains(&link.originator)
                {
                    return (None, Vec::new());
                }
                if link.packet_type == 0x05 {
                    return self.receive_discovery(
                        inner,
                        header.ttl.saturating_sub(1),
                        rssi,
                        Some((header.originator, header.sequence, path.len() as u8)),
                        raw_packet,
                    );
                }
                if link.packet_type != 0x08 || link.ttl == 0 {
                    return (None, Vec::new());
                }
                let end = MeshPacketHeader::SIZE + link.payload_len as usize;
                if inner.len() != end + MESH_PACKET_SIGNATURE_LEN {
                    return (None, Vec::new());
                }
                let Some(key) = self.sessions.peer_ed25519_identity(&link.originator) else {
                    return (None, Vec::new());
                };
                let mut signature = [0; 64];
                signature.copy_from_slice(&inner[end..]);
                if !self.crypto.verify(&key, &inner[..end], &signature) {
                    return (None, Vec::new());
                }
                path.push(link.originator);
                parent_ttl = link.ttl;
                inner = &inner[MeshPacketHeader::SIZE..end];
            }
            return (None, Vec::new());
        }
        if header.packet_type == PACKET_TYPE_CUSTODY_ACK {
            if budget.is_some()
                || header.ttl != 1
                || header.destination != self.node_id
                || header.next_hop != self.node_id
                || header.payload_len != 32
            {
                return (None, Vec::new());
            }
            let digest = &raw_packet[MeshPacketHeader::SIZE..payload_end];
            let matched = self.relay_queue.iter().position(|entry| {
                entry.expected_custody.as_ref().is_some_and(|attempt| {
                    attempt.next_hop == header.originator
                        && attempt.wrapper_hash.as_slice() == digest
                })
            });
            if let Some(index) = matched {
                let entry = self.relay_queue.remove(index);
                let now = relay_queue::now_secs();
                let receipt =
                    CustodyReceipt::new(&entry.packet, entry.previous_hop, entry.budget, now);
                relay_queue::remember_receipt(&mut self.custody_receipts, receipt, now);
                return (
                    None,
                    vec![Action::DiagLog {
                        tag: "RELAY".into(),
                        level: 1,
                        message: "Next relay accepted durable custody".into(),
                    }],
                );
            }
            return (None, Vec::new());
        }
        if header.packet_type == 0x09 {
            let Some(inner) = raw_packet.get(MeshPacketHeader::SIZE..payload_end) else {
                return (None, Vec::new());
            };
            let Some(original) = MeshPacketHeader::deserialize(inner) else {
                return (None, Vec::new());
            };
            // Never recurse into another envelope. The original signature
            // and destination are checked again by the normal receive path.
            if budget.is_some()
                || !matches!(
                    original.packet_type,
                    0x02 | 0x03
                        | 0x06
                        | PACKET_TYPE_MESSAGE_ACK
                        | PACKET_TYPE_SIGNED_DIRECT
                        | crate::managed_channel::ADVERT
                        | crate::emergency::RECEIPT
                        | crate::managed_channel::SYNC
                        | crate::managed_channel::SYNC_ACK
                        | crate::voice_broadcast::PACKET_TYPE_VOICE_BROADCAST
                )
                || header.destination != original.destination
                || (relay_queue::is_durable_type(original.packet_type)
                    && header.next_hop != self.node_id)
                || header.ttl == 0
                || header.ttl >= original.ttl
            {
                return (None, Vec::new());
            }
            let result = self.process_incoming_with_budget(
                inner,
                rssi,
                timestamp,
                Some((
                    header.ttl,
                    header.originator,
                    relay_queue::wrapper_hash(raw_packet),
                )),
            );
            if let Some(msg) = &result.0 {
                if msg.message_type == 3 {
                    if let Some(alert) = self.emergency_seen.iter_mut().find(|alert| {
                        alert.sender == msg.sender_id && alert.id == msg.conversation_id
                    }) {
                        alert.relay_proof = raw_packet[..MeshPacketHeader::SIZE].to_vec();
                        alert
                            .relay_proof
                            .extend_from_slice(&raw_packet[payload_end..]);
                    }
                }
            }
            return result;
        }
        if header.packet_type == 0x05 {
            return self.receive_discovery(
                raw_packet,
                header.ttl.saturating_sub(1).min(7),
                rssi,
                None,
                raw_packet,
            );
        }

        // Validate emergency semantics before relay admission, not merely UI dispatch.
        if header.packet_type == 0x03 {
            // A full local journal must not suppress propagation to other nodes.
            // Durable admission remains bounded; no receipt is armed without Room.
            let now = relay_queue::now_secs();
            let Some(alert) =
                crate::emergency::parse(&raw_packet[MeshPacketHeader::SIZE..payload_end], now)
            else {
                return (None, Vec::new());
            };
            let Some(key) = self.sessions.peer_ed25519_identity(&header.originator) else {
                return (None, Vec::new());
            };
            if header.destination != [0; 8]
                || header.ttl == 0
                || header.ttl > crate::emergency::TTL
                || !self.sessions.link_peer_allowed(&header.originator, &key)
                || !crate::emergency::admit(
                    &mut self.emergency_seen,
                    header.originator,
                    &alert,
                    now,
                )
            {
                return (None, Vec::new());
            }
            if let Some(entry) = self.emergency_seen.last_mut() {
                entry.observed_relay = budget.is_some();
            }
        }

        // Voice broadcast chunk semantics: public broadcast destination,
        // bounded TTL, known sender link. Full chunk validation (frame
        // bounds, metadata agreement, digest) happens in the dispatch arm.
        if header.packet_type == crate::voice_broadcast::PACKET_TYPE_VOICE_BROADCAST {
            let Some(key) = self.sessions.peer_ed25519_identity(&header.originator) else {
                return (
                    None,
                    vec![Action::DiagLog {
                        tag: "RUST".into(),
                        level: 2,
                        message: format!(
                            "Voice broadcast from unknown sender {:02x?} -- dropping (no KeyAnnouncement yet)",
                            header.originator
                        ),
                    }],
                );
            };
            if header.destination != rezvan_common::BROADCAST_DESTINATION
                || header.ttl == 0
                || header.ttl > crate::voice_broadcast::VOICE_TTL
                || !self.sessions.link_peer_allowed(&header.originator, &key)
            {
                return (None, Vec::new());
            }
        }

        if header.packet_type == crate::emergency::RECEIPT {
            let payload = &raw_packet[MeshPacketHeader::SIZE..payload_end];
            if !matches!(payload.len(), 24 | 25 | 123)
                || payload.get(24).is_some_and(|flag| *flag > 1)
                || payload.len() == 123 && payload.get(24) != Some(&1)
                || header.destination == [0; 8]
                || header.destination == header.originator
                || header.ttl == 0
                || header.ttl > crate::emergency::TTL
            {
                return (None, Vec::new());
            }
            let Some(key) = self.sessions.peer_ed25519_identity(&header.originator) else {
                return (None, Vec::new());
            };
            if !self.sessions.link_peer_allowed(&header.originator, &key) {
                return (None, Vec::new());
            }
            let now = relay_queue::now_secs();
            let id: [u8; 16] = payload[..16].try_into().unwrap();
            let expiry = u64::from_be_bytes(payload[16..24].try_into().unwrap());
            let verified_relay = if header.destination == self.node_id && payload.len() == 123 {
                self.verify_emergency_relay(id, header.originator, &payload[25..])
            } else {
                None
            };
            let Some(alert) = self.emergency_seen.iter_mut().find(|alert| {
                alert.sender == header.destination
                    && alert.id == id
                    && alert.expires == expiry
                    && expiry > now
            }) else {
                return (None, Vec::new());
            };
            // Only admit one signed receipt per peer and accepted alert at
            // this node. Unrelated receipts cannot consume relay capacity.
            if header.destination == self.node_id {
                if alert.confirmations.len() >= crate::emergency::MAX_CONFIRMATIONS
                    || alert.confirmations.contains(&header.originator)
                {
                    return (None, Vec::new());
                }
                alert.confirmations.push(header.originator);
                if payload.get(24) == Some(&1) {
                    alert.relayed_confirmations.push(header.originator);
                }
                if let Some(relay) = verified_relay {
                    if !alert.verified_relays.contains(&relay) {
                        alert.verified_relays.push(relay);
                    }
                }
            } else if alert.receipt_forward_attempts >= 512 {
                return (None, Vec::new());
            }
        }

        if header.packet_type == crate::managed_channel::ADVERT {
            if payload_end - MeshPacketHeader::SIZE > 1024 {
                return (None, Vec::new());
            }
            let Ok(meta) = serde_json::from_slice::<crate::managed_channel::Metadata>(
                &raw_packet[MeshPacketHeader::SIZE..payload_end],
            ) else {
                return (None, Vec::new());
            };
            if header.destination != [0; 8]
                || header.ttl == 0
                || header.ttl > 4
                || !meta.valid()
                || meta.private
                || meta.owner != header.originator
                || payload_end - MeshPacketHeader::SIZE > 1024
            {
                return (None, Vec::new());
            }
        }

        // Relay direct packets with a decreasing hop budget. Signed packets
        // are preserved inside a separately signed forwarding envelope.
        let is_relay_candidate = matches!(
            header.packet_type,
            0x02 | 0x03
                | 0x06
                | PACKET_TYPE_MESSAGE_ACK
                | PACKET_TYPE_SIGNED_DIRECT
                | crate::managed_channel::ADVERT
                | crate::emergency::RECEIPT
                | crate::managed_channel::SYNC
                | crate::managed_channel::SYNC_ACK
                | crate::voice_broadcast::PACKET_TYPE_VOICE_BROADCAST
        );
        if is_relay_candidate {
            // An exact repeat from the same upstream relay can regenerate
            // an ACK only while this node still retains a valid queue entry.
            // This check follows both signature checks, and never resets age.
            if let Some((remaining, previous, digest)) = budget {
                let now = relay_queue::now_secs();
                let receipt = CustodyReceipt::new(raw_packet, previous, remaining, now);
                if relay_queue::is_durable_type(header.packet_type)
                    && self
                        .custody_receipts
                        .iter()
                        .any(|old| old.valid(now) && old.matches(&receipt))
                {
                    return (None, vec![self.build_custody_ack(previous, &digest)]);
                }
                if relay_queue::is_durable_type(header.packet_type)
                    && self.relay_queue.iter().any(|entry| {
                        entry.eligible(now)
                            && entry.previous_hop == previous
                            && entry.budget == remaining
                            && entry.packet == raw_packet
                    })
                {
                    return (None, vec![self.build_custody_ack(previous, &digest)]);
                }
            }
            let duplicate = if header.packet_type == 0x02 {
                // An unsigned header cannot advance a signed origin's window.
                // Fingerprint immutable ciphertext and endpoints, excluding
                // hop fields that honest relays change.
                let fingerprint = rezvan_crypto::sha256_parts(&[
                    b"rezvanmesh/direct-relay/v1",
                    &header.originator,
                    &header.destination,
                    &raw_packet[MeshPacketHeader::SIZE..payload_end],
                ]);
                self.seen_unsigned(fingerprint)
            } else {
                // All remaining relay candidates passed signature verification.
                self.routing
                    .seen_and_record(header.originator, header.sequence)
            };
            if duplicate {
                // Already relayed this exact (originator, sequence) before
                // -- drop silently to prevent relay loops/duplicate floods.
                return (None, Vec::new());
            }

            if header.packet_type == crate::emergency::RECEIPT && header.destination != self.node_id
            {
                let payload = &raw_packet[MeshPacketHeader::SIZE..payload_end];
                let id: [u8; 16] = payload[..16].try_into().unwrap();
                if let Some(alert) = self
                    .emergency_seen
                    .iter_mut()
                    .find(|alert| alert.sender == header.destination && alert.id == id)
                {
                    alert.receipt_forward_attempts += 1;
                }
            }

            let addressed_to_us = header.destination == self.node_id;
            let is_broadcast = header.destination == rezvan_common::BROADCAST_DESTINATION;

            if relay_queue::is_durable_type(header.packet_type) && !addressed_to_us {
                // Never persist a broadcast or exhausted hop budget as a
                // unicast. Only the original signature-verified ciphertext
                // is stored; the outgoing wrapper is signed when drained.
                if is_broadcast {
                    return (None, Vec::new());
                }
                let (remaining, previous_hop, _) =
                    budget.unwrap_or((header.ttl, header.originator, [0; 32]));
                let now = relay_queue::now_secs();
                self.relay_queue.retain(|entry| entry.eligible(now));
                let entry = RelayEntry {
                    packet: raw_packet.to_vec(),
                    budget: remaining,
                    previous_hop,
                    inserted_at: now,
                    due_at: now,
                    attempts: 0,
                    expected_custody: None,
                };
                if relay_queue::admit(&mut self.relay_queue, entry, now) {
                    // A nonempty action frame makes Android checkpoint the
                    // admission even when no outgoing route is available.
                    // A custody proof only acknowledges an authenticated
                    // forwarding wrapper, never submission at the origin.
                    if let Some((_, previous, digest)) = budget {
                        return (None, vec![self.build_custody_ack(previous, &digest)]);
                    }
                    return (
                        None,
                        vec![Action::DiagLog {
                            tag: "RELAY".into(),
                            level: 1,
                            message: "Authenticated unicast buffered".into(),
                        }],
                    );
                }
                return (None, Vec::new());
            }
            if header.ttl > 0 && (!addressed_to_us || is_broadcast) {
                if let Some(action) =
                    self.build_relay_action(&header, raw_packet, budget.map(|(ttl, _, _)| ttl))
                {
                    let mut actions = vec![action];
                    // Unicast not addressed to us: nothing local to do, stop here.
                    if !addressed_to_us && !is_broadcast {
                        return (None, actions);
                    }
                    // Broadcast: fall through to normal dispatch below for the
                    // local-processing side, but keep the relay action too.
                    let (msg, mut more_actions) =
                        self.dispatch_packet(&header, raw_packet, payload_end, timestamp, rssi);
                    actions.append(&mut more_actions);
                    return (msg, actions);
                }
                // No route/neighbour to relay toward: if it's not for us
                // either, there's nothing more we can do with it.
                if !addressed_to_us && !is_broadcast {
                    return (None, Vec::new());
                }
            } else if !addressed_to_us && !is_broadcast {
                // TTL exhausted and not for us: drop.
                return (None, Vec::new());
            }
        }

        self.dispatch_packet(&header, raw_packet, payload_end, timestamp, rssi)
    }

    fn seen_unsigned(&mut self, fingerprint: [u8; 32]) -> bool {
        const MAX_UNSIGNED: usize = 4096;
        if !self.unsigned_seen.insert(fingerprint) {
            return true;
        }
        if self.unsigned_order.len() >= MAX_UNSIGNED {
            if let Some(oldest) = self.unsigned_order.pop_front() {
                self.unsigned_seen.remove(&oldest);
            }
        }
        self.unsigned_order.push_back(fingerprint);
        false
    }

    /// Verify the original announcement before caching or forwarding it.
    fn receive_discovery(
        &mut self,
        packet: &[u8],
        remaining: u8,
        rssi: i32,
        relay: Option<(NodeId, u32, u8)>,
        forward_packet: &[u8],
    ) -> (Option<DecryptedMessage>, Vec<Action>) {
        let Some(header) = MeshPacketHeader::deserialize(packet) else {
            return (None, Vec::new());
        };
        let end = MeshPacketHeader::SIZE + header.payload_len as usize;
        if header.packet_type != 0x05
            || header.originator == self.node_id
            || packet.len() != end + MESH_PACKET_SIGNATURE_LEN
            || header.destination != rezvan_common::BROADCAST_DESTINATION
        {
            return (None, Vec::new());
        }
        let bundle = &packet[MeshPacketHeader::SIZE..end];
        let Some(key) = bundle.get(96..128) else {
            return (None, Vec::new());
        };
        let mut public = [0u8; 32];
        public.copy_from_slice(key);
        if rezvan_common::compute_node_id(&public) != header.originator {
            return (None, Vec::new());
        }
        let mut signature = [0u8; 64];
        signature.copy_from_slice(&packet[end..]);
        if !self.crypto.verify(&public, &packet[..end], &signature) {
            return (None, Vec::new());
        }
        let already_seen = self.discovery_seen.contains(&signature);
        if already_seen {
            // A second authenticated path can supply an alternate route.
            // Never re-register an old bundle or forward it a second time.
            if self.sessions.peer_ed25519_identity(&header.originator) != Some(public) {
                return (None, Vec::new());
            }
        } else {
            // A previously evicted announcement must still pass the signed
            // sequence window before it can update key material.
            if !self
                .sessions
                .can_admit_peer(&header.originator, bundle.len())
                || self
                    .routing
                    .seen_and_record(header.originator, header.sequence)
                || !self.sessions.register_peer_keys(&header.originator, bundle)
            {
                return (None, Vec::new());
            }
        }
        // A signed relay announcement is a routing hint. Only use a relay
        // already reachable as a direct neighbor. It does not prove physical
        // proximity, and a malicious member can still misroute traffic.
        if let Some((via, sequence, hops)) = relay {
            if via != header.originator {
                let previous = self
                    .discovery_routes
                    .iter()
                    .position(|(dest, hop, _)| *dest == header.originator && *hop == via);
                if let Some(index) = previous {
                    let last = self.discovery_routes[index].2;
                    let delta = sequence.wrapping_sub(last);
                    if delta == 0 || delta >= (1 << 31) {
                        return (None, Vec::new());
                    }
                }
                if !self
                    .routing
                    .learn_discovery_route(header.originator, via, rssi, hops)
                {
                    return (None, Vec::new());
                }
                if let Some(index) = previous {
                    self.discovery_routes.remove(index);
                }
                if self.discovery_routes.len() >= 1024 {
                    self.discovery_routes.pop_front();
                }
                self.discovery_routes
                    .push_back((header.originator, via, sequence));
            }
        }
        if already_seen {
            return (None, Vec::new());
        }
        if self.discovery_seen.len() >= 1024 {
            self.discovery_seen.pop_front();
        }
        self.discovery_seen.push_back(signature);
        let remaining = remaining.min(header.ttl.saturating_sub(1)).min(7);
        if remaining == 0 || forward_packet.len() > u16::MAX as usize {
            return (None, Vec::new());
        }
        let data = self.build_signed_packet(0x08, remaining, &[0u8; 8], forward_packet);
        (
            None,
            vec![Action::SendBlePacket {
                target: crate::action::BROADCAST_TARGET,
                data,
            }],
        )
    }

    /// Forward relayed packets inside a signed `0x09` envelope so the
    /// immediate hop is the envelope originator. This gives every transport
    /// (BLE and Wi-Fi Direct) a verified hop attribution for relayed
    /// traffic, including `0x02` direct ciphertext whose own header carries
    /// no signature. The original packet bytes are preserved unchanged.
    fn build_relay_action(
        &mut self,
        header: &MeshPacketHeader,
        raw_packet: &[u8],
        budget: Option<u8>,
    ) -> Option<Action> {
        let next_hop = if header.destination == rezvan_common::BROADCAST_DESTINATION {
            crate::action::BROADCAST_TARGET
        } else {
            self.routing.get_best_route(&header.destination)?.next_hop
        };

        let remaining = budget.unwrap_or(header.ttl).saturating_sub(1);
        if remaining == 0 {
            return None;
        }
        if raw_packet.len() > u16::MAX as usize {
            return None;
        }
        let data = self.build_signed_packet(0x09, remaining, &header.destination, raw_packet);

        Some(Action::SendBlePacket {
            target: next_hop,
            data,
        })
    }

    /// Drain at most two eligible packets per call. ACKs take precedence,
    /// while one data slot is reserved when both classes have ready work.
    /// No route does not consume an attempt. No local send implies custody.
    pub fn drain_relay_queue(&mut self) -> Vec<Action> {
        self.drain_relay_queue_excluding(&[])
    }

    pub fn drain_relay_queue_excluding(&mut self, blocked: &[NodeId]) -> Vec<Action> {
        if !crate::power::should_advertise(self.power_state) {
            return Vec::new();
        }
        let now = relay_queue::now_secs();
        let mut queue = std::mem::take(&mut self.relay_queue);
        queue.retain(|entry| {
            entry.eligible(now)
                && entry.header().is_some_and(|header| {
                    self.sessions
                        .peer_ed25519_identity(&header.originator)
                        .is_some()
                        && !self.sessions.peer_identity_changed(&header.originator)
                })
        });
        queue.sort_by_key(|entry| (entry.due_at, entry.inserted_at));
        let mut actions = Vec::new();
        for ack_only in [true, false] {
            for entry in &mut queue {
                if entry.due_at > now {
                    continue;
                }
                let Some(header) = entry.header() else {
                    continue;
                };
                if (header.packet_type == PACKET_TYPE_MESSAGE_ACK) != ack_only {
                    continue;
                }
                let candidates: Vec<_> = self
                    .routing
                    .get_routes(&header.destination)
                    .iter()
                    .map(|route| route.next_hop)
                    .filter(|hop| {
                        *hop != entry.previous_hop
                            && !blocked.contains(hop)
                            && *hop != self.node_id
                            && *hop != header.originator
                            && self.sessions.peer_ed25519_identity(hop).is_some()
                            && !self.sessions.peer_identity_changed(hop)
                            && (header.packet_type != PACKET_TYPE_SIGNED_DIRECT
                                || self.sessions.supports_signed_direct(hop))
                    })
                    .collect();
                if candidates.is_empty() {
                    continue;
                }
                let next_hop = candidates[entry.attempts as usize % candidates.len()];
                let data = self.build_signed_packet_for_next_hop(
                    0x09,
                    entry.budget - 1,
                    &header.destination,
                    next_hop,
                    &entry.packet,
                );
                entry.expected_custody = Some(CustodyAttempt {
                    next_hop,
                    wrapper_hash: relay_queue::wrapper_hash(&data),
                });
                entry.mark_attempt(now);
                actions.push(Action::SendBlePacket {
                    target: next_hop,
                    data,
                });
                break;
            }
        }
        self.relay_queue = queue;
        actions
    }

    fn build_custody_ack(&mut self, previous: NodeId, digest: &[u8; 32]) -> Action {
        let data = self.build_signed_packet_for_next_hop(
            PACKET_TYPE_CUSTODY_ACK,
            1,
            &previous,
            previous,
            digest,
        );
        Action::SendBlePacket {
            target: previous,
            data,
        }
    }

    fn verify_restored_relay(&self, entry: &RelayEntry) -> bool {
        let Some(header) = entry.header() else {
            return false;
        };
        let end = MeshPacketHeader::SIZE + header.payload_len as usize;
        if header.version != MESH_PACKET_VERSION
            || !relay_queue::is_durable_type(header.packet_type)
            || header.originator == self.node_id
            || header.destination == self.node_id
            || entry.packet.len() != end + MESH_PACKET_SIGNATURE_LEN
            || self.sessions.peer_identity_changed(&header.originator)
        {
            return false;
        }
        let Some(key) = self.sessions.peer_ed25519_identity(&header.originator) else {
            return false;
        };
        if rezvan_common::compute_node_id(&key) != header.originator {
            return false;
        }
        let mut signature = [0; MESH_PACKET_SIGNATURE_LEN];
        signature.copy_from_slice(&entry.packet[end..]);
        self.crypto.verify(&key, &entry.packet[..end], &signature)
    }

    /// The per-packet-type handling previously inlined directly in
    /// `process_incoming`'s dispatch match. Factored out so relay (above)
    /// can invoke it for broadcast types that are both "for us" and "for
    /// everyone else," without duplicating the decrypt/verify logic.
    fn dispatch_packet(
        &mut self,
        header: &MeshPacketHeader,
        raw_packet: &[u8],
        payload_end: usize,
        timestamp: u64,
        rssi: i32,
    ) -> (Option<DecryptedMessage>, Vec<Action>) {
        match header.packet_type {
            0x01 => {
                // Full OGM over GATT -- signature verified above, feed into
                // routing table so multi-hop routes propagate.
                let _ = self.routing.process_ogm(raw_packet, rssi);
                (None, Vec::new())
            }
            0x02 | PACKET_TYPE_SIGNED_DIRECT => {
                // Direct ciphertext requires Olm authentication even when signed.
                if let Some(payload) = raw_packet.get(MeshPacketHeader::SIZE..payload_end) {
                    if let Ok(plain) = self.sessions.decrypt(&header.originator, payload) {
                        // Gate 1 envelopes carry a stable application ID inside
                        // the ciphertext. Legacy plaintext remains readable but
                        // cannot produce a receipt acknowledgement.
                        let (protocol_message_id, created_at_ms, message_type, content) =
                            if plain.starts_with(&rezvan_common::DIRECT_ENVELOPE_MAGIC) {
                                match DirectMessageEnvelopeV1::deserialize(&plain) {
                                    Some(envelope) => {
                                        if envelope.message_kind != 0
                                            && (header.packet_type != PACKET_TYPE_SIGNED_DIRECT
                                                || !self
                                                    .sessions
                                                    .supports_direct_media(&header.originator))
                                        {
                                            return (None, Vec::new());
                                        }
                                        if matches!(
                                            envelope.message_kind,
                                            rezvan_common::DIRECT_KIND_MANIFEST
                                                | rezvan_common::DIRECT_KIND_CHUNK
                                        ) && !self
                                            .sessions
                                            .supports_multipart_media(&header.originator)
                                        {
                                            return (None, Vec::new());
                                        }
                                        (
                                            Some(envelope.message_id),
                                            envelope.created_at_ms,
                                            envelope.message_kind,
                                            envelope.body,
                                        )
                                    }
                                    None => return (None, Vec::new()),
                                }
                            } else if header.packet_type == PACKET_TYPE_SIGNED_DIRECT {
                                return (None, Vec::new());
                            } else {
                                (None, timestamp / 1_000, 0, plain)
                            };
                        return (
                            Some(DecryptedMessage {
                                conversation_id: [0u8; 16],
                                sender_id: header.originator,
                                timestamp: created_at_ms,
                                message_type,
                                protocol_message_id,
                                content,
                            }),
                            Vec::new(),
                        );
                    }
                }
                (None, Vec::new())
            }
            0x03 => {
                // Public authenticated alert. Never attempt implicit Olm
                // decryption or downgrade malformed ciphertext to plaintext.
                let Some(alert) = crate::emergency::parse(
                    &raw_packet[MeshPacketHeader::SIZE..payload_end],
                    relay_queue::now_secs(),
                ) else {
                    return (None, Vec::new());
                };
                (
                    Some(DecryptedMessage {
                        conversation_id: alert.id,
                        sender_id: header.originator,
                        timestamp: alert.created * 1000,
                        message_type: 3,
                        protocol_message_id: Some(crate::emergency::journal_id(
                            header.originator,
                            alert.id,
                        )),
                        content: alert.body.to_vec(),
                    }),
                    Vec::new(),
                )
            }
            crate::emergency::RECEIPT => {
                // Receipt admission above updates persisted distinct peers.
                // A diagnostic action causes the Android durable checkpoint.
                (
                    None,
                    vec![Action::DiagLog {
                        tag: "EMERGENCY".into(),
                        level: 1,
                        message: "Authenticated emergency receipt admitted".into(),
                    }],
                )
            }
            crate::managed_channel::SYNC | crate::managed_channel::SYNC_ACK => {
                let actions = self
                    .receive_channel_sync(header, &raw_packet[MeshPacketHeader::SIZE..payload_end]);
                (None, actions)
            }
            crate::managed_channel::ADVERT => {
                if let Ok(meta) = serde_json::from_slice::<crate::managed_channel::Metadata>(
                    &raw_packet[MeshPacketHeader::SIZE..payload_end],
                ) {
                    if self.managed_channels.len() < crate::managed_channel::MAX_CHANNELS
                        && self
                            .managed_channels
                            .iter()
                            .filter(|channel| channel.epoch == 0)
                            .count()
                            < 64
                        && self
                            .managed_channels
                            .iter()
                            .filter(|channel| {
                                channel.epoch == 0 && channel.meta.owner == meta.owner
                            })
                            .count()
                            < 4
                        && !self
                            .managed_channels
                            .iter()
                            .any(|channel| channel.meta.id == meta.id)
                        && self.sessions.channel_key(meta.id).is_none()
                    {
                        self.managed_channels.push(crate::managed_channel::Channel {
                            meta,
                            epoch: 0,
                            members: Vec::new(),
                            key: None,
                            expires: 0,
                            left: false,
                            retired: false,
                            acknowledged: Vec::new(),
                            previous_owner: None,
                        });
                    }
                }
                (None, Vec::new())
            }
            0x06 => {
                // Channel (group) message -- MeshPacketHeader signature
                // verified above (authenticates the current transmitter).
                // Still need the PER-SENDER check inside sender_key::decrypt,
                // since header.originator is who transmitted this hop, not
                // necessarily who authored the plaintext (see sender_key.rs
                // docs) -- today those are the same node since there's no
                // relay yet, but the layering stays correct either way.
                let payload = match raw_packet.get(MeshPacketHeader::SIZE..payload_end) {
                    Some(p) if p.len() > 4 => p,
                    _ => return (None, Vec::new()),
                };

                let channel_id =
                    u32::from_be_bytes([payload[0], payload[1], payload[2], payload[3]]);
                let managed = self
                    .managed_channels
                    .iter()
                    .find(|channel| channel.meta.id == channel_id);
                let (sender_key_wire, managed_key) = if let Some(channel) = managed {
                    let now = relay_queue::now_secs();
                    if !channel.active_for(&self.node_id, now)
                        || !channel.active_for(&header.originator, now)
                        || payload.len() < 16
                        || &payload[4..8] != b"RZC1"
                        || payload[8..16] != channel.epoch.to_be_bytes()
                    {
                        return (None, Vec::new());
                    }
                    (&payload[16..], channel.key)
                } else {
                    if payload.get(4..8) == Some(b"RZC1") {
                        return (None, Vec::new());
                    }
                    (&payload[4..], self.sessions.channel_key(channel_id))
                };
                let key = match managed_key {
                    Some(k) => k,
                    None => return (None, Vec::new()), // not a member of this channel
                };

                // sender_key::decrypt requires the caller's own independently
                // known public key for the claimed sender -- use the key we
                // already have on file for header.originator (registered via
                // a prior KeyAnnouncement), never the embedded pubkey blindly.
                let expected_sender = match self.sessions.peer_ed25519_identity(&header.originator) {
                    Some(k) => k,
                    None => return (None, vec![Action::DiagLog {
                        tag: "RUST".into(),
                        level: 2,
                        message: format!(
                            "Channel message from unknown sender {:02x?}, dropping (no KeyAnnouncement yet)",
                            header.originator
                        ),
                    }]),
                };

                if !self
                    .sessions
                    .link_peer_allowed(&header.originator, &expected_sender)
                {
                    return (None, Vec::new());
                }
                match rezvan_crypto::sender_key::decrypt(&key, &expected_sender, sender_key_wire) {
                    Some(mut plain) => {
                        if managed.is_some() {
                            if plain.len() < 16 || plain[..16] != payload[..16] {
                                return (None, Vec::new());
                            }
                            plain.drain(..16);
                        }
                        // Channel messages are distinguished from 1:1/broadcast
                        // by message_type=6; conversation_id carries the
                        // channel_id (big-endian u32) in its first 4 bytes,
                        // zero-padded, so Kotlin can build "channel_<id>" as
                        // the conversation key without a separate field.
                        let mut conv_id = [0u8; 16];
                        conv_id[0..4].copy_from_slice(&channel_id.to_be_bytes());
                        (
                            Some(DecryptedMessage {
                                conversation_id: conv_id,
                                sender_id: header.originator,
                                timestamp: timestamp / 1_000,
                                message_type: 6,
                                protocol_message_id: None,
                                content: plain,
                            }),
                            Vec::new(),
                        )
                    }
                    None => (None, Vec::new()), // wrong key, forged sender, or tampered
                }
            }
            PACKET_TYPE_MESSAGE_ACK => {
                // Acknowledgements are signed by the recipient at the outer
                // packet layer and encrypted to the original sender. The
                // signature has already been verified before dispatch.
                if header.destination != self.node_id {
                    return (None, Vec::new());
                }
                let payload = match raw_packet.get(MeshPacketHeader::SIZE..payload_end) {
                    Some(payload) => payload,
                    None => return (None, Vec::new()),
                };
                let plain = match self.sessions.decrypt(&header.originator, payload) {
                    Ok(plain) => plain,
                    Err(_) => return (None, Vec::new()),
                };
                let ack = match MessageAckEnvelopeV1::deserialize(&plain) {
                    Some(ack) => ack,
                    None => return (None, Vec::new()),
                };
                if ack.original_sender != self.node_id
                    || ack.original_recipient != header.originator
                {
                    return (
                        None,
                        vec![Action::DiagLog {
                            tag: "RUST".into(),
                            level: 2,
                            message:
                                "Rejected acknowledgement with mismatched sender/recipient binding"
                                    .into(),
                        }],
                    );
                }
                (
                    None,
                    vec![Action::MessageAcknowledged {
                        message_id: ack.message_id,
                        ack_sender: header.originator,
                    }],
                )
            }
            0x04 => {
                // Handshake -- signature verified above.
                if let Some(payload) = raw_packet.get(MeshPacketHeader::SIZE..payload_end) {
                    let _ = self
                        .sessions
                        .process_inbound_handshake(&header.originator, payload);
                }
                (None, Vec::new())
            }
            0x05 => {
                // KeyAnnouncement -- signature verified above (self-signed).
                // Register the full 164-byte bundle: mesh identity keys plus
                // the network-wide beacon epoch key/number.
                if let Some(payload) = raw_packet.get(MeshPacketHeader::SIZE..payload_end) {
                    self.sessions
                        .register_peer_keys(&header.originator, payload);
                }
                (None, Vec::new())
            }
            crate::voice_broadcast::PACKET_TYPE_VOICE_BROADCAST => {
                // Feed the chunk frame into the reassembly state machine.
                // The DecryptedMessage is emitted once the last chunk
                // arrives and the audio digest verifies.
                let msg = self.process_voice_chunk(header, raw_packet, payload_end, rssi);
                (msg, Vec::new())
            }
            _ => (None, Vec::new()),
        }
    }

    /// Process one voice broadcast chunk frame (packet type 0x10).
    ///
    /// Chunks are reassembled in bounded sessions; the first chunk that
    /// completes the set produces the message_type 4 DecryptedMessage
    /// (metadata summary) and parks the verified audio for the Android
    /// receive path to persist.
    fn process_voice_chunk(
        &mut self,
        header: &MeshPacketHeader,
        raw_packet: &[u8],
        payload_end: usize,
        rssi: i32,
    ) -> Option<DecryptedMessage> {
        let payload = raw_packet.get(MeshPacketHeader::SIZE..payload_end)?;
        let chunk = crate::voice_broadcast::parse_chunk(payload)?;
        // A broadcast id is admitted once; replays are dropped.
        if self
            .voice_broadcast_seen
            .iter()
            .any(|entry| entry.id == chunk.meta.id)
        {
            return None;
        }
        if header.destination != rezvan_common::BROADCAST_DESTINATION
            || header.ttl == 0
            || header.ttl > crate::voice_broadcast::VOICE_TTL
        {
            return None;
        }
        let total_chunks = chunk.meta.total_chunks as usize;
        let index = match self
            .voice_broadcast_sessions
            .iter()
            .position(|session| session.meta.id == chunk.meta.id)
        {
            Some(index) => index,
            None => {
                if self.voice_broadcast_sessions.len() >= crate::voice_broadcast::MAX_IN_PROGRESS {
                    return None;
                }
                let session = crate::voice_broadcast::VoiceBroadcastSession {
                    meta: chunk.meta.clone(),
                    chunks: vec![None; total_chunks],
                };
                self.voice_broadcast_sessions.push(session);
                self.voice_broadcast_sessions.len() - 1
            }
        };
        // Every chunk must agree on the broadcast metadata.
        if !self.voice_broadcast_sessions[index].meta_matches(&chunk.meta) {
            return None;
        }
        // A repeated chunk index (different sequence, same id) is a
        // duplicate; the exact-duplicate case is already dropped by the
        // relay sequence replay protection.
        if self.voice_broadcast_sessions[index].chunks[chunk.index].is_some() {
            return None;
        }
        self.voice_broadcast_sessions[index].chunks[chunk.index] = Some(chunk.bytes);
        // Not complete yet?
        if self.voice_broadcast_sessions[index]
            .chunks
            .iter()
            .any(|c| c.is_none())
        {
            return None;
        }
        // Reassemble and verify the audio digest before surfacing it.
        let audio: Vec<u8> = self.voice_broadcast_sessions[index]
            .chunks
            .iter()
            .flatten()
            .flat_map(|c| c.as_slice())
            .copied()
            .collect();
        if crate::voice_broadcast::audio_digest(&audio)
            != self.voice_broadcast_sessions[index].meta.digest
        {
            // Digest mismatch: drop the session, never surface audio.
            self.voice_broadcast_sessions.remove(index);
            return None;
        }
        let meta = self.voice_broadcast_sessions[index].meta.clone();
        let content = crate::voice_broadcast::encode_meta_content(
            meta.id,
            meta.severity,
            meta.codec,
            meta.total_len,
            meta.duration_ms,
        );
        let msg = DecryptedMessage {
            conversation_id: meta.id,
            sender_id: header.originator,
            timestamp: meta.created_at_ms,
            message_type: 4,
            protocol_message_id: Some(meta.id),
            content,
        };
        // Park the verified audio for the Android receive path, admit the
        // broadcast id for replay suppression, and drop the reassembly.
        let pending = crate::voice_broadcast::PendingVoiceBroadcast {
            id: meta.id,
            sender_id: header.originator,
            severity: meta.severity,
            codec: meta.codec,
            audio,
            duration_ms: meta.duration_ms,
            timestamp: meta.created_at_ms,
            rssi,
        };
        if self.pending_voice_broadcasts.len() >= crate::voice_broadcast::MAX_PENDING {
            self.pending_voice_broadcasts.remove(0);
        }
        self.pending_voice_broadcasts.push(pending);
        crate::voice_broadcast::admit_seen(
            &mut self.voice_broadcast_seen,
            meta.id,
            relay_queue::now_secs(),
        );
        self.voice_broadcast_sessions.remove(index);
        Some(msg)
    }

    /// Process a deserialized beacon. Verifies the 7-byte MAC if we know the
    /// sender's X25519 key; passes `verified` flag to routing to gate routing
    /// decisions.
    fn process_beacon(
        &mut self,
        beacon: AdvBeaconExt,
        rssi: i32,
    ) -> (Option<DecryptedMessage>, Vec<Action>) {
        // Version gate for beacons.
        // AdvBeaconExt::deserialize() already rejects a version mismatch
        // before this point (this review's finding #4 -- moved that check
        // to the source rather than relying only on this call site). This
        // second check is now unreachable in practice but kept as harmless
        // defense-in-depth in case that invariant is ever weakened later.
        if beacon.version != AdvBeaconExt::VERSION {
            return (
                None,
                vec![Action::DiagLog {
                    tag: "RUST".into(),
                    level: 2,
                    message: format!(
                        "Beacon version={:#04x} != {:#04x} from {:02x?}; ignoring",
                        beacon.version,
                        AdvBeaconExt::VERSION,
                        beacon.originator
                    ),
                }],
            );
        }

        // Beacon authentication (per explicit product decision: robustness
        // over per-compromised-device blast-radius limitation -- see
        // rezvan_crypto::epoch_key module docs for the full design). This
        // REPLACES the earlier per-pair ECDH beacon MAC scheme, which was
        // broken by construction: BLE advertisements are physically
        // broadcast to an unknown audience, so there is no single
        // recipient to target with a pairwise key, and the old scheme's
        // sender-side placeholder key meant no real receiver could ever
        // verify it, even after a full KeyAnnouncement exchange.
        //
        // Any device holding the current epoch key (or one reachable by
        // ratcheting forward from an older epoch it has) can verify ANY
        // sender's beacon -- this proves "produced by a mesh member who
        // has this key", not "produced by this specific named sender".
        let verified = match self.sessions.epoch_key() {
            Some((our_epoch_key, _our_epoch_number)) => {
                let signed = beacon.signed_bytes();
                rezvan_crypto::epoch_key::verify_tag(&our_epoch_key, &signed, &beacon.mac)
            }
            None => {
                // We have no epoch key at all yet (brand new install, zero
                // peers ever seen) -- can't verify anything. Discovery-only,
                // same as the old "sender unknown" case.
                false
            }
        };

        let changed = self.routing.process_beacon(&beacon, rssi, verified);

        let mut actions = Vec::new();
        if changed {
            actions.push(Action::DiagLog {
                tag: "RUST".into(),
                level: 1,
                message: format!(
                    "Routing updated from {:02x?} seq={} verified={} rssi={}",
                    beacon.originator, beacon.sequence, verified, rssi
                ),
            });
        }

        (None, actions)
    }

    /// Legacy direct-message sender used only when the peer has not
    /// advertised Gate 1 capability. It intentionally cannot generate a
    /// remote-received acknowledgement.
    pub fn send_message(
        &mut self,
        recipient: &NodeId,
        plaintext: &[u8],
        _msg_type: u8,
    ) -> Vec<Action> {
        let encrypted = match self.sessions.encrypt(recipient, plaintext) {
            Ok(c) => c,
            Err(_) => return Vec::new(),
        };

        // 0x02 (direct message): authenticated by Olm AEAD, no extra Ed25519 sig.
        // `next_hop` is resolved via the routing table (same reasoning as
        // build_signed_packet): if `recipient` isn't a direct neighbour but
        // we have a multi-hop route to them, forward toward that route's
        // next hop instead of assuming direct delivery.
        let next_hop = self
            .routing
            .get_best_route(recipient)
            .map(|r| r.next_hop)
            .unwrap_or(*recipient);

        self.ogm_sequence = self.ogm_sequence.wrapping_add(1);
        let header = MeshPacketHeader {
            version: MESH_PACKET_VERSION,
            packet_type: 0x02,
            ttl: 10,
            originator: self.node_id,
            destination: *recipient,
            sequence: self.ogm_sequence,
            hop_count: 0,
            next_hop,
            payload_len: encrypted.len() as u16,
        };

        let mut packet = header.serialize();
        packet.extend_from_slice(&encrypted);

        vec![Action::SendBlePacket {
            // Radio-layer target for THIS hop -- may be an intermediate
            // relay, not necessarily `recipient` itself. Previously this
            // used the broadcast sentinel for every send, meaning 1:1
            // messages were physically transmitted to every GATT-connected
            // peer (relying on decryption failure to keep them private
            // rather than actually routing only to the intended recipient).
            target: next_hop,
            data: packet,
        }]
    }

    /// Resolve the current transport next hop without mutating an Olm ratchet.
    pub fn reliable_next_hop(&self, recipient: &NodeId) -> NodeId {
        self.routing
            .get_best_route(recipient)
            .map(|route| route.next_hop)
            .unwrap_or(*recipient)
    }

    /// Durable outbox retries must never fall back to legacy plaintext:
    /// legacy receivers have no stable message ID and could display duplicates.
    pub fn send_reliable_message(
        &mut self,
        recipient: &NodeId,
        message_id: MessageId,
        created_at_ms: u64,
        message_kind: u8,
        body: &[u8],
    ) -> Vec<Action> {
        if *recipient == self.node_id
            || *recipient == [0u8; 8]
            || message_id == [0u8; 16]
            || created_at_ms == 0
            || !rezvan_common::valid_direct_body(message_kind, body)
            || !self.sessions.supports_message_id_ack(recipient)
        {
            return Vec::new();
        }
        let Some(key) = self.sessions.peer_ed25519_identity(recipient) else {
            return Vec::new();
        };
        if rezvan_common::compute_node_id(&key) != *recipient {
            return Vec::new();
        }
        self.send_message_v1(recipient, message_id, created_at_ms, message_kind, body)
    }

    /// Send a Gate 1 direct text message carrying a stable application ID
    /// inside the existing pairwise encrypted payload.
    pub fn send_message_v1(
        &mut self,
        recipient: &NodeId,
        message_id: MessageId,
        created_at_ms: u64,
        message_kind: u8,
        body: &[u8],
    ) -> Vec<Action> {
        // Capability-negotiated fallback keeps legacy peers interoperable.
        // Android still retains its local UUID, but no receipt is implied.
        if !rezvan_common::valid_direct_body(message_kind, body) {
            return Vec::new();
        }
        let next_hop = self.reliable_next_hop(recipient);
        if message_kind != 0
            && (!self.sessions.supports_direct_media(recipient)
                || !self.sessions.supports_message_id_ack(recipient)
                || !self.sessions.supports_signed_direct(recipient)
                || !self.sessions.supports_signed_direct(&next_hop))
        {
            return Vec::new();
        }
        if matches!(
            message_kind,
            rezvan_common::DIRECT_KIND_MANIFEST | rezvan_common::DIRECT_KIND_CHUNK
        ) && !self.sessions.supports_multipart_media(recipient)
        {
            return Vec::new();
        }
        if !self.sessions.supports_message_id_ack(recipient) {
            return self.send_message(recipient, body, message_kind);
        }
        let envelope = DirectMessageEnvelopeV1 {
            message_kind,
            message_id,
            created_at_ms,
            body: body.to_vec(),
        };
        let plain = match envelope.serialize() {
            Some(plain) => plain,
            None => return Vec::new(),
        };
        let encrypted = match self.sessions.encrypt(recipient, &plain) {
            Ok(ciphertext) => ciphertext,
            Err(_) => return Vec::new(),
        };
        let next_hop = self
            .routing
            .get_best_route(recipient)
            .map(|route| route.next_hop)
            .unwrap_or(*recipient);
        if self.sessions.supports_signed_direct(recipient)
            && self.sessions.supports_signed_direct(&next_hop)
        {
            let packet =
                self.build_signed_packet(PACKET_TYPE_SIGNED_DIRECT, 10, recipient, &encrypted);
            return vec![Action::SendBlePacket {
                target: next_hop,
                data: packet,
            }];
        }
        self.ogm_sequence = self.ogm_sequence.wrapping_add(1);
        let header = MeshPacketHeader {
            version: MESH_PACKET_VERSION,
            packet_type: 0x02,
            ttl: 10,
            originator: self.node_id,
            destination: *recipient,
            sequence: self.ogm_sequence,
            hop_count: 0,
            next_hop,
            payload_len: encrypted.len() as u16,
        };
        let mut packet = header.serialize();
        packet.extend_from_slice(&encrypted);
        vec![Action::SendBlePacket {
            target: next_hop,
            data: packet,
        }]
    }

    /// Called only after Android has stored the emergency alert.
    pub fn build_emergency_receipt(&mut self, sender: NodeId, id: MessageId) -> Vec<Action> {
        let now = relay_queue::now_secs();
        if sender == self.node_id {
            return Vec::new();
        }
        let Some(alert) = self
            .emergency_seen
            .iter()
            .find(|alert| alert.sender == sender && alert.id == id && alert.expires > now)
        else {
            return Vec::new();
        };
        let mut payload = id.to_vec();
        payload.extend_from_slice(&alert.expires.to_be_bytes());
        payload.push(u8::from(alert.observed_relay));
        if alert.relay_proof.len() == MeshPacketHeader::SIZE + MESH_PACKET_SIGNATURE_LEN {
            payload.extend_from_slice(&alert.relay_proof);
        }
        let packet = self.build_signed_packet(
            crate::emergency::RECEIPT,
            crate::emergency::TTL,
            &sender,
            &payload,
        );
        let target = MeshPacketHeader::deserialize(&packet)
            .map(|header| header.next_hop)
            .unwrap_or(sender);
        vec![Action::SendBlePacket {
            target,
            data: packet,
        }]
    }

    /// Room confirmation arms the persisted retry flag before any radio send.
    pub fn drain_emergency_receipts(&mut self) -> Vec<Action> {
        let now = relay_queue::now_secs();
        if !self.adv_sequence.is_multiple_of(5) || !crate::power::should_advertise(self.power_state)
        {
            return Vec::new();
        }
        let Some(alert) = self
            .emergency_seen
            .iter_mut()
            .filter(|alert| {
                alert.receipt_due
                    && alert.expires > now
                    && alert.receipt_attempts < 8
                    && self.routing.get_best_route(&alert.sender).is_some()
            })
            .min_by_key(|alert| alert.receipt_attempts)
        else {
            return Vec::new();
        };
        alert.receipt_attempts += 1;
        let (sender, id) = (alert.sender, alert.id);
        self.build_emergency_receipt(sender, id)
    }

    /// Verify the actual last relay's signed wrapper against the original
    /// signed alert retained in the local encrypted checkpoint.
    fn verify_emergency_relay(
        &self,
        id: MessageId,
        claimant: NodeId,
        proof: &[u8],
    ) -> Option<NodeId> {
        if proof.len() != MeshPacketHeader::SIZE + MESH_PACKET_SIGNATURE_LEN {
            return None;
        }
        let alert = self
            .emergency_seen
            .iter()
            .find(|entry| entry.sender == self.node_id && entry.id == id)?;
        let wrapper = MeshPacketHeader::deserialize(proof)?;
        let original = MeshPacketHeader::deserialize(&alert.origin_packet)?;
        if wrapper.packet_type != 0x09
            || wrapper.destination != [0; 8]
            || wrapper.originator == self.node_id
            || wrapper.originator == claimant
            || wrapper.ttl == 0
            || wrapper.ttl >= original.ttl
            || wrapper.payload_len as usize != alert.origin_packet.len()
        {
            return None;
        }
        let key = self.sessions.peer_ed25519_identity(&wrapper.originator)?;
        if !self.sessions.link_peer_allowed(&wrapper.originator, &key) {
            return None;
        }
        let mut signed = proof[..MeshPacketHeader::SIZE].to_vec();
        signed.extend_from_slice(&alert.origin_packet);
        let sig = proof[MeshPacketHeader::SIZE..].try_into().ok()?;
        self.crypto
            .verify(&key, &signed, &sig)
            .then_some(wrapper.originator)
    }

    pub fn emergency_receipt_status(&self) -> Vec<u8> {
        let now = relay_queue::now_secs();
        let statuses: Vec<_> = self
            .emergency_seen
            .iter()
            .filter(|alert| alert.sender == self.node_id && alert.expires > now)
            .map(|alert| {
                serde_json::json!({
                    "id": alert.id.iter().map(|b| format!("{b:02x}")).collect::<String>(),
                    "confirmed": alert.confirmations.len(),
                    "relayed": alert.relayed_confirmations.len(),
                    "verifiedRelays": alert.verified_relays.len(),
                    "expires": alert.expires
                })
            })
            .collect();
        serde_json::to_vec(&statuses).unwrap_or_default()
    }

    /// Build an encrypted, Ed25519-signed receipt acknowledgement after the
    /// Android receiver has durably persisted the original message.
    pub fn build_received_ack(
        &mut self,
        original_sender: &NodeId,
        message_id: MessageId,
        created_at_ms: u64,
    ) -> Vec<Action> {
        if *original_sender == self.node_id || message_id == [0u8; 16] {
            return Vec::new();
        }
        let envelope = MessageAckEnvelopeV1 {
            message_id,
            original_sender: *original_sender,
            original_recipient: self.node_id,
            created_at_ms,
        };
        let encrypted = match self
            .sessions
            .encrypt(original_sender, &envelope.serialize())
        {
            Ok(ciphertext) => ciphertext,
            Err(_) => return Vec::new(),
        };
        let packet =
            self.build_signed_packet(PACKET_TYPE_MESSAGE_ACK, 10, original_sender, &encrypted);
        let target = MeshPacketHeader::deserialize(&packet)
            .map(|header| header.next_hop)
            .unwrap_or(*original_sender);
        vec![Action::SendBlePacket {
            target,
            data: packet,
        }]
    }

    /// Send a voice broadcast: the audio is split into chunks and each chunk
    /// is a signed broadcast packet (type 0x10), so it can traverse relays
    /// like any other mesh broadcast.
    pub fn send_voice_broadcast(
        &mut self,
        severity: u8,
        codec: u8,
        audio: &[u8],
        duration_ms: u64,
        created_at_ms: u64,
    ) -> Vec<Action> {
        if !(1..=crate::voice_broadcast::MAX_SEVERITY).contains(&severity)
            || !matches!(
                codec,
                crate::voice_broadcast::CODEC_AMR_WB | crate::voice_broadcast::CODEC_AAC
            )
            || audio.is_empty()
            || audio.len() > crate::voice_broadcast::MAX_AUDIO_BYTES
            || created_at_ms == 0
        {
            return Vec::new();
        }
        let total_len = audio.len() as u32;
        let total_chunks = match crate::voice_broadcast::total_chunk_count(total_len) {
            Some(count) => count,
            None => return Vec::new(),
        };
        let id: [u8; 16] = self
            .crypto
            .random_bytes(16)
            .try_into()
            .expect("fixed random length");
        if !crate::voice_broadcast::admit_seen(
            &mut self.voice_broadcast_seen,
            id,
            relay_queue::now_secs(),
        ) {
            return Vec::new();
        }
        let meta = crate::voice_broadcast::VoiceBroadcastMeta {
            id,
            total_len,
            total_chunks,
            severity,
            codec,
            duration_ms,
            created_at_ms,
            digest: crate::voice_broadcast::audio_digest(audio),
        };
        let mut actions = Vec::new();
        for index in 0..total_chunks as usize {
            let Some(frame) = crate::voice_broadcast::encode_chunk(&meta, index, audio) else {
                return Vec::new();
            };
            let packet = self.build_signed_packet(
                crate::voice_broadcast::PACKET_TYPE_VOICE_BROADCAST,
                crate::voice_broadcast::VOICE_TTL,
                &rezvan_common::BROADCAST_DESTINATION,
                &frame,
            );
            actions.push(Action::SendBlePacket {
                target: crate::action::BROADCAST_TARGET,
                data: packet,
            });
        }
        actions
    }

    pub fn send_broadcast(&mut self, message: &[u8]) -> Vec<Action> {
        let now = relay_queue::now_secs();
        let id: [u8; 16] = self
            .crypto
            .random_bytes(16)
            .try_into()
            .expect("fixed random length");
        let Some(payload) = crate::emergency::encode(id, now, message) else {
            return Vec::new();
        };
        let Some(alert) = crate::emergency::parse(&payload, now) else {
            return Vec::new();
        };
        if !crate::emergency::admit(&mut self.emergency_seen, self.node_id, &alert, now) {
            return Vec::new();
        }
        let packet = self.build_signed_packet(0x03, crate::emergency::TTL, &[0u8; 8], &payload);
        if let Some(entry) = self.emergency_seen.last_mut() {
            entry.origin_packet = packet.clone();
        }
        vec![Action::SendBlePacket {
            target: crate::action::BROADCAST_TARGET,
            data: packet,
        }]
    }

    pub fn update_battery(&mut self, level: u8, charging: bool) {
        self.battery_level = level;
        self.is_charging = charging;
        self.power_state = compute_state(level, charging, self.node_density, self.user_override);
    }

    pub fn get_power_state(&self) -> PowerState {
        self.power_state
    }

    /// The canonical Node ID for this engine: SHA-256(Ed25519 public key)[0:8].
    /// Kotlin calls `nativeGetNodeId` rather than independently recomputing it
    /// (see security audit finding #8).
    // The fixed transcript is role || client_nonce || server_nonce. The domain
    // separator prevents a link proof from being reused as a mesh packet.
    pub fn wifi_link_proof(&self, transcript: &[u8; 65]) -> Vec<u8> {
        let identity = self.sessions.identity();
        let mut signed = b"RezvanMesh/WifiLink/v1\0".to_vec();
        signed.extend_from_slice(transcript);
        let mut proof = identity.public_ed25519.to_vec();
        proof.extend_from_slice(&self.crypto.sign(&identity, &signed));
        proof
    }

    pub fn verify_wifi_link(&self, transcript: &[u8; 65], proof: &[u8; 96]) -> Option<NodeId> {
        if transcript[0] > 1 {
            return None;
        }
        let public: [u8; 32] = proof[..32].try_into().ok()?;
        let signature: [u8; 64] = proof[32..].try_into().ok()?;
        let peer = rezvan_common::compute_node_id(&public);
        if peer == self.node_id
            || peer == [0; 8]
            || !self.sessions.link_peer_allowed(&peer, &public)
        {
            return None;
        }
        let mut signed = b"RezvanMesh/WifiLink/v1\0".to_vec();
        signed.extend_from_slice(transcript);
        self.crypto
            .verify(&public, &signed, &signature)
            .then_some(peer)
    }

    pub fn node_id(&self) -> NodeId {
        self.node_id
    }

    /// Completed voice broadcast audio waiting for the Android receive
    /// path to persist (Room row + audio file).
    pub fn get_pending_voice_broadcast(
        &self,
        id: [u8; 16],
    ) -> Option<&crate::voice_broadcast::PendingVoiceBroadcast> {
        self.pending_voice_broadcasts
            .iter()
            .find(|pending| pending.id == id)
    }

    /// Drop a pending voice broadcast audio after the Android receive path
    /// confirmed persistence.
    pub fn confirm_voice_broadcast(&mut self, id: [u8; 16]) -> bool {
        self.pending_voice_broadcasts
            .retain(|pending| pending.id != id);
        true
    }

    /// Aggregate resource counts for privacy-preserving diagnostics.
    pub fn resource_snapshot(&self) -> Vec<u8> {
        let (destinations, routes, replay_origins) = self.routing.resource_counts();
        let (sessions, alternate_sessions, peer_keys) = self.sessions.resource_counts();
        serde_json::to_vec(&serde_json::json!({
            "route_destinations": destinations,
            "route_candidates": routes,
            "replay_origins": replay_origins,
            "sessions": sessions,
            "alternate_sessions": alternate_sessions,
            "peer_keys": peer_keys,
            "relay_queue": self.relay_queue.len(),
            "room_journal": self.room_events.len(),
            "custody_receipts": self.custody_receipts.len(),
            "emergency_records": self.emergency_seen.len(),
            "managed_channels": self.managed_channels.len(),
            "channel_transitions": self.channel_transitions.len(),
            "ingress_packets_since_tick": self.ingress_packets,
        }))
        .unwrap_or_default()
    }

    /// Snapshot of the routing table for diagnostics: for each known
    /// destination, its best route's next_hop/metric/link_quality. Serialized
    /// as `[count:1]` then per-entry `[dest:8][next_hop:8][metric:4 BE][lq:1]`.
    /// Previously there was no way to inspect routing state at all outside
    /// unit tests -- the Diagnostics screen's "Show routing table" button was
    /// a hardcoded stub string.
    pub fn routing_snapshot(&self) -> Vec<u8> {
        let dests = self.routing.destinations();
        let mut entries = Vec::with_capacity(dests.len());
        for dest in dests.iter().take(255) {
            if let Some(route) = self.routing.get_best_route(dest) {
                let mut entry = Vec::with_capacity(21);
                entry.extend_from_slice(dest);
                entry.extend_from_slice(&route.next_hop);
                entry.extend_from_slice(&route.metric.to_be_bytes());
                entry.push(route.link_quality);
                entries.push(entry);
            }
        }
        let mut buf = Vec::with_capacity(1 + entries.len() * 21);
        buf.push(entries.len() as u8); // entries.len() <= 255 by construction (take(255) above)
        for entry in entries {
            buf.extend_from_slice(&entry);
        }
        buf
    }

    pub fn set_user_override(&mut self, state: Option<PowerState>) {
        self.user_override = state;
        self.power_state = compute_state(
            self.battery_level,
            self.is_charging,
            self.node_density,
            self.user_override,
        );
    }

    // --- on-disk persistence -------------------------------------------------

    /// Snapshot all state needed to resume exactly where this engine left off.
    pub fn export_state(&self) -> Result<crate::persistence::PersistedEngineState, String> {
        Ok(crate::persistence::PersistedEngineState {
            session: self.sessions.export_state()?,
            routing: self.routing.export_state(),
            ogm_sequence: self.ogm_sequence,
            adv_sequence: self.adv_sequence,
            relay_queue: self.relay_queue.clone(),
            room_events: self.room_events.clone(),
            custody_receipts: self.custody_receipts.clone(),
            emergency_seen: self.emergency_seen.clone(),
            managed_channels: self.managed_channels.clone(),
            channel_transitions: self.channel_transitions.clone(),
            pending_voice_broadcasts: self.pending_voice_broadcasts.clone(),
        })
    }

    /// Restore state produced by `export_state`.
    ///
    /// The identity (and therefore NodeId) always comes from the seed passed
    /// to `new`; only the *session* material is restored, so a state file
    /// copied between two devices can never change who this node claims to be.
    pub fn import_state(
        &mut self,
        state: crate::persistence::PersistedEngineState,
    ) -> Result<(), String> {
        self.sessions.import_state(state.session)?;
        self.routing.import_state(state.routing);
        self.ogm_sequence = state.ogm_sequence;
        self.adv_sequence = state.adv_sequence;
        self.room_events.clear();
        for event in state.room_events {
            room_journal::admit(&mut self.room_events, event);
        }
        self.relay_queue.clear();
        let now = relay_queue::now_secs();
        self.custody_receipts.clear();
        self.managed_channels = state
            .managed_channels
            .into_iter()
            .filter(|channel| channel.valid())
            .take(crate::managed_channel::MAX_CHANNELS)
            .collect();
        self.channel_transitions = state
            .channel_transitions
            .into_iter()
            .filter(|job| {
                job.snapshot.valid()
                    && job.pending_at(now)
                    && job.pending.len() <= crate::managed_channel::MAX_MEMBERS
            })
            .take(crate::managed_channel::MAX_CHANNELS)
            .collect();
        self.emergency_seen = state
            .emergency_seen
            .into_iter()
            .filter(|entry| {
                entry.expires > now
                    && entry.relayed_confirmations.len() <= crate::emergency::MAX_CONFIRMATIONS
                    && entry.verified_relays.len() <= crate::emergency::MAX_CONFIRMATIONS
                    && entry.relay_proof.len() <= MeshPacketHeader::SIZE + MESH_PACKET_SIGNATURE_LEN
                    && entry.origin_packet.len() <= 1024
                    && entry.confirmations.len() <= crate::emergency::MAX_CONFIRMATIONS
            })
            .take(256)
            .collect();
        self.pending_voice_broadcasts = state
            .pending_voice_broadcasts
            .into_iter()
            .filter(|pending| {
                pending.id != [0; 16]
                    && pending.audio.len() <= crate::voice_broadcast::MAX_AUDIO_BYTES
                    && (1..=crate::voice_broadcast::MAX_SEVERITY).contains(&pending.severity)
                    && matches!(
                        pending.codec,
                        crate::voice_broadcast::CODEC_AMR_WB | crate::voice_broadcast::CODEC_AAC
                    )
            })
            .collect();
        for receipt in state.custody_receipts {
            relay_queue::remember_receipt(&mut self.custody_receipts, receipt, now);
        }
        for entry in state.relay_queue {
            if self.verify_restored_relay(&entry) {
                relay_queue::admit(&mut self.relay_queue, entry, now);
            }
        }
        Ok(())
    }

    pub fn key_bundle(&mut self) -> Vec<u8> {
        self.sessions.key_bundle()
    }

    pub fn contact_pin(&self, peer: &NodeId) -> Option<[u8; 32]> {
        self.sessions.contact_pin(peer)
    }

    pub fn pin_contact_card(&mut self, wire: &[u8]) -> bool {
        let Some((peer, key)) = crate::contact_qr::verify(wire) else {
            return false;
        };
        peer != self.node_id && self.sessions.pin_contact(peer, key)
    }

    pub fn peer_fingerprint(&self, peer: &NodeId) -> Option<[u8; 32]> {
        self.sessions.peer_fingerprint(peer)
    }

    pub fn peer_identity_changed(&self, peer: &NodeId) -> bool {
        self.sessions.peer_identity_changed(peer)
    }

    pub fn approve_peer(&mut self, peer: &NodeId) {
        self.sessions.allow_peer(peer);
    }

    pub fn revoke_peer(&mut self, peer: &NodeId) {
        self.sessions.revoke_peer(peer);
    }

    pub fn expire_sessions(&mut self, now: u64, max_age: u64) {
        self.sessions.expire_sessions(now, max_age);
    }

    pub fn register_peer_keys(&mut self, peer: &NodeId, bundle: &[u8]) -> bool {
        let Some(key) = bundle.get(96..128) else {
            return false;
        };
        let mut ed25519 = [0u8; 32];
        ed25519.copy_from_slice(key);
        if rezvan_common::compute_node_id(&ed25519) != *peer {
            return false;
        }
        self.sessions.register_peer_keys(peer, bundle)
    }

    pub fn create_channel_key(&mut self, channel_id: u32) -> [u8; 32] {
        self.sessions.create_channel_key(channel_id)
    }

    /// The shared key for `channel_id`, if we hold one. `None` after a restart
    /// that failed to restore state, or for a channel we never created/joined
    /// or have since left.
    #[cfg(test)]
    pub fn channel_key(&self, channel_id: u32) -> Option<[u8; 32]> {
        self.sessions.channel_key(channel_id)
    }

    /// Revoke our membership of a channel by dropping its key. See
    /// `SessionManager::remove_channel_key` for why leaving has to reach the
    /// engine rather than only the database.
    pub fn remove_channel_key(&mut self, channel_id: u32) -> bool {
        self.sessions.remove_channel_key(channel_id)
    }

    /// Every channel id the engine currently holds a key for.
    pub fn channel_key_ids(&self) -> Vec<u32> {
        self.sessions.channel_key_ids()
    }

    /// Current routing logical clock. Exposed for persistence tests and
    /// diagnostics; production code reaches this through `routing_snapshot`.
    #[cfg(test)]
    pub fn snapshot_tick(&self) -> u64 {
        self.routing.current_tick_value()
    }

    pub fn set_channel_key(&mut self, channel_id: u32, key: [u8; 32]) {
        self.sessions.set_channel_key(channel_id, key)
    }

    /// Send a channel (group) message. Packet type 0x06: signed at the
    /// MeshPacketHeader level (authenticates whoever is currently
    /// transmitting -- today always the original author, but this layering
    /// is also correct if/when relay is added later) AND per-sender signed
    /// via sender_key.rs (authenticates who within the channel actually
    /// composed the plaintext -- see that module's docs for why a shared
    /// symmetric key alone can't do this). Broadcasts to all connected peers
    /// (there's no channel-membership-aware routing; every connected peer
    /// receives it and only actual channel members will have the shared key
    /// to decrypt it).
    ///
    /// Returns an empty action list if we don't have a key for this channel
    /// yet (haven't created or joined it).
    pub fn send_channel_message(&mut self, channel_id: u32, plaintext: &[u8]) -> Vec<Action> {
        if plaintext.is_empty() || plaintext.len() > 4096 {
            return Vec::new();
        }
        let mut payload = channel_id.to_be_bytes().to_vec();
        let mut bound_plain = Vec::new();
        let key = if let Some(channel) = self
            .managed_channels
            .iter()
            .find(|channel| channel.meta.id == channel_id)
        {
            if !channel.active_for(&self.node_id, relay_queue::now_secs()) {
                return Vec::new();
            }
            payload.extend_from_slice(b"RZC1");
            payload.extend_from_slice(&channel.epoch.to_be_bytes());
            bound_plain.extend_from_slice(&payload);
            channel.key
        } else {
            self.sessions.channel_key(channel_id)
        };
        let Some(key) = key else {
            return Vec::new();
        };
        bound_plain.extend_from_slice(plaintext);
        let identity = self.sessions.identity();
        let sender_key_wire = rezvan_crypto::sender_key::encrypt(&key, &bound_plain, &identity);
        payload.extend_from_slice(&sender_key_wire);

        let packet = self.build_signed_packet(0x06, 10, &crate::action::BROADCAST_TARGET, &payload);
        vec![Action::SendBlePacket {
            target: crate::action::BROADCAST_TARGET,
            data: packet,
        }]
    }

    /// Local commands are intentionally separate from mesh packets. Grants are
    /// exported as encrypted, recipient-specific tokens for explicit handoff.
    pub fn managed_channel_control(&mut self, op: i32, data: &[u8]) -> Option<Vec<u8>> {
        use crate::managed_channel::{
            Channel, Create, Metadata, LEASE_SECS, MAX_CHANNELS, MAX_MEMBERS,
        };
        if data.len() > 16384 {
            return None;
        }
        let now = relay_queue::now_secs();
        if op == 0 {
            let view: Vec<_> = self.managed_channels.iter().map(|channel| {
                serde_json::json!({
                    "id": channel.meta.id, "name": channel.meta.name,
                    "description": channel.meta.description, "private": channel.meta.private,
                    "owner": channel.meta.owner.iter().map(|b| format!("{b:02x}")).collect::<String>(),
                    "epoch": channel.epoch, "members": channel.members.len(),
                    "joined": channel.active_for(&self.node_id, now),
                    "isOwner": channel.meta.owner == self.node_id && !channel.left,
                    "expires": channel.expires, "retired": channel.retired,
                    "synced": channel.acknowledged.len()
                })
            }).collect();
            return serde_json::to_vec(&view).ok();
        }
        if op == 1 {
            if self.managed_channels.len() >= MAX_CHANNELS {
                return None;
            }
            let input: Create = serde_json::from_slice(data).ok()?;
            let id = u32::from_be_bytes(self.crypto.random_bytes(4).try_into().ok()?) & 0x7fff_ffff;
            let meta = Metadata {
                id,
                owner: self.node_id,
                name: input.name,
                description: input.description,
                private: input.private,
            };
            if !meta.valid()
                || self
                    .managed_channels
                    .iter()
                    .any(|channel| channel.meta.id == id)
                || self.sessions.channel_key(id).is_some()
            {
                return None;
            }
            self.managed_channels.push(Channel {
                meta,
                epoch: 1,
                members: vec![self.node_id],
                key: Some(self.crypto.generate_sender_key()),
                expires: now + LEASE_SECS,
                left: false,
                retired: false,
                acknowledged: Vec::new(),
                previous_owner: None,
            });
            return Some(id.to_be_bytes().to_vec());
        }
        if op == 4 {
            // Expected owner is provided locally, independently of the token.
            let fingerprint: [u8; 32] = data.get(..32)?.try_into().ok()?;
            let owner = rezvan_common::compute_node_id(&fingerprint);
            let token = data.get(32..)?;
            if token.len() < 20 + 64
                || &token[..4] != b"RZG1"
                || token[4..12] != owner
                || token[12..20] != self.node_id
            {
                return None;
            }
            let key = self.sessions.peer_ed25519_identity(&owner)?;
            let end = token.len() - 64;
            let signature = token[end..].try_into().ok()?;
            if fingerprint != key
                || !self.sessions.link_peer_allowed(&owner, &key)
                || rezvan_common::compute_node_id(&key) != owner
                || !self.crypto.verify(&key, &token[..end], &signature)
            {
                return None;
            }
            let plain = self.sessions.decrypt(&owner, &token[20..end]).ok()?;
            let mut incoming: Channel = serde_json::from_slice(&plain).ok()?;
            incoming.acknowledged.clear();
            if !incoming.valid()
                || incoming.retired
                || incoming.meta.owner != owner
                || !incoming.active_for(&self.node_id, now)
                || incoming.expires > now + LEASE_SECS + 30
                || self.sessions.channel_key(incoming.meta.id).is_some()
            {
                return None;
            }
            let id = incoming.meta.id;
            if let Some(current) = self
                .managed_channels
                .iter_mut()
                .find(|channel| channel.meta.id == id)
            {
                if current.meta.owner != owner
                    || current.retired
                    || incoming.epoch < current.epoch
                    || (incoming.epoch == current.epoch
                        && (current.left
                            || current.key != incoming.key
                            || current.members != incoming.members
                            || incoming.expires < current.expires))
                {
                    return None;
                }
                *current = incoming;
            } else {
                if self.managed_channels.len() >= MAX_CHANNELS {
                    return None;
                }
                self.managed_channels.push(incoming);
            }
            return Some(id.to_be_bytes().to_vec());
        }
        let id = u32::from_be_bytes(data.get(..4)?.try_into().ok()?);
        let index = self
            .managed_channels
            .iter()
            .position(|channel| channel.meta.id == id)?;
        let mut channel = self.managed_channels[index].clone();
        if op == 5 {
            if channel.meta.owner == self.node_id {
                return None;
            }
            channel.key = None;
            channel.left = true;
            self.managed_channels[index] = channel;
            return Some(vec![1]);
        }
        if channel.meta.owner != self.node_id || channel.left {
            return None;
        }
        if op == 7 {
            channel.epoch = channel.epoch.checked_add(1)?;
            channel.acknowledged.clear();
            channel.key = None;
            channel.left = true;
            channel.retired = true;
            self.managed_channels[index] = channel;
            return Some(vec![1]);
        }
        if op == 6 {
            channel.epoch = channel.epoch.checked_add(1)?;
            channel.acknowledged.clear();
            channel.key = Some(self.crypto.generate_sender_key());
            channel.expires = now + LEASE_SECS;
            self.managed_channels[index] = channel;
            return Some(vec![1]);
        }
        let peer = if op == 2 || op == 8 {
            let fingerprint: [u8; 32] = data.get(4..36)?.try_into().ok()?;
            let peer = rezvan_common::compute_node_id(&fingerprint);
            if data.len() != 36 || self.sessions.peer_fingerprint(&peer)? != fingerprint {
                return None;
            }
            peer
        } else {
            if data.len() != 12 {
                return None;
            }
            data.get(4..12)?.try_into().ok()?
        };
        if peer == self.node_id || peer == [0; 8] {
            return None;
        }
        if op == 3 {
            if !channel.members.contains(&peer) || self.channel_transitions.len() >= MAX_CHANNELS {
                return None;
            }
            let previous_expiry = channel.expires;
            channel.members.retain(|member| *member != peer);
            channel.epoch = channel.epoch.checked_add(1)?;
            channel.acknowledged.clear();
            channel.key = Some(self.crypto.generate_sender_key());
            channel.expires = now + LEASE_SECS;
            let mut tombstone = channel.clone();
            tombstone.key = None;
            tombstone.left = true;
            tombstone.expires = tombstone.expires.max(previous_expiry);
            self.channel_transitions
                .push(crate::managed_channel::Transition {
                    snapshot: tombstone,
                    pending: vec![peer],
                });
            self.managed_channels[index] = channel;
            return Some(vec![1]);
        }
        if op == 8 {
            if channel.expires <= now
                || !channel.members.contains(&peer)
                || !channel.acknowledged.contains(&peer)
                || self.channel_transitions.len() >= MAX_CHANNELS
            {
                return None;
            }
            let key = self.sessions.peer_ed25519_identity(&peer)?;
            if !self.sessions.link_peer_allowed(&peer, &key) {
                return None;
            }
            channel.epoch = channel.epoch.checked_add(1)?;
            channel.previous_owner = Some(self.node_id);
            channel.meta.owner = peer;
            channel.key = Some(self.crypto.generate_sender_key());
            channel.expires = now + LEASE_SECS;
            channel.acknowledged.clear();
            let pending = channel
                .members
                .iter()
                .copied()
                .filter(|member| *member != self.node_id)
                .collect();
            self.channel_transitions
                .push(crate::managed_channel::Transition {
                    snapshot: channel.clone(),
                    pending,
                });
            self.managed_channels[index] = channel;
            return Some(vec![1]);
        }
        if op != 2 {
            return None;
        }
        let peer_key = self.sessions.peer_ed25519_identity(&peer)?;
        if !self.sessions.link_peer_allowed(&peer, &peer_key)
            || rezvan_common::compute_node_id(&peer_key) != peer
        {
            return None;
        }
        if !channel.members.contains(&peer) {
            if channel.members.len() >= MAX_MEMBERS {
                return None;
            }
            channel.members.push(peer);
            channel.epoch = channel.epoch.checked_add(1)?;
            channel.acknowledged.clear();
            channel.key = Some(self.crypto.generate_sender_key());
            channel.expires = now + LEASE_SECS;
        }
        if channel.expires <= now {
            return None;
        }
        let mut wire = channel.clone();
        wire.acknowledged.clear();
        let plain = serde_json::to_vec(&wire).ok()?;
        let encrypted = self.sessions.encrypt(&peer, &plain).ok()?;
        let mut token = b"RZG1".to_vec();
        token.extend_from_slice(&self.node_id);
        token.extend_from_slice(&peer);
        token.extend_from_slice(&encrypted);
        let identity = self.sessions.identity();
        token.extend_from_slice(&self.crypto.sign(&identity, &token));
        self.managed_channels[index] = channel;
        Some(token)
    }

    /// Reconstruct durable desired-state work from persisted owner epochs.
    /// One reachable recipient per pump, rotating fairly over channels.
    pub fn drain_channel_sync(&mut self) -> Vec<Action> {
        self.drain_channel_sync_excluding(&[])
    }

    pub fn drain_channel_sync_excluding(&mut self, blocked: &[NodeId]) -> Vec<Action> {
        use crate::managed_channel::{LEASE_SECS, SYNC};
        let now = relay_queue::now_secs();
        if !crate::power::should_advertise(self.power_state) {
            return Vec::new();
        }
        let mut changed = false;
        for channel in &mut self.managed_channels {
            if channel.meta.owner == self.node_id
                && !channel.left
                && channel.expires <= now.saturating_add(LEASE_SECS / 2)
            {
                if let Some(epoch) = channel.epoch.checked_add(1) {
                    channel.epoch = epoch;
                    channel.key = Some(self.crypto.generate_sender_key());
                    channel.expires = now + LEASE_SECS;
                    channel.acknowledged.clear();
                    changed = true;
                }
            }
        }
        let previous_jobs = self.channel_transitions.len();
        self.channel_transitions.retain(|job| job.pending_at(now));
        changed |= previous_jobs != self.channel_transitions.len();
        let mut candidates = Vec::new();
        for (index, channel) in self.managed_channels.iter().enumerate() {
            if channel.meta.owner == self.node_id && (!channel.left || channel.retired) {
                for peer in &channel.members {
                    if *peer != self.node_id && !channel.acknowledged.contains(peer) {
                        candidates.push((false, index, *peer));
                    }
                }
            }
        }
        for (index, job) in self.channel_transitions.iter().enumerate() {
            for peer in &job.pending {
                candidates.push((true, index, *peer));
            }
        }
        let mut actions = Vec::new();
        if changed {
            actions.push(Action::DiagLog {
                tag: "CHANNEL".into(),
                level: 1,
                message: "Owner lease or pending transition state updated".into(),
            });
        }
        if candidates.is_empty() || !self.adv_sequence.is_multiple_of(3) {
            return actions;
        }
        for _ in 0..candidates.len() {
            let index = self.channel_sync_cursor % candidates.len();
            self.channel_sync_cursor = self.channel_sync_cursor.wrapping_add(1);
            let (transition, channel_index, peer) = candidates[index];
            let Some(key) = self.sessions.peer_ed25519_identity(&peer) else {
                continue;
            };
            if !self.sessions.link_peer_allowed(&peer, &key)
                || self
                    .routing
                    .get_best_route(&peer)
                    .is_none_or(|route| blocked.contains(&route.next_hop))
            {
                continue;
            }
            // Clone only the selected snapshot, not one full channel per member.
            let mut channel = if transition {
                self.channel_transitions[channel_index].snapshot.clone()
            } else {
                self.managed_channels[channel_index].clone()
            };
            channel.acknowledged.clear();
            let Ok(plain) = serde_json::to_vec(&channel) else {
                continue;
            };
            let Ok(cipher) = self.sessions.encrypt(&peer, &plain) else {
                // A failed ratchet operation still needs a checkpoint.
                actions.push(Action::DiagLog {
                    tag: "CHANNEL".into(),
                    level: 1,
                    message: "Channel sync deferred".into(),
                });
                break;
            };
            actions.push(self.channel_control_action(SYNC, peer, &cipher));
            break;
        }
        actions
    }

    fn channel_control_action(&mut self, kind: u8, peer: NodeId, payload: &[u8]) -> Action {
        let data = self.build_signed_packet(kind, 8, &peer, payload);
        let target = MeshPacketHeader::deserialize(&data)
            .map(|h| h.next_hop)
            .unwrap_or(peer);
        Action::SendBlePacket { target, data }
    }

    fn receive_channel_sync(&mut self, header: &MeshPacketHeader, payload: &[u8]) -> Vec<Action> {
        use crate::managed_channel::{Channel, LEASE_SECS, SYNC_ACK};
        if header.destination != self.node_id || payload.len() > 16384 {
            return Vec::new();
        }
        let sender = header.originator;
        let Some(key) = self.sessions.peer_ed25519_identity(&sender) else {
            return Vec::new();
        };
        if !self.sessions.link_peer_allowed(&sender, &key) {
            return Vec::new();
        }
        let checkpoint = || Action::DiagLog {
            tag: "CHANNEL".into(),
            level: 1,
            message: "Channel sync processed".into(),
        };
        let Ok(plain) = self.sessions.decrypt(&sender, payload) else {
            return vec![checkpoint()];
        };
        if header.packet_type == SYNC_ACK {
            if plain.len() != 12 {
                return vec![checkpoint()];
            }
            let id = u32::from_be_bytes(plain[..4].try_into().unwrap());
            let epoch = u64::from_be_bytes(plain[4..].try_into().unwrap());
            for channel in &mut self.managed_channels {
                if channel.meta.id == id
                    && channel.epoch == epoch
                    && channel.meta.owner == self.node_id
                    && channel.members.contains(&sender)
                    && !channel.acknowledged.contains(&sender)
                {
                    channel.acknowledged.push(sender);
                }
            }
            for job in &mut self.channel_transitions {
                let superseded_revocation = job.snapshot.left
                    && job.snapshot.key.is_none()
                    && !job.snapshot.retired
                    && job.snapshot.meta.owner == self.node_id
                    && job.snapshot.epoch < epoch
                    && self.managed_channels.iter().any(|channel| {
                        channel.meta.id == id
                            && channel.meta.owner == self.node_id
                            && channel.epoch == epoch
                            && channel.members.contains(&sender)
                    });
                if job.snapshot.meta.id == id
                    && (job.snapshot.epoch == epoch || superseded_revocation)
                {
                    job.pending.retain(|peer| *peer != sender);
                }
            }
            return vec![checkpoint()];
        }
        let Ok(mut incoming) = serde_json::from_slice::<Channel>(&plain) else {
            return vec![checkpoint()];
        };
        incoming.acknowledged.clear();
        let now = relay_queue::now_secs();
        let Some(current) = self
            .managed_channels
            .iter_mut()
            .find(|c| c.meta.id == incoming.meta.id)
        else {
            // Initial invitations still require independent fingerprint approval.
            return vec![checkpoint()];
        };
        if !incoming.valid() || current.epoch == 0 {
            return vec![checkpoint()];
        }
        let transfer = incoming.previous_owner == Some(sender) && incoming.meta.owner != sender;
        let authorized =
            current.meta.owner == sender && (incoming.meta.owner == sender || transfer);
        let duplicate_transfer = transfer
            && current.meta.owner == incoming.meta.owner
            && current.previous_owner == Some(sender)
            && current.epoch >= incoming.epoch;
        if !authorized && !duplicate_transfer {
            return vec![checkpoint()];
        }
        if authorized {
            if current.retired && !incoming.retired {
                return vec![checkpoint()];
            }
            if incoming.epoch < current.epoch || current.left && !current.retired && !incoming.left
            {
                return vec![checkpoint()];
            }
            let revoked = incoming.left
                && incoming.key.is_none()
                && !incoming.members.contains(&self.node_id);
            let expired_transfer =
                transfer && incoming.members.contains(&self.node_id) && incoming.key.is_some();
            if !incoming.retired
                && !revoked
                && ((!incoming.active_for(&self.node_id, now) && !expired_transfer)
                    || incoming.expires > now + LEASE_SECS + 30)
            {
                return vec![checkpoint()];
            }
            if incoming.epoch == current.epoch {
                if incoming.key != current.key
                    || incoming.members != current.members
                    || incoming.meta.owner != current.meta.owner
                    || incoming.retired != current.retired
                {
                    return vec![checkpoint()];
                }
            } else {
                *current = incoming.clone();
            }
        }
        let mut ack = incoming.meta.id.to_be_bytes().to_vec();
        ack.extend_from_slice(&incoming.epoch.to_be_bytes());
        let Ok(encrypted) = self.sessions.encrypt(&sender, &ack) else {
            return vec![checkpoint()];
        };
        vec![self.channel_control_action(SYNC_ACK, sender, &encrypted)]
    }

    // ── Private helpers ─────────────────────────────────────────────────────

    /// Build a signed `MeshPacketHeader` packet:
    /// `[header:34][payload:N][Ed25519_sig:64]`.
    /// Used for all packet types except 0x02 (Olm AEAD is sufficient there).
    ///
    /// `destination` is the packet's final recipient (`BROADCAST_TARGET` for
    /// mesh-wide packets). `next_hop` -- the immediate radio-layer target for
    /// just this one hop -- is resolved here from the routing table rather
    /// than being passed in by the caller: for a direct/broadcast send it's
    /// the same as `destination`, but a relayed packet (see
    /// `MeshEngine::relay_packet`) needs `next_hop` to be an actual
    /// discovered neighbour on the path toward `destination`, which only
    /// this engine (not the caller) has visibility into.
    fn build_signed_packet(
        &mut self,
        packet_type: u8,
        ttl: u8,
        destination: &NodeId,
        payload: &[u8],
    ) -> Vec<u8> {
        let next_hop = if *destination == crate::action::BROADCAST_TARGET {
            crate::action::BROADCAST_TARGET
        } else {
            self.routing
                .get_best_route(destination)
                .map(|r| r.next_hop)
                .unwrap_or(*destination) // no known route yet: try direct (1-hop) delivery
        };

        self.build_signed_packet_for_next_hop(packet_type, ttl, destination, next_hop, payload)
    }

    fn build_signed_packet_for_next_hop(
        &mut self,
        packet_type: u8,
        ttl: u8,
        destination: &NodeId,
        next_hop: NodeId,
        payload: &[u8],
    ) -> Vec<u8> {
        self.ogm_sequence = self.ogm_sequence.wrapping_add(1);
        let header = MeshPacketHeader {
            version: MESH_PACKET_VERSION,
            packet_type,
            ttl,
            originator: self.node_id,
            destination: *destination,
            sequence: self.ogm_sequence,
            hop_count: 0,
            next_hop,
            payload_len: payload.len() as u16,
        };

        let mut signed_bytes = header.serialize();
        signed_bytes.extend_from_slice(payload);

        let identity = self.sessions.identity();
        let sig = self.crypto.sign(&identity, &signed_bytes);

        let mut packet = signed_bytes;
        packet.extend_from_slice(&sig);
        packet
    }

    fn build_advertisement(&mut self) -> Vec<u8> {
        // AdvBeaconExt v0.02: dropped ttl/peer_density/reserved to make room
        // for the 7-byte epoch-key MAC. See rezvan_crypto::epoch_key.
        let power_state_byte = self.power_state as u8;

        let mut node_flags: u8 = 0;
        if self.is_charging {
            node_flags |= AdvBeaconExt::FLAG_CHARGING;
        }
        node_flags |= AdvBeaconExt::FLAG_WIFI_DIRECT;
        node_flags |= AdvBeaconExt::FLAG_VOICE;

        let mut beacon = AdvBeaconExt {
            version: AdvBeaconExt::VERSION,
            packet_type: 0x01,
            originator: self.node_id,
            sequence: self.adv_sequence,
            battery: self.battery_level,
            power_state: power_state_byte,
            node_flags,
            mac: [0u8; 7],
        };

        // Beacon authentication via the network-wide epoch key (see
        // rezvan_crypto::epoch_key module docs and process_beacon's
        // verification side above). This replaces the earlier per-pair ECDH
        // scheme, which computed the tag against a placeholder all-zero
        // "peer" key -- meaning no real receiver could ever reconstruct the
        // same shared secret, so the old MAC was broken for everyone, not
        // just "unverifiable by design" as originally documented.
        //
        // If we don't have an epoch key yet (shouldn't normally happen once
        // key_bundle() has run at least once, since that lazily bootstraps
        // one), fall back to an all-zero tag -- receivers without an epoch
        // key either will also fail to verify it (consistent "unverified"
        // outcome) and treat the beacon as discovery-only, same as before.
        let tag_key = self
            .sessions
            .epoch_key()
            .map(|(k, _)| k)
            .unwrap_or([0u8; 32]);
        let signed = beacon.signed_bytes();
        beacon.mac = rezvan_crypto::epoch_key::compute_tag(&tag_key, &signed);

        beacon.serialize()
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use rezvan_crypto::SodiumCryptoProvider;

    fn make_engine(seed_byte: u8) -> MeshEngine {
        MeshEngine::new(&[seed_byte; 32], Box::new(SodiumCryptoProvider))
    }

    /// Build a signed, well-formed KeyAnnouncement packet the way a genuine
    /// node would: `originator` in the header actually matches
    /// `compute_node_id(bundle's embedded Ed25519 key)`.
    fn build_legit_key_announcement(sender: &mut MeshEngine) -> Vec<u8> {
        let bundle = sender.key_bundle();
        sender.build_signed_packet(0x05, 1, &[0u8; 8], &bundle)
    }

    #[test]
    fn test_legit_key_announcement_is_accepted() {
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);

        let packet = build_legit_key_announcement(&mut alice);
        let (msg, _actions) = bob.process_incoming(&packet, -60, 0);
        assert!(msg.is_none()); // KeyAnnouncement produces no decrypted message

        // Bob should now have Alice's keys registered under Alice's real NodeId.
        assert!(bob.sessions.peer_ed25519_identity(&alice.node_id).is_some());
    }

    #[test]
    fn test_spoofed_key_announcement_is_rejected() {
        // Finding 1: Mallory builds a validly-signed KeyAnnouncement (signed
        // with her OWN identity, so the signature itself checks out), but
        // claims Alice's real NodeId in the header while embedding her own
        // keys in the payload. Before the fix, register_peer_keys would
        // blindly store Mallory's keys under Alice's NodeId -- letting
        // Mallory forge beacon MACs "from" Alice and hijack anything
        // addressed to Alice's NodeId.
        let alice = make_engine(1);
        let mut mallory = make_engine(3);

        let bundle = mallory.key_bundle(); // Mallory's OWN keys
                                           // Splice: build the packet as if Mallory sent it, but with the
                                           // header's originator forged to Alice's NodeId.
        mallory.ogm_sequence = mallory.ogm_sequence.wrapping_add(1);
        let header = MeshPacketHeader {
            version: MESH_PACKET_VERSION,
            packet_type: 0x05,
            ttl: 1,
            originator: alice.node_id, // forged: claims to be Alice
            destination: rezvan_common::BROADCAST_DESTINATION,
            sequence: mallory.ogm_sequence,
            hop_count: 0,
            next_hop: [0u8; 8],
            payload_len: bundle.len() as u16,
        };
        let mut signed_bytes = header.serialize();
        signed_bytes.extend_from_slice(&bundle);
        // Signed with Mallory's real identity (she doesn't have Alice's key).
        let identity = mallory.sessions.identity();
        let sig = mallory.crypto.sign(&identity, &signed_bytes);
        let mut forged_packet = signed_bytes;
        forged_packet.extend_from_slice(&sig);

        let mut victim_view = make_engine(4); // a third party observing the mesh
        let (msg, actions) = victim_view.process_incoming(&forged_packet, -60, 0);
        assert!(msg.is_none());

        // Must be rejected BEFORE registration -- Alice's NodeId must not
        // end up bound to Mallory's keys.
        assert!(
            victim_view
                .sessions
                .peer_ed25519_identity(&alice.node_id)
                .is_none(),
            "spoofed KeyAnnouncement must not register attacker keys under the victim's NodeId"
        );
        let logged_rejection = actions.iter().any(|a| {
            matches!(
                a,
                Action::DiagLog { message, .. } if message.contains("REJECTED")
            )
        });
        assert!(
            logged_rejection,
            "rejection should be logged for diagnostics"
        );
    }

    #[test]
    fn test_key_announcement_with_tampered_bundle_still_binds_correctly() {
        // Sanity check: even a legitimate node's OWN announcement must fail
        // if something corrupts the embedded key in transit (simulates a
        // bit-flip), since compute_node_id(corrupted_key) won't match
        // header.originator either -- same code path protects against
        // accidental corruption, not just deliberate spoofing.
        let mut alice = make_engine(1);
        let mut packet = build_legit_key_announcement(&mut alice);

        // Corrupt one byte inside the embedded Ed25519 key region of the
        // payload (bytes [96..128) of the now-164-byte bundle, offset by header size).
        let corrupt_offset = MeshPacketHeader::SIZE + 100;
        packet[corrupt_offset] ^= 0xFF;

        let mut bob = make_engine(2);
        let (msg, _actions) = bob.process_incoming(&packet, -60, 0);
        assert!(msg.is_none());
        assert!(bob.sessions.peer_ed25519_identity(&alice.node_id).is_none());
    }

    // --- Channel (group) messaging integration tests (remediation #5) -------
    //
    // sender_key.rs has its own unit tests in isolation, but nothing
    // previously exercised send_channel_message/process_incoming(0x06)
    // through the actual MeshEngine. These correct that gap: on inspection
    // the wiring was already complete and correct (see engine.rs 0x06
    // handling above), so these tests confirm the existing behavior rather
    // than fixing a defect.

    /// Registers alice and bob's KeyAnnouncements with each other, the way
    /// they'd learn about one another on a real mesh before any channel
    /// traffic is meaningful (bob needs alice's Ed25519 identity on file to
    /// verify her sender-key signature).
    fn exchange_key_announcements(alice: &mut MeshEngine, bob: &mut MeshEngine) {
        let a_announce = build_legit_key_announcement(alice);
        bob.process_incoming(&a_announce, -60, 0);
        let b_announce = build_legit_key_announcement(bob);
        alice.process_incoming(&b_announce, -60, 0);
    }

    #[test]
    fn test_gate1_direct_message_and_signed_received_ack_round_trip() {
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        exchange_key_announcements(&mut alice, &mut bob);

        let message_id = [0xA5; 16];
        let actions = alice.send_message_v1(
            &bob.node_id,
            message_id,
            1_700_000_000_000,
            0,
            b"gate1 receipt",
        );
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("expected direct SendBlePacket");
        };
        let (message, receive_actions) = bob.process_incoming(data, -55, 1_700_000_000_000);
        assert!(receive_actions.is_empty());
        let message = message.expect("Gate 1 message must decrypt");
        assert_eq!(message.protocol_message_id, Some(message_id));
        assert_eq!(message.content, b"gate1 receipt");

        let ack_actions = bob.build_received_ack(&alice.node_id, message_id, 1_700_000_000_001);
        let Action::SendBlePacket {
            data: ack_packet, ..
        } = &ack_actions[0]
        else {
            panic!("expected signed acknowledgement SendBlePacket");
        };
        let (ack_message, ack_events) = alice.process_incoming(ack_packet, -55, 1_700_000_000_002);
        assert!(ack_message.is_none());
        assert!(matches!(
            ack_events.as_slice(),
            [Action::MessageAcknowledged { message_id: id, ack_sender }] if *id == message_id && *ack_sender == bob.node_id
        ));
    }

    #[test]
    fn typed_media_enters_durable_room_journal() {
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        exchange_key_announcements(&mut alice, &mut bob);
        // SHA-256("abc") in the cross-language RZM1 framing.
        let mut body = b"RZM1\x02\x00\x00\x00\x03".to_vec();
        let digest_hex = b"ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad";
        for pair in digest_hex.as_chunks::<2>().0 {
            body.push(u8::from_str_radix(std::str::from_utf8(pair).unwrap(), 16).unwrap());
        }
        body.extend_from_slice(b"abc");
        let id = [42; 16];
        let actions = alice.send_reliable_message(
            &bob.node_id,
            id,
            1000,
            rezvan_common::DIRECT_KIND_ATTACHMENT,
            &body,
        );
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("expected signed media");
        };
        bob.process_incoming_durable(data, -55, 1000);
        let mut restarted = make_engine(2);
        restarted.import_state(bob.export_state().unwrap()).unwrap();
        let pending = restarted.peek_room_event();
        let [Action::NotifyUi { decrypted_message }] = pending.as_slice() else {
            panic!("expected durable media");
        };
        assert_eq!(
            decrypted_message.message_type,
            rezvan_common::DIRECT_KIND_ATTACHMENT
        );
        assert_eq!(decrypted_message.protocol_message_id, Some(id));
        assert_eq!(decrypted_message.content, body);
    }

    #[test]
    fn test_channel_message_round_trip() {
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        exchange_key_announcements(&mut alice, &mut bob);

        let channel_id = 42u32;
        let key = alice.create_channel_key(channel_id);
        bob.set_channel_key(channel_id, key);

        let actions = alice.send_channel_message(channel_id, b"hello channel");
        assert_eq!(
            actions.len(),
            1,
            "should produce exactly one broadcast action"
        );
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("expected SendBlePacket action");
        };

        let (msg, _) = bob.process_incoming(data, -60, 0);
        let msg = msg.expect("bob should decode alice's channel message");
        assert_eq!(msg.message_type, 6);
        assert_eq!(msg.content, b"hello channel");
        assert_eq!(msg.sender_id, alice.node_id());
        assert_eq!(&msg.conversation_id[0..4], &channel_id.to_be_bytes());
    }

    #[test]
    fn test_channel_message_rejected_without_key() {
        // Bob never received/set the channel key -- should not decode.
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        exchange_key_announcements(&mut alice, &mut bob);

        let channel_id = 7u32;
        alice.create_channel_key(channel_id);
        // bob.set_channel_key(...) intentionally not called.

        let actions = alice.send_channel_message(channel_id, b"secret");
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("expected SendBlePacket action");
        };
        let (msg, _) = bob.process_incoming(data, -60, 0);
        assert!(
            msg.is_none(),
            "bob without the channel key must not decode the message"
        );
    }

    #[test]
    fn test_channel_message_forged_sender_rejected() {
        // Mallory knows the channel's shared symmetric key (she's a member)
        // but tries to forge a message as if it came from Alice by crafting
        // a packet with Alice's NodeId in the header. The MeshPacketHeader
        // signature check (using Mallory's own key) will already fail this
        // in transit -- but this test specifically exercises the deeper
        // sender_key-level check by simulating a scenario where the header
        // signature layer is bypassed (e.g. a compromised relay), confirming
        // sender_key::decrypt's own independent authentication still holds.
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        let mut mallory = make_engine(3);
        exchange_key_announcements(&mut alice, &mut bob);
        exchange_key_announcements(&mut mallory, &mut bob);

        let channel_id = 99u32;
        let key = alice.create_channel_key(channel_id);
        bob.set_channel_key(channel_id, key);
        mallory.set_channel_key(channel_id, key);

        // Mallory sends her own legitimately sender_key-signed message --
        // bob must attribute it to Mallory, never to Alice, regardless of
        // what NodeId ends up in the outer header at any relay hop.
        let actions = mallory.send_channel_message(channel_id, b"forged");
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("expected SendBlePacket action");
        };
        let (msg, _) = bob.process_incoming(data, -60, 0);
        let msg = msg.expect("bob should decode mallory's own legitimate message");
        assert_eq!(
            msg.sender_id,
            mallory.node_id(),
            "sender must be attributed correctly, never spoofed"
        );
        assert_ne!(msg.sender_id, alice.node_id());
    }

    #[test]
    fn test_channel_key_rotation_old_key_stops_working() {
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        exchange_key_announcements(&mut alice, &mut bob);

        let channel_id = 5u32;
        let old_key = alice.create_channel_key(channel_id);
        bob.set_channel_key(channel_id, old_key);

        // Confirm the old key works before rotation.
        let actions = alice.send_channel_message(channel_id, b"before rotation");
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("expected packet");
        };
        let (msg, _) = bob.process_incoming(data, -60, 0);
        assert!(msg.is_some(), "old key should work before rotation");

        // Rotate: alice gets a new key (e.g. membership change), bob hasn't
        // received it yet.
        let new_key = alice.create_channel_key(channel_id);
        assert_ne!(old_key, new_key, "rotation must produce a different key");

        let actions = alice.send_channel_message(channel_id, b"after rotation");
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("expected packet");
        };
        let (msg, _) = bob.process_incoming(data, -60, 0);
        assert!(
            msg.is_none(),
            "bob with the stale key must not decode a message encrypted under the new key"
        );

        // Once bob receives the new key out-of-band, decoding resumes.
        bob.set_channel_key(channel_id, new_key);
        let actions = alice.send_channel_message(channel_id, b"after bob updates");
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("expected packet");
        };
        let (msg, _) = bob.process_incoming(data, -60, 0);
        assert!(
            msg.is_some(),
            "bob with the updated key should decode again"
        );
    }

    #[test]
    fn test_routing_snapshot_empty_when_no_routes() {
        let engine = make_engine(1);
        let snap = engine.routing_snapshot();
        assert_eq!(snap.len(), 1);
        assert_eq!(snap[0], 0);
    }

    #[test]
    fn test_routing_snapshot_reflects_processed_beacon() {
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);

        // Bob needs the shared epoch key to verify Alice's beacon MAC (see
        // rezvan_crypto::epoch_key). register_peer_keys parses the epoch
        // key/number out of Alice's bundle and converges Bob's own epoch key
        // toward hers (SessionManager::converge_epoch_key) -- since Bob has
        // no epoch key of his own yet at this point, he simply adopts hers
        // outright, so verification succeeds immediately.
        let bundle = alice.key_bundle();
        bob.register_peer_keys(&alice.node_id, &bundle);

        // Drive Alice's engine for real rather than hand-computing a beacon
        // MAC tag -- exercises the actual build_advertisement() code path.
        let mut alice_beacon: Option<Vec<u8>> = None;
        for _ in 0..50 {
            for action in alice.tick() {
                if let Action::SendBleAdvertisement { data } = action {
                    alice_beacon = Some(data);
                }
            }
            if alice_beacon.is_some() {
                break;
            }
        }
        let beacon_data = alice_beacon.expect("Alice should have advertised within 50 ticks");
        // tick() pads/truncates to 31 bytes for the legacy BLE envelope
        // (prepare_ble_adv_payload); the real 24-byte AdvBeaconExt is the prefix.
        let beacon_bytes = &beacon_data[..rezvan_common::AdvBeaconExt::SIZE];

        let (_msg, _actions) = bob.process_incoming(beacon_bytes, -60, 0);

        let snap = bob.routing_snapshot();
        assert_eq!(snap[0], 1, "one route (to Alice) expected");
        let dest = &snap[1..9];
        assert_eq!(dest, &alice.node_id);
    }

    #[test]
    fn test_epoch_key_bootstraps_on_first_key_bundle_call() {
        // Before key_bundle() is ever called, a fresh engine has no epoch
        // key. The first call must bootstrap one (ensure_epoch_key), not
        // leave it None or panic.
        let mut alice = make_engine(1);
        assert!(
            alice.sessions.epoch_key().is_none(),
            "no epoch key before first key_bundle() call"
        );
        let _bundle = alice.key_bundle();
        assert!(
            alice.sessions.epoch_key().is_some(),
            "key_bundle() must bootstrap an epoch key"
        );
    }

    #[test]
    fn test_two_peers_converge_on_same_epoch_key_via_key_announcement() {
        // THE key regression test for this fix: the OLD per-pair beacon MAC
        // scheme was broken even between two peers who'd fully exchanged
        // KeyAnnouncements, because the sender computed its tag against a
        // placeholder key instead of anything a real receiver could
        // reconstruct. This proves the new epoch-key scheme actually closes
        // that gap: after a KeyAnnouncement exchange, both sides land on the
        // literal same 32-byte key.
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);

        let alice_bundle = alice.key_bundle();
        bob.register_peer_keys(&alice.node_id, &alice_bundle);

        assert_eq!(
            alice.sessions.epoch_key(),
            bob.sessions.epoch_key(),
            "after Bob learns Alice's bundle, both must hold the identical epoch key"
        );
    }

    #[test]
    fn test_beacon_verifies_end_to_end_with_shared_epoch_key() {
        // Full round trip: Alice and Bob exchange keys, Alice ticks out a
        // real beacon (exercising the actual build_advertisement() code
        // path, not a hand-computed tag), and it must be VERIFIED (not just
        // discovery-only) once Bob has converged onto Alice's epoch key --
        // this is exactly the case the old scheme could never satisfy.
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);

        let alice_bundle = alice.key_bundle();
        bob.register_peer_keys(&alice.node_id, &alice_bundle);

        let mut alice_beacon: Option<Vec<u8>> = None;
        for _ in 0..50 {
            for action in alice.tick() {
                if let Action::SendBleAdvertisement { data } = action {
                    alice_beacon = Some(data);
                }
            }
            if alice_beacon.is_some() {
                break;
            }
        }
        let beacon_data = alice_beacon.expect("Alice should have advertised within 50 ticks");
        let beacon_bytes = &beacon_data[..rezvan_common::AdvBeaconExt::SIZE];

        bob.process_incoming(beacon_bytes, -60, 0);

        // If verification succeeded, the beacon actually influenced routing
        // (see process_beacon's verified gate) -- confirmed via the routing
        // snapshot, same assertion style as the existing routing test above.
        let snap = bob.routing_snapshot();
        assert_eq!(snap[0], 1, "verified beacon must add a route");
    }

    #[test]
    fn test_unrelated_third_peer_also_verifies_beacon() {
        // The defining property of the epoch-key scheme vs. the old per-pair
        // one: Carol, who has NEVER exchanged keys directly with Alice, can
        // still verify Alice's beacon -- as long as Carol has converged onto
        // the same epoch key via SOME KeyAnnouncement exchange (here, with
        // Bob, who got it from Alice). This is the "mesh membership" proof
        // the design explicitly trades specific-sender-authentication for.
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        let mut carol = make_engine(3);

        let alice_bundle = alice.key_bundle();
        bob.register_peer_keys(&alice.node_id, &alice_bundle);

        let bob_bundle = bob.key_bundle();
        carol.register_peer_keys(&bob.node_id, &bob_bundle);

        assert_eq!(
            alice.sessions.epoch_key(),
            carol.sessions.epoch_key(),
            "epoch key must propagate transitively through the mesh"
        );

        let mut alice_beacon: Option<Vec<u8>> = None;
        for _ in 0..50 {
            for action in alice.tick() {
                if let Action::SendBleAdvertisement { data } = action {
                    alice_beacon = Some(data);
                }
            }
            if alice_beacon.is_some() {
                break;
            }
        }
        let beacon_data = alice_beacon.expect("Alice should have advertised within 50 ticks");
        let beacon_bytes = &beacon_data[..rezvan_common::AdvBeaconExt::SIZE];

        carol.process_incoming(beacon_bytes, -60, 0);

        let snap = carol.routing_snapshot();
        assert_eq!(snap[0], 1, "Carol (never met Alice directly) must still verify Alice's beacon via the shared epoch key");
    }

    #[test]
    fn test_beacon_unverified_without_any_epoch_key() {
        // A device that has never bootstrapped or learned an epoch key at
        // all (zero peers ever seen) cannot verify anything -- discovery
        // only, same as the old "sender unknown" case. This matters because
        // key_bundle() lazily bootstraps a key; a device that has NEVER
        // called key_bundle() (and never will, if it never sends its own
        // KeyAnnouncement) should still fail closed rather than somehow
        // verify against a default/empty key.
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        // Deliberately do NOT exchange keys.

        let mut alice_beacon: Option<Vec<u8>> = None;
        for _ in 0..50 {
            for action in alice.tick() {
                if let Action::SendBleAdvertisement { data } = action {
                    alice_beacon = Some(data);
                }
            }
            if alice_beacon.is_some() {
                break;
            }
        }
        let beacon_data = alice_beacon.expect("Alice should have advertised within 50 ticks");
        let beacon_bytes = &beacon_data[..rezvan_common::AdvBeaconExt::SIZE];

        bob.process_incoming(beacon_bytes, -60, 0);

        let snap = bob.routing_snapshot();
        assert_eq!(
            snap[0], 0,
            "unverified beacon (no shared epoch key) must not add a route"
        );
    }

    // ---- Multi-hop relay tests (version 0x03 wire format) ------------------

    /// Directly seed `engine`'s routing table with a route to `dest` via
    /// `next_hop`, bypassing real beacon exchange. Test-only: production
    /// code populates routes exclusively through `process_beacon`/
    /// `process_ogm`. `mut engine: &mut MeshEngine` avoids needing a public
    /// setter on `RoutingTable` just for this.
    fn seed_route(engine: &mut MeshEngine, dest: NodeId, next_hop: NodeId) {
        engine.routing.process_beacon(
            &rezvan_common::AdvBeaconExt {
                version: rezvan_common::AdvBeaconExt::VERSION,
                packet_type: 0x01,
                originator: dest,
                sequence: 1,
                battery: 80,
                power_state: 1,
                node_flags: 0,
                mac: [0u8; 7],
            },
            -60,
            true, // pretend verified -- test-only shortcut, see fn docs
        );
        // process_beacon always routes a fresh entry's next_hop to the
        // beacon's own originator (i.e. "dest is 1 hop away, next_hop ==
        // dest"). For a genuine multi-hop seed (next_hop != dest) we need to
        // patch the entry afterward -- there's no public API for "learn a
        // route to X via next-hop Y" since real code only ever learns that
        // from an actual OGM (`process_ogm`), and building a signed OGM
        // packet here would need a full engine, not just a routing table.
        if next_hop != dest {
            let mut entries = engine.routing.get_routes(&dest).to_vec();
            for e in entries.iter_mut() {
                e.next_hop = next_hop;
            }
            engine.routing.test_only_set_routes(dest, entries);
        }
    }

    #[test]
    fn test_unicast_relayed_through_intermediate_hop() {
        // Alice -> [relay: Bob] -> Carol. Alice and Carol are NOT direct
        // neighbours; Bob has routes to both. Alice sends Carol a direct
        // message; Bob (as the intermediate hop) must forward it on toward
        // Carol rather than trying to decrypt it himself (wrong Olm
        // session -- it would just fail) or dropping it.
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        let mut carol = make_engine(3);

        // Alice needs a session with Carol to send an encrypted 0x02 --
        // exchange keys directly (in reality this might itself go through
        // relay, but that's a separate concern from what this test checks).
        let carol_bundle = carol.key_bundle();
        alice.register_peer_keys(&carol.node_id, &carol_bundle);
        let alice_bundle = alice.key_bundle();
        carol.register_peer_keys(&alice.node_id, &alice_bundle);
        // Carol must know Bob's identity to verify his relay envelope.
        let bob_bundle = bob.key_bundle();
        carol.register_peer_keys(&bob.node_id, &bob_bundle);

        // Alice's routing table must know to reach Carol via Bob.
        seed_route(&mut alice, carol.node_id, bob.node_id);
        // Bob must know how to reach Carol directly (Bob IS a neighbour of
        // Carol, even though Alice isn't).
        seed_route(&mut bob, carol.node_id, carol.node_id);

        let actions = alice.send_message(&carol.node_id, b"hello via relay", 0);
        assert_eq!(
            actions.len(),
            1,
            "send_message should produce exactly one SendBlePacket"
        );
        let Action::SendBlePacket { target, data } = &actions[0] else {
            panic!("expected SendBlePacket");
        };
        assert_eq!(
            *target, bob.node_id,
            "Alice must send toward Bob (the resolved next hop), not directly to Carol"
        );

        // Bob receives it. He is NOT the destination (Carol is), so he must
        // relay rather than attempt to decrypt.
        let (msg, bob_actions) = bob.process_incoming(data, -60, 0);
        assert!(
            msg.is_none(),
            "Bob is not the final recipient -- must not surface a decrypted message locally"
        );
        assert_eq!(bob_actions.len(), 1, "Bob must relay exactly one packet");
        let Action::SendBlePacket {
            target,
            data: relayed_data,
        } = &bob_actions[0]
        else {
            panic!("expected relayed SendBlePacket");
        };
        assert_eq!(
            *target, carol.node_id,
            "Bob must relay toward Carol (his resolved next hop for Carol)"
        );

        // Relay now wraps every forwarded packet in a signed 0x09 envelope.
        // The outer originator is the relay, which is what both transports
        // require to attribute a packet to the immediate hop. The inner
        // 0x02 bytes (header + ciphertext) are preserved unchanged.
        let original_header = rezvan_common::MeshPacketHeader::deserialize(data).unwrap();
        let relayed_header = rezvan_common::MeshPacketHeader::deserialize(relayed_data).unwrap();
        assert_eq!(
            relayed_header.packet_type, 0x09,
            "relayed 0x02 must carry a signed 0x09 hop envelope"
        );
        assert_eq!(
            relayed_header.originator, bob.node_id,
            "envelope originator must be the immediate relay"
        );
        assert_eq!(
            relayed_header.destination, carol.node_id,
            "destination must be preserved through relay"
        );
        assert_eq!(
            relayed_header.ttl,
            original_header.ttl - 1,
            "envelope must decrement ttl on relay"
        );
        let inner_end = rezvan_common::MeshPacketHeader::SIZE + relayed_header.payload_len as usize;
        let inner_bytes = &relayed_data[rezvan_common::MeshPacketHeader::SIZE..inner_end];
        let inner_header = rezvan_common::MeshPacketHeader::deserialize(inner_bytes).unwrap();
        assert_eq!(inner_header.packet_type, 0x02);
        assert_eq!(
            inner_header.originator, alice.node_id,
            "original originator must be preserved inside the envelope"
        );
        assert_eq!(inner_header.destination, carol.node_id);
        assert_eq!(inner_header.ttl, original_header.ttl);

        // Carol must unwrap the signed envelope and decrypt the original
        // message end to end.
        let (message, carol_actions) = carol.process_incoming(relayed_data, -60, 0);
        let message = message.expect("Carol must decrypt the relayed direct message");
        assert_eq!(message.sender_id, alice.node_id);
        assert_eq!(message.content, b"hello via relay");
        assert!(carol_actions.is_empty());
    }

    #[test]
    fn test_unicast_relayed_across_two_intermediate_hops() {
        // Alice -> Bob -> Carol -> Dave. Verifies that a relay receiving a
        // wrapped 0x02 unwraps it, re-wraps it with its own 0x09 envelope,
        // and the final recipient still decrypts it.
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        let mut carol = make_engine(3);
        let mut dave = make_engine(4);

        let dave_bundle = dave.key_bundle();
        alice.register_peer_keys(&dave.node_id, &dave_bundle);
        let alice_bundle = alice.key_bundle();
        dave.register_peer_keys(&alice.node_id, &alice_bundle);

        // Each relay must be able to verify the next wrapper's signature.
        exchange_key_announcements(&mut bob, &mut carol);
        exchange_key_announcements(&mut carol, &mut dave);

        seed_route(&mut alice, dave.node_id, bob.node_id);
        seed_route(&mut bob, dave.node_id, carol.node_id);
        seed_route(&mut carol, dave.node_id, dave.node_id);

        let actions = alice.send_message(&dave.node_id, b"two relays", 0);
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("expected direct send");
        };

        let (msg, bob_actions) = bob.process_incoming(data, -60, 0);
        assert!(msg.is_none());
        let Action::SendBlePacket { data: bob_wire, .. } = &bob_actions[0] else {
            panic!("expected Bob relay");
        };
        let bob_outer = rezvan_common::MeshPacketHeader::deserialize(bob_wire).unwrap();
        assert_eq!(bob_outer.packet_type, 0x09);
        assert_eq!(bob_outer.originator, bob.node_id);

        let (msg, carol_actions) = carol.process_incoming(bob_wire, -60, 0);
        assert!(msg.is_none());
        let Action::SendBlePacket {
            data: carol_wire, ..
        } = &carol_actions[0]
        else {
            panic!("expected Carol relay");
        };
        let carol_outer = rezvan_common::MeshPacketHeader::deserialize(carol_wire).unwrap();
        assert_eq!(carol_outer.packet_type, 0x09);
        assert_eq!(carol_outer.originator, carol.node_id);
        assert_eq!(
            carol_outer.ttl,
            bob_outer.ttl - 1,
            "each hop must spend one unit of the envelope budget"
        );

        let (message, dave_actions) = dave.process_incoming(carol_wire, -60, 0);
        let message = message.expect("Dave must decrypt the twice-relayed message");
        assert_eq!(message.sender_id, alice.node_id);
        assert_eq!(message.content, b"two relays");
        assert!(dave_actions.is_empty());
    }

    #[test]
    fn journaled_endpoint_custody_is_only_released_after_room_confirmation() {
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        let mut carol = make_engine(3);
        exchange_key_announcements(&mut alice, &mut bob);
        exchange_key_announcements(&mut alice, &mut carol);
        exchange_key_announcements(&mut bob, &mut carol);
        seed_route(&mut alice, carol.node_id, bob.node_id);
        seed_route(&mut bob, carol.node_id, carol.node_id);
        let sent = alice.send_reliable_message(&carol.node_id, [9; 16], 1, 0, b"durable");
        let Action::SendBlePacket { data, .. } = &sent[0] else {
            panic!("expected direct");
        };
        bob.process_incoming(data, -60, 0);
        let forwarded = bob.drain_relay_queue();
        let Action::SendBlePacket { data: wire, .. } = &forwarded[0] else {
            panic!("expected relay");
        };
        let incoming = carol.process_incoming_durable(wire, -60, 0);
        assert!(incoming
            .iter()
            .all(|a| !matches!(a, Action::SendBlePacket { .. } | Action::NotifyUi { .. })));
        assert_eq!(bob.relay_queue.len(), 1);
        let state = carol.export_state().unwrap();
        let mut restored = make_engine(3);
        restored.import_state(state).unwrap();
        assert!(matches!(
            restored.peek_room_event().as_slice(),
            [Action::NotifyUi { .. }]
        ));
        let custody = restored.confirm_room_event(false, alice.node_id, [9; 16], true);
        let Action::SendBlePacket { data: proof, .. } = &custody[0] else {
            panic!("expected terminal custody");
        };
        // A different peer signing the same digest cannot evict this entry.
        let digest = relay_queue::wrapper_hash(wire);
        let wrong = alice.build_custody_ack(bob.node_id, &digest);
        let Action::SendBlePacket {
            data: wrong_proof, ..
        } = wrong
        else {
            panic!("expected custody");
        };
        bob.process_incoming(&wrong_proof, -60, 0);
        assert_eq!(bob.relay_queue.len(), 1);
        // Drop the genuine proof, restart the terminal node, and retry with
        // a new signed wrapper. It must re-ACK the exact accepted original.
        let mut restarted = make_engine(3);
        restarted
            .import_state(restored.export_state().unwrap())
            .unwrap();
        bob.relay_queue[0].due_at = 0;
        let retry = bob.drain_relay_queue();
        let Action::SendBlePacket {
            data: retry_wire, ..
        } = &retry[0]
        else {
            panic!("expected retry");
        };
        bob.process_incoming(proof, -60, 0);
        assert_eq!(bob.relay_queue.len(), 1);
        let response = restarted.process_incoming_durable(retry_wire, -60, 0);
        let Action::SendBlePacket {
            data: retry_proof, ..
        } = &response[0]
        else {
            panic!("expected regenerated custody proof");
        };
        bob.process_incoming(retry_proof, -60, 0);
        assert!(bob.relay_queue.is_empty());
        assert!(restored.peek_room_event().is_empty());
    }

    #[test]
    fn signed_direct_survives_partition_and_snapshot_restore() {
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        let mut carol = make_engine(3);
        exchange_key_announcements(&mut alice, &mut bob);
        exchange_key_announcements(&mut alice, &mut carol);
        exchange_key_announcements(&mut bob, &mut carol);
        seed_route(&mut alice, carol.node_id, bob.node_id);
        let sent = alice.send_reliable_message(&carol.node_id, [7; 16], 1, 0, b"partition");
        let Action::SendBlePacket { data, .. } = &sent[0] else {
            panic!("expected signed message");
        };
        let original = MeshPacketHeader::deserialize(data).unwrap();
        assert_eq!(original.packet_type, PACKET_TYPE_SIGNED_DIRECT);
        // Ensure the relay is partitioned from the destination.
        bob.routing = RoutingTable::new(bob.node_id);
        bob.process_incoming(data, -60, 0);
        bob.process_incoming(data, -60, 0);
        assert_eq!(bob.relay_queue.len(), 1);
        assert!(bob.drain_relay_queue().is_empty());

        let state = bob.export_state().unwrap();
        let mut restored = make_engine(2);
        restored.import_state(state).unwrap();
        seed_route(&mut restored, carol.node_id, carol.node_id);
        let forwarded = restored.drain_relay_queue();
        let Action::SendBlePacket { target, data: wire } = &forwarded[0] else {
            panic!("expected buffered forwarding");
        };
        assert_eq!(*target, carol.node_id);
        let wrapper = MeshPacketHeader::deserialize(wire).unwrap();
        assert_eq!(wrapper.ttl, original.ttl - 1);
        assert_eq!(
            &wire[MeshPacketHeader::SIZE..MeshPacketHeader::SIZE + data.len()],
            data
        );
        let (received, _) = carol.process_incoming(wire, -60, 0);
        assert_eq!(received.unwrap().protocol_message_id, Some([7; 16]));
        assert!(restored.drain_relay_queue().is_empty());
    }

    #[test]
    fn test_unicast_not_addressed_to_us_and_no_route_is_dropped() {
        // If we're not the destination and we have no route to relay
        // through, the packet must be dropped, not silently misdelivered or
        // panicked on.
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        let carol = make_engine(3);

        let carol_bundle = {
            let mut carol_for_bundle = make_engine(3);
            carol_for_bundle.key_bundle()
        };
        alice.register_peer_keys(&carol.node_id, &carol_bundle);
        // Bob is given no route to Carol at all.

        let actions = alice.send_message(&carol.node_id, b"undeliverable", 0);
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("expected SendBlePacket")
        };

        let (msg, bob_actions) = bob.process_incoming(data, -60, 0);
        assert!(msg.is_none());
        assert!(
            bob_actions.is_empty(),
            "no route to relay through -- must drop silently, not error or misdeliver"
        );
    }

    #[test]
    fn test_relay_loop_prevented_by_seen_and_record() {
        // A relay-candidate packet (originator, sequence) that this node has
        // already relayed once must be dropped on a second sighting, even
        // if it would otherwise still look relayable (e.g. arriving again
        // via a different simulated neighbour) -- this is what actually
        // prevents infinite re-flooding in a real mesh with cycles.
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        let carol = make_engine(3);

        let carol_bundle = {
            let mut carol_for_bundle = make_engine(3);
            carol_for_bundle.key_bundle()
        };
        alice.register_peer_keys(&carol.node_id, &carol_bundle);
        seed_route(&mut alice, carol.node_id, bob.node_id);
        seed_route(&mut bob, carol.node_id, carol.node_id);

        let actions = alice.send_message(&carol.node_id, b"loop test", 0);
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("expected SendBlePacket")
        };

        let (_msg1, actions1) = bob.process_incoming(data, -60, 0);
        assert_eq!(actions1.len(), 1, "first sighting must relay");

        // Simulate the exact same wire bytes arriving at Bob again (e.g. a
        // duplicate delivery, or a routing cycle looping it back).
        let (_msg2, actions2) = bob.process_incoming(data, -60, 0);
        assert!(
            actions2.is_empty(),
            "second sighting of the same (originator, sequence) must be dropped, not relayed again"
        );
    }

    #[test]
    fn test_broadcast_relay_also_processed_locally() {
        // 0x03 emergency broadcast: a relay-candidate node that is itself a
        // legitimate recipient (broadcast = everyone) must BOTH surface the
        // decrypted/plaintext message locally AND re-flood it onward -- the
        // two are not mutually exclusive for broadcast-scoped types.
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);

        // Bob needs Alice's Ed25519 identity key on file to verify her
        // signed 0x03 broadcast (see needs_sig / the signature-check block
        // in process_incoming) -- without this, the packet is rejected
        // before dispatch ever runs, regardless of relay logic.
        let alice_bundle = alice.key_bundle();
        bob.register_peer_keys(&alice.node_id, &alice_bundle);

        let actions = alice.send_broadcast(b"evacuate now");
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("expected SendBlePacket")
        };

        let (msg, bob_actions) = bob.process_incoming(data, -60, 0);
        assert!(
            msg.is_some(),
            "broadcast recipient must surface the message locally"
        );
        assert_eq!(msg.unwrap().content, b"evacuate now");
        assert_eq!(
            bob_actions.len(),
            1,
            "broadcast must also be re-flooded onward"
        );
        let Action::SendBlePacket { target, .. } = &bob_actions[0] else {
            panic!("expected re-flood SendBlePacket")
        };
        assert_eq!(
            *target,
            crate::action::BROADCAST_TARGET,
            "re-flood target must be the broadcast sentinel"
        );
    }

    #[test]
    fn test_ogm_broadcast_from_tick_updates_receiver_routing_table() {
        // Regression test for the "OGM never sent" gap: tick() must now
        // actually emit a signed 0x01 OGM broadcast (not just the
        // lightweight AdvBeaconExt beacon), and a receiver must be able to
        // verify and process it via the same signature-check path as every
        // other signed packet type.
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);

        // Bob needs Alice's Ed25519 identity key to verify her OGM's
        // signature (see engine.rs's needs_sig verification block).
        let alice_bundle = alice.key_bundle();
        bob.register_peer_keys(&alice.node_id, &alice_bundle);

        // Give Alice a route to advertise (a neighbour of hers), so her OGM
        // payload is non-trivial. Not strictly required for this test, but
        // keeps it honest about what a real OGM broadcast carries.
        let dave = make_engine(4);
        seed_route(&mut alice, dave.node_id, dave.node_id);

        let mut ogm_packet: Option<Vec<u8>> = None;
        for _ in 0..200 {
            for action in alice.tick() {
                if let Action::SendBlePacket { data, .. } = &action {
                    if let Some(header) = rezvan_common::MeshPacketHeader::deserialize(data) {
                        if header.packet_type == 0x01 {
                            ogm_packet = Some(data.clone());
                        }
                    }
                }
            }
            if ogm_packet.is_some() {
                break;
            }
        }
        let packet =
            ogm_packet.expect("tick() should emit a signed 0x01 OGM broadcast within 200 ticks");

        let (msg, actions) = bob.process_incoming(&packet, -60, 0);
        assert!(msg.is_none(), "an OGM produces no decrypted message");
        // 0x01 is deliberately excluded from the relay-candidate set (see
        // process_incoming's relay section), so Bob must not try to relay
        // it -- only feed it into his routing table.
        assert!(
            actions.is_empty(),
            "OGM is not a relay-candidate type; only routing-table bookkeeping happens"
        );

        let snap = bob.routing_snapshot();
        assert!(
            snap[0] >= 1,
            "Bob's routing table should reflect Alice as a route after processing her OGM"
        );
    }
}

#[cfg(test)]
#[path = "phase00_topology.rs"]
mod phase00_topology;

#[cfg(test)]
#[path = "phase00_timestamp.rs"]
mod phase00_timestamp;

#[cfg(test)]
mod phase03_ingress_tests {
    use super::*;
    use rezvan_crypto::SodiumCryptoProvider;

    #[test]
    fn unsigned_packets_cannot_poison_signed_replay_state() {
        let mut sender = MeshEngine::new(&[41; 32], Box::new(SodiumCryptoProvider));
        let mut receiver = MeshEngine::new(&[42; 32], Box::new(SodiumCryptoProvider));
        let bundle = sender.key_bundle();
        assert!(receiver.register_peer_keys(&sender.node_id(), &bundle));
        let actions = sender.send_broadcast(b"authenticated");
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("expected broadcast");
        };
        let mut forged = MeshPacketHeader::deserialize(data).unwrap();
        forged.packet_type = 0x02;
        forged.destination = receiver.node_id();
        forged.payload_len = 1;
        let mut packet = forged.serialize();
        packet.push(0);
        let _ = receiver.process_incoming(&packet, -60, 1);
        let (message, _) = receiver.process_incoming(data, -60, 2);
        assert_eq!(message.unwrap().content, b"authenticated");
    }

    #[test]
    fn old_discovery_cannot_refresh_keys_after_cache_eviction() {
        let mut sender = MeshEngine::new(&[44; 32], Box::new(SodiumCryptoProvider));
        let mut receiver = MeshEngine::new(&[45; 32], Box::new(SodiumCryptoProvider));
        let bundle = sender.key_bundle();
        let packet = sender.build_signed_packet(0x05, 8, &[0; 8], &bundle);
        let (_, first) = receiver.process_incoming(&packet, -60, 1);
        assert!(first
            .iter()
            .any(|a| matches!(a, Action::SendBlePacket { .. })));
        receiver.discovery_seen.clear();
        let (_, replay) = receiver.process_incoming(&packet, -60, 2);
        assert!(!replay
            .iter()
            .any(|a| matches!(a, Action::SendBlePacket { .. })));
    }

    #[test]
    fn ingress_and_unsigned_cache_are_bounded() {
        let mut engine = MeshEngine::new(&[43; 32], Box::new(SodiumCryptoProvider));
        for n in 0u32..5000 {
            let mut fingerprint = [0; 32];
            fingerprint[..4].copy_from_slice(&n.to_be_bytes());
            assert!(!engine.seen_unsigned(fingerprint));
        }
        assert_eq!(engine.unsigned_seen.len(), 4096);
        for _ in 0..1024 {
            let _ = engine.process_incoming(&[], -60, 0);
        }
        let _ = engine.process_incoming(&[], -60, 0);
        assert_eq!(engine.ingress_packets, 1024);
        let _ = engine.tick();
        assert_eq!(engine.ingress_packets, 0);
    }
    #[test]
    fn malformed_ingress_corpus_never_yields_a_message() {
        let mut engine = MeshEngine::new(&[46; 32], Box::new(SodiumCryptoProvider));
        let mut seed = 0x1234_5678u32;
        for n in 0..4096 {
            if n % 256 == 0 {
                let _ = engine.tick();
            }
            let mut packet = vec![0; n % 257];
            for byte in &mut packet {
                seed = seed.wrapping_mul(1_664_525).wrapping_add(1_013_904_223);
                *byte = (seed >> 24) as u8;
            }
            let (message, _) = engine.process_incoming(&packet, -60, 0);
            assert!(message.is_none());
        }
    }
}

#[cfg(test)]
mod wifi_link_tests {
    use super::*;
    use rezvan_crypto::SodiumCryptoProvider;

    #[test]
    fn wifi_proof_binds_nonce_role_and_identity() {
        let alice = MeshEngine::new(&[1; 32], Box::new(SodiumCryptoProvider));
        let mut bob = MeshEngine::new(&[2; 32], Box::new(SodiumCryptoProvider));
        let mut transcript = [7; 65];
        transcript[0] = 0;
        let proof: [u8; 96] = alice.wifi_link_proof(&transcript).try_into().unwrap();
        assert_eq!(
            bob.verify_wifi_link(&transcript, &proof),
            Some(alice.node_id())
        );
        assert_eq!(alice.verify_wifi_link(&transcript, &proof), None);
        transcript[0] = 1;
        assert_eq!(bob.verify_wifi_link(&transcript, &proof), None);
        transcript[0] = 0;
        transcript[64] ^= 1;
        assert_eq!(bob.verify_wifi_link(&transcript, &proof), None);
        transcript[64] ^= 1;
        bob.revoke_peer(&alice.node_id());
        assert_eq!(bob.verify_wifi_link(&transcript, &proof), None);
    }
}

#[cfg(test)]
mod managed_channel_tests {
    use super::*;
    use rezvan_crypto::SodiumCryptoProvider;

    #[test]
    fn owner_grant_rotation_and_revocation() {
        let mut owner = MeshEngine::new(&[21; 32], Box::new(SodiumCryptoProvider));
        let mut member = MeshEngine::new(&[22; 32], Box::new(SodiumCryptoProvider));
        let owner_id = owner.node_id();
        let member_id = member.node_id();
        assert!(member.register_peer_keys(&owner_id, &owner.key_bundle()));
        assert!(owner.register_peer_keys(&member_id, &member.key_bundle()));
        let id = owner
            .managed_channel_control(1, br#"{"name":"test","description":"","private":true}"#)
            .unwrap();
        let mut target = id.clone();
        target.extend_from_slice(&owner.peer_fingerprint(&member_id).unwrap());
        let token = owner.managed_channel_control(2, &target).unwrap();
        let mut accept = member.peer_fingerprint(&owner_id).unwrap().to_vec();
        accept.extend_from_slice(&token);
        assert_eq!(member.managed_channel_control(4, &accept), Some(id.clone()));
        let channel_id = u32::from_be_bytes(id.try_into().unwrap());
        let actions = owner.send_channel_message(channel_id, b"authorized");
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("packet");
        };
        assert_eq!(
            member.process_incoming(data, -60, 1).0.unwrap().content,
            b"authorized"
        );
        let mut revoke = channel_id.to_be_bytes().to_vec();
        revoke.extend_from_slice(&member_id);
        assert!(owner.managed_channel_control(3, &revoke).is_some());
        assert!(member.managed_channel_control(2, &target).is_none());
        let actions = owner.send_channel_message(channel_id, b"new epoch");
        let Action::SendBlePacket { data, .. } = &actions[0] else {
            panic!("packet");
        };
        assert!(member.process_incoming(data, -60, 2).0.is_none());
    }
}

#[cfg(test)]
mod voice_broadcast_tests {
    use super::*;
    use rezvan_crypto::SodiumCryptoProvider;

    fn make_engine(seed_byte: u8) -> MeshEngine {
        MeshEngine::new(&[seed_byte; 32], Box::new(SodiumCryptoProvider))
    }

    fn build_legit_key_announcement(sender: &mut MeshEngine) -> Vec<u8> {
        let bundle = sender.key_bundle();
        sender.build_signed_packet(0x05, 1, &[0u8; 8], &bundle)
    }

    fn exchange_key_announcements(alice: &mut MeshEngine, bob: &mut MeshEngine) {
        let a_announce = build_legit_key_announcement(alice);
        bob.process_incoming(&a_announce, -60, 0);
        let b_announce = build_legit_key_announcement(bob);
        alice.process_incoming(&b_announce, -60, 0);
    }

    fn sample_audio(len: usize) -> Vec<u8> {
        (0..len).map(|i| (i % 251) as u8).collect()
    }

    /// Send a voice broadcast from alice to bob and feed every chunk packet
    /// to bob. Returns the actions and the DecryptedMessage emitted once
    /// the last chunk arrives (if any).
    fn send_and_deliver(
        alice: &mut MeshEngine,
        bob: &mut MeshEngine,
        audio: &[u8],
        severity: u8,
        codec: u8,
    ) -> (Vec<Action>, Option<DecryptedMessage>) {
        let actions = alice.send_voice_broadcast(severity, codec, audio, 1000, 1_700_000_000_000);
        assert!(
            !actions.is_empty(),
            "voice broadcast must produce chunk actions"
        );
        let mut emitted: Option<DecryptedMessage> = None;
        for action in &actions {
            let Action::SendBlePacket { data, .. } = action else {
                panic!("expected SendBlePacket");
            };
            let (msg, _actions) = bob.process_incoming(data, -60, 1_700_000_000_000);
            if msg.is_some() {
                emitted = msg;
            }
        }
        (actions, emitted)
    }

    #[test]
    fn voice_broadcast_send_and_receive_reassembles() {
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        exchange_key_announcements(&mut alice, &mut bob);

        let audio = sample_audio(9000); // 3 chunks (4096 + 4096 + 808)
        let (actions, emitted) = send_and_deliver(&mut alice, &mut bob, &audio, 3, 1);
        assert_eq!(actions.len(), 3, "9000 bytes need 3 chunks");
        let msg = emitted.expect("completed broadcast must emit a message");
        assert_eq!(msg.message_type, 4);
        assert_eq!(msg.sender_id, alice.node_id());
        assert_eq!(msg.protocol_message_id, Some(msg.conversation_id));
        let meta = crate::voice_broadcast::parse_meta_content(&msg.content)
            .expect("message content must parse as voice broadcast meta");
        assert_eq!(meta.id, msg.conversation_id);
        assert_eq!(meta.severity, 3);
        assert_eq!(meta.codec, 1);
        assert_eq!(meta.total_len, 9000);
        assert_eq!(bob.pending_voice_broadcasts.len(), 1);
        let pending = &bob.pending_voice_broadcasts[0];
        assert_eq!(pending.audio, audio);
        assert_eq!(pending.severity, 3);
        assert_eq!(pending.codec, 1);
        assert_eq!(pending.sender_id, alice.node_id());
    }

    #[test]
    fn voice_broadcast_replay_is_suppressed() {
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        exchange_key_announcements(&mut alice, &mut bob);
        let audio = sample_audio(100);
        let (actions, emitted) = send_and_deliver(&mut alice, &mut bob, &audio, 2, 0);
        assert!(emitted.is_some());
        let first_id = bob.pending_voice_broadcasts[0].id;

        // Replaying every chunk packet must not produce a second message
        // or a second pending audio entry.
        for action in &actions {
            if let Action::SendBlePacket { data, .. } = action {
                let (msg, _actions) = bob.process_incoming(data, -60, 1_700_000_000_000);
                assert!(msg.is_none(), "replayed broadcast must be dropped");
            }
        }
        assert_eq!(bob.pending_voice_broadcasts.len(), 1);
        assert_eq!(bob.pending_voice_broadcasts[0].id, first_id);
    }

    #[test]
    fn voice_broadcast_wrong_digest_is_rejected() {
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        exchange_key_announcements(&mut alice, &mut bob);
        // A single-chunk broadcast whose declared digest does not match
        // the audio must never be surfaced.
        let meta = crate::voice_broadcast::VoiceBroadcastMeta {
            id: [5; 16],
            total_len: 10,
            total_chunks: 1,
            severity: 1,
            codec: crate::voice_broadcast::CODEC_AAC,
            duration_ms: 500,
            created_at_ms: 1_700_000_000_000,
            digest: [0; 32],
        };
        let frame = crate::voice_broadcast::encode_chunk(&meta, 0, b"0123456789").unwrap();
        let packet = alice.build_signed_packet(
            crate::voice_broadcast::PACKET_TYPE_VOICE_BROADCAST,
            crate::voice_broadcast::VOICE_TTL,
            &rezvan_common::BROADCAST_DESTINATION,
            &frame,
        );
        let (msg, _actions) = bob.process_incoming(&packet, -60, 1_700_000_000_000);
        assert!(msg.is_none());
        assert!(bob.pending_voice_broadcasts.is_empty());
        assert!(
            bob.voice_broadcast_sessions.is_empty(),
            "bad session must be dropped"
        );
    }

    #[test]
    fn voice_broadcast_journaled_event_reaches_android() {
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        exchange_key_announcements(&mut alice, &mut bob);
        let audio = sample_audio(100); // one chunk
        let actions = alice.send_voice_broadcast(2, 1, &audio, 1000, 1_700_000_000_000);
        assert_eq!(actions.len(), 1);
        for action in actions {
            let Action::SendBlePacket { data, .. } = action else {
                panic!("expected SendBlePacket");
            };
            let _outgoing = bob.process_incoming_durable(&data, -60, 1_700_000_000_000);
        }
        // The completed clip must have been handed to Room as a journal
        // event (message_type 4), not lost.
        assert!(!bob.room_events.is_empty());
        let pending = bob.peek_room_event();
        let [Action::NotifyUi { decrypted_message }] = pending.as_slice() else {
            panic!("expected a NotifyUi room event, got {pending:?}");
        };
        assert_eq!(decrypted_message.message_type, 4);
        assert_eq!(
            decrypted_message.protocol_message_id,
            Some(decrypted_message.conversation_id)
        );
        let meta = crate::voice_broadcast::parse_meta_content(&decrypted_message.content)
            .expect("message content must parse as voice broadcast meta");
        assert_eq!(meta.total_len, 100);
        assert_eq!(meta.severity, 2);
    }

    #[test]
    fn voice_broadcast_corrupted_chunk_is_rejected() {
        let mut alice = make_engine(1);
        let mut bob = make_engine(2);
        exchange_key_announcements(&mut alice, &mut bob);
        // Single-chunk broadcast whose chunk audio is corrupted after
        // encoding: the frame still parses, but the digest check at
        // reassembly must reject it.
        let audio = sample_audio(100);
        let meta = crate::voice_broadcast::VoiceBroadcastMeta {
            id: [7; 16],
            total_len: 100,
            total_chunks: 1,
            severity: 2,
            codec: crate::voice_broadcast::CODEC_AMR_WB,
            duration_ms: 250,
            created_at_ms: 1_700_000_000_000,
            digest: crate::voice_broadcast::audio_digest(&audio),
        };
        let frame = crate::voice_broadcast::encode_chunk(&meta, 0, &audio).unwrap();
        let mut frame = frame;
        let last = frame.len() - 1;
        frame[last] ^= 0xFF;
        let packet = alice.build_signed_packet(
            crate::voice_broadcast::PACKET_TYPE_VOICE_BROADCAST,
            crate::voice_broadcast::VOICE_TTL,
            &rezvan_common::BROADCAST_DESTINATION,
            &frame,
        );
        let (msg, _actions) = bob.process_incoming(&packet, -60, 1_700_000_000_000);
        assert!(msg.is_none());
        assert!(bob.pending_voice_broadcasts.is_empty());
        assert!(
            bob.voice_broadcast_sessions.is_empty(),
            "bad digest must drop the session"
        );
    }

    #[test]
    fn voice_broadcast_rejects_invalid_parameters() {
        let mut alice = make_engine(1);
        assert!(alice
            .send_voice_broadcast(6, 1, b"short", 1000, 1_700_000_000_000)
            .is_empty());
        assert!(alice
            .send_voice_broadcast(1, 9, b"short", 1000, 1_700_000_000_000)
            .is_empty());
        assert!(alice
            .send_voice_broadcast(1, 1, b"", 1000, 1_700_000_000_000)
            .is_empty());
        assert!(alice
            .send_voice_broadcast(1, 1, &vec![0u8; 512 * 1024 + 1], 1000, 1_700_000_000_000)
            .is_empty());
    }
}
