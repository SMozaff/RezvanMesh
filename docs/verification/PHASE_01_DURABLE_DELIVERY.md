# Phase 01 — Durable direct-message delivery (RZ-009, RZ-001)

Implementation status: submitted; new schema/native code not qualified at submission.

## State ownership

Room / SQLCipher is the sole durable outbox. The direct message row and its stable 128-bit wire ID, owner (local NodeId), recipient, body and creation timestamp are committed before native submission. UI does not directly send. A single foreground-service coroutine polls a bounded due batch, atomically claims each row by incrementing its attempt and writing the retry deadline, and only then asks Rust to create a fresh ciphertext. The process can die before or after queueing without leaving an in-flight lock behind.

| State | Evidence |
| --- | --- |
| QUEUED | Local database commit, no confirmed local transport acceptance |
| LOCAL_TRANSPORT_ACCEPTED | A local radio queue accepted a packet; retry remains eligible |
| REMOTE_RECEIVED | Rust verified/decrypted signed V1 receipt and Room matched its wire ID, intended remote peer and bound local identity |
| FAILED | Invalid persistent data or a pre-upgrade ambiguous queued row; manual recovery only |
| READ | Reserved; not inferred by delivery |

Conditional Room updates prevent a concurrent local send result from overwriting an authenticated receipt. The first receipt observation timestamp is retained. Background storage/receipt handling works even without a bound UI. Process death after receive commit but before receipt transmission is handled by the next sender retry, which re-ACKs a matching committed duplicate. The receipt is regenerated rather than persisted as a separate outbound packet.

## Retry defaults and limits

- Up to 1024 pending direct texts per local identity and 16 KiB UTF-8 per text; batch of 8 every second of foreground service runtime.
- Persistent exponential delays of 30, 60, 120, 240 and then 300 seconds; automatic retries continue while unacknowledged, subject to service lifecycle. Offline routing is checked before advancing the encryption ratchet. The BLE producer reconnects discovered peers with a bounded 15-second cooldown and supports reverse client links for receipts.
- A strict new JNI symbol never silently falls back to a legacy envelope. Legacy/non-capable contacts remain queued until capability is known and supported; legacy receive and the old explicit native send API are unchanged.
- Encrypted native state is saved before direct message/receipt packet dispatch; concurrent state saves hold the engine lock through the write. This is not a distributed transaction between the native state file and Room.
- Incoming transport actions are dispatched using the existing ActionDispatcher, including forwarding actions; the framing is checked before processing. Rust signature identity binding is checked for receipts and externally registered key bundles.

## Migration and privacy

Room schema 4 adds outbox bookkeeping and a dedup receipt ledger. Existing inbound identified messages populate the ledger with a SHA-256 body digest and creation timestamp. For new receive events, ledger and visible row commit atomically. Duplicate IDs with changed timestamp/body are rejected, not acknowledged. Ledger entries remain after ordinary message/history deletion (no retained plaintext, encrypted database); deleting the database clears them. There is intentionally no expiry for this dedup ledger, and its growth/retention policy needs review. Automatic 30-day history cleanup preserves outstanding managed outbox rows; explicit deletion cancels future scheduling, not writes already in flight.

Pre-upgrade outgoing rows are not automatically adopted: they could have been sent without an on-wire ID to legacy peers, and their original local identity was not persisted. Historical queued direct records become FAILED; prior acceptance status is preserved. Explicit retry of a failed historical row binds it to the currently running identity and reuses the saved ID, but cannot undo a prior legacy delivery. Newly composed messages require an established local NodeId, even if radio connectivity is absent. Delivery resumes when the foreground service and the same identity are active. A stopped service is not independently restarted by this scheduler.

## Remaining qualification

Physical direct/multihop delivery, simultaneous Olm session establishment, stale native state recovery, storage failure, migration, process death, deletion and identity change need independent qualification. No authenticated receipt contract is claimed for channels, broadcasts, voice or files, and no UI read receipt is fabricated. Existing characterization assertion for RZ-001 is updated, not removed; dedicated test execution deferred per owner instruction. Standard CI remains unchanged.
