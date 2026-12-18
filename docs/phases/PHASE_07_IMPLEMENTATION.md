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

## Not complete

Voice capture/playback, bounded multi-packet resumable attachments, image compression/private storage, contact QR and history retention integration remain open. No hardware qualification or independent cryptographic review is claimed. Verify API 26+ devices and fresh-install restart/recovery behavior before release.
