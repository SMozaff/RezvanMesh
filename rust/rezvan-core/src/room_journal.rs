//! Durable handoff of authenticated reliable-message events to Room.
//! Entries are not removed until Android confirms the database transaction.
use crate::action::Action;
use crate::relay_queue::{CustodyAttempt, CustodyReceipt};
use rezvan_common::{DecryptedMessage, MessageId, NodeId};

pub const MAX_EVENTS: usize = 128;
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
                && (msg.message_type == 0
                    || msg.message_type == 3
                        && crate::emergency::journal_id(msg.sender_id, msg.conversation_id)
                            == self.id)
                && msg.timestamp > 0
                && !msg.content.is_empty()
                && msg.content.len() <= MAX_BODY
                && std::str::from_utf8(&msg.content).is_ok()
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
