//! Owner-authorized membership epochs. The grant is carried only inside an
//! authenticated pairwise Olm session; public adverts never include keys.
use rezvan_common::NodeId;
use serde::{Deserialize, Serialize};

pub const MAX_CHANNELS: usize = 128;
pub const MAX_MEMBERS: usize = 32;
pub const LEASE_SECS: u64 = 24 * 60 * 60;
pub const ADVERT: u8 = 0x0C;
pub const SYNC: u8 = 0x0E;
pub const SYNC_ACK: u8 = 0x0F;

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Metadata {
    pub id: u32,
    pub owner: NodeId,
    pub name: String,
    pub description: String,
    pub private: bool,
}

impl Metadata {
    pub fn valid(&self) -> bool {
        self.id > 0
            && self.id <= i32::MAX as u32
            && self.owner != [0; 8]
            && !self.name.trim().is_empty()
            && self.name.len() <= 80
            && self.description.len() <= 256
    }
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Channel {
    pub meta: Metadata,
    pub epoch: u64,
    pub members: Vec<NodeId>,
    pub key: Option<[u8; 32]>,
    pub expires: u64,
    pub left: bool,
    #[serde(default)]
    pub retired: bool,
    #[serde(default)]
    pub acknowledged: Vec<NodeId>,
    #[serde(default)]
    pub previous_owner: Option<NodeId>,
}

impl Channel {
    pub fn valid(&self) -> bool {
        self.meta.valid()
            && self.members.len() <= MAX_MEMBERS
            && self.members.iter().all(|member| *member != [0; 8])
            && self
                .members
                .iter()
                .enumerate()
                .all(|(i, member)| !self.members[..i].contains(member))
            && self.acknowledged.len() <= MAX_MEMBERS
            && (!self.retired || self.key.is_none() && self.left)
            && (self.key.is_none() || self.epoch > 0 && self.members.contains(&self.meta.owner))
    }

    pub fn active_for(&self, node: &NodeId, now: u64) -> bool {
        !self.left && self.key.is_some() && self.expires > now && self.members.contains(node)
    }
}

#[derive(Deserialize)]
pub struct Create {
    pub name: String,
    pub description: String,
    pub private: bool,
}

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Transition {
    pub snapshot: Channel,
    pub pending: Vec<NodeId>,
}

impl Transition {
    /// A revocation notification has no key and its stale lease is bounded.
    /// A transfer carries authority and must not be discarded on lease expiry.
    pub fn pending_at(&self, now: u64) -> bool {
        !self.pending.is_empty()
            && (!(self.snapshot.left && self.snapshot.key.is_none() && !self.snapshot.retired)
                || now < self.snapshot.expires.saturating_add(30))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn expired_revocation_releases_capacity_but_transfer_does_not() {
        let mut job = Transition {
            snapshot: Channel {
                meta: Metadata {
                    id: 1,
                    owner: [1; 8],
                    name: "test".into(),
                    description: String::new(),
                    private: true,
                },
                epoch: 2,
                members: vec![[1; 8]],
                key: None,
                expires: 100,
                left: true,
                retired: false,
                acknowledged: Vec::new(),
                previous_owner: None,
            },
            pending: vec![[2; 8]],
        };
        assert!(job.pending_at(129));
        assert!(!job.pending_at(130));
        job.snapshot.left = false;
        job.snapshot.key = Some([3; 32]);
        assert!(job.pending_at(1000));
    }
}
