# Phase 04 — Software implementation closure

## Delivery and crash consistency

PR #25 established the durable Room outbox, authenticated end-to-end ACKs,
bounded relay storage, custody, cancellation/expiry, native-to-Room journal,
and non-destructive recovery. This follow-up adds:

- Replayable custody evidence: 2,048 compact resolved original-packet
  digests bound to the exact predecessor and hop budget, retained for 24 hours.
  Only an accepted Room event or an actual authenticated downstream custody
  transfer can create that evidence. An authenticated retry can regenerate
  a proof for its new wrapper. Cache eviction never asserts custody.
- First native-state checkpoint before engine publication and a persisted
  initialization marker. A missing state file after initialization or when
  reliable history exists stops the engine instead of silently creating fresh
  ratchets. This is crash/missing-file protection, not hardware anti-rollback.
- User-visible receipt-ledger occupancy. Permanent receipt tombstones must
  remain until a future protocol explicitly limits stable-ID replay even
  after manual retries. The hard cap rejects novel messages, not old receipts.
  No age-based deletion or probabilistic filter is safe under the current wire
  contract; this policy deliberately chooses safety over availability at cap.

## Backup/recovery

Settings exports a consistent logical snapshot of stable-ID direct text
history and receipt tombstones from one Room transaction. The RZH1 archive is
AES-256-GCM with authenticated format header, random 16-byte salt and
12-byte nonce, and PBKDF2-HMAC-SHA256 (600,000 iterations); passwords are
user supplied. Limits: 32 MiB plaintext, 100,000 receipts, 10,000 messages.
Oversized or unsupported histories fail visibly, never truncate silently.
Restore authenticates the entire file before parsing and is additive and
transactional. It requires the same mesh identity, preserves local deletion
tombstones, rejects conflicts/capacity overflow, and never overwrites existing
records. Imported outgoing records are cancelled/unmanaged historical rows,
not delivery claims or active transmissions. The archive excludes identity
seeds, native ratchets, contacts/channel keys, legacy/non-direct messages,
media and attachment files. The local Keystore identity remains separate; cross-device identity
migration is not implemented. Offline history export can derive the public
node ID without starting the native ratchet. No automatic native snapshot rollback or destructive reset is
introduced. Device-bound rescue remains available for an unreadable database.

## Qualification boundary

The software implementation does not prove physical delivery, power-loss
recovery, independent security review, migration behavior on existing OEM
devices, or hardware-backed anti-rollback. The master plan's exit gate remains
unfulfilled until the approved fault-injection and multi-node physical
qualification corpus passes. Archive limits and KDF cost need device baseline
measurement. The full portable application backup (identity, channel/media
state) is not implied by the direct-history format.
