//! Bounded storage for authenticated, opaque unicast frames. A radio
//! admission is not a custody receipt; retries deliberately retain ciphertext.
use rezvan_common::{MeshPacketHeader, NodeId, PACKET_TYPE_MESSAGE_ACK, PACKET_TYPE_SIGNED_DIRECT};

const MAX_ENTRIES: usize = 128;
const MAX_DATA_ENTRIES: usize = 96;
const MAX_PER_ORIGIN: usize = 8;
const MAX_BYTES: usize = 2 * 1024 * 1024;
const MAX_DATA_BYTES: usize = 1536 * 1024;
const MAX_PACKET_BYTES: usize = 24 * 1024;
const MAX_ACK_BYTES: usize = 2048;
const MAX_AGE_SECS: u64 = 24 * 60 * 60;
const MAX_ATTEMPTS: u8 = 16;

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct RelayEntry {
    pub packet: Vec<u8>,
    pub budget: u8,
    pub previous_hop: NodeId,
    pub inserted_at: u64,
    pub due_at: u64,
    pub attempts: u8,
    #[serde(default)]
    pub expected_custody: Option<CustodyAttempt>,
}

#[derive(Debug, Clone, serde::Serialize, serde::Deserialize)]
pub struct CustodyAttempt {
    pub next_hop: NodeId,
    pub wrapper_hash: [u8; 32],
}

pub fn wrapper_hash(wrapper: &[u8]) -> [u8; 32] {
    rezvan_crypto::sha256_parts(&[b"rezvanmesh/custody/v1", wrapper])
}

impl RelayEntry {
    pub fn header(&self) -> Option<MeshPacketHeader> {
        MeshPacketHeader::deserialize(&self.packet)
    }

    pub fn eligible(&self, now: u64) -> bool {
        self.inserted_at <= now
            && now - self.inserted_at < MAX_AGE_SECS
            && self.attempts < MAX_ATTEMPTS
            && self.budget > 1
    }

    pub fn mark_attempt(&mut self, now: u64) {
        let delay = (30u64 << self.attempts.min(4)).min(300);
        self.attempts += 1;
        self.due_at = now.saturating_add(delay);
    }
}

pub fn now_secs() -> u64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .unwrap_or_default()
        .as_secs()
}

pub fn is_durable_type(packet_type: u8) -> bool {
    matches!(
        packet_type,
        PACKET_TYPE_SIGNED_DIRECT | PACKET_TYPE_MESSAGE_ACK
    )
}

/// Every caller must verify the original signature and identity binding first.
/// Restoration uses the same bounds, including per-origin and reserved ACK
/// space; no previously admitted entry is evicted to accept another.
pub fn admit(queue: &mut Vec<RelayEntry>, entry: RelayEntry, now: u64) -> bool {
    let Some(header) = entry.header() else {
        return false;
    };
    let ack = header.packet_type == PACKET_TYPE_MESSAGE_ACK;
    if !entry.eligible(now)
        || !is_durable_type(header.packet_type)
        || entry.budget > header.ttl
        || header.destination == [0; 8]
        || header.destination == header.originator
        || entry.packet.len() > if ack { MAX_ACK_BYTES } else { MAX_PACKET_BYTES }
        || queue.len() >= MAX_ENTRIES
        || queue.iter().map(|e| e.packet.len()).sum::<usize>() + entry.packet.len() > MAX_BYTES
    {
        return false;
    }

    let mut origin_count = 0;
    let mut data_count = 0;
    let mut data_bytes = 0;
    for existing in queue.iter() {
        let Some(other) = existing.header() else {
            continue;
        };
        if other.originator == header.originator {
            if other.sequence == header.sequence {
                return false;
            }
            // Separate per-origin quotas for data and ACKs.
            if (other.packet_type == PACKET_TYPE_MESSAGE_ACK) == ack {
                origin_count += 1;
            }
        }
        if other.packet_type != PACKET_TYPE_MESSAGE_ACK {
            data_count += 1;
            data_bytes += existing.packet.len();
        }
    }
    if origin_count >= MAX_PER_ORIGIN
        || (!ack
            && (data_count >= MAX_DATA_ENTRIES || data_bytes + entry.packet.len() > MAX_DATA_BYTES))
    {
        return false;
    }
    queue.push(entry);
    true
}
