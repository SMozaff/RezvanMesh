//! SessionManager — 1:1 message encryption via vodozemac (Olm + Double Ratchet).
//!
//! This replaces the old hand-rolled X3DH + ratchet. Split of responsibility:
//!   * Mesh identity (NodeId, packet signing) stays the seed-derived Ed25519
//!     `IdentityKeypair` — unchanged.
//!   * vodozemac owns ONLY message-encryption keys: a separate Curve25519 Olm
//!     `Account`.
//!
//! Because there is no server to hand out key bundles, each peer's Olm public
//! keys arrive out-of-band (a KeyAnnouncement broadcast or a scanned QR contact)
//! and are handed in via `register_peer_keys`. Our own bundle to advertise is
//! produced by `key_bundle`.

use std::collections::{HashMap, HashSet};

// Bound remotely discovered identities without evicting existing sessions.
const MAX_PEER_KEYS: usize = 512;
const MAX_KEY_BUNDLE_BYTES: usize = 256;

use rezvan_common::{
    NodeId, CAPABILITY_FORMAT_VERSION, CAP_DIRECT_MEDIA, CAP_MESSAGE_ID_AND_ACK,
    CAP_MULTIPART_MEDIA, CAP_SIGNED_DIRECT,
};
use rezvan_crypto::{CryptoProvider, IdentityKeypair};
use vodozemac::olm::{Account, OlmMessage, Session, SessionConfig};
use vodozemac::olm::{AccountPickle, SessionPickle};
use vodozemac::{Curve25519PublicKey, KeyId};

/// A peer's advertised keys, in a form that can be written to disk.
///
/// The Olm `Curve25519PublicKey`s are stored as raw 32-byte arrays rather than
/// the vodozemac type so this stays plain serde data with no custom impls;
/// `register_peer_keys` already takes the equivalent raw bytes off the wire,
/// and `import_state` rebuilds the typed keys with `from_bytes`.
#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct PersistedPeerKeys {
    pub olm_identity: [u8; 32],
    pub one_time: [u8; 32],
    pub x25519_identity: [u8; 32],
    pub ed25519_identity: [u8; 32],
    pub capabilities: u32,
}

/// Everything in a `SessionManager` that must outlive the process.
///
/// The Olm `Account` and `Session` pickles are stored as opaque JSON strings
/// rather than typed fields: their internal shape is vodozemac's business and
/// carries its own versioning, so re-encoding through our own structs would
/// couple us to a layout we don't own.
#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct PersistedSessionState {
    /// `Account::pickle()` serialized as JSON.
    pub account_pickle: String,
    /// peer NodeId -> `Session::pickle()` serialized as JSON.
    pub session_pickles: Vec<(NodeId, String)>,
    pub peer_keys: Vec<(NodeId, PersistedPeerKeys)>,
    #[serde(default)]
    pub alternate_pickles: Vec<(NodeId, String)>,
    #[serde(default)]
    pub revoked_peers: Vec<NodeId>,
    #[serde(default)]
    pub changed_peers: Vec<NodeId>,
    #[serde(default)]
    pub contact_pins: Vec<(NodeId, [u8; 32])>,
    #[serde(default)]
    pub session_created_ms: Vec<(NodeId, u64)>,
    #[serde(default)]
    pub age_checkpoint_ms: Option<u64>,
    #[serde(default)]
    pub session_age_ms: Vec<(NodeId, u64)>,
    #[serde(default)]
    pub expired_peers: Vec<NodeId>,
    pub channel_keys: Vec<(u32, [u8; 32])>,
    pub epoch_key: Option<[u8; 32]>,
    pub epoch_number: u32,
    /// Already-advertised one-time-key ids. `KeyId` is `Serialize`, so these
    /// round-trip exactly -- and because they are intersected with the
    /// restored account's own key set on import, ids belonging to a batch the
    /// account no longer holds are harmlessly dropped.
    pub otk_advertised: Vec<KeyId>,
}

#[derive(Debug)]
pub enum SessionError {
    /// We don't have this peer's Olm keys yet (need a KeyAnnouncement / QR scan).
    NoPeerKeys,
    /// A normal message arrived but no session exists to decrypt it.
    NoSession,
    /// Wire bytes could not be parsed as an Olm message.
    BadMessage,
    /// vodozemac returned an error.
    Olm(String),
}

impl std::fmt::Display for SessionError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        match self {
            Self::NoPeerKeys => f.write_str("peer keys are unavailable"),
            Self::NoSession => f.write_str("session does not exist"),
            Self::BadMessage => f.write_str("invalid Olm message"),
            Self::Olm(message) => write!(f, "Olm error: {message}"),
        }
    }
}

/// A peer's advertised keys: Olm Curve25519 half (message encryption) plus
/// the seed-derived mesh identity keys (beacon MAC + packet signatures).
/// `olm_identity`/`one_time` are vodozemac's Olm account keys -- distinct
/// from `x25519_identity`, which is the same seed-derived X25519 keypair
/// used for the beacon MAC (see rezvan_crypto::identity::IdentityKeypair
/// and rezvan_crypto::beacon_mac). Keeping them separate is deliberate:
/// Olm session keys and mesh-identity keys serve different purposes and
/// must not be conflated.
struct PeerKeys {
    olm_identity: Curve25519PublicKey,
    one_time: Curve25519PublicKey,
    x25519_identity: [u8; 32],
    ed25519_identity: [u8; 32],
    capabilities: u32,
}

pub struct SessionManager {
    identity: IdentityKeypair,          // seed-derived; drives NodeId + signing
    account: Account,                   // our Olm account (message-encryption keys)
    sessions: HashMap<NodeId, Session>, // established Olm sessions, per peer
    peer_keys: HashMap<NodeId, PeerKeys>,
    alternate_sessions: HashMap<NodeId, Session>,
    revoked_peers: HashSet<NodeId>,
    changed_peers: HashSet<NodeId>,
    contact_pins: HashMap<NodeId, [u8; 32]>,
    session_created_ms: HashMap<NodeId, u64>,
    // Runtime elapsed age; persisted timestamps remain backward compatible.
    session_age_ms: HashMap<NodeId, u64>,
    expired_peers: HashSet<NodeId>, // peers' advertised key bundles
    /// Per-channel shared symmetric keys for group messaging (see
    /// rezvan_crypto::sender_key). Distribution mechanism (how members agree
    /// on this key out-of-band) is intentionally out of scope here, same as
    /// documented in sender_key.rs -- this only stores/retrieves whatever key
    /// the UI layer has already agreed on for a given channel.
    channel_keys: HashMap<u32, [u8; 32]>,
    /// Set of one-time-key IDs from the current generated batch that have
    /// already been advertised via `key_bundle()`.
    ///
    /// Bug fix (found while re-auditing security audit finding #9): the
    /// original rotation scheme tracked a positional index
    /// (`otk_advertise_index`) into `Account::one_time_keys()`, on the
    /// assumption noted in this field's old doc comment that "iteration
    /// order is stable across calls." It is NOT: vodozemac's
    /// `one_time_keys()` returns a brand-new `HashMap<KeyId,
    /// Curve25519PublicKey>` built fresh on every call (`.collect()` over
    /// its internal store), and `HashMap` iteration order is not guaranteed
    /// stable even across two calls over identical underlying data. In
    /// practice this was verified to actually repeat keys within a single
    /// 20-key batch (caught by
    /// `test_key_bundle_rotates_through_full_batch_without_repeat`), which
    /// defeats one-time-prekey forward secrecy exactly the way the original
    /// finding #9 bug did -- just non-deterministically instead of always.
    ///
    /// Fixed by tracking actual advertised `KeyId`s (vodozemac's own stable,
    /// generation-order identifier for each one-time key) in a set, and
    /// picking any not-yet-advertised key each call. This is correct
    /// regardless of `one_time_keys()`'s iteration order because membership
    /// in the set is keyed by identity, not position.
    otk_advertised: HashSet<KeyId>,
    /// Network-wide shared beacon-authentication key + its epoch number (see
    /// rezvan_crypto::epoch_key module docs for the full design rationale).
    /// `None` until either (a) this device bootstraps a brand-new mesh with
    /// no prior key from anyone, or (b) it learns one from a peer's
    /// KeyAnnouncement. Every device that has done at least one
    /// KeyAnnouncement exchange ends up holding this.
    epoch_key: Option<[u8; 32]>,
    epoch_number: u32,
}

impl SessionManager {
    /// `_crypto` is accepted only for API compatibility with the engine; it is
    /// no longer used for sessions, because vodozemac owns that now.
    pub fn new(_crypto: Box<dyn CryptoProvider>, identity: IdentityKeypair) -> Self {
        let mut account = Account::new();
        account.generate_one_time_keys(20);
        Self {
            identity,
            account,
            sessions: HashMap::new(),
            peer_keys: HashMap::new(),
            alternate_sessions: HashMap::new(),
            revoked_peers: HashSet::new(),
            changed_peers: HashSet::new(),
            contact_pins: HashMap::new(),
            session_created_ms: HashMap::new(),
            session_age_ms: HashMap::new(),
            expired_peers: HashSet::new(),
            channel_keys: HashMap::new(),
            otk_advertised: HashSet::new(),
            epoch_key: None,
            epoch_number: 0,
        }
    }

    /// Ensures this device has SOME epoch key, generating a fresh one if it
    /// doesn't have one yet (bootstrapping a brand-new mesh with no prior
    /// key from any peer). Idempotent: does nothing if we already have one
    /// (from a prior bootstrap or from learning one via KeyAnnouncement).
    /// Called lazily the first time `key_bundle()` needs to advertise one.
    fn ensure_epoch_key(&mut self) {
        if self.epoch_key.is_none() {
            self.epoch_key = Some(rezvan_crypto::epoch_key::generate_seed_key());
            self.epoch_number = 0;
        }
    }

    /// Learn a peer's epoch key/number from their KeyAnnouncement bundle, and
    /// converge onto whichever one is "ahead":
    ///   - If we have no epoch key at all yet, adopt theirs outright.
    ///   - If theirs is at a later epoch than ours, ratchet OUR key forward
    ///     to catch up (this recovers the same key they have, since the
    ///     ratchet is deterministic -- see epoch_key::advance_to).
    ///   - If ours is later than theirs (they're behind, e.g. rejoining after
    ///     being offline), we keep ours -- they'll catch up when they see a
    ///     KeyAnnouncement from someone ahead, including possibly us.
    ///   - If we're at the same epoch, no-op (should already match, since
    ///     the ratchet is deterministic from a shared history).
    fn converge_epoch_key(&mut self, their_epoch: u32, their_key: [u8; 32]) {
        match self.epoch_key {
            None => {
                self.epoch_key = Some(their_key);
                self.epoch_number = their_epoch;
            }
            Some(our_key) => {
                if their_epoch > self.epoch_number {
                    if let Some(caught_up) = rezvan_crypto::epoch_key::advance_to(
                        &our_key,
                        self.epoch_number,
                        their_epoch,
                    ) {
                        self.epoch_key = Some(caught_up);
                        self.epoch_number = their_epoch;
                    }
                    // If advance_to returned None (implausible gap), keep our
                    // current key/epoch rather than adopting an unverified
                    // one blindly -- see epoch_key::MAX_RATCHET_STEPS.
                }
                // their_epoch <= self.epoch_number: nothing to do.
            }
        }
    }

    /// Locally advance our epoch by one ratchet step. Call periodically
    /// (see rezvan_crypto::epoch_key::EPOCH_DURATION_SECS) from the engine's
    /// tick() cadence. No-op if we don't have an epoch key yet.
    pub fn advance_epoch(&mut self) {
        if let Some(key) = self.epoch_key {
            self.epoch_key = Some(rezvan_crypto::epoch_key::ratchet_forward(&key));
            self.epoch_number += 1;
        }
    }

    /// Current epoch key + number, for computing/verifying beacon tags.
    /// `None` if we haven't bootstrapped or learned one yet (e.g. brand new
    /// install with zero peers ever seen) -- callers must treat that as "no
    /// beacon authentication possible yet", same as the old per-pair scheme's
    /// "sender unknown" case.
    pub fn epoch_key(&self) -> Option<([u8; 32], u32)> {
        self.epoch_key.map(|k| (k, self.epoch_number))
    }

    /// Generate a new random shared key for a channel and store it. Called
    /// when the local user creates a channel; the same 32 bytes must then be
    /// shared with other members out-of-band (QR code, manual entry, etc --
    /// distribution mechanism is intentionally not designed here, same scope
    /// note as sender_key.rs). Returns the generated key so the caller can
    /// display/export it.
    pub fn create_channel_key(&mut self, channel_id: u32) -> [u8; 32] {
        let key = rezvan_crypto::sender_key::generate();
        self.channel_keys.insert(channel_id, key);
        key
    }

    /// Store a channel key received out-of-band (e.g. scanned from another
    /// member's QR code, or entered manually when joining an existing
    /// channel).
    pub fn set_channel_key(&mut self, channel_id: u32, key: [u8; 32]) {
        self.channel_keys.insert(channel_id, key);
    }

    /// Returns the shared key for a channel, if we have one (i.e. we created
    /// it or joined with a key). `None` means we can't send/receive on this
    /// channel yet.
    pub fn channel_key(&self, channel_id: u32) -> Option<[u8; 32]> {
        self.channel_keys.get(&channel_id).copied()
    }

    /// Drop the shared key for a channel, e.g. when the user leaves it.
    ///
    /// Returns `true` if a key was actually held and removed, `false` if there
    /// was nothing to remove.
    ///
    /// This is not just hygiene. The key is the only thing that lets us decrypt
    /// channel traffic, and it is copied into the encrypted engine-state file
    /// every time that is saved. So a "leave" that only cleared the database
    /// row would leave the engine able to read the channel for the rest of the
    /// process's life, and the next state save would write the key straight back
    /// into the state file -- meaning the revocation would never take effect at
    /// all, not even across a restart. Removing it here is what makes leaving
    /// mean leaving.
    pub fn remove_channel_key(&mut self, channel_id: u32) -> bool {
        self.channel_keys.remove(&channel_id).is_some()
    }

    /// Every channel id we currently hold a key for.
    ///
    /// Used to reconcile the engine's membership against the authoritative
    /// database on start-up: anything the engine holds that the database does
    /// not is a channel we are supposed to have left, and has to be revoked
    /// rather than silently kept.
    pub fn channel_key_ids(&self) -> Vec<u32> {
        let mut ids: Vec<u32> = self.channel_keys.keys().copied().collect();
        // Sorted so the result is deterministic, which keeps the JNI payload
        // and any test expectations stable across runs.
        ids.sort_unstable();
        ids
    }

    pub fn identity(&self) -> IdentityKeypair {
        self.identity.clone()
    }

    // --- serverless key-bundle exchange -------------------------------------

    /// Our bundle to advertise, in full. Kotlin broadcasts this in a
    /// KeyAnnouncement (packet type 0x05) and embeds it in the QR code.
    ///
    /// ```text
    /// offset  size  field
    ///      0    32  Olm identity key (curve25519)
    ///     32    32  Olm one-time key
    ///     64    32  mesh X25519 identity key   (beacon MAC derivation)
    ///     96    32  mesh Ed25519 identity key  (packet signatures)
    ///    128     4  beacon epoch number, big-endian
    ///    132    32  beacon epoch key
    ///    --- 164 bytes: the mandatory bundle ---
    ///    164     1  capability format version
    ///    165     4  capability bitmask, big-endian
    ///    --- 169 bytes: what `key_bundle` actually emits ---
    /// ```
    ///
    /// The mesh identity keys at offsets 64..128 are what let peers verify
    /// beacon MACs and `MeshPacketHeader` signatures (security audit finding
    /// #3 / Fix 3) -- before this they were never exchanged at all.
    ///
    /// The trailing 5 bytes are the backward-compatible Gate 1 capability
    /// extension. `register_peer_keys` accepts either length and treats a
    /// 164-byte bundle as legacy (no capabilities), which is why
    /// `supports_message_id_ack` returns false for a legacy peer rather than
    /// erroring.
    ///
    /// The offset of the embedded Ed25519 key (96) is load-bearing in
    /// `engine.rs`'s self-authenticating KeyAnnouncement check, which verifies
    /// the signature *after* extracting the key it is about to trust, and then
    /// checks that `compute_node_id(key) == header.originator`. Changing the
    /// layout means changing that offset too.
    ///
    /// One-time-key hygiene (security audit finding #9, later re-fixed): the
    /// original version of this function always returned
    /// `one_time_keys().values().next()` and never called
    /// `mark_keys_as_published()`, so the exact same OTK was advertised in
    /// every KeyAnnouncement forever -- defeating one-time-prekey forward
    /// secrecy (if that key is ever compromised, it compromises every
    /// session anyone ever established using it, not just one).
    ///
    /// That was first fixed by rotating through the generated batch via a
    /// positional index into `one_time_keys()`'s iteration order, on the
    /// documented assumption that the order was stable across calls. It
    /// was not: vodozemac's `one_time_keys()` returns a freshly-collected
    /// `HashMap` on every call, whose iteration order is not guaranteed
    /// stable even over unchanged underlying data, and this was verified in
    /// practice to intermittently repeat a key within a single batch.
    ///
    /// Fixed for real by tracking already-advertised keys by their stable
    /// `vodozemac::KeyId` (a monotonic generation-order identifier, not a
    /// position) in `otk_advertised`. Once every key in the current batch
    /// has been advertised at least once, the whole batch is marked
    /// published and a fresh one is generated -- same rotation behavior as
    /// before, just correct regardless of iteration order.
    /// Our bundle to advertise: Olm identity key (32) ++ Olm one-time key (32)
    /// ++ mesh X25519 identity key (32) ++ mesh Ed25519 identity key (32) ++
    /// beacon epoch number (4) ++ beacon epoch key (32) = 164 bytes total.
    /// Kotlin broadcasts this in a KeyAnnouncement and embeds it in the QR
    /// code. The mesh identity keys let peers verify MeshPacketHeader
    /// signatures (security audit finding #3 / Fix 3); the epoch
    /// number/key let peers verify beacon MACs via the network-wide shared
    /// key scheme (see rezvan_crypto::epoch_key -- this superseded an
    /// earlier per-pair ECDH scheme that turned out to be broken for
    /// broadcast beacons, since there's no single addressable recipient to
    /// target).
    pub fn key_bundle(&mut self) -> Vec<u8> {
        if self.account.one_time_keys().is_empty() {
            self.account.generate_one_time_keys(20);
            self.otk_advertised.clear();
        }

        let olm_identity = *self.account.curve25519_key().as_bytes();

        let available = self.account.one_time_keys();
        // Pick any key from the current batch we haven't advertised yet.
        // Iteration order over `available` is NOT assumed stable (see
        // `otk_advertised` field docs) -- correctness here comes from set
        // membership by KeyId, not from position.
        let mut unadvertised = available
            .iter()
            .find(|(id, _)| !self.otk_advertised.contains(id));

        if unadvertised.is_none() {
            // Whole batch advertised at least once already -- rotate.
            self.account.mark_keys_as_published();
            self.account.generate_one_time_keys(20);
            self.otk_advertised.clear();
        }

        // Re-borrow after any rotation above (the previous `available` may
        // now be stale / the account's key set has changed).
        let available = self.account.one_time_keys();
        if unadvertised.is_none() {
            unadvertised = available.iter().next();
        }

        let (one_time_id, one_time_key) = match unadvertised {
            Some((id, key)) => (*id, *key.as_bytes()),
            // Only reachable if `generate_one_time_keys(20)` somehow produced
            // zero keys, which vodozemac's own contract does not permit; we
            // can't construct a placeholder `KeyId` (its inner field isn't
            // public), so fail loudly instead of silently advertising an
            // all-zero key, which would be a much worse failure mode.
            None => panic!(
                "vodozemac Account::generate_one_time_keys(20) produced no keys; \
                 cannot advertise a key bundle"
            ),
        };
        self.otk_advertised.insert(one_time_id);
        let one_time = one_time_key;

        // Bootstrap our own epoch key if we've never had one from anyone --
        // every device that advertises a KeyAnnouncement must carry SOME
        // epoch key/number, since receivers need it to authenticate our
        // beacons (see rezvan_crypto::epoch_key module docs).
        self.ensure_epoch_key();
        let epoch_key = self
            .epoch_key
            .expect("ensure_epoch_key just guaranteed this is Some");
        let epoch_number = self.epoch_number;

        let mut out = Vec::with_capacity(169);
        out.extend_from_slice(&olm_identity);
        out.extend_from_slice(&one_time);
        out.extend_from_slice(&self.identity.public_x25519);
        out.extend_from_slice(&self.identity.public_ed25519);
        out.extend_from_slice(&epoch_number.to_be_bytes());
        out.extend_from_slice(&epoch_key);
        // Optional, backward-compatible Gate 1 capability extension.
        out.push(CAPABILITY_FORMAT_VERSION);
        out.extend_from_slice(
            &(CAP_MESSAGE_ID_AND_ACK | CAP_SIGNED_DIRECT | CAP_DIRECT_MEDIA | CAP_MULTIPART_MEDIA)
                .to_be_bytes(),
        );
        out
    }

    /// Store a peer's advertised bundle: olm_identity(32) ++ one_time(32) ++
    /// x25519_identity(32) ++ ed25519_identity(32) ++ epoch_number(4) ++
    /// epoch_key(32) = 164 bytes. Also converges our own epoch key toward
    /// theirs if theirs is further along (see `converge_epoch_key`).
    pub(crate) fn can_admit_peer(&self, peer: &NodeId, bundle_len: usize) -> bool {
        !self.revoked_peers.contains(peer)
            && !self.changed_peers.contains(peer)
            && (164..=MAX_KEY_BUNDLE_BYTES).contains(&bundle_len)
            && (self.peer_keys.contains_key(peer) || self.peer_keys.len() < MAX_PEER_KEYS)
    }

    pub fn register_peer_keys(&mut self, peer: &NodeId, bundle: &[u8]) -> bool {
        if !self.can_admit_peer(peer, bundle.len()) {
            return false;
        }
        let mut olm_id = [0u8; 32];
        let mut ot = [0u8; 32];
        let mut x25519_id = [0u8; 32];
        let mut ed25519_id = [0u8; 32];
        olm_id.copy_from_slice(&bundle[0..32]);
        ot.copy_from_slice(&bundle[32..64]);
        x25519_id.copy_from_slice(&bundle[64..96]);
        ed25519_id.copy_from_slice(&bundle[96..128]);

        if self
            .contact_pins
            .get(peer)
            .is_some_and(|expected| expected != &ed25519_id)
        {
            self.changed_peers.insert(*peer);
            return false;
        }

        // A changed Olm or mesh identity requires explicit local approval.
        // A new one-time key for the same identity is an ordinary refresh.
        if let Some(old) = self.peer_keys.get(peer) {
            if old.olm_identity.as_bytes() != &olm_id
                || old.ed25519_identity != ed25519_id
                || old.x25519_identity != x25519_id
            {
                self.changed_peers.insert(*peer);
                log::warn!("peer identity changed; refusing key replacement");
                return false;
            }
        }

        if self.expired_peers.contains(peer) {
            let fresh = self
                .peer_keys
                .get(peer)
                .map(|old| old.one_time.as_bytes() != &ot)
                .unwrap_or(false);
            if !fresh {
                return false;
            }
            self.expired_peers.remove(peer);
        }

        let their_epoch = u32::from_be_bytes([bundle[128], bundle[129], bundle[130], bundle[131]]);
        let mut their_epoch_key = [0u8; 32];
        their_epoch_key.copy_from_slice(&bundle[132..164]);
        self.converge_epoch_key(their_epoch, their_epoch_key);

        let capabilities = if bundle.len() >= 169 && bundle[164] == CAPABILITY_FORMAT_VERSION {
            u32::from_be_bytes([bundle[165], bundle[166], bundle[167], bundle[168]])
        } else {
            0
        };

        self.peer_keys.insert(
            *peer,
            PeerKeys {
                olm_identity: Curve25519PublicKey::from_bytes(olm_id),
                one_time: Curve25519PublicKey::from_bytes(ot),
                x25519_identity: x25519_id,
                ed25519_identity: ed25519_id,
                capabilities,
            },
        );
        true
    }

    /// The peer's mesh X25519 identity key, for deriving a beacon MAC key.
    /// `None` if we haven't received a KeyAnnouncement from this peer yet --
    /// callers MUST treat that as "cannot verify this beacon" and not act on
    /// its contents for routing.
    /// The peer's mesh Ed25519 identity key, for verifying MeshPacketHeader
    /// signatures. `None` if no KeyAnnouncement has been received yet.
    /// A link proof authenticates key ownership, not contact trust or an Olm session.
    pub fn contact_pin(&self, peer: &NodeId) -> Option<[u8; 32]> {
        self.contact_pins.get(peer).copied()
    }

    pub fn pin_contact(&mut self, peer: NodeId, key: [u8; 32]) -> bool {
        if peer == [0; 8]
            || rezvan_common::compute_node_id(&key) != peer
            || self.revoked_peers.contains(&peer)
            || self.changed_peers.contains(&peer)
            || self.contact_pins.get(&peer).is_some_and(|old| old != &key)
            || self
                .peer_keys
                .get(&peer)
                .is_some_and(|old| old.ed25519_identity != key)
            || (!self.contact_pins.contains_key(&peer) && self.contact_pins.len() >= MAX_PEER_KEYS)
        {
            return false;
        }
        self.contact_pins.insert(peer, key);
        true
    }

    pub fn link_peer_allowed(&self, peer: &NodeId, public: &[u8; 32]) -> bool {
        !self.revoked_peers.contains(peer)
            && !self.changed_peers.contains(peer)
            && self.contact_pins.get(peer).is_none_or(|key| key == public)
            && self
                .peer_keys
                .get(peer)
                .is_none_or(|keys| &keys.ed25519_identity == public)
    }

    pub fn peer_ed25519_identity(&self, peer: &NodeId) -> Option<[u8; 32]> {
        self.peer_keys.get(peer).map(|k| k.ed25519_identity)
    }

    /// Whether a peer has advertised the Gate 1 direct-message identity and
    /// acknowledgement extension. Missing or unknown extensions are legacy.
    pub fn supports_message_id_ack(&self, peer: &NodeId) -> bool {
        self.peer_keys
            .get(peer)
            .map(|keys| keys.capabilities & CAP_MESSAGE_ID_AND_ACK != 0)
            .unwrap_or(false)
    }

    pub fn supports_signed_direct(&self, peer: &NodeId) -> bool {
        self.peer_keys
            .get(peer)
            .is_some_and(|keys| keys.capabilities & CAP_SIGNED_DIRECT != 0)
    }

    pub fn supports_direct_media(&self, peer: &NodeId) -> bool {
        self.peer_keys
            .get(peer)
            .is_some_and(|keys| keys.capabilities & CAP_DIRECT_MEDIA != 0)
    }

    pub fn supports_multipart_media(&self, peer: &NodeId) -> bool {
        self.peer_keys
            .get(peer)
            .is_some_and(|keys| keys.capabilities & CAP_MULTIPART_MEDIA != 0)
    }

    // --- message encryption -------------------------------------------------

    pub fn encrypt(&mut self, peer: &NodeId, plaintext: &[u8]) -> Result<Vec<u8>, SessionError> {
        if self.revoked_peers.contains(peer)
            || self.changed_peers.contains(peer)
            || self.expired_peers.contains(peer)
        {
            return Err(SessionError::NoPeerKeys);
        }
        if !self.sessions.contains_key(peer) {
            // Copy the keys out so the peer_keys borrow ends before we touch account.
            let (identity, one_time) = {
                let keys = self.peer_keys.get(peer).ok_or(SessionError::NoPeerKeys)?;
                (keys.olm_identity, keys.one_time)
            };
            let session = self
                .account
                .create_outbound_session(SessionConfig::version_1(), identity, one_time)
                .map_err(|e| SessionError::Olm(e.to_string()))?;
            self.sessions.insert(*peer, session);
            self.session_created_ms.insert(*peer, now_ms());
            self.session_age_ms.insert(*peer, 0);
        }

        let session = self.sessions.get_mut(peer).ok_or(SessionError::NoSession)?;
        let olm = session
            .encrypt(plaintext)
            .map_err(|e| SessionError::Olm(e.to_string()))?;
        Ok(encode_olm(olm))
    }

    /// Revoke locally until explicitly re-enabled. A new announcement cannot
    /// silently restore a revoked peer.
    pub fn revoke_peer(&mut self, peer: &NodeId) {
        self.sessions.remove(peer);
        self.alternate_sessions.remove(peer);
        self.peer_keys.remove(peer);
        self.revoked_peers.insert(*peer);
        self.session_created_ms.remove(peer);
        self.session_age_ms.remove(peer);
        self.expired_peers.remove(peer);
    }

    pub fn peer_fingerprint(&self, peer: &NodeId) -> Option<[u8; 32]> {
        self.peer_keys.get(peer).map(|keys| keys.ed25519_identity)
    }

    pub fn peer_identity_changed(&self, peer: &NodeId) -> bool {
        self.changed_peers.contains(peer)
    }

    /// Expire local ratchets; a fresh peer bundle is required for recovery.
    pub fn expire_sessions(&mut self, now: u64, max_age_ms: u64) {
        let expired: Vec<_> = self
            .session_created_ms
            .iter()
            .filter(|(_, created)| now.saturating_sub(**created) >= max_age_ms)
            .map(|(peer, _)| *peer)
            .collect();
        for peer in expired {
            self.sessions.remove(&peer);
            self.alternate_sessions.remove(&peer);
            self.session_created_ms.remove(&peer);
            self.session_age_ms.remove(&peer);
            self.expired_peers.insert(peer);
        }
    }

    /// Advance local ratchet age without consulting a mutable wall clock.
    /// The absolute wire timestamps and replay checks remain unchanged.
    pub(crate) fn resource_counts(&self) -> (usize, usize, usize) {
        (
            self.sessions.len(),
            self.alternate_sessions.len(),
            self.peer_keys.len(),
        )
    }

    pub(crate) fn expire_sessions_elapsed(&mut self, delta_ms: u64, max_age_ms: u64) {
        let mut expired = Vec::new();
        for (peer, age) in &mut self.session_age_ms {
            *age = age.saturating_add(delta_ms);
            if *age >= max_age_ms {
                expired.push(*peer);
            }
        }
        for peer in expired {
            self.sessions.remove(&peer);
            self.alternate_sessions.remove(&peer);
            self.session_created_ms.remove(&peer);
            self.session_age_ms.remove(&peer);
            self.expired_peers.insert(peer);
        }
    }

    pub fn allow_peer(&mut self, peer: &NodeId) {
        self.expired_peers.remove(peer);
        self.revoked_peers.remove(peer);
        self.changed_peers.remove(peer);
        self.contact_pins.remove(peer);
        self.peer_keys.remove(peer);
        self.sessions.remove(peer);
        self.alternate_sessions.remove(peer);
        self.session_created_ms.remove(peer);
        self.session_age_ms.remove(peer);
    }

    pub fn decrypt(&mut self, peer: &NodeId, wire: &[u8]) -> Result<Vec<u8>, SessionError> {
        if self.revoked_peers.contains(peer)
            || self.changed_peers.contains(peer)
            || self.expired_peers.contains(peer)
        {
            return Err(SessionError::NoPeerKeys);
        }
        let olm = decode_olm(wire)?;
        if let Some(session) = self.sessions.get_mut(peer) {
            if let Ok(plain) = session.decrypt(&olm) {
                return Ok(plain);
            }
        }
        if let Some(session) = self.alternate_sessions.get_mut(peer) {
            if let Ok(plain) = session.decrypt(&olm) {
                return Ok(plain);
            }
        }
        match olm {
            OlmMessage::PreKey(prekey) => {
                let identity = self
                    .peer_keys
                    .get(peer)
                    .ok_or(SessionError::NoPeerKeys)?
                    .olm_identity;
                let result = self
                    .account
                    .create_inbound_session(SessionConfig::version_1(), identity, &prekey)
                    .map_err(|e| SessionError::Olm(e.to_string()))?;
                // Concurrent outbound creation can leave two valid sessions.
                // Keep both and choose the same primary at both endpoints.
                if let Some(existing) = self.sessions.remove(peer) {
                    if existing.session_id() <= result.session.session_id() {
                        self.sessions.insert(*peer, existing);
                        self.alternate_sessions.insert(*peer, result.session);
                    } else {
                        self.sessions.insert(*peer, result.session);
                        self.alternate_sessions.insert(*peer, existing);
                    }
                } else {
                    self.sessions.insert(*peer, result.session);
                }
                self.session_created_ms.entry(*peer).or_insert_with(now_ms);
                self.session_age_ms.entry(*peer).or_insert(0);
                Ok(result.plaintext)
            }
            OlmMessage::Normal(_) => Err(SessionError::NoSession),
        }
    }

    /// Engine calls this for an explicit handshake packet (type 0x04). With Olm
    /// the first data message already carries the pre-key, so this just ensures
    /// a session exists; any recovered plaintext is ignored here.
    pub fn process_inbound_handshake(
        &mut self,
        peer: &NodeId,
        wire: &[u8],
    ) -> Result<(), SessionError> {
        let _ = self.decrypt(peer, wire)?;
        Ok(())
    }

    // --- on-disk persistence -------------------------------------------------

    /// Snapshot everything needed to rebuild this manager after a restart.
    ///
    /// Without this, every service restart minted a brand-new Olm identity
    /// key, threw away all ratchet sessions and channel keys, and reset the
    /// beacon epoch -- so peers had to re-exchange KeyAnnouncements before any
    /// direct message could be decrypted again, and any message queued during
    /// that window was undecryptable.
    pub fn export_state(&self) -> Result<PersistedSessionState, String> {
        let account_pickle = serde_json::to_string(&self.account.pickle())
            .map_err(|e| format!("account pickle: {e}"))?;

        let mut session_pickles = Vec::with_capacity(self.sessions.len());
        for (peer, session) in &self.sessions {
            let encoded = serde_json::to_string(&session.pickle())
                .map_err(|e| format!("session pickle for {peer:?}: {e}"))?;
            session_pickles.push((*peer, encoded));
        }
        // Deterministic order keeps the state file byte-stable across saves
        // when nothing changed, which makes "did anything actually change?"
        // cheap to answer and avoids pointless rewrites.
        session_pickles.sort_by_key(|(peer, _)| *peer);

        let mut peer_keys: Vec<(NodeId, PersistedPeerKeys)> = self
            .peer_keys
            .iter()
            .map(|(peer, keys)| {
                (
                    *peer,
                    PersistedPeerKeys {
                        olm_identity: *keys.olm_identity.as_bytes(),
                        one_time: *keys.one_time.as_bytes(),
                        x25519_identity: keys.x25519_identity,
                        ed25519_identity: keys.ed25519_identity,
                        capabilities: keys.capabilities,
                    },
                )
            })
            .collect();
        peer_keys.sort_by_key(|(peer, _)| *peer);

        let mut channel_keys: Vec<(u32, [u8; 32])> = self
            .channel_keys
            .iter()
            .map(|(id, key)| (*id, *key))
            .collect();
        channel_keys.sort_by_key(|(id, _)| *id);

        // Sorted so the output is stable regardless of HashSet iteration order.
        let mut otk_advertised: Vec<KeyId> = self.otk_advertised.iter().copied().collect();
        otk_advertised.sort();

        let mut alternate_pickles = Vec::new();
        for (peer, session) in &self.alternate_sessions {
            alternate_pickles.push((
                *peer,
                serde_json::to_string(&session.pickle()).map_err(|e| e.to_string())?,
            ));
        }
        alternate_pickles.sort_by_key(|(peer, _)| *peer);
        let mut revoked_peers: Vec<_> = self.revoked_peers.iter().copied().collect();
        revoked_peers.sort();
        let checkpoint = now_ms();
        let mut session_age_ms: Vec<_> = self
            .session_age_ms
            .iter()
            .map(|(p, a)| (*p, *a))
            .collect();
        session_age_ms.sort_by_key(|(peer, _)| *peer);
        Ok(PersistedSessionState {
            age_checkpoint_ms: (!session_age_ms.is_empty()).then_some(checkpoint),
            session_age_ms,
            alternate_pickles,
            revoked_peers,
            expired_peers: self.expired_peers.iter().copied().collect(),
            changed_peers: self.changed_peers.iter().copied().collect(),
            contact_pins: self.contact_pins.iter().map(|(p, k)| (*p, *k)).collect(),
            session_created_ms: self
                .session_created_ms
                .iter()
                .map(|(p, t)| {
                    let created = self
                        .session_age_ms
                        .get(p)
                        .map_or(*t, |age| checkpoint.saturating_sub(*age));
                    (*p, created)
                })
                .collect(),
            account_pickle,
            session_pickles,
            peer_keys,
            channel_keys,
            epoch_key: self.epoch_key,
            epoch_number: self.epoch_number,
            otk_advertised,
        })
    }

    /// Rebuild a manager's state from a snapshot produced by `export_state`.
    ///
    /// Returns an error (leaving `self` untouched) if any pickle is malformed,
    /// so a partially-corrupt state file is rejected as a unit rather than
    /// restoring a half-valid ratchet -- a silently-wrong session is worse
    /// than a clean re-handshake, because it fails as "message didn't arrive"
    /// rather than as a diagnosable error.
    pub fn import_state(&mut self, state: PersistedSessionState) -> Result<(), String> {
        if state.peer_keys.len() > MAX_PEER_KEYS
            || state.session_pickles.len() > MAX_PEER_KEYS
            || state.alternate_pickles.len() > MAX_PEER_KEYS
            || state.contact_pins.len() > MAX_PEER_KEYS
            || state.session_age_ms.len() > MAX_PEER_KEYS
            || state.session_created_ms.len() > MAX_PEER_KEYS
        {
            return Err("peer state exceeds capacity".into());
        }
        let account_pickle: AccountPickle = serde_json::from_str(&state.account_pickle)
            .map_err(|e| format!("account pickle: {e}"))?;
        let account = Account::from_pickle(account_pickle);

        let mut sessions = HashMap::with_capacity(state.session_pickles.len());
        for (peer, encoded) in &state.session_pickles {
            let pickle: SessionPickle = serde_json::from_str(encoded)
                .map_err(|e| format!("session pickle for {peer:?}: {e}"))?;
            sessions.insert(*peer, Session::from_pickle(pickle));
        }

        let mut alternate_sessions = HashMap::new();
        for (peer, encoded) in &state.alternate_pickles {
            let pickle: SessionPickle = serde_json::from_str(encoded).map_err(|e| e.to_string())?;
            if !sessions.contains_key(peer) {
                return Err("orphan alternate session".into());
            }
            alternate_sessions.insert(*peer, Session::from_pickle(pickle));
        }
        let revoked_peers: HashSet<_> = state.revoked_peers.iter().copied().collect();
        if sessions.keys().any(|peer| revoked_peers.contains(peer)) {
            return Err("revoked session in state".into());
        }
        let mut peer_keys = HashMap::with_capacity(state.peer_keys.len());
        for (peer, keys) in &state.peer_keys {
            peer_keys.insert(
                *peer,
                PeerKeys {
                    olm_identity: Curve25519PublicKey::from_bytes(keys.olm_identity),
                    one_time: Curve25519PublicKey::from_bytes(keys.one_time),
                    x25519_identity: keys.x25519_identity,
                    ed25519_identity: keys.ed25519_identity,
                    capabilities: keys.capabilities,
                },
            );
        }

        let mut contact_pins = HashMap::new();
        for (peer, key) in state.contact_pins {
            if peer == [0; 8]
                || rezvan_common::compute_node_id(&key) != peer
                || contact_pins.insert(peer, key).is_some()
                || peer_keys
                    .get(&peer)
                    .is_some_and(|known| known.ed25519_identity != key)
            {
                return Err("invalid contact pin".into());
            }
        }
        let channel_keys = state.channel_keys.into_iter().collect();

        // Intersect the persisted ids with the keys the *restored* account
        // actually holds. Ids for keys the account no longer has are simply
        // dropped -- keeping them would be harmless but meaningless, and
        // dropping them avoids an unbounded set if a state file were carried
        // across an account rotation.
        let advertised: std::collections::HashSet<KeyId> =
            state.otk_advertised.into_iter().collect();
        let otk_advertised = account
            .one_time_keys()
            .keys()
            .filter(|id| advertised.contains(id))
            .copied()
            .collect();

        self.account = account;
        self.sessions = sessions;
        self.alternate_sessions = alternate_sessions;
        self.revoked_peers = revoked_peers;
        self.expired_peers = state.expired_peers.into_iter().collect();
        self.changed_peers = state.changed_peers.into_iter().collect();
        self.session_created_ms = state.session_created_ms.into_iter().collect();
        self.session_created_ms
            .retain(|peer, _| self.sessions.contains_key(peer));
        self.session_age_ms.clear();
        // A restart lacks an elapsed-clock continuity guarantee. Reconstruct
        // age from the authenticated checkpoint; a future timestamp fails closed.
        let now = now_ms();
        let stored_ages: HashMap<_, _> = state.session_age_ms.into_iter().collect();
        for peer in self.sessions.keys() {
            let created = *self.session_created_ms.entry(*peer).or_insert(now);
            let age = match (state.age_checkpoint_ms, stored_ages.get(peer)) {
                (Some(checkpoint), Some(age)) => now
                    .checked_sub(checkpoint)
                    .map_or(u64::MAX, |offline| age.saturating_add(offline)),
                _ => now.checked_sub(created).unwrap_or(u64::MAX),
            };
            self.session_age_ms.insert(*peer, age);
        }
        self.peer_keys = peer_keys;
        self.contact_pins = contact_pins;
        self.channel_keys = channel_keys;
        self.epoch_key = state.epoch_key;
        self.epoch_number = state.epoch_number;
        self.otk_advertised = otk_advertised;
        Ok(())
    }
}

fn now_ms() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis().min(u64::MAX as u128) as u64)
        .unwrap_or(0)
}

// --- wire framing:  [ olm_type : 1 byte ][ ciphertext ... ] -----------------

fn encode_olm(msg: OlmMessage) -> Vec<u8> {
    let (msg_type, ciphertext) = msg.to_parts();
    let mut out = Vec::with_capacity(1 + ciphertext.len());
    out.push(msg_type as u8);
    out.extend_from_slice(&ciphertext);
    out
}

fn decode_olm(wire: &[u8]) -> Result<OlmMessage, SessionError> {
    if wire.is_empty() {
        return Err(SessionError::BadMessage);
    }
    OlmMessage::from_parts(wire[0] as usize, &wire[1..]).map_err(|_| SessionError::BadMessage)
}

#[cfg(test)]
mod tests {
    use super::*;
    use rezvan_crypto::{identity::generate_identity, SodiumCryptoProvider};

    // --- channel membership tests -------------------------------------------

    #[test]
    fn removing_a_channel_key_reports_whether_one_was_held() {
        let mut mgr = SessionManager::new(
            Box::new(SodiumCryptoProvider),
            generate_identity(&[1u8; 32]),
        );
        let key = mgr.create_channel_key(7);
        assert_eq!(mgr.channel_key(7), Some(key));
        assert!(mgr.channel_key_ids().contains(&7));

        assert!(
            mgr.remove_channel_key(7),
            "a held key should be reported as removed"
        );
        assert_eq!(mgr.channel_key(7), None, "the key must actually be gone");
        assert!(!mgr.channel_key_ids().contains(&7));

        // Second removal has nothing to do, and must say so rather than
        // pretending it revoked something.
        assert!(
            !mgr.remove_channel_key(7),
            "removing an absent key is a no-op"
        );
        assert!(!mgr.remove_channel_key(1234), "unknown channel is a no-op");
    }

    #[test]
    fn removing_one_channel_leaves_the_others_alone() {
        let mut mgr = SessionManager::new(
            Box::new(SodiumCryptoProvider),
            generate_identity(&[2u8; 32]),
        );
        let keep1 = mgr.create_channel_key(1);
        let _drop_me = mgr.create_channel_key(2);
        let keep2 = mgr.create_channel_key(3);

        assert!(mgr.remove_channel_key(2));
        assert_eq!(mgr.channel_key(1), Some(keep1));
        assert_eq!(mgr.channel_key(2), None);
        assert_eq!(mgr.channel_key(3), Some(keep2));
        assert_eq!(mgr.channel_key_ids(), vec![1, 3]);
    }

    #[test]
    fn channel_key_ids_are_sorted_and_deduplicated() {
        let mut mgr = SessionManager::new(
            Box::new(SodiumCryptoProvider),
            generate_identity(&[3u8; 32]),
        );
        for id in [300u32, 7, 65535, 42, 1] {
            mgr.set_channel_key(id, [id as u8; 32]);
        }
        // Setting the same id again must not produce a duplicate entry.
        mgr.set_channel_key(42, [0xAA; 32]);

        let ids = mgr.channel_key_ids();
        assert_eq!(
            ids,
            vec![1, 7, 42, 300, 65535],
            "sorted, and 42 written twice appears once"
        );
        let mut sorted = ids.clone();
        sorted.sort_unstable();
        assert_eq!(
            ids, sorted,
            "ids must be sorted for a deterministic JNI payload"
        );
    }

    /// The bug this guards: a removed key must not reappear in the persisted
    /// state, or the next start-up would restore the membership the user just
    /// gave up and the revocation would never take effect.
    #[test]
    fn a_removed_channel_key_does_not_come_back_through_persistence() {
        let mut mgr = SessionManager::new(
            Box::new(SodiumCryptoProvider),
            generate_identity(&[4u8; 32]),
        );
        mgr.create_channel_key(1);
        mgr.create_channel_key(2);
        assert!(mgr.remove_channel_key(2));

        let state = mgr.export_state().expect("export");
        assert_eq!(
            state
                .channel_keys
                .iter()
                .map(|(id, _)| *id)
                .collect::<Vec<_>>(),
            vec![1],
            "the revoked key must not be in the exported state"
        );

        // A fresh manager, as after a process restart, must not inherit it.
        let mut restored = SessionManager::new(
            Box::new(SodiumCryptoProvider),
            generate_identity(&[4u8; 32]),
        );
        restored.import_state(state).expect("import");
        assert_eq!(
            restored.channel_key(2),
            None,
            "revocation must survive a restart"
        );
        assert_eq!(restored.channel_key_ids(), vec![1]);
    }

    /// A removed channel must also stop being *usable*: `send_channel_message`
    /// returns no actions once there is no key, which is what actually prevents
    /// the user from posting to a channel they left.
    #[test]
    fn a_removed_channel_cannot_send() {
        use crate::action::Action;
        use crate::engine::MeshEngine;

        let mut engine = MeshEngine::new(&[5u8; 32], Box::new(SodiumCryptoProvider));
        engine.create_channel_key(9);
        assert_eq!(engine.channel_key_ids(), vec![9]);
        assert!(
            matches!(
                engine.send_channel_message(9, b"before").as_slice(),
                [Action::SendBlePacket { .. }]
            ),
            "a channel we hold a key for must be sendable"
        );

        assert!(engine.remove_channel_key(9));
        assert!(
            engine.send_channel_message(9, b"after").is_empty(),
            "a channel we have left must produce no actions"
        );
        assert!(engine.channel_key(9).is_none());
        assert!(engine.channel_key_ids().is_empty());
    }

    #[test]
    fn contact_pin_survives_restart_and_requires_explicit_reset() {
        let own = generate_identity(&[9; 32]);
        let remote = generate_identity(&[8; 32]);
        let peer = rezvan_common::compute_node_id(&remote.public_ed25519);
        let mut manager = SessionManager::new(Box::new(SodiumCryptoProvider), own.clone());
        assert!(manager.pin_contact(peer, remote.public_ed25519));
        assert!(!manager.link_peer_allowed(&peer, &[1; 32]));
        let snapshot = manager.export_state().unwrap();
        let mut restored = SessionManager::new(Box::new(SodiumCryptoProvider), own);
        restored.import_state(snapshot).unwrap();
        assert_eq!(restored.contact_pin(&peer), Some(remote.public_ed25519));
        assert!(restored.link_peer_allowed(&peer, &remote.public_ed25519));
        assert!(!restored.link_peer_allowed(&peer, &[1; 32]));
        restored.allow_peer(&peer);
        assert!(restored.contact_pin(&peer).is_none());
    }

    #[test]
    fn test_key_bundle_rotates_one_time_key() {
        let identity = generate_identity(&[9u8; 32]);
        let mut mgr = SessionManager::new(Box::new(SodiumCryptoProvider), identity);

        let bundle1 = mgr.key_bundle();
        let bundle2 = mgr.key_bundle();

        assert_eq!(
            bundle1.len(),
            169,
            "bundle includes epoch fields and Gate 1 capability extension"
        );
        assert_eq!(bundle2.len(), 169);
        assert_eq!(bundle1[164], CAPABILITY_FORMAT_VERSION);
        assert_eq!(
            u32::from_be_bytes(bundle1[165..169].try_into().unwrap()),
            CAP_MESSAGE_ID_AND_ACK | CAP_SIGNED_DIRECT | CAP_DIRECT_MEDIA | CAP_MULTIPART_MEDIA
        );
        // Olm identity key (bytes 0..32) and mesh identity keys (64..128)
        // must stay the same across calls -- only the OTK (32..64) rotates.
        assert_eq!(
            &bundle1[0..32],
            &bundle2[0..32],
            "olm identity key must be stable"
        );
        assert_eq!(
            &bundle1[64..128],
            &bundle2[64..128],
            "mesh identity keys must be stable"
        );
        assert_ne!(
            &bundle1[32..64],
            &bundle2[32..64],
            "one-time key must rotate between calls, not repeat forever (finding #9)"
        );
        // Epoch number/key (bytes 128..164) must ALSO stay stable across
        // calls within the same session -- key_bundle() should not
        // re-bootstrap a new epoch key every time it's called.
        assert_eq!(
            &bundle1[128..164],
            &bundle2[128..164],
            "epoch key/number must be stable across key_bundle() calls"
        );
    }

    #[test]
    fn test_key_bundle_rotates_through_full_batch_without_repeat() {
        let identity = generate_identity(&[3u8; 32]);
        let mut mgr = SessionManager::new(Box::new(SodiumCryptoProvider), identity);

        // Batch size is 20; collect OTKs across a full batch and confirm no
        // immediate repeats within that batch.
        let mut seen = std::collections::HashSet::new();
        for _ in 0..20 {
            let bundle = mgr.key_bundle();
            let otk: [u8; 32] = bundle[32..64].try_into().unwrap();
            assert!(
                seen.insert(otk),
                "one-time key repeated within a single batch"
            );
        }
    }

    // ---- Epoch key (network-wide beacon authentication) tests ----

    #[test]
    fn test_no_epoch_key_before_bootstrap() {
        let identity = generate_identity(&[1u8; 32]);
        let mgr = SessionManager::new(Box::new(SodiumCryptoProvider), identity);
        assert!(
            mgr.epoch_key().is_none(),
            "fresh SessionManager has no epoch key until key_bundle() or converge_epoch_key() runs"
        );
    }

    #[test]
    fn test_key_bundle_bootstraps_epoch_key_at_zero() {
        let identity = generate_identity(&[2u8; 32]);
        let mut mgr = SessionManager::new(Box::new(SodiumCryptoProvider), identity);
        mgr.key_bundle();
        let (_, epoch) = mgr
            .epoch_key()
            .expect("key_bundle() must bootstrap an epoch key");
        assert_eq!(
            epoch, 0,
            "a freshly bootstrapped epoch key starts at epoch 0"
        );
    }

    #[test]
    fn test_converge_adopts_peer_key_when_we_have_none() {
        let identity_a = generate_identity(&[3u8; 32]);
        let identity_b = generate_identity(&[4u8; 32]);
        let mut alice = SessionManager::new(Box::new(SodiumCryptoProvider), identity_a);
        let mut bob = SessionManager::new(Box::new(SodiumCryptoProvider), identity_b);

        let alice_bundle = alice.key_bundle(); // bootstraps Alice's epoch key
        bob.register_peer_keys(&[1u8; 8], &alice_bundle);

        assert_eq!(
            alice.epoch_key(),
            bob.epoch_key(),
            "Bob (no prior key) must adopt Alice's outright"
        );
    }

    #[test]
    fn test_converge_ratchets_forward_when_peer_is_ahead() {
        let identity_a = generate_identity(&[5u8; 32]);
        let identity_b = generate_identity(&[6u8; 32]);
        let mut alice = SessionManager::new(Box::new(SodiumCryptoProvider), identity_a);
        let mut bob = SessionManager::new(Box::new(SodiumCryptoProvider), identity_b);

        alice.key_bundle(); // Alice bootstraps at epoch 0
        bob.register_peer_keys(&[1u8; 8], &alice.key_bundle()); // Bob adopts epoch 0

        // Advance Alice forward several epochs; Bob is now behind.
        alice.advance_epoch();
        alice.advance_epoch();
        alice.advance_epoch();
        let (_, alice_epoch) = alice.epoch_key().unwrap();
        assert_eq!(alice_epoch, 3);

        // Bob learns Alice is at epoch 3 via a fresh bundle -- must catch up
        // by ratcheting forward, landing on the EXACT same key, not just
        // adopting a number.
        bob.register_peer_keys(&[1u8; 8], &alice.key_bundle());
        assert_eq!(
            alice.epoch_key(),
            bob.epoch_key(),
            "Bob must ratchet forward to match Alice's epoch 3 key exactly"
        );
    }

    #[test]
    fn test_converge_keeps_our_key_when_we_are_ahead() {
        let identity_a = generate_identity(&[7u8; 32]);
        let identity_b = generate_identity(&[8u8; 32]);
        let mut alice = SessionManager::new(Box::new(SodiumCryptoProvider), identity_a);
        let mut bob = SessionManager::new(Box::new(SodiumCryptoProvider), identity_b);

        bob.key_bundle(); // Bob bootstraps at epoch 0
        bob.advance_epoch();
        bob.advance_epoch();
        let bob_key_before = bob.epoch_key();

        // Alice is behind (still at epoch 0 from her own bootstrap) --
        // Bob receiving Alice's bundle must NOT regress backward.
        let alice_bundle = alice.key_bundle();
        bob.register_peer_keys(&[2u8; 8], &alice_bundle);

        assert_eq!(
            bob.epoch_key(),
            bob_key_before,
            "Bob must not regress to a peer's older epoch"
        );
    }
}

#[cfg(test)]
mod phase03_admission_tests {
    use super::*;
    use rezvan_crypto::{identity::generate_identity, SodiumCryptoProvider};

    #[test]
    fn peer_capacity_rejects_new_keys_but_allows_refresh() {
        let mut manager =
            SessionManager::new(Box::new(SodiumCryptoProvider), generate_identity(&[71; 32]));
        let mut other =
            SessionManager::new(Box::new(SodiumCryptoProvider), generate_identity(&[72; 32]));
        let bundle = other.key_bundle();
        for n in 0..MAX_PEER_KEYS {
            let peer = (n as u64).to_be_bytes();
            assert!(manager.register_peer_keys(&peer, &bundle));
        }
        assert!(!manager.register_peer_keys(&(MAX_PEER_KEYS as u64).to_be_bytes(), &bundle));
        assert!(manager.register_peer_keys(&0u64.to_be_bytes(), &bundle));
        let mut oversized = bundle.clone();
        oversized.resize(MAX_KEY_BUNDLE_BYTES + 1, 0);
        assert!(!manager.register_peer_keys(&0u64.to_be_bytes(), &oversized));
    }
}
