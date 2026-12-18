# Phase 07 — Media and identity recovery

## Increment 1: identity recovery

- Settings exports the identity seed plus canonical Rust-derived node ID in RZI1: 32-byte authenticated header (magic, random 16-byte salt, random 12-byte nonce), AES-256-GCM ciphertext and 128-bit tag. PBKDF2-HMAC-SHA256 uses 600,000 iterations. The file is exactly 88 bytes.
- First-run setup requires explicit creation or recovery before database initialization and radio startup. Restore verifies authentication and the native node ID before durable Keystore-backed seed storage. Missing seed with established state is a blocking error, not a reset.
- The archive does not include database keys, message history, sessions, ratchets, peer trust, or pending deliveries. Re-establish trusted relationships and sessions after restoring. Do not operate two devices with the same identity. Export files are sensitive; use a strong unique password and keep it separate.
- Existing direct text history export remains separate. Unit coverage includes round trip, wrong password, tampering, truncation, and appended bytes.

## Not complete

Voice capture/playback/transmission, bounded resumable attachments, image compression/private storage, contact QR and history retention integration remain open. No hardware qualification or independent cryptographic review is claimed. Verify API 26+ devices and fresh-install restart/recovery behavior before release.
