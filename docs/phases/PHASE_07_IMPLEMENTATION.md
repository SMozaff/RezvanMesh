# Phase 07 — Media and identity recovery

## Increment 1: identity recovery

- Settings exports the identity seed plus canonical Rust-derived node ID in RZI1: 32-byte authenticated header (magic, random 16-byte salt, random 12-byte nonce), AES-256-GCM ciphertext and 128-bit tag. PBKDF2-HMAC-SHA256 uses 600,000 iterations. The file is exactly 88 bytes.
- First-run setup requires explicit creation or recovery before database initialization and radio startup. Restore verifies authentication and the native node ID before durable Keystore-backed seed storage. Missing seed with established state is a blocking error, not a reset.
- The archive does not include database keys, message history, sessions, ratchets, peer trust, or pending deliveries. Re-establish trusted relationships and sessions after restoring. Do not operate two devices with the same identity. Export files are sensitive; use a strong unique password and keep it separate.
- Existing direct text history export remains separate. Unit coverage includes round trip, wrong password, tampering, truncation, and appended bytes.

## Increment 2: authenticated direct media transport

- Capability bit 4 advertises typed media support. Kind 8 is opaque MP4 voice data; kind 9 is opaque file data. RZM1 framing validates exact length, type and SHA-256 at native and Android boundaries. Media requires signed direct packets and negotiated endpoint support; never falls back to unsigned or legacy text.
- An 8 KiB payload cap keeps each object within existing relay and journal bounds. This is single-object delivery, not a multi-packet file transfer protocol.
- Encrypted Room stores canonical Base64 of the immutable wire body (binary across JNI/Olm); existing outbox IDs, claim/retry/expiry, journal checkpoint and signed receipt semantics cover both kinds. Media receipts domain-separate kind and payload without changing legacy text receipt digests. A duplicate is acknowledged only after the committed receipt matches.
- Storage is capped at 2048 media rows globally and 128 per peer; existing receipt capacity and outbound count gates also apply. No automatic eviction and no remote-supplied path. Explicit user export is via the Storage Access Framework.
- Direct chat has experimental small-file selection and export; voice kind has a repository API but recording/playback are not enabled. Older peers remain compatible for text. Direct-text history backup excludes media bodies but retains replay tombstones.

## Increment 3: resumable multipart transfers

- Capability bit 8 and reliable kinds 10/11 add manifest/chunk transport without downgrading to single-object or text peers. Manifest payload commits a random 16-byte transfer ID, media kind, exact byte size and SHA-256. Chunk payload commits transfer ID, zero-based index and bytes; protocol chunk ID is the first 16 bytes of SHA-256 over fixed domain, transfer ID and big-endian index.
- 512 KiB maximum object, 8174-byte data chunks (65 chunks maximum). The outgoing manifest and all chunks are inserted atomically. Chunks become eligible only after the manifest receipt. Each part uses existing retries; received chunks are never retransmitted deliberately. Process restart resumes pending parts from Room.
- Receiver reserves every expected row and receipt slot atomically with manifest receipt; chunks cannot create arbitrary rows. Last missing chunk is not acknowledged unless ordered reassembly matches whole-file digest. Export verifies again. Per-peer/global capacity includes placeholders; deletion does not remove replay receipts.
- Direct chat aggregates chunk delivery status and provides transfer-wide retry/cancel and explicit export. Cancellation stops local pending retries, not already queued radio packets or remote deletion. Multipart automatic time-based cleanup is deliberately deferred to keep group integrity; deleting a conversation releases storage.
- Image picker accepts compressed sources up to 8 MiB and creates bounded, downsampled JPEG up to 512 KiB with source metadata removed. Original orientation/alpha/animation are not preserved. Media remains encrypted in Room; only explicit export writes outside it.

## Increment 4: direct voice capture and playback

- Runtime microphone permission, foreground chat-only AAC/MP4 recording capped at 30 seconds and 512 KiB. Stop produces a private draft; send is explicit and commits the voice object via multipart delivery. No automatic recording or broadcast.
- Recording is cancelled on screen/foreground exit; committed transfers resume through Room. Uncommitted draft audio uses app-private cache, is deleted on discard/send/close, and stale cache files are removed by the next voice capture initialization.
- Explicit playback uses reassembled, hash-verified bytes via Android MediaDataSource, without a plaintext playback file. Android decoder failure is reported; playback stops on screen exit. No PTT/emergency broadcast semantics.
- Recording and playback require physical Android qualification; format and device interoperability not yet established.

## Increment 5: contact verification, media archive and retention

- RZQ1 contact cards contain magic, canonical NodeId, full Ed25519 public key and signature. Native verification rejects malformed cards and invalid signatures. Explicit confirmation pins the expected signing key in encrypted persisted native session state before discovery; conflicting announced keys and link proofs are rejected. Verified UI status additionally requires the authenticated peer key to match. Legacy ID QR remains unverified. A self-signed card is not proof of human identity or liveness.
- RZH2 password-encrypted logical history includes text, single media and complete digest-verified multipart groups, plus all replay tombstones. RZH1 text archives remain readable. Restoration is additive and same-identity only, validates typed digests and complete groups, honors capacity and local deletion, rejects partial local overlaps and never restores executable outbox or ratchet state. Incomplete media bodies are excluded; their receipts remain.
- Explicit 30-day cleanup removes whole inactive multipart groups, preserves active outbound transfers and retains receipts. Optional automatic cleanup (default off) runs hourly while the radio worker is active and only removes old incomplete/failed groups; restored and completed media are preserved. Freed Room capacity is reusable; physical DB file shrink is not guaranteed. Settings expose media row usage including reservations.
- Fix unread flow to exclude hidden chunks. Independent protocol review and physical qualification remain mandatory.

## Increment 6: bounded image previews

- Direct chat opens an explicit in-memory thumbnail of a complete, digest-verified JPEG. Decode is off the UI thread, bounded by encoded size and image dimensions; no plaintext thumbnail file is written. Incomplete transfers cannot be previewed.

## Gate decision (2026-12-19)

- Owner decision: narrow Phase 07-only deferral of physical-device failure and reliability qualification due to unavailable dedicated lab devices. No physical test is removed or deemed passed. Production release remains blocked on every mandatory physical qualification, reliability threshold, soak, latency/energy measurement and independent security review.
- Final Phase 07 implementation merged in PR #39. Both its PR and merged-main CI runs passed. See [Phase 07 closure](PHASE_07_CLOSURE.md) for the scoped PASS, evidence, remaining release obligations and limitations.

## Release qualification and scope limitations

Physical voice capture/playback qualification and format validation, independent verification and hardware qualification remain open. Bounded attachments support at most 512 KiB, not arbitrary-sized files. No hardware qualification or independent cryptographic review is claimed. Verify API 26+ devices and fresh-install restart/recovery behavior before release.
