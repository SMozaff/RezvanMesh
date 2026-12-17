//! P00-T05: characterize the real encrypted receive path before RZ-011 remediation.
use crate::action::Action;
use crate::engine::MeshEngine;
use rezvan_common::{MessageId, NodeId};
use rezvan_crypto::SodiumCryptoProvider;

const CREATED_MS: u64 = 1_700_000_000_123;
const RECEIVED_MS: u64 = 1_700_000_000_456;
const RECEIVED_US: u64 = RECEIVED_MS * 1_000;
const ID: MessageId = [0x33; 16];

fn pair() -> (MeshEngine, MeshEngine) {
    let mut alice = MeshEngine::new(&[0x41; 32], Box::new(SodiumCryptoProvider));
    let mut bob = MeshEngine::new(&[0x42; 32], Box::new(SodiumCryptoProvider));
    let alice_bundle = alice.key_bundle();
    let bob_bundle = bob.key_bundle();
    let aid = alice.node_id();
    let bid = bob.node_id();
    assert!(alice.register_peer_keys(&bid, &bob_bundle));
    assert!(bob.register_peer_keys(&aid, &alice_bundle));
    (alice, bob)
}

fn wire(actions: Vec<Action>, destination: NodeId) -> Vec<u8> {
    match actions.as_slice() {
        [Action::SendBlePacket { target, data }] if *target == destination => data.clone(),
        _ => panic!("expected exactly one directed BLE packet"),
    }
}

#[test]
fn phase00_timestamp_v1_and_legacy_characterization() {
    let (mut alice, mut bob) = pair();
    let bid = bob.node_id();
    let aid = alice.node_id();
    let bytes = wire(
        alice.send_message_v1(&bid, ID, CREATED_MS, 0, b"v1 timestamp"),
        bid,
    );
    let (message, actions) = bob.process_incoming(&bytes, -55, RECEIVED_US);
    assert!(actions.is_empty());
    let message = message.expect("V1 authenticated direct message");
    assert_eq!(message.sender_id, aid);
    assert_eq!(message.protocol_message_id, Some(ID));
    assert_eq!(message.timestamp, CREATED_MS);
    assert_eq!(message.content, b"v1 timestamp");

    let (mut alice, mut bob) = pair();
    let bid = bob.node_id();
    let aid = alice.node_id();
    let bytes = wire(alice.send_message(&bid, b"legacy timestamp", 0), bid);
    let (message, actions) = bob.process_incoming(&bytes, -55, RECEIVED_US);
    assert!(actions.is_empty());
    let message = message.expect("legacy authenticated direct message");
    assert_eq!(message.sender_id, aid);
    assert_eq!(message.protocol_message_id, None);
    assert_eq!(message.content, b"legacy timestamp");
    // BASELINE DEFECT: Android sends microseconds, legacy fallback returns
    // them unchanged while the V1 path returns milliseconds.
    assert_eq!(message.timestamp, RECEIVED_US);
    assert_ne!(message.timestamp, RECEIVED_MS);
    println!(
        "P00-T05 BASELINE_TIMESTAMP_UNITS v1={CREATED_MS} legacy={} expected_ms={RECEIVED_MS}",
        message.timestamp
    );
}
