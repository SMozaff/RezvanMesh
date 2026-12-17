//! P00-T02: real MeshEngine actions on a fixed adjacency graph.
//! Deterministic scheduling/seeds, not deterministic Olm ciphertext.

use super::*;
use rezvan_crypto::SodiumCryptoProvider;
use std::collections::VecDeque;

const TICKS: u64 = 60;
const MESSAGE_ID: MessageId = [0xA5; 16];
const BODY: &[u8] = b"phase00 topology";

struct Line {
    engines: [MeshEngine; 3],
    messages: Vec<(usize, DecryptedMessage)>,
    receipts: Vec<(usize, MessageId, NodeId)>,
}

impl Line {
    fn new() -> Self {
        Self {
            engines: [1, 2, 3]
                .map(|seed| MeshEngine::new(&[seed; 32], Box::new(SodiumCryptoProvider))),
            messages: Vec::new(),
            receipts: Vec::new(),
        }
    }

    // Only A<->B and B<->C. A directed packet to a non-neighbor is never
    // delivered, even when the engine requests it.
    fn adjacent(from: usize, to: usize) -> bool {
        from.abs_diff(to) == 1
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
                if !Self::adjacent(source, to) {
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

    fn discover(&mut self) {
        for tick in 1..=TICKS {
            for source in 0..self.engines.len() {
                let actions = self.engines[source].tick();
                self.deliver(source, actions, tick * 1_000_000);
            }
        }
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

    // Discovery now propagates authenticated key announcements across B.
    // Route installation is a separate Phase 02 requirement.
    assert!(line.engines[0].sessions.peer_ed25519_identity(&c).is_some());
    assert!(line.engines[2].sessions.peer_ed25519_identity(&a).is_some());
    assert!(line.engines[0].routing.get_best_route(&c).is_none());
    assert!(line.engines[2].routing.get_best_route(&a).is_none());
    let remote = line.engines[0].send_message_v1(&c, [0xB6; 16], 60_003, 0, BODY);
    line.deliver(0, remote, 60_003_000);
    assert_eq!(line.messages.len(), 1, "no multihop route installed yet");
    assert_eq!(line.receipts.len(), 1);
}

#[test]
fn phase02_discovery_rejects_tampering_and_suppresses_repeats() {
    let mut line = Line::new();
    let origin = line.engines[0].node_id();
    let bundle = line.engines[0].sessions.key_bundle();
    let packet = line.engines[0].build_signed_packet(0x05, 8, &[0; 8], &bundle);
    let mut tampered = packet.clone();
    let last = tampered.len() - 1;
    tampered[last] ^= 1;
    let (_, rejected) = line.engines[1].process_incoming(&tampered, -60, 1);
    assert!(!rejected.iter().any(|a| matches!(a, Action::SendBlePacket { .. })));
    assert!(line.engines[1].sessions.peer_ed25519_identity(&origin).is_none());
    let (_, forwarded) = line.engines[1].process_incoming(&packet, -60, 2);
    assert!(forwarded.iter().any(|a| matches!(a, Action::SendBlePacket { .. })));
    assert!(line.engines[1].sessions.peer_ed25519_identity(&origin).is_some());
    let (_, repeated) = line.engines[1].process_incoming(&packet, -60, 3);
    assert!(!repeated.iter().any(|a| matches!(a, Action::SendBlePacket { .. })));
}
