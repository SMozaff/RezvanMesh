//! P00-T02: real MeshEngine actions on a fixed adjacency graph.
//! Deterministic scheduling/seeds, not deterministic Olm ciphertext.

use super::*;
use rezvan_crypto::SodiumCryptoProvider;
use std::collections::VecDeque;

const TICKS: u64 = 60;
const MESSAGE_ID: MessageId = [0xA5; 16];
const BODY: &[u8] = b"phase00 topology";

struct Line {
    engines: Vec<MeshEngine>,
    edges: Vec<(usize, usize)>,
    messages: Vec<(usize, DecryptedMessage)>,
    receipts: Vec<(usize, MessageId, NodeId)>,
}

impl Line {
    fn new() -> Self {
        Self::with_edges(3, vec![(0, 1), (1, 2)])
    }

    fn with_edges(count: u8, edges: Vec<(usize, usize)>) -> Self {
        Self {
            engines: (1..=count)
                .map(|seed| MeshEngine::new(&[seed; 32], Box::new(SodiumCryptoProvider)))
                .collect(),
            edges,
            messages: Vec::new(),
            receipts: Vec::new(),
        }
    }

    // Deliver directed packets only across actual physical links.
    fn adjacent(&self, from: usize, to: usize) -> bool {
        self.edges
            .iter()
            .any(|&(a, b)| (a == from && b == to) || (a == to && b == from))
    }

    fn deliver(&mut self, from: usize, actions: Vec<Action>, timestamp: u64) {
        let mut pending: VecDeque<_> = actions.into_iter().map(|action| (from, action)).collect();
        let mut processed = 0;
        while let Some((source, action)) = pending.pop_front() {
            processed += 1;
            assert!(processed <= 1_000, "unexpected unbounded action loop");
            let (target, bytes) = match action {
                Action::SendBleAdvertisement { data } => ([0u8; 8], data),
                Action::SendBlePacket { target, data } => (target, data),
                Action::MessageAcknowledged {
                    message_id,
                    ack_sender,
                } => {
                    self.receipts.push((source, message_id, ack_sender));
                    continue;
                }
                _ => continue,
            };
            for to in 0..self.engines.len() {
                if !self.adjacent(source, to) {
                    continue;
                }
                if target != [0u8; 8] && target != self.engines[to].node_id() {
                    continue;
                }
                let (message, followups) =
                    self.engines[to].process_incoming(&bytes, -60, timestamp);
                if let Some(message) = message {
                    self.messages.push((to, message));
                }
                pending.extend(followups.into_iter().map(|action| (to, action)));
            }
        }
    }

    // Mirror Android's separate durable relay worker. Each pass drains a
    // bounded batch; a multi-hop route can require multiple worker passes.
    fn drain_relays(&mut self, timestamp: u64) {
        for _ in 0..self.engines.len() {
            let mut progressed = false;
            for source in 0..self.engines.len() {
                let actions = self.engines[source].drain_relay_queue();
                progressed |= !actions.is_empty();
                self.deliver(source, actions, timestamp);
            }
            if !progressed {
                break;
            }
        }
    }

    fn advance(&mut self, start: u64, ticks: u64) {
        for tick in start..start + ticks {
            for source in 0..self.engines.len() {
                let actions = self.engines[source].tick();
                self.deliver(source, actions, tick * 1_000_000);
            }
            self.drain_relays(tick * 1_000_000);
        }
    }

    fn discover(&mut self) {
        self.advance(1, TICKS);
        assert!(self.messages.is_empty());
        assert!(self.receipts.is_empty());
    }
}

#[test]
fn phase00_line_discovery_characterization() {
    let mut line = Line::new();
    line.discover();
    let a = line.engines[0].node_id();
    let b = line.engines[1].node_id();
    let c = line.engines[2].node_id();

    // Positive control: normal ticks and packet delivery must bootstrap the
    // adjacent peers without direct calls to register keys or seed routes.
    assert!(line.engines[0].sessions.peer_ed25519_identity(&b).is_some());
    assert!(line.engines[1].sessions.peer_ed25519_identity(&a).is_some());
    assert!(line.engines[1].sessions.peer_ed25519_identity(&c).is_some());
    assert!(line.engines[2].sessions.peer_ed25519_identity(&b).is_some());
    let direct = line.engines[0].send_message_v1(&b, MESSAGE_ID, 60_001, 0, BODY);
    assert!(!direct.is_empty(), "adjacent send positive control");
    line.deliver(0, direct, 60_001_000);
    assert_eq!(line.messages.len(), 1);
    let (receiver, message) = &line.messages[0];
    assert_eq!(*receiver, 1);
    assert_eq!(message.sender_id, a);
    assert_eq!(message.content, BODY);
    assert_eq!(message.protocol_message_id, Some(MESSAGE_ID));
    let ack = line.engines[1].build_received_ack(&a, MESSAGE_ID, 60_002);
    assert!(!ack.is_empty());
    line.deliver(1, ack, 60_002_000);
    assert_eq!(line.receipts, vec![(0, MESSAGE_ID, b)]);

    // Discovery must install a route through the actual intermediate node.
    assert!(line.engines[0].sessions.peer_ed25519_identity(&c).is_some());
    assert!(line.engines[2].sessions.peer_ed25519_identity(&a).is_some());
    assert_eq!(
        line.engines[0].routing.get_best_route(&c).unwrap().next_hop,
        b
    );
    assert_eq!(
        line.engines[2].routing.get_best_route(&a).unwrap().next_hop,
        b
    );

    let remote_id = [0xB6; 16];
    let remote = line.engines[0].send_message_v1(&c, remote_id, 60_003, 0, BODY);
    assert!(!remote.is_empty());
    line.deliver(0, remote, 60_003_000);
    line.drain_relays(60_003_000);
    assert_eq!(line.messages.len(), 2);
    let (receiver, message) = &line.messages[1];
    assert_eq!(*receiver, 2);
    assert_eq!(message.sender_id, a);
    assert_eq!(message.protocol_message_id, Some(remote_id));
    assert_eq!(message.content, BODY);

    let ack = line.engines[2].build_received_ack(&a, remote_id, 60_004);
    assert!(!ack.is_empty());
    line.deliver(2, ack, 60_004_000);
    line.drain_relays(60_004_000);
    assert_eq!(line.receipts, vec![(0, MESSAGE_ID, b), (0, remote_id, c)]);
}

#[test]
fn phase02_signed_forwarding_rejects_tampering_and_respects_budget() {
    let mut line = Line::new();
    line.discover();

    let now = crate::relay_queue::now_secs();
    let payload = crate::emergency::encode([1; 16], now, b"signed").unwrap();
    let original = line.engines[0].build_signed_packet(0x03, 2, &[0; 8], &payload);
    let (message, actions) = line.engines[1].process_incoming(&original, -60, 1);
    assert!(message.is_some());
    let Action::SendBlePacket {
        data: forwarded, ..
    } = &actions[0]
    else {
        panic!("expected signed relay envelope");
    };
    let header = rezvan_common::MeshPacketHeader::deserialize(forwarded).unwrap();
    assert_eq!(header.packet_type, 0x09);
    assert_eq!(header.ttl, 1);

    let mut tampered = forwarded.clone();
    let last = tampered.len() - 1;
    tampered[last] ^= 1;
    let (message, _) = line.engines[2].process_incoming(&tampered, -60, 2);
    assert!(message.is_none());

    let (message, actions) = line.engines[2].process_incoming(forwarded, -60, 3);
    assert_eq!(message.unwrap().content, b"signed");
    assert!(!actions
        .iter()
        .any(|a| matches!(a, Action::SendBlePacket { .. })));

    let payload = crate::emergency::encode([2; 16], now, b"local").unwrap();
    let limited = line.engines[0].build_signed_packet(0x03, 1, &[0; 8], &payload);
    let (message, actions) = line.engines[1].process_incoming(&limited, -60, 4);
    assert!(message.is_some());
    assert!(!actions
        .iter()
        .any(|a| matches!(a, Action::SendBlePacket { .. })));
}

#[test]
fn phase02_ring_routes_and_acknowledges_across_multiple_hops() {
    let mut ring = Line::with_edges(5, vec![(0, 1), (1, 2), (2, 3), (3, 4), (4, 0)]);
    ring.discover();
    let a = ring.engines[0].node_id();
    let d = ring.engines[3].node_id();
    let route = ring.engines[0].routing.get_best_route(&d).unwrap();
    assert!(
        route.next_hop == ring.engines[1].node_id() || route.next_hop == ring.engines[4].node_id()
    );
    let id = [0xD1; 16];
    let actions = ring.engines[0].send_message_v1(&d, id, 61_000, 0, BODY);
    ring.deliver(0, actions, 61_000_000);
    ring.drain_relays(61_000_000);
    assert_eq!(ring.messages.len(), 1);
    assert_eq!(ring.messages[0].0, 3);
    assert_eq!(ring.messages[0].1.sender_id, a);
    let ack = ring.engines[3].build_received_ack(&a, id, 61_001);
    ring.deliver(3, ack, 61_001_000);
    ring.drain_relays(61_001_000);
    assert_eq!(ring.receipts, vec![(0, id, d)]);

    // Remove the selected first hop and allow stale routes to expire.
    let first = ring.engines[0].routing.get_best_route(&d).unwrap().next_hop;
    let first_index = ring
        .engines
        .iter()
        .position(|engine| engine.node_id() == first)
        .unwrap();
    ring.edges
        .retain(|&(a, b)| !((a == 0 && b == first_index) || (b == 0 && a == first_index)));
    ring.advance(61, 180);
    let alternate = ring.engines[0].routing.get_best_route(&d).unwrap().next_hop;
    assert_ne!(alternate, first);
    let actions = ring.engines[0].send_message_v1(&d, [0xD2; 16], 241_000, 0, BODY);
    ring.deliver(0, actions, 241_000_000);
    ring.drain_relays(241_000_000);
    assert_eq!(ring.messages.len(), 2);
    assert_eq!(ring.messages[1].0, 3);
}

#[test]
fn phase02_star_partition_ages_and_reconverges() {
    let edges = vec![(0, 1), (0, 2), (0, 3), (0, 4)];
    let mut star = Line::with_edges(5, edges.clone());
    star.discover();
    let leaf = star.engines[4].node_id();
    assert!(star.engines[1].routing.get_best_route(&leaf).is_some());
    star.edges.retain(|&(a, b)| a != 4 && b != 4);
    star.advance(61, 180);
    assert!(star.engines[1].routing.get_best_route(&leaf).is_none());
    star.edges = edges;
    star.advance(241, 90);
    let hub = star.engines[0].node_id();
    assert_eq!(
        star.engines[1]
            .routing
            .get_best_route(&leaf)
            .unwrap()
            .next_hop,
        hub
    );
    let actions = star.engines[1].send_message_v1(&leaf, [0xE2; 16], 331_000, 0, BODY);
    star.deliver(1, actions, 331_000_000);
    star.drain_relays(331_000_000);
    assert_eq!(star.messages.len(), 1);
    assert_eq!(star.messages[0].0, 4);
}

#[test]
fn phase06_emergency_receipt_is_distinct_and_multihop() {
    let mut line = Line::new();
    line.discover();
    let sender = line.engines[0].node_id();
    let actions = line.engines[0].send_broadcast(b"emergency");
    line.deliver(0, actions, 70_000_000);
    let id = line
        .messages
        .iter()
        .find(|(receiver, _)| *receiver == 2)
        .unwrap()
        .1
        .conversation_id;
    let receipt = line.engines[2].build_emergency_receipt(sender, id);
    line.deliver(2, receipt, 70_001_000);
    let repeat = line.engines[2].build_emergency_receipt(sender, id);
    line.deliver(2, repeat, 70_002_000);
    let status: serde_json::Value =
        serde_json::from_slice(&line.engines[0].emergency_receipt_status()).unwrap();
    assert_eq!(status[0]["confirmed"], 1);
    assert_eq!(status[0]["verifiedRelays"], 1);
    assert!(line.engines[2]
        .build_emergency_receipt(sender, [0; 16])
        .is_empty());
}

#[test]
fn phase06_sync_epochs_transfer_and_retire() {
    let mut line = Line::new();
    line.discover();
    let owner = line.engines[0].node_id();
    let member = line.engines[2].node_id();
    let member_key = line.engines[0].peer_fingerprint(&member).unwrap();
    let owner_key = line.engines[2].peer_fingerprint(&owner).unwrap();
    let id = line.engines[0]
        .managed_channel_control(1, br#"{"name":"sync","description":"","private":true}"#)
        .unwrap();
    let mut target = id.clone();
    target.extend_from_slice(&member_key);
    let token = line.engines[0].managed_channel_control(2, &target).unwrap();
    let mut accept = owner_key.to_vec();
    accept.extend_from_slice(&token);
    assert_eq!(
        line.engines[2].managed_channel_control(4, &accept),
        Some(id.clone())
    );
    assert!(line.engines[0].managed_channel_control(6, &id).is_some());
    line.engines[0].adv_sequence = 60;
    let actions = line.engines[0].drain_channel_sync();
    line.deliver(0, actions, 70_000_000);
    assert_eq!(
        line.engines[0].managed_channels[0].epoch,
        line.engines[2].managed_channels[0].epoch
    );
    assert!(line.engines[0].managed_channels[0]
        .acknowledged
        .contains(&member));
    assert!(line.engines[0]
        .managed_channel_control(8, &target)
        .is_some());
    let actions = line.engines[0].drain_channel_sync();
    line.deliver(0, actions, 70_001_000);
    assert_eq!(line.engines[2].managed_channels[0].meta.owner, member);
    assert!(line.engines[2].managed_channel_control(7, &id).is_some());
    line.engines[2].adv_sequence = 60;
    let actions = line.engines[2].drain_channel_sync();
    line.deliver(2, actions, 70_002_000);
    assert!(line.engines[0].managed_channels[0].retired);
    assert!(line.engines[0].managed_channels[0].key.is_none());
}
