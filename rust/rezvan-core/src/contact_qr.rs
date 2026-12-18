//! Self-signed contact card. A valid signature is not proof of human identity;
//! the user must confirm the card was obtained through a trusted channel.
use rezvan_common::{compute_node_id, NodeId};
use rezvan_crypto::{CryptoProvider, IdentityKeypair, SodiumCryptoProvider};

const MAGIC: &[u8; 4] = b"RZQ1";
pub const SIZE: usize = 108;
const SIGNED_SIZE: usize = 44;

pub fn encode(identity: &IdentityKeypair) -> Vec<u8> {
    let mut out = Vec::with_capacity(SIZE);
    out.extend_from_slice(MAGIC);
    out.extend_from_slice(&compute_node_id(&identity.public_ed25519));
    out.extend_from_slice(&identity.public_ed25519);
    let sig = SodiumCryptoProvider.sign(identity, &out);
    out.extend_from_slice(&sig);
    out
}

pub fn verify(wire: &[u8]) -> Option<(NodeId, [u8; 32])> {
    if wire.len() != SIZE || &wire[..4] != MAGIC {
        return None;
    }
    let node: NodeId = wire[4..12].try_into().ok()?;
    let key: [u8; 32] = wire[12..SIGNED_SIZE].try_into().ok()?;
    let sig: [u8; 64] = wire[SIGNED_SIZE..].try_into().ok()?;
    if node == [0; 8]
        || compute_node_id(&key) != node
        || !SodiumCryptoProvider.verify(&key, &wire[..SIGNED_SIZE], &sig)
    {
        return None;
    }
    Some((node, key))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rejects_tampered_card_and_wrong_identity() {
        let identity = SodiumCryptoProvider.generate_identity(&[9; 32]);
        let card = encode(&identity);
        assert_eq!(
            verify(&card),
            Some((
                compute_node_id(&identity.public_ed25519),
                identity.public_ed25519
            ))
        );
        let mut tampered = card.clone();
        tampered[12] ^= 1;
        assert!(verify(&tampered).is_none());
        let mut tampered = card.clone();
        tampered[SIZE - 1] ^= 1;
        assert!(verify(&tampered).is_none());
        assert!(verify(&card[..SIZE - 1]).is_none());
    }
}
