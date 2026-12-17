//! Tests the actual old/new encrypted state and wire compatibility.
//! Only synthetic identities are used; files are temporary CI fixtures.

use crate::action::Action;
use crate::engine::MeshEngine;
use crate::persistence;
use rezvan_common::{MessageId, NodeId};
use rezvan_crypto::SodiumCryptoProvider;
use std::fs;
use std::path::Path;

const ALICE: [u8; 32] = [0x41; 32];
const BOB: [u8; 32] = [0x42; 32];
const FIRST: MessageId = [1; 16];
const OLD_TO_NEW: MessageId = [2; 16];
const NEW_TO_OLD: MessageId = [3; 16];
const NOW: u64 = 1_700_000_000_000;

fn engine(seed: &[u8; 32]) -> MeshEngine {
    MeshEngine::new(seed, Box::new(SodiumCryptoProvider))
}

fn packet(actions: &[Action], destination: NodeId) -> Vec<u8> {
    match actions {
        [Action::SendBlePacket { target, data }] if *target == destination => data.clone(),
        _ => panic!("expected exactly one directed BLE packet"),
    }
}

fn send(sender: &mut MeshEngine, recipient: NodeId, id: MessageId) -> Vec<u8> {
    packet(
        &sender.send_message_v1(&recipient, id, NOW, 0, b"migration"),
        recipient,
    )
}

fn receive(receiver: &mut MeshEngine, sender: NodeId, id: MessageId, bytes: &[u8]) {
    let (message, actions) = receiver.process_incoming(bytes, -55, NOW);
    assert!(actions.is_empty());
    let message = message.expect("authenticated message decrypts");
    assert_eq!(message.sender_id, sender);
    assert_eq!(message.protocol_message_id, Some(id));
    assert_eq!(message.content, b"migration");
}

fn ack(receiver: &mut MeshEngine, sender: NodeId, id: MessageId) -> Vec<u8> {
    packet(&receiver.build_received_ack(&sender, id, NOW), sender)
}

fn receive_ack(sender: &mut MeshEngine, recipient: NodeId, id: MessageId, bytes: &[u8]) {
    let (message, actions) = sender.process_incoming(bytes, -55, NOW);
    assert!(message.is_none());
    assert!(matches!(
        actions.as_slice(),
        [Action::MessageAcknowledged { message_id, ack_sender }]
            if *message_id == id && *ack_sender == recipient
    ));
}

fn save(engine: &MeshEngine, path: &Path, seed: &[u8; 32]) {
    let state = engine.export_state().expect("export state");
    assert_eq!(state.session.session_pickles.len(), 1);
    persistence::save(path, seed, &state).expect("seal state");
}

fn restore(path: &Path, seed: &[u8; 32]) -> MeshEngine {
    let state = persistence::load(path, seed)
        .expect("load state")
        .expect("valid persisted state");
    assert_eq!(state.session.session_pickles.len(), 1);
    let mut result = engine(seed);
    result
        .import_state(state)
        .expect("import existing account/session");
    result
}

#[test]
#[ignore = "requires CI to alternate old and candidate lockfiles"]
fn cross_version_state() {
    let fixture = std::env::var("REZVAN_MIGRATION_DIR").expect("fixture directory");
    let dir = Path::new(&fixture);
    let stage = std::env::var("REZVAN_MIGRATION_STAGE").expect("migration stage");
    let alice_path = dir.join("alice-old.bin");
    let bob_path = dir.join("bob-old.bin");
    let new_alice_path = dir.join("alice-new.bin");

    match stage.as_str() {
        "old_generate" => {
            let mut alice = engine(&ALICE);
            let mut bob = engine(&BOB);
            let aid = alice.node_id();
            let bid = bob.node_id();
            let alice_bundle = alice.key_bundle();
            let bob_bundle = bob.key_bundle();
            assert!(bob.register_peer_keys(&aid, &alice_bundle));
            assert!(alice.register_peer_keys(&bid, &bob_bundle));
            fs::write(dir.join("alice-olm-id"), &alice_bundle[..32]).unwrap();
            let channel_key = alice.create_channel_key(7);
            fs::write(dir.join("channel-key"), channel_key).unwrap();

            let first = send(&mut alice, bid, FIRST);
            receive(&mut bob, aid, FIRST, &first);
            let receipt = ack(&mut bob, aid, FIRST);
            receive_ack(&mut alice, bid, FIRST, &receipt);
            save(&alice, &alice_path, &ALICE);

            // The old peer advances its ratchet and emits a packet for the
            // candidate to decrypt after restoring real old encrypted state.
            let old_packet = send(&mut bob, aid, OLD_TO_NEW);
            fs::write(dir.join("old-to-new.packet"), old_packet).unwrap();
            save(&bob, &bob_path, &BOB);
        }
        "new_accept" => {
            let mut alice = restore(&alice_path, &ALICE);
            let aid = alice.node_id();
            let bid = engine(&BOB).node_id();
            assert_ne!(aid, bid);
            let expected_id = fs::read(dir.join("alice-olm-id")).unwrap();
            assert_eq!(&alice.key_bundle()[..32], expected_id.as_slice());
            let expected_channel = fs::read(dir.join("channel-key")).unwrap();
            assert_eq!(
                alice.channel_key(7).unwrap().as_slice(),
                expected_channel.as_slice()
            );

            let old_packet = fs::read(dir.join("old-to-new.packet")).unwrap();
            receive(&mut alice, bid, OLD_TO_NEW, &old_packet);
            let receipt = ack(&mut alice, bid, OLD_TO_NEW);
            fs::write(dir.join("new-to-old.ack"), receipt).unwrap();
            let new_packet = send(&mut alice, bid, NEW_TO_OLD);
            fs::write(dir.join("new-to-old.packet"), new_packet).unwrap();
            save(&alice, &new_alice_path, &ALICE);
        }
        "old_verify" => {
            let mut bob = restore(&bob_path, &BOB);
            let aid = engine(&ALICE).node_id();
            let receipt = fs::read(dir.join("new-to-old.ack")).unwrap();
            receive_ack(&mut bob, aid, OLD_TO_NEW, &receipt);
            let new_packet = fs::read(dir.join("new-to-old.packet")).unwrap();
            receive(&mut bob, aid, NEW_TO_OLD, &new_packet);
            let receipt = ack(&mut bob, aid, NEW_TO_OLD);
            fs::write(dir.join("old-to-new.ack"), receipt).unwrap();
        }
        "new_finish" => {
            let mut alice = restore(&new_alice_path, &ALICE);
            let bid = engine(&BOB).node_id();
            let receipt = fs::read(dir.join("old-to-new.ack")).unwrap();
            receive_ack(&mut alice, bid, NEW_TO_OLD, &receipt);
        }
        other => panic!("unknown migration stage: {other}"),
    }
    println!("P00-T08 {stage} PASS");
}
