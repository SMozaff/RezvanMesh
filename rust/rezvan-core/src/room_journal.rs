//! Durable handoff of authenticated reliable-message events to Room.
//! Entries are not removed until Android confirms the database transaction.
use crate::action::Action;
use crate::relay_queue::{CustodyAttempt, CustodyReceipt};
use rezvan_common::{DecryptedMessage, MessageId, NodeId};

pub const MAX_EVENTS: usize = 128;
/// Ordinary traffic cannot consume the last eight slots reserved for alerts.
pub const MAX_NORMAL_EVENTS: usize = MAX_EVENTS - 8;
pub const MAX_BODY: usize = 16 * 1024;

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct RoomEvent {
    pub ack: bool,
    pub peer: NodeId,
    pub id: MessageId,
    pub message: Vec<u8>,
    pub custody: Option<CustodyAttempt>,
    #[serde(default)]
    pub custody_receipt: Option<CustodyReceipt>,
}

impl RoomEvent {
    pub fn valid(&self) -> bool {
        if self.peer == [0; 8] || self.id == [0; 16] {
            return false;
        }
        if self.ack {
            return self.message.is_empty();
        }
        DecryptedMessage::deserialize(&self.message).is_some_and(|msg| {
            msg.sender_id == self.peer
                && msg.protocol_message_id == Some(self.id)
                && msg.timestamp > 0
                && if msg.message_type == 3 {
                    crate::emergency::journal_id(msg.sender_id, msg.conversation_id) == self.id
                        && !msg.content.is_empty()
                        && msg.content.len() <= MAX_BODY
                        && std::str::from_utf8(&msg.content).is_ok()
                } else if msg.message_type == 4 {
                    // Voice broadcast summary: the id, severity, codec,
                    // total length and duration must parse.
                    crate::voice_broadcast::parse_meta_content(&msg.content).is_some_and(|meta| {
                        meta.id == self.id
                            && meta.total_len > 0
                            && (meta.total_len as usize) <= crate::voice_broadcast::MAX_AUDIO_BYTES
                    })
                } else {
                    rezvan_common::valid_direct_body(msg.message_type, &msg.content)
                }
        })
    }

    pub fn same_key(&self, ack: bool, peer: NodeId, id: MessageId) -> bool {
        self.ack == ack && self.peer == peer && self.id == id
    }

    pub fn action(&self) -> Option<Action> {
        if self.ack {
            Some(Action::MessageAcknowledged {
                message_id: self.id,
                ack_sender: self.peer,
            })
        } else {
            Some(Action::NotifyUi {
                decrypted_message: DecryptedMessage::deserialize(&self.message)?,
            })
        }
    }
}

pub fn admit(events: &mut Vec<RoomEvent>, event: RoomEvent) -> bool {
    if events.len() >= MAX_EVENTS
        || !event.valid()
        || events
            .iter()
            .any(|old| old.same_key(event.ack, event.peer, event.id))
    {
        return false;
    }
    events.push(event);
    true
}

/// Apply priority admission only to new events, never to restoration of an
/// existing checkpoint (which may predate the reserved capacity policy).
pub fn admit_live(events: &mut Vec<RoomEvent>, event: RoomEvent) -> bool {
    let emergency = !event.ack
        && DecryptedMessage::deserialize(&event.message).is_some_and(|msg| msg.message_type == 3);
    if !emergency && events.len() >= MAX_NORMAL_EVENTS {
        return false;
    }
    admit(events, event)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn emergency_slots_are_reserved_without_discarding_old_checkpoints() {
        let mut events = Vec::new();
        for n in 1..=MAX_NORMAL_EVENTS {
            assert!(admit_live(
                &mut events,
                RoomEvent {
                    ack: true,
                    peer: [1; 8],
                    id: [n as u8; 16],
                    message: Vec::new(),
                    custody: None,
                    custody_receipt: None,
                }
            ));
        }
        let ordinary = RoomEvent {
            ack: true,
            peer: [2; 8],
            id: [1; 16],
            message: Vec::new(),
            custody: None,
            custody_receipt: None,
        };
        assert!(!admit_live(&mut events, ordinary.clone()));
        let mut restored = events.clone();
        assert!(admit(&mut restored, ordinary));
        for n in 1..=MAX_EVENTS - MAX_NORMAL_EVENTS {
            let sender_id = [3; 8];
            let conversation_id = [n as u8; 16];
            let id = crate::emergency::journal_id(sender_id, conversation_id);
            let msg = DecryptedMessage {
                conversation_id,
                sender_id,
                timestamp: 1000,
                message_type: 3,
                protocol_message_id: Some(id),
                content: b"alert".to_vec(),
            };
            assert!(admit_live(
                &mut events,
                RoomEvent {
                    ack: false,
                    peer: sender_id,
                    id,
                    message: msg.serialize(),
                    custody: None,
                    custody_receipt: None,
                }
            ));
        }
        assert_eq!(events.len(), MAX_EVENTS);
    }
}
