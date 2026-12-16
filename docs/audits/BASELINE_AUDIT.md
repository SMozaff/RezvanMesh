# Phase 00 — Baseline audit and evidence ledger

Status: IMPLEMENTING (not an exit-gate approval). Inspected 2026-12-17.
Pinned source: [6b0dcd4c6bb8d63b4c0ebfd76a2cbe145a216130](https://github.com/SMozaff/RezvanMesh/tree/6b0dcd4c6bb8d63b4c0ebfd76a2cbe145a216130) (main, unchanged from prior audit).
Git tree: `9327efd70dff9c7e97aa04eb027068364acd6927`.
The original development plan is in [MASTER_DEVELOPMENT_PLAN.md](../MASTER_DEVELOPMENT_PLAN.md).

## Evidence and limits

- L0: exact-commit tree and selected source files re-read. Finding status **confirmed (source)** means the relevant construction is present, not that a live exploit, physical failure or complete regression has been reproduced.
- L1/L2 historical: [CI run 36262924333](https://github.com/SMozaff/RezvanMesh/actions/runs/36262924333), exact head above, reported success. Job 108462039922 reported successful formatting, Clippy, lock verification and three crate tests. Job 108462403354 reported cross-compilation, JVM tests and debug APK build successful. Job 108462039791 reported advisory success, but the scan uses continue-on-error.
- No fresh compilation, raw CI logs, APK contents, device tests, advisory database scan or independent review obtained at kickoff. Do not equate historical step conclusions with new evidence.
- Artifacts metadata: [debug archive 10913345069](https://github.com/SMozaff/RezvanMesh/actions/runs/36262924333/artifacts/10913345069), archive SHA-256 a7414e243cb8b0b611fa8461d82b34d8684d6bfa51edc20e0bfb9a9e97c171d6; [JVM report archive 10913270714](https://github.com/SMozaff/RezvanMesh/actions/runs/36262924333/artifacts/10913270714), archive SHA-256 b8b73deb48c5a3bb06ef20e462c86e86e0bb49d74125843c3da3734993e3082c. API reported both unexpired and expiring 2026-12-25 UTC. Preserve after owner-authorized retrieval; archive digests are NOT APK digests or independent integrity verification.
- Branch API returned main protected=false; repository ruleset list empty. No branch protection changed.
- Existing technical verification documents refer to an older commit. Treat this ledger as the current kickoff snapshot; historical documentation is retained.

## Build and artifact inventory

| Item | Observed configuration |
|---|---|
| Android | minSdk 26; compileSdk/targetSdk 35; Java 17; versionCode 1, versionName 1.0.0 (engineering beta) |
| Gradle wrapper | 8.9-all; distribution URL validation enabled, distribution SHA-256 not declared in wrapper properties |
| Build plugins | AGP 8.7.3; Kotlin/Compose plugin 2.2.20; KSP 2.2.20-2.0.2 |
| Rust | workspace: rezvan-common, rezvan-crypto, rezvan-core; Cargo.lock checked in, 115 package records; CI uses floating stable Rust |
| Dependency lock identifiers | Cargo.lock Git blob 56c6424f69f4b5173106d5594c61f7613a463bb2 (not a SHA-256); no Gradle lock file in source tree |
| Selected locked Rust versions | vodozemac 0.10.0, ed25519-dalek 2.2.0, x25519-dalek 2.0.1, chacha20poly1305 0.10.1, jni 0.21.1, serde 1.0.229, sha2 0.10.9 |
| Android native targets | arm64-v8a and armeabi-v7a only; no x86/x86_64 ABI presently configured |
| Checked-in arm64 library | 1,120,832 bytes; Git blob 07a7634bb22304f709e41c3c29fc657fa75eeb70 |
| Checked-in armv7 library | 837,452 bytes; Git blob 10a1470c24abe7a3080b79641fab6bca69236cdd |
| Native CI build | cargo-ndk installed at run time, latest available NDK selected, cargo ndk build --release --locked |
| Native local build | scripts/build_rust.sh installs cargo-ndk without pin, performs cargo clean, builds without --locked; align with CI before claiming reproducibility |
| CI workflow | .github/workflows/ci.yml, Git blob f7013b8f1649f7998202f05c25e9fcc439494a6a; runner ubuntu-latest; action version tags not immutable SHA pins |
| Integration harness | integration-tests/mesh_simulator.py uses adb against devices/emulators; not an in-process deterministic topology simulator. Some commands clear app data; use dedicated test devices only. |

## Audit register

All paths anchored to pinned commit; A = android/app/src/main/java/com/rezvani/mesh; R = rust/rezvan-core/src. No issue is marked fixed. Severity and priority are carried from the master plan pending formal review.

| ID | Priority | Reconciliation | Evidence and remaining verification | Remediation phase |
|---|---|---|---|---|
| RZ-001 | P0 | Confirmed (source) | A/radio/RezvanRadioService.kt:411–479 consumes only 0x05 and 0x07; R/lib.rs:235–254 serializes engine actions plus UI. R/engine.rs:478–506 returns SendBlePacket. Reproduce in actual receive dispatcher (P00-T01). | 01 |
| RZ-002 | P0 | Confirmed (source limitation); end-to-end reproduction required | R/engine.rs:110–157,374–409 explicitly scopes handshake/key announcement to neighbours and excludes OGM from relay; R/routing.rs:400–466 adds new route with originator as next hop; tests seed routes R/engine.rs:1705–1742. Run enforced A-B-C without seeding or direct A-C (P00-T02). | 02 |
| RZ-003 | P1 | Confirmed (source) | R/session.rs:408–423 includes epoch key in advertised bundle; R/engine.rs:715–769 says shared MAC authenticates group possession, not unique sender. Threat model and negative tests required. | 03 |
| RZ-004 | P1 | Confirmed (source) | R/engine.rs:478–506 mutates hop budget only for 0x02; signed relay packets are copied unchanged. Verify signed forward limits in topology. | 02/03 |
| RZ-005 | P1 | Confirmed (source gap) | R/routing.rs:157–162 accumulates per-originator sequence sets; periodic purge 489–572 bounds some identities/ages but not per-active-originator sequence count. R/session.rs:431–465 inserts peer keys. Measure and define caps. | 03 |
| RZ-006 | P1 | Confirmed (source gap) | A/radio/RezvanRadioService.kt:390–409 logs and swallows persistence failures; R/lib.rs:183–215 returns success/failure on snapshots. Prove impact using crash/rollback tests. | 04 |
| RZ-007 | P1 | Confirmed (source) | A/data/DbKeyProvider.kt:38–59 regenerates corrupt passphrase and ignores commit return; A/backup/IdentityBackupHelper.kt:26–41 ignores commit failure and turns decode failure into null. Verify existing DB/identity failure recovery. | 03/04 |
| RZ-008 | P1 | Confirmed (source exposure) | A/radio/RadioControllerImpl.kt:928–982 accepts sockets, starts per-client threads and blocks on reads without local admission cap or timeout shown. Test controlled resource bounds on authorized lab network. | 03/05 |
| RZ-009 | P1 | Requires evidence (partial source support) | A/ui/viewmodel/ChatDetailViewModel.kt:50–132 persists message and distinguishes local acceptance, but manual retry shown; inspect restart scheduler, async failure and ACK reconciliation, run process death and transport loss tests. Existing Gate 1 receipt semantics must be preserved. | 01/04 |
| RZ-010 | P1 | Confirmed (configuration) | .github/workflows/ci.yml advisory job sets continue-on-error true. Historical green outcome is not proof of absent advisories. | 00/03 |
| RZ-011 | P2 | Confirmed (source inconsistency) | A/radio/RezvanRadioService.kt:416 uses microseconds, R/engine.rs:535–552 uses ms for V1 envelope and raw incoming timestamp for legacy. Verify affected UI/DB conversion and migration. | 01 |
| RZ-012 | P2 | Confirmed (source mismatch) | A/radio/BleFragmenter.kt:49–84 allows 64 KiB, 4096 fragments but MTU limits; A/radio/BlePacketSender.kt:60–138 queues fragments individually, cap 128. Verify boundary matrix and rejection semantics, including queue concurrency. | 01 |
| RZ-013 | P2 | Confirmed (source exposure) | A/utils/DiagLogger.kt writes session identifiers, device model and free-form logs to app external files; export to Downloads. A/radio/RadioControllerImpl.kt includes IP in log. Review redaction/retention and consent. | 03 |
| RZ-014 | P2 | Confirmed (tree/configuration) | Two tracked native binaries; CI rebuilds them but no verified source-to-artifact digest binding. Inventory above. | 00/11 |
| RZ-015 | P2 | Confirmed (configuration gap) | CI uses floating versions, debug packaging, no physical topology or release signing; checked-in artifacts lack verified reproducibility. | 00/11 |

## Baseline gate state

- Pinned source and original audit traceability: established at L0.
- RZ-001 and RZ-002 deterministic regressions: NOT RUN.
- Raw historical logs and archive contents: NOT REVIEWED; preserve promptly if available.
- Clean build reproducibility, fresh advisories and provenance: NOT RUN.
- Hardware inventory, device performance and RF results: BLOCKED (no connected test devices or approved matrix provided).
- Scope, targets and waiver approval: PENDING owner decision.
- Phase 00: IMPLEMENTING. Phase 01: NOT_STARTED. Production release: NO-GO.
