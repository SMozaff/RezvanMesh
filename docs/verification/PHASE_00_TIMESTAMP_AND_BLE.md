# Phase 00 — P00-T05 timestamp and BLE boundary characterization

State: tests submitted, actual CI pending. No remediation of RZ-011/RZ-012 is claimed.

## RZ-011 receive timestamp units

Source chain on the pinned main base:
- `RezvanRadioService.onPacketReceived` calls JNI with `System.currentTimeMillis() * 1000`.
- `MeshEngine::dispatch_packet` decrypts a real pairwise message; V1 envelope uses sender `created_at_ms`, legacy fallback returns incoming timestamp unchanged.
- `dispatchIncomingActions` reconstructs the 64-bit timestamp unchanged. `MeshServiceConnection.addReceivedMessage` forwards positive timestamps to the repository; the repository persists those values. This last chain was reviewed statically, not tested with an Android database.

Golden test inputs: creation 1700000000123 ms, reception 1700000000456 ms / 1700000000456000 µs. Rust test uses real encrypted packets, actual peer-key registration, and the actual receive path. V1 must preserve creation timestamp and message ID; legacy must deliver plaintext but no message ID and (baseline defect) return reception microseconds. The JVM test feeds equivalent NotifyUi frames through actual receive dispatcher, checks both timestamps pass unchanged. No native JNI or Room invocation is exercised by the JVM fixture.

Commands:
- `cd rust && cargo test -p rezvan-core --locked engine::phase00_timestamp::phase00_timestamp_v1_and_legacy_characterization -- --exact --nocapture`
- `./gradlew :android:app:testDebugUnitTest --tests '*ActionDispatcherTest.phase00IncomingTimestampUnitsCharacterization'`

Expected observed evidence: P00-T05 BASELINE_TIMESTAMP_UNITS and BASELINE_JVM_TIMESTAMP log markers. Unexpected success/failure must be investigated. Phase 01 converts these assertions to a consistent typed timestamp contract and separately qualifies stored legacy migration.

## RZ-012 fragment/queue boundary

The fragmenter declares 64 KiB / 4096 fragments. The actual sender queue accepts at most 128 writes. Extracted existing enqueue/rollback loop into `offerBleWrites` without changing queue capacity or behavior. Tests invoke production fragmenter/reassembler and production enqueue operation in an idle queue (no GATT stack or concurrent worker).

| Negotiated ATT MTU | Fragment payload | 128-fragment boundary | First packet rejected by empty queue |
|---|---:|---:|---:|
| 23 | 12 | 1536 | 1537 |
| 247 | 236 | 30208 | 30209 |
| 517 | 506 | 64768 | 64769 |

Test exact boundary roundtrip and rejection/rollback; prove nonempty queue preserves prior entries after a rejected batch; verify default MTU fragment cap 49152 vs 49153 and 65536 bytes at MTU 517 requires 130 fragments. These are golden expected inputs from source math, not measured RF capacity or an approved maximum application payload. The sender currently rolls back only queue entries that remain; a concurrent consumer can observe partial writes, so atomic batch semantics and concurrent drain/close remain open.

Command: `./gradlew :android:app:testDebugUnitTest --tests '*Phase00BleBoundariesTest'`.

Phase 01 must implement explicit negotiated application packet/queue budgets, atomic logical admission, bounded reassembly and truthful failures; test concurrency, callbacks, malformed frames, retry, and actual Android transport before claiming fixes. No release or wire behavior intended to change in Phase 00.

## PR #9 evidence

[CI run 49944583919](https://github.com/SMozaff/RezvanMesh/actions/runs/49944583919), Rust job 153940971761: fmt and Clippy zero diagnostics, 16+61+86 ordinary tests passed, one migration test ignored in ordinary suite. The separate exact test printed `P00-T05 BASELINE_TIMESTAMP_UNITS v1=1700000000123 legacy=1700000000456000 expected_ms=1700000000456`. RZ-011 Rust baseline defect confirmed. The Android job 153941216314 failed during root buildscript resolution of Kotlin reflect/stdlib 1.9.23, annotations 13.0 and other artifacts before JVM tests. No Android characterization result inferred. Failed jobs rerun requested.

## Android rerun evidence

The [PR #9 CI rerun](https://github.com/SMozaff/RezvanMesh/actions/runs/49944583919) passed all four jobs. The [JVM test report archive](https://github.com/SMozaff/RezvanMesh/actions/runs/49944583919/artifacts/17066632630) was independently verified with SHA-256 `7c6c4f7b4ce522a6207e44ddb714745d50260fa745bdf375d130255e8d909463`. It recorded the JVM timestamp mismatch and all three empty-queue boundaries, including rejection at 1537, 30209 and 64769 bytes. The idle queue characterization passed. Concurrent admission and physical BLE qualification remain separate.
