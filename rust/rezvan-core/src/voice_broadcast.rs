//! Voice broadcast: a mesh-wide, signed, chunked audio broadcast.
//!
//! Voice broadcasts are *not* pairwise direct messages: every mesh node
//! receives them, like emergency alerts. The audio never travels inside
//! an unauthenticated transport packet: each chunk is a normal signed
//! mesh packet (`PACKET_TYPE_VOICE_BROADCAST = 0x10`) whose payload is a
//! small `RZV1` chunk frame. Chunk frames are additionally covered by the
//! per-packet Ed25519 signature, the broadcast id (dedup/replay), the
//! sender NodeId, and a SHA-256 digest of the complete audio, so a
//! reassembled clip is verified before it is surfaced to the UI.
//!
//! Layout of one chunk frame (all integers big-endian):
//!
//! ```text
//! RZV1                         4 bytes
//! id                           16 bytes
//! total_len                     u32
//! total_chunks                  u16
//! chunk_index                   u16
//! severity                      u8   (1..=5)
//! codec                         u8   (0 = AMR-WB, 1 = AAC/MP4)
//! created_at_ms                u64
//! audio_digest                32 bytes (SHA-256 of the full audio)
//! chunk bytes                  total_len - index*CHUNK_BYTES, bounded
//! ```

use serde::{Deserialize, Serialize};

pub const PACKET_TYPE_VOICE_BROADCAST: u8 = 0x10;
pub const VOICE_BROADCAST_MAGIC: [u8; 4] = *b"RZV1";
/// Mirrors `crate::emergency::TTL`: enough hops for relay while still
/// bounded.
pub const VOICE_TTL: u8 = 8;
pub const MAX_AUDIO_BYTES: usize = 512 * 1024;
pub const CHUNK_BYTES: usize = 4096;
pub const MAX_SEVERITY: u8 = 5;
pub const CODEC_AMR_WB: u8 = 0;
pub const CODEC_AAC: u8 = 1;
/// Bound on simultaneously reassembling broadcasts (a clip is at most
/// 512 KiB, so 4 concurrent clips stay small).
pub const MAX_IN_PROGRESS: usize = 4;
/// Bound on completed broadcasts awaiting Android persistence.
pub const MAX_PENDING: usize = 2;
const FRAME_HEADER: usize = 70;

pub const MAX_TRACKED_VOICE: usize = 256;
const VOICE_WINDOW: u64 = 300;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct VoiceBroadcastMeta {
    pub id: [u8; 16],
    pub total_len: u32,
    pub total_chunks: u16,
    pub severity: u8,
    pub codec: u8,
    pub duration_ms: u64,
    pub created_at_ms: u64,
    pub digest: [u8; 32],
}

impl VoiceBroadcastMeta {
    pub fn valid(&self) -> bool {
        self.id != [0; 16]
            && self.total_len != 0
            && (self.total_len as usize) <= MAX_AUDIO_BYTES
            && total_chunk_count(self.total_len) == Some(self.total_chunks)
            && (1..=MAX_SEVERITY).contains(&self.severity)
            && matches!(self.codec, CODEC_AMR_WB | CODEC_AAC)
    }
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct VoiceBroadcastSeen {
    pub id: [u8; 16],
    pub expires: u64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct VoiceBroadcastSession {
    pub meta: VoiceBroadcastMeta,
    pub chunks: Vec<Option<Vec<u8>>>,
}

/// A completed, reassembled clip waiting for the Android receive path to
/// persist it (Room row + audio file).
#[derive(Debug, Clone, Serialize, Deserialize)]
pub struct PendingVoiceBroadcast {
    pub id: [u8; 16],
    pub sender_id: [u8; 8],
    pub severity: u8,
    pub codec: u8,
    pub audio: Vec<u8>,
    pub duration_ms: u64,
    pub timestamp: u64,
    pub rssi: i32,
}

/// Admission helper for completed broadcast ids (replay suppression).
pub fn admit_seen(seen: &mut Vec<VoiceBroadcastSeen>, id: [u8; 16], now: u64) -> bool {
    seen.retain(|entry| entry.expires > now);
    if seen.len() >= MAX_TRACKED_VOICE || seen.iter().any(|entry| entry.id == id) {
        return false;
    }
    seen.push(VoiceBroadcastSeen {
        id,
        expires: now.saturating_add(VOICE_WINDOW),
    });
    true
}

pub fn total_chunk_count(total_len: u32) -> Option<u16> {
    if total_len == 0 || total_len as usize > MAX_AUDIO_BYTES {
        return None;
    }
    Some((total_len as usize).div_ceil(CHUNK_BYTES) as u16)
}

impl VoiceBroadcastSession {
    /// Every chunk of one broadcast must agree on the metadata.
    pub fn meta_matches(&self, other: &VoiceBroadcastMeta) -> bool {
        crate::voice_broadcast::chunk_meta_matches(&self.meta, other)
    }
}

/// SHA-256 of the complete audio, for chunk digest verification.
pub fn audio_digest(audio: &[u8]) -> [u8; 32] {
    let parts: [&[u8]; 1] = [audio];
    rezvan_crypto::sha256_parts(&parts)
}

/// A single chunk frame, decoded and bounds-checked.
#[derive(Debug, Clone)]
pub struct VoiceChunk {
    pub meta: VoiceBroadcastMeta,
    pub index: usize,
    pub bytes: Vec<u8>,
}

pub fn encode_chunk(meta: &VoiceBroadcastMeta, index: usize, audio: &[u8]) -> Option<Vec<u8>> {
    if !meta.valid() || index >= meta.total_chunks as usize {
        return None;
    }
    let start = index * CHUNK_BYTES;
    let end = (start + CHUNK_BYTES).min(meta.total_len as usize);
    if end <= start || start >= audio.len() || audio.len() < end {
        return None;
    }
    let mut out = Vec::with_capacity(FRAME_HEADER + (end - start));
    out.extend_from_slice(&VOICE_BROADCAST_MAGIC);
    out.extend_from_slice(&meta.id);
    out.extend_from_slice(&meta.total_len.to_be_bytes());
    out.extend_from_slice(&meta.total_chunks.to_be_bytes());
    out.extend_from_slice(&(index as u16).to_be_bytes());
    out.push(meta.severity);
    out.push(meta.codec);
    out.extend_from_slice(&meta.created_at_ms.to_be_bytes());
    out.extend_from_slice(&meta.digest);
    out.extend_from_slice(&audio[start..end]);
    Some(out)
}

pub fn parse_chunk(frame: &[u8]) -> Option<VoiceChunk> {
    if frame.len() < FRAME_HEADER || frame[..4] != VOICE_BROADCAST_MAGIC {
        return None;
    }
    let id: [u8; 16] = frame[4..20].try_into().ok()?;
    let total_len = u32::from_be_bytes(frame[20..24].try_into().ok()?);
    let total_chunks = u16::from_be_bytes(frame[24..26].try_into().ok()?);
    let index = u16::from_be_bytes(frame[26..28].try_into().ok()?) as usize;
    let severity = frame[28];
    let codec = frame[29];
    let created_at_ms = u64::from_be_bytes(frame[30..38].try_into().ok()?);
    let digest: [u8; 32] = frame[38..70].try_into().ok()?;
    let meta = VoiceBroadcastMeta {
        id,
        total_len,
        total_chunks,
        severity,
        codec,
        duration_ms: 0,
        created_at_ms,
        digest,
    };
    if !meta.valid() || index >= total_chunks as usize {
        return None;
    }
    let expected = if index + 1 == total_chunks as usize {
        total_len as usize - index * CHUNK_BYTES
    } else {
        CHUNK_BYTES
    };
    if expected == 0 || frame.len() != FRAME_HEADER + expected {
        return None;
    }
    Some(VoiceChunk {
        meta,
        index,
        bytes: frame[FRAME_HEADER..].to_vec(),
    })
}

/// All chunks of one broadcast must agree on every metadata field.
pub fn chunk_meta_matches(a: &VoiceBroadcastMeta, b: &VoiceBroadcastMeta) -> bool {
    a.id == b.id
        && a.total_len == b.total_len
        && a.total_chunks == b.total_chunks
        && a.severity == b.severity
        && a.codec == b.codec
        && a.created_at_ms == b.created_at_ms
        && a.digest == b.digest
}

/// Stable summary of a completed broadcast, carried in the
/// `DecryptedMessage` (message_type 4) content. Small enough for the
/// action/room-journal payload limits.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct VoiceBroadcastMetaContent {
    pub id: [u8; 16],
    pub severity: u8,
    pub codec: u8,
    pub total_len: u32,
    pub duration_ms: u64,
}

pub fn encode_meta_content(
    id: [u8; 16],
    severity: u8,
    codec: u8,
    total_len: u32,
    duration_ms: u64,
) -> Vec<u8> {
    let mut out = Vec::with_capacity(30);
    out.extend_from_slice(&id);
    out.push(severity);
    out.push(codec);
    out.extend_from_slice(&total_len.to_be_bytes());
    out.extend_from_slice(&duration_ms.to_be_bytes());
    out
}

pub fn parse_meta_content(bytes: &[u8]) -> Option<VoiceBroadcastMetaContent> {
    if bytes.len() != 30 {
        return None;
    }
    let id: [u8; 16] = bytes[0..16].try_into().ok()?;
    let severity = bytes[16];
    let codec = bytes[17];
    let total_len = u32::from_be_bytes(bytes[18..22].try_into().ok()?);
    let duration_ms = u64::from_be_bytes(bytes[22..30].try_into().ok()?);
    if id == [0; 16] || !(1..=MAX_SEVERITY).contains(&severity) {
        return None;
    }
    if !matches!(codec, CODEC_AMR_WB | CODEC_AAC) {
        return None;
    }
    Some(VoiceBroadcastMetaContent {
        id,
        severity,
        codec,
        total_len,
        duration_ms,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample_audio(len: usize) -> Vec<u8> {
        (0..len).map(|i| (i % 251) as u8).collect()
    }

    #[test]
    fn chunk_round_trip_and_bounds() {
        let audio = sample_audio(5000);
        let total_chunks = total_chunk_count(5000).unwrap();
        assert_eq!(total_chunks, 2);
        let meta = VoiceBroadcastMeta {
            id: [7; 16],
            total_len: 5000,
            total_chunks,
            severity: 3,
            codec: CODEC_AAC,
            duration_ms: 2500,
            created_at_ms: 123_000,
            digest: rezvan_crypto::sha256_parts(&[&audio[..]]),
        };
        assert!(meta.valid());
        let frame0 = encode_chunk(&meta, 0, &audio).unwrap();
        let chunk0 = parse_chunk(&frame0).unwrap();
        assert_eq!(chunk0.index, 0);
        assert_eq!(chunk0.bytes, &audio[..CHUNK_BYTES]);
        assert!(chunk_meta_matches(&chunk0.meta, &meta));
        assert_eq!(chunk0.meta.total_chunks, 2);
        // Out-of-range index must fail.
        assert!(encode_chunk(&meta, 2, &audio).is_none());
        // Wrong audio length for the declared total must fail.
        assert!(encode_chunk(&meta, 1, &audio[..4000]).is_none());
        let frame1 = encode_chunk(&meta, 1, &audio).unwrap();
        let chunk1 = parse_chunk(&frame1).unwrap();
        assert_eq!(chunk1.index, 1);
        assert_eq!(chunk1.bytes.len(), 904);
        assert_eq!(&chunk1.bytes, &audio[4096..]);
    }

    #[test]
    fn rejects_bad_frames() {
        assert!(!VoiceBroadcastMeta {
            id: [0; 16],
            total_len: 10,
            total_chunks: 1,
            severity: 3,
            codec: CODEC_AAC,
            duration_ms: 1,
            created_at_ms: 1,
            digest: [0; 32],
        }
        .valid());
        assert!(total_chunk_count(0).is_none());
        assert!(total_chunk_count(512 * 1024 + 1).is_none());
        assert!(total_chunk_count(512 * 1024).is_some());
        let meta = VoiceBroadcastMeta {
            id: [1; 16],
            total_len: 10,
            total_chunks: 1,
            severity: 1,
            codec: CODEC_AAC,
            duration_ms: 1,
            created_at_ms: 1,
            digest: audio_digest(b"0123456789"),
        };
        let frame = encode_chunk(&meta, 0, b"0123456789").unwrap();
        assert!(parse_chunk(&frame).is_some());
        let mut frame = frame;
        for byte in frame[4..20].iter_mut() {
            *byte = 0;
        }
        assert!(parse_chunk(&frame).is_none(), "zero id must be rejected");
    }

    #[test]
    fn meta_content_round_trip() {
        let id = [9; 16];
        let content = encode_meta_content(id, 4, CODEC_AAC, 1000, 1500);
        assert_eq!(content.len(), 30);
        let parsed = parse_meta_content(&content).unwrap();
        assert_eq!(parsed.id, id);
        assert_eq!(parsed.severity, 4);
        assert_eq!(parsed.codec, CODEC_AAC);
        assert_eq!(parsed.total_len, 1000);
        assert_eq!(parsed.duration_ms, 1500);
        assert!(parse_meta_content(&content[..29]).is_none());
    }
}
