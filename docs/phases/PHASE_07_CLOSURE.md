# Phase 07 — closure decision

**Decision date:** 2026-12-19  
**Status:** PASS — software implementation and CI gate, with owner-authorized Phase 07-only physical qualification deferral.  
**Production release:** BLOCKED pending all applicable release requirements.  
**Qualified software candidate:** `55f329190752379768ff2f8120057607623aa1dc` (merge of PR #39).

## Implemented scope

| Work package | Implementation evidence |
|---|---|
| Identity recovery | Password-encrypted identity seed export/restore, authenticated archive and native identity comparison; onboarding blocks silent identity reset. |
| Direct media | Typed authenticated Rust/JNI/Room messages, durable receipt-backed delivery, no text/unsigned downgrade. |
| Attachments | Bounded manifest/chunk protocol, atomic admission/reservation, retries, Room-backed progress, process restart resume, integrity-checked reassembly, local cancellation and explicit export. |
| Voice | Explicit direct AAC/MP4 recording and playback, private draft storage, multipart delivery, microphone/lifecycle cleanup. |
| Images | Bounded JPEG compression, metadata removal, integrity-verified in-memory thumbnail, private encrypted Room storage. |
| QR contacts | Signed RZQ1 card, persistent expected signing-key pin, authenticated discovery comparison and conflict rejection. |
| History | Encrypted same-identity RZH2 logical export/restore with legacy RZH1 compatibility, complete verified multipart groups and retained replay tombstones. |
| Retention | Whole-group cleanup, preservation of active sends and replay receipts, explicit capacity reporting, optional conservative automatic cleanup. |

Implementation detail and earlier increments: [PHASE_07_IMPLEMENTATION.md](PHASE_07_IMPLEMENTATION.md). The latest implementation PRs are [#35](https://github.com/SMozaff/RezvanMesh/pull/35), [#36](https://github.com/SMozaff/RezvanMesh/pull/36), [#37](https://github.com/SMozaff/RezvanMesh/pull/37), [#38](https://github.com/SMozaff/RezvanMesh/pull/38) and [#39](https://github.com/SMozaff/RezvanMesh/pull/39).

## Evidence

- [PR #39 CI](https://github.com/SMozaff/RezvanMesh/actions/runs/50340472829): four jobs completed successfully.
- [Merged-main CI](https://github.com/SMozaff/RezvanMesh/actions/runs/50341039594): four jobs completed successfully on the exact candidate above.
- Rust formatting, Clippy, locked dependency check, core/common/crypto tests and old/new encrypted-session compatibility passed. Main run reports 17 common, 61 crypto, 109 core tests passed, zero failures; one core test ignored in the default invocation and a separate characterization invocation passed one test. Logs specifically show typed-media length/kind/digest rejection, durable journal admission, contact-card tamper rejection and persistent contact pinning, malformed ingress and replay rejection.
- Blocking Rust advisory scan passed at the recorded database revision; this is not an independent security audit.
- Android JVM unit-test task and debug APK build passed; native provenance verifier confirmed packaged JNI bytes for both ARM ABIs match fresh source outputs. These are host build/test results, not physical-device evidence.
- Uploaded artifacts, verified present and unexpired at closure review: [debug APK](https://github.com/SMozaff/RezvanMesh/actions/runs/50341039594/artifacts/17247865995), [JVM test reports](https://github.com/SMozaff/RezvanMesh/actions/runs/50341039594/artifacts/17247506553), [build provenance](https://github.com/SMozaff/RezvanMesh/actions/runs/50341039594/artifacts/17247252775). Artifact presence and CI verifier success were checked; no independent clean-build/hash comparison is claimed here.

## Owner-approved exception and gate interpretation

The owner explicitly authorized a narrow Phase 07-only physical-test deferral on 2026-12-18 because dedicated physical devices are unavailable, retaining **every mandatory production release test**. The scoped phase PASS records software completion and passing automated CI, not verified real-device reliability or complete adversarial qualification. No independent review submission was recorded on PR #39; independent protocol/security review and repository review policy remain applicable. The owner's merge and scope decision are not an independent security assessment.

Before production release, validate the full enabled feature matrix on representative API 26+ ARM64/ARMv7 devices, including microphone/codec interoperability, image decode/resource limits, interruption, disconnect/reconnect, process death, restart, low storage, corruption, replay, unauthorized access, duplicate and false ACK prevention, recovery/restore, cancellation and retention. Preserve required multi-hop topology tests, approved direct/multi-hop delivery thresholds, parser corpus, 72-hour soak, latency/energy budgets and independent assessment. Do not mark missing evidence as passed.

## Explicit limits

- Attachments and compressed images: 512 KiB maximum per object; no arbitrary-size file support. Voice: 30 seconds and 512 KiB maximum. PTT is not enabled; the mesh-wide voice broadcast (signed chunk packets, max 512 KiB) is implemented but hardware-qualified on physical devices pending.
- Compression does not preserve original metadata, orientation, transparency or animation. Uncommitted voice recording uses private cache rather than encrypted Room; it is deleted on discard/send/close or stale-cache cleanup.
- Cancellation stops local pending retries, not already queued packets or remote erasure. Restored archive history does not restore ratchets, executable outbox or incomplete attachment bodies. Identity recovery restores identity seed, not database keys; do not operate simultaneous devices with the same identity.
- Logical cleanup reclaims row capacity; no guarantee of immediate physical database shrink. Signed QR verifies possession/signature and pinned key, not human identity without trusted out-of-band comparison.

## Transition

Phase 07 software development may close under the stated exception after this record is integrated. Phase 08 remains NOT_STARTED and begins separately with Android lifecycle, reconnect, service restart and power policy implementation. This closure neither certifies other phases nor authorizes production release.
