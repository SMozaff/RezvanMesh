//! Public, signed, short-lived emergency alerts. No confidential data implied.
use rezvan_common::NodeId;

pub const MAX_BODY: usize = 512;
pub const TTL: u8 = 8;
pub const RECEIPT: u8 = 0x0D;
pub const MAX_CONFIRMATIONS: usize = 64;
const WINDOW: u64 = 120;
const MAX_TRACKED: usize = 256;
const MAX_PER_ORIGIN: usize = 2;
const MAX_GLOBAL: usize = 32;

#[derive(Clone, Debug, serde::Serialize, serde::Deserialize)]
pub struct Seen {
    pub sender: NodeId,
    pub id: [u8; 16],
    pub expires: u64,
    pub accepted: u64,
    #[serde(default)]
    pub confirmations: Vec<NodeId>,
    #[serde(default)]
    pub relayed_confirmations: Vec<NodeId>,
    #[serde(default)]
    pub observed_relay: bool,
    #[serde(default)]
    pub relay_proof: Vec<u8>,
    #[serde(default)]
    pub origin_packet: Vec<u8>,
    #[serde(default)]
    pub verified_relays: Vec<NodeId>,
    #[serde(default)]
    pub receipt_due: bool,
    #[serde(default)]
    pub receipt_attempts: u8,
    #[serde(default)]
    pub receipt_forward_attempts: u16,
}

pub struct Alert<'a> {
    pub id: [u8; 16],
    pub created: u64,
    pub expires: u64,
    pub body: &'a [u8],
}

pub fn encode(id: [u8; 16], now: u64, body: &[u8]) -> Option<Vec<u8>> {
    if id == [0; 16] || body.is_empty() || body.len() > MAX_BODY {
        return None;
    }
    std::str::from_utf8(body).ok()?;
    let mut out = b"RZE1".to_vec();
    out.extend_from_slice(&id);
    out.extend_from_slice(&now.to_be_bytes());
    out.extend_from_slice(&now.saturating_add(WINDOW).to_be_bytes());
    out.extend_from_slice(body);
    Some(out)
}

pub fn parse(wire: &[u8], now: u64) -> Option<Alert<'_>> {
    if !(37..=36 + MAX_BODY).contains(&wire.len()) || &wire[..4] != b"RZE1" {
        return None;
    }
    let id: [u8; 16] = wire[4..20].try_into().ok()?;
    let created = u64::from_be_bytes(wire[20..28].try_into().ok()?);
    let expires = u64::from_be_bytes(wire[28..36].try_into().ok()?);
    if id == [0; 16]
        || created > now.saturating_add(30)
        || expires <= now
        || expires.checked_sub(created)? != WINDOW
    {
        return None;
    }
    let body = &wire[36..];
    std::str::from_utf8(body).ok()?;
    Some(Alert {
        id,
        created,
        expires,
        body,
    })
}

pub fn admit(seen: &mut Vec<Seen>, sender: NodeId, alert: &Alert<'_>, now: u64) -> bool {
    seen.retain(|entry| entry.expires > now);
    if seen.len() >= MAX_TRACKED
        || seen
            .iter()
            .any(|entry| entry.sender == sender && entry.id == alert.id)
        || seen
            .iter()
            .filter(|entry| now.saturating_sub(entry.accepted) < 60)
            .count()
            >= MAX_GLOBAL
        || seen
            .iter()
            .filter(|entry| entry.sender == sender && now.saturating_sub(entry.accepted) < 60)
            .count()
            >= MAX_PER_ORIGIN
    {
        return false;
    }
    seen.push(Seen {
        sender,
        id: alert.id,
        expires: alert.expires,
        accepted: now,
        confirmations: Vec::new(),
        relayed_confirmations: Vec::new(),
        observed_relay: false,
        relay_proof: Vec::new(),
        origin_packet: Vec::new(),
        verified_relays: Vec::new(),
        receipt_due: false,
        receipt_attempts: 0,
        receipt_forward_attempts: 0,
    });
    true
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn rejects_expired_duplicate_and_over_quota() {
        let wire = encode([1; 16], 100, b"alert").unwrap();
        let mut seen = Vec::new();
        let alert = parse(&wire, 101).unwrap();
        assert!(admit(&mut seen, [1; 8], &alert, 101));
        assert!(!admit(&mut seen, [1; 8], &alert, 102));
        assert!(parse(&wire, 220).is_none());
        let next = encode([2; 16], 103, b"alert").unwrap();
        assert!(admit(&mut seen, [1; 8], &parse(&next, 103).unwrap(), 103));
        let third = encode([3; 16], 104, b"alert").unwrap();
        assert!(!admit(&mut seen, [1; 8], &parse(&third, 104).unwrap(), 104));
    }
}

/// Separate emergency Room journal IDs from the wire alert ID.
pub fn journal_id(sender: NodeId, id: [u8; 16]) -> [u8; 16] {
    rezvan_crypto::sha256_parts(&[b"rezvanmesh/emergency-room/v1", &sender, &id])[..16]
        .try_into()
        .unwrap()
}
