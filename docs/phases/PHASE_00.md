# Phase 00 — Baseline and Engineering Governance

## Autonomous engineering execution specification

| Control | Value |
|---|---|
| Repository | SMozaff/RezvanMesh |
| Baseline | `6b0dcd4c6bb8d63b4c0ebfd76a2cbe145a216130` |
| Branch | `phase-00/baseline-and-governance` |
| Initiated | 2026-12-17 |
| State | IMPLEMENTING — not closed |
| Parent plan | [Master development plan](../MASTER_DEVELOPMENT_PLAN.md) |
| Current audit | [Baseline audit](../audits/BASELINE_AUDIT.md) |
| Baseline contracts | [Architecture and protocol snapshot](PHASE_00_BASELINE_CONTRACTS.md) |
| Evidence | [Evidence policy](../verification/PHASE_00_EVIDENCE.md) |
| Next phase | Phase 01 held until a reviewed PASS |
| Owner decisions | [Recorded scope and narrow hardware deferral](PHASE_00_OWNER_DECISIONS.md) |

## Mission and boundaries

Create a reproducible engineering baseline, confirm or refute the prior audit, and establish approved requirements and measurable gates before core fixes. Retain Kotlin/Compose, Rust and existing maintained cryptographic primitives. Preserve Gate 1 ACK behavior and existing release limitations. Do not rewrite the routing engine, alter cryptographic protocols, enable voice/recovery, change native binaries, publish releases, weaken authentication, or mark failures as passing in this phase. The kickoff commit contained documentation only. A subsequent behavior-preserving receive-dispatch extraction and characterization harness enable baseline execution; no transport or routing fix is included.

## Work packages

| ID | Work and concrete outputs | Exit evidence | Kickoff |
|---|---|---|---|
| P00-W01 | Pin source; inventory toolchains, dependency locks, ABI, CI and artifacts. Record clean checkout and exact hashes. | Ledger, pinned version manifest, historical CI metadata, fresh build logs and artifact hashes | Source/metadata done; build not run |
| P00-W02 | Review 15 audit findings; implement failing RZ-001/RZ-002 tests without changing production behavior. | L0 register and named real-path failing regression reports, or approved refutation | Source register done; characterization tests submitted, CI pending |
| P00-W03 | Document actual architecture, packet/action contracts, timestamp and state ownership. Resolve deviations with code; draft target contracts and ADRs. | Reviewed architecture and wire/state spec and compatibility decisions | Snapshot drafted; review pending |
| P00-W04 | Draft product requirements, threat model, scope and release gates, then obtain explicit owner approval. | Signed-off decisions and linked tests | Proposed; approval pending |
| P00-W05 | Establish deterministic fixtures, raw evidence capture and exact-commit clean builds; validate shell commands and harness. | Re-runnable fixture, environment manifest, CI artifacts and evidence records | Not run |
| P00-W06 | Make required CI checks effective; pin toolchain and action revisions, lock dependencies, enforce advisory policy, generate provenance; do not silently allow failures. | CI configuration, reviewed exceptions, fresh positive/negative check evidence | Not implemented |
| P00-W07 | Approve physical-device matrix and test budget; capture initial smoke/benchmark results if available; publish gate review. | Hardware records or explicit blocked test and approved scoped waiver where allowed; closure report | Hardware access and decisions pending |

Work order: W01 → W02/W03/W04 (these can be independently designed) → W05/W06 → W07 → gate review. W04 owner approval is required before accepting scope/performance or hardware deferral. No dependent feature implementation is authorized merely by opening this PR.

## Test contracts

| Test ID | Requirement / finding | Procedure and expected result |
|---|---|---|
| P00-T01 | RZ-001, native action contract | Deliver a native-serialized batch containing a relay SendBlePacket plus a valid NotifyUi and/or MessageAcknowledged to the actual Android receive path with a recording RadioController. Verify each supported action is consumed once and matching destination/payload preserved. Baseline source predicts missing transport call; record real failing test, not a grep proxy. Include unknown/truncated frame, empty frame and mixed action ordering cases. |
| P00-T02 | RZ-002, decentralized discovery | Run three real MeshEngine instances with deterministic A↔B↔C adjacency; prevent A↔C in both directions. Drive normal ticks, advertisement/key/OGM actions and packet delivery only on permitted edges. Never manually seed routes/peer keys or inject verified flags. Verify A learns C's identity/route through B, exchanges encrypted message and authenticated ACK, and records intermediate actions. Baseline prediction: incomplete remote identity/routing. Capture exact stage of failure rather than assuming it. Include direct A↔B positive control. |
| P00-T03 | RZ-010 | Run current advisory scan against locked dependency graph; preserve output, audit DB revision/date, cargo-audit version and exit code. Validate required-check behavior on a safe synthetic failing input or isolated test workflow. A green non-blocking check is insufficient. |
| P00-T04 | RZ-014/015 | Build Rust and Android in two clean environments from pinned source and toolchain manifest; compare unsigned APK/native library SHA-256. If nondeterminism remains, retain both digests and investigate without promising bit-for-bit equivalence. |
| P00-T05 | RZ-011/012 | Golden fixtures cover timestamp ms vs µs and min/default/max negotiated MTU with packet-size/fragment-count/queue boundaries. Record fixture data, expectations and observed rejection. Fixing behavior belongs to Phase 01. |
| P00-T06 | Hardware baseline | If dedicated devices available, record two-node discovery/direct send/ACK, reconnect, screen-off, RSSI, latency and loss. Keep result separate from host/emulator evidence. Do not clear personal app data. |
| P00-T07 | Governance | Verify status schema rejects PASS without exact SHA, command, actual observation, evidence references, and mandatory scope/review decisions; verify failing checks block merge subject to owner-approved repository policy. |

Tests P00-T01/T02 that intentionally fail on baseline belong to an explicit characterization suite with the expected-failure reason preserved and exact matching failure verified. They must not be masked as ordinary passing product tests. In subsequent remediation phases promote to mandatory passing functional checks. Unexpected success requires investigation rather than forcing failure. Existing green tests remain mandatory; never delete or weaken them.

## Requirements and decision record (proposed)

| ID | Requirement | Acceptance |
|---|---|---|
| REQ-00-01 | Exact-commit traceability | All executed tests reference commit, artifact digests, environment, commands, observed result and raw evidence |
| REQ-00-02 | Source correctness baseline | RZ-001/RZ-002 reproduced or refuted using actual production paths and an evidence-backed classification of all 15 findings |
| REQ-00-03 | Build reproducibility | Pin Rust, NDK, cargo-ndk, cargo-audit, JDK distribution/patch, Gradle wrapper checksum and immutable action revisions; preserve dependency locks and trusted checksums; document any nondeterminism |
| REQ-00-04 | Truthful receipt | Local queue acceptance ≠ transmission ≠ authenticated remote receipt ≠ user read; maintain immutable correlation ID and correct recipient binding |
| REQ-00-05 | Security | Authenticate remote identity/receipts; enforce bounded resource use and forward budgets; secure key storage; reject malformed inputs without crashing; no unsupported anonymity or guaranteed emergency claim |
| REQ-00-06 | Product scope | Required v1 features, deferred entry points, supported devices and performance conditions recorded and approved |
| REQ-00-07 | Qualification | Approved test matrix, no fabricated evidence, explicitly blocked missing hardware; no unauthorized production deployment |
| REQ-00-08 | Governance | Required build/test/advisory gates and documented review/exception policy; no force-push to main, no merge before review |

### Owner decisions — see recorded approvals

The separate [decision record](PHASE_00_OWNER_DECISIONS.md) captures actual owner selections. The list below remains the original decision checklist; unrecorded decisions remain pending.

- DEC-00-01: v1 scope: propose authenticated direct/multihop messaging, channels, emergency and durable queues as core. Explicitly decide voice, attachments and identity recovery (mandatory/deferred).
- DEC-00-02: supported API/OEM/ABI and available lab devices; propose current API 26+ on ARM only as build compatibility, not qualified support. Identify minimum two, three and five Android devices for test topologies.
- DEC-00-03: approve thresholds and conditions from master plan §13 (direct 99.5%, multi-hop 99%, zero false ACK/duplicates/unauthorized acceptance, parser crash-free corpus, 72h soak as provisional release criteria). Set load, sample count, environment, latency and energy budgets before testing.
- DEC-00-04: approve threat model and independent protocol/security review; select trust, revocation, migration and compatibility policies.
- DEC-00-05: authorize main protection/required checks, exception approver, responsible release signer, hardware budget/runner availability and retention of evidence. No settings have been changed.
- DEC-00-06: approve any narrow Phase 00-only deferral of unavailable nonessential physical benchmark measurement. Mandatory final physical release criteria cannot be waived here.

## Baseline build/test procedure

Run from a clean checkout of the exact source SHA. Record versions and check all supported target artifacts. Do not use checked-in native libraries as evidence of a current source build. Existing CI uses these commands; pin versions discovered from historical logs or approved manifest before claiming reproducibility.

```sh
git rev-parse HEAD
git status --porcelain
rustc -Vv
cargo -V
java -version
./gradlew --version
cargo ndk --version
cargo audit --version
(cd rust && cargo fmt --all -- --check)
(cd rust && cargo clippy --workspace --all-targets --locked -- -D warnings)
(cd rust && cargo test --workspace --locked)
(cd rust && cargo audit)
(cd rust && cargo ndk -t arm64-v8a -t armeabi-v7a -o ../android/app/src/main/jniLibs build --release --locked -p rezvan-core)
./gradlew :android:app:testDebugUnitTest --stacktrace --warning-mode all
./gradlew assembleDebug --stacktrace --warning-mode all
sha256sum android/app/src/main/jniLibs/*/librezvan_core.so android/app/build/outputs/apk/debug/*.apk
```

Record selected NDK source.properties, Runner OS/images, SDK packages, locks and the dependency graph before compiling; cargo-audit, cargo-ndk, SDK/NDK and targets must already be installed using approved versions. These are command specifications, not claims of successful execution at kickoff. Run the existing ADB scripts only on dedicated test devices after confirming their control intents and assertions; they are not topology simulation evidence.

## Compatibility and rollback

Kickoff changes documentation only; no app, database, crypto, protocol or release changes. Keep existing technical documents for history. Future test seams must be test/debug-only and never exported in release builds. Preserve mixed-version policy and test migrations before wire/storage changes. If a Phase 00 workflow changes toolchains, record diffs and reproduce prior behavior; revert focused commit if necessary, never rewrite main history. When evaluating reproducibility, identify generated artifacts and keep builds in clean worktrees.

## Closure checklist

- [x] Pin baseline and verify historical CI metadata.
- [x] Reconcile static audit register and inventory source-tree build configuration.
- [x] Draft execution specification and exact-commit evidence standards.
- [x] Obtain actual baseline characterization evidence for P00-T01/P00-T02 (see verification documents; defects remain unfixed).
- [ ] Complete reviewed product requirements, threat model, architecture/protocol specs and ADRs.
- [ ] Capture fresh build and advisory evidence, lock/pin reproducible environment, prove mandatory gates.
- [ ] Approve exact supported hardware matrix; v1 scope and Phase 00-only physical measurement deferral now explicitly recorded. No devices or physical results available.
- [ ] Publish closure report with exact candidate SHA, evidence links, approvals and residual risk.
- [ ] Review and accept Phase 00 PASS.

Closure status: **NOT CLOSED**. Phase 01 remains NOT_STARTED until all mandatory conditions pass. A green draft PR alone does not close Phase 00.
