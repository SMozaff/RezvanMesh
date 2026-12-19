# RezvanMesh — Master Development Plan

> **From engineering beta to a verified, secure, decentralized offline communication platform.**

| Document control | Value |
|---|---|
| Repository | [SMozaff/RezvanMesh](https://github.com/SMozaff/RezvanMesh) |
| Recommended repository path | `docs/MASTER_DEVELOPMENT_PLAN.md` |
| Revision | 1.0 — proposed engineering baseline |
| Date | 2026-12-16 |
| Audited branch | `main` |
| Audited commit | [`6b0dcd4c6bb8d63b4c0ebfd76a2cbe145a216130`](https://github.com/SMozaff/RezvanMesh/commit/6b0dcd4c6bb8d63b4c0ebfd76a2cbe145a216130) |
| Current classification | Engineering beta; not production-qualified |
| Program status | Phase 00 initiated; scope and gates pending review |

## Table of contents

- [1. Mission and product scope](#1-mission-and-product-scope)
- [2. Baseline assessment](#2-baseline-assessment)
- [3. Target architecture](#3-target-architecture)
- [4. Development principles](#4-development-principles)
- [5. Phase roadmap](#5-phase-roadmap)
- [6. Detailed phase specifications](#6-detailed-phase-specifications)
- [7. Audit remediation traceability](#7-audit-remediation-traceability)
- [8. Dependencies and parallel workstreams](#8-dependencies-and-parallel-workstreams)
- [9. Verification and qualification strategy](#9-verification-and-qualification-strategy)
- [10. Autonomous engineering execution](#10-autonomous-engineering-execution)
- [11. Repository governance](#11-repository-governance)
- [12. Progress and phase gates](#12-progress-and-phase-gates)
- [13. Production acceptance criteria](#13-production-acceptance-criteria)
- [14. Risks and open decisions](#14-risks-and-open-decisions)
- [15. Immediate next action](#15-immediate-next-action)

## 1. Mission and product scope

Complete RezvanMesh as a secure, reliable, decentralized Android communication platform capable of operating without internet infrastructure. Preserve the Kotlin/Jetpack Compose application and Rust networking/cryptography foundation. Prefer focused remediation, explicit interfaces and incremental protocol evolution over a wholesale rewrite.

The target product shall support authenticated peer discovery, encrypted direct messaging, real multi-hop routing, authenticated delivery acknowledgements, secure channels, emergency broadcasts, durable offline queues, adaptive BLE and Wi-Fi Direct transport, and truthful network diagnostics. Extended capabilities include voice messages, attachments and identity recovery; their inclusion in the first production release requires an explicit product decision.

The project must not claim guaranteed emergency delivery, anonymity, protection against radio jamming, or security against a compromised operating system. Radio connectivity, recipient receipt and user acknowledgement are distinct conditions.

## 2. Baseline assessment

The preceding static audit identified 15 prioritized findings (2 P0, 8 P1, 5 P2). These are audit hypotheses or source-supported defects, not independently reproduced hardware test results. Phase 00 must reconcile each finding against the pinned source and latest approved baseline.

The exact audited commit had a successful [GitHub Actions workflow](https://github.com/SMozaff/RezvanMesh/actions/runs/36262924333) dated 2026-09-26. Rust tests, formatting, Clippy, cross-compilation, Android JVM tests and debug APK generation reported success. The dependency advisory step was non-blocking; its success conclusion alone is not evidence that no advisories were present. Hardware behavior was not verified in the audit.

| Area | Qualitative audit score / 100 |
|---|---:|
| Technology selection | 90 |
| Architecture and separation | 75 |
| Cryptographic foundations | 80 |
| Code maintainability | 70 |
| Build and CI automation | 75 |
| Local persistence reliability | 55 |
| Protocol correctness | 45 |
| Transport reliability | 45 |
| Multi-hop completeness | 25 |
| Adversarial resilience | 35 |
| Hardware validation evidence | 15 |
| Production readiness | 35 |

The arithmetic mean of the listed scores is **53.75/100 (53.8 rounded)**. These are subjective assessments, not measured compliance, progress percentages or certification.

Current release posture: **GO** for development and controlled engineering validation; **NO-GO** for claims of fully operational multi-hop networking, unrestricted production deployment or reliance on RezvanMesh as the sole means of emergency communication.

## 3. Target architecture

```mermaid
flowchart TD
    UI[Compose UI and application API] --> APP[Application services]
    APP --> JNI[Typed JNI command and event boundary]
    JNI --> MSG[Reliable message engine]
    MSG --> SEC[Security engine: identity, trust, ratchet, group keys]
    MSG --> CTRL[Mesh control plane: discovery, routes, topology]
    SEC --> TRANS[Adaptive transport orchestration]
    CTRL --> TRANS
    TRANS --> BLE[BLE discovery and GATT]
    TRANS --> WIFI[Wi-Fi Direct links]
    INFRA[Persistence, metrics, power, testing] -.-> MSG
    INFRA -.-> SEC
    INFRA -.-> CTRL
    INFRA -.-> TRANS
```

This is a logical target, not a prescribed process/thread layout or a claim that the current implementation already has these boundaries. Phase 00 shall document ownership of each state machine, including which layer owns persistence and scheduling, to avoid duplicate Rust/Kotlin sources of truth.

| Layer | Responsibility |
|---|---|
| Presentation | Compose UI, localization, accessibility, actual application state |
| Application services | Messaging, contacts, channels, emergency, media and lifecycle orchestration |
| JNI boundary | Versioned commands, actions, events, errors and capability negotiation |
| Reliable messaging | Persistent outbox/inbox, stable IDs, retry, ACK processing, deduplication |
| Security engine | Identity, trust, established crypto libraries, authenticated envelopes, key lifecycle |
| Mesh control plane | Remote identity resolution, route discovery, next-hop selection, reconvergence |
| Transport manager | Link capabilities, scheduling, congestion control, backpressure, failover |
| Physical links | BLE advertisements/GATT and Wi-Fi Direct sockets |
| Cross-cutting infrastructure | Durable state, power policy, bounded diagnostics, testing and reproducible builds |

Retain Vodozemac/Olm, Ed25519, X25519, HKDF-SHA256 and XChaCha20-Poly1305 where appropriate; do not design new cryptographic primitives. The threat model and protocol review must determine the correct application of those primitives.

## 4. Development principles

1. Correctness before feature expansion. Repair broken execution paths before relying on them.
2. Define invariants before implementation; treat wire compatibility as an explicit engineering decision.
3. Keep cryptography, routing and logical message semantics transport-independent.
4. Do not equate transport queue acceptance, radio writes and authenticated remote receipt.
5. Bound memory, disk, connections, parsing work, queue depth and retry budgets.
6. Fail closed on security-sensitive storage errors; do not silently replace existing key material.
7. Collect physical-device evidence continuously; simulation and CI cannot replace RF verification.
8. Never fabricate results, hide failing tests, weaken authentication for convenience, or label disabled functionality complete.
9. Preserve existing behavior unless a documented migration, deprecation or approved scope change requires otherwise.
10. Maintain traceability from each requirement and finding to implementation, tests, exact commit and evidence.

## 5. Phase roadmap

Weights are provisional planning weights, not engineering effort estimates or measurements. They total 100%.

| Phase | Name | Weight | Primary exit gate |
|---|---|---:|---|
| 00 | Baseline and engineering governance | 5% | Baseline and defect reproduction accepted |
| 01 | Core correctness and JNI integration | 10% | All native actions handled or explicitly rejected |
| 02 | True decentralized multi-hop networking | 15% | Enforced topology routing and identity resolution verified |
| 03 | Cryptography and security hardening | 12% | Security invariants and regression corpus pass |
| 04 | Reliable messaging and persistence | 10% | Durable delivery and crash recovery verified |
| 05 | Adaptive multi-transport engine | 10% | Cross-transport delivery and failover verified |
| 06 | Channels and emergency communications | 8% | Membership and broadcast policy verified |
| 07 | Voice, attachments and identity recovery | 7% | Enabled extended features qualified |
| 08 | Android lifecycle and power optimization | 5% | Background reliability and energy targets met |
| 09 | UI/UX and product completion | 5% | Truthful state, localization and usability verified |
| 10 | Hardware and adversarial qualification | 9% | Approved physical evidence matrix complete |
| 11 | Production release engineering | 4% | Signed release and all release gates accepted |

## 6. Detailed phase specifications

### Phase 00 — Baseline and engineering governance

**Objective:** Establish an authoritative, reproducible baseline and approved scope before implementation.

- [ ] Pin the source revision, record toolchain versions, supported ABIs, dependency locks and build instructions.
- [ ] Reconcile the audit register with current code; label each finding confirmed, disproved, duplicate, or requiring evidence.
- [ ] Reproduce discarded native actions using a failing regression fixture. Inspect route/key discovery with an enforced simulated topology; distinguish lack of tests from actual defects.
- [ ] Document current and target architecture, state ownership, protocol packet types, byte order, timestamp units, versioning and security invariants.
- [ ] Create product requirements, threat model, architecture decision records and release acceptance criteria.
- [ ] Inventory dependencies and packaged native binaries; define blocking CI and advisory-exception policy.
- [ ] Establish reproducible build/test commands, deterministic topology fixtures, evidence schema and baseline measurements where hardware is available.
- [ ] Define device matrix, budget, scope decisions, benchmark methodology, and owner-approved targets.

**Deliverables:** Baseline audit, defect register, canonical specifications, test harness, CI policy and phase closure report.

**Exit gate:** Reproducible baseline, traceable audit findings and approved scope/requirements. Missing physical measurements remain explicitly blocked; no invented results or substitution of host results for device evidence. A scoped waiver may defer nonessential measurements, not mandatory release criteria.

### Phase 01 — Core correctness and JNI integration

**Objective:** Restore the end-to-end execution contract between the Rust core and Android service.

- [ ] Define typed native actions, a single validated decoder and a unified execution pipeline for incoming packets, ticks, commands, diagnostics, UI notifications and ACKs.
- [ ] Ensure mixed action batches execute all supported actions and report malformed/unknown types without silent loss.
- [ ] Correct timestamp units across Rust, JNI, repositories, database and UI; define migration behavior for existing data.
- [ ] Audit JNI handle lifecycle, concurrency, destruction, serialization and error propagation.
- [ ] Correct BLE fragmentation limits and queue capacity mismatch; queue complete logical packets and stream fragments under bounded budgets.
- [ ] Distinguish local acceptance from asynchronous transmission outcomes; propagate failures and cancellation.
- [ ] Add regression tests for RZ-001, RZ-011, RZ-012 and relevant portions of RZ-009. Begin real two-device smoke tests.

**Exit gate:** Mixed transport/UI/ACK batches verified through the Android execution path. Supported packet boundaries, timestamp conversions and lifecycle tests pass; no silently dropped valid actions. Physical smoke-test evidence recorded when required by the approved gate.

### Phase 02 — True decentralized multi-hop networking

**Objective:** Establish genuine remote-node discovery and forwarding across nodes outside direct radio range.

- [ ] Select and document a routing protocol suited to intermittently connected mobile meshes; justify route metrics, advertisements and convergence strategy.
- [ ] Establish authenticated remote originator and public-key discovery, session establishment, next-hop binding and forwarding.
- [ ] Implement route aging, alternate routes, partition/rejoin, mobility and reconvergence behavior.
- [ ] Define immutable authenticated content and validated forwarding metadata; enforce bounded hop budgets and loop prevention.
- [ ] Define bounded store-and-forward behavior for unavailable routes, coordinated with the durable outbox in Phase 04.
- [ ] Add deterministic linear, ring, star and partitioned topology tests using the actual protocol engine; verify intermediate relay execution through Android.
- [ ] Run enforced 3-node and 5-node physical topologies, demonstrating that endpoint devices cannot connect directly.

**Exit gate:** Remote identity resolution, end-to-end message and ACK delivery, loop prevention, route expiration and reconvergence are demonstrated on approved topologies. Do not claim physical multi-hop completion when only simulation is available.

### Phase 03 — Cryptography and security hardening

**Objective:** Resolve protocol trust and security-state weaknesses without replacing established primitives unnecessarily.

- [ ] Finalize threat model: untrusted local peers, compromised members, metadata exposure, replay, resource exhaustion, storage failures and explicit out-of-scope threats.
- [ ] Separate discovery hints from authenticated routing information and individual identity verification from shared group authentication.
- [ ] Harden signed envelopes, key-announcement validation, recipient/context binding, version negotiation and session identity handling.
- [ ] Introduce bounded replay windows, per-peer/global limits, admission and rate controls; authenticate before modifying trusted replay state.
- [ ] Validate signed-packet forwarding semantics and real hop-budget enforcement with Phase 02.
- [ ] Define secure channel key lifecycle, rotation, membership revocation and trust semantics; complete feature integration in Phase 06.
- [ ] Harden key persistence and corruption handling; check storage commit results, lengths and failure reporting.
- [ ] Limit Wi-Fi sockets, worker count, idle time, ingress traffic and parsing budgets; verify listening-interface policy.
- [ ] Minimize and redact diagnostic metadata; define log retention and export consent.
- [ ] Add parser fuzzing, known-answer and negative tests; enforce blocking advisory checks with reviewed exceptions.

**Exit gate:** Security requirements traced to tests; no unresolved P0/P1 security findings in scope. Review protocol changes independently before adopting them; production still requires independent security assessment.

### Phase 04 — Reliable messaging and durable persistence

**Objective:** Prevent silent message loss, incorrect acknowledgement state and unsafe state rollback.

```mermaid
flowchart TD
    CREATE[Create stable message ID] --> STORE[Persist outbox record]
    STORE --> SEND[Schedule transmission]
    SEND --> WAIT[Await authenticated remote receipt]
    WAIT -->|Valid ACK| CONF[Remote receipt confirmed]
    WAIT -->|Timeout / link failure| RETRY{Retry budget and expiry}
    RETRY -->|Eligible| SEND
    RETRY -->|Exhausted| FAIL[Explicit failed or expired state]
```

- [ ] Define durable message, attempt and receipt records with explicit state transitions and correlation IDs.
- [ ] Implement bounded retry with backoff, expiry, priority, cancellation and restart recovery.
- [ ] Ensure ACK processing validates sender, recipient and message ID; duplicates must not create duplicate UI messages.
- [ ] Coordinate receiver persistence and acknowledgement issuance; handle duplicate deliveries idempotently.
- [ ] Design transactional cryptographic-state persistence, preventing unsafe rollback across crashes and concurrent writes.
- [ ] Distinguish missing state, corruption and key failure; preserve recoverable data rather than silently replacing it.
- [ ] Test database migrations, interrupted writes, abrupt process death, restart, power loss, queue exhaustion and offline/online transitions.

**Exit gate:** No silent message loss, false receipt confirmation or duplicate user-visible messages in the approved fault-injection corpus; durable state and explicit recovery paths verified.

### Phase 05 — Adaptive multi-transport engine

**Objective:** Unify BLE and Wi-Fi Direct behind a capability-aware, measured transport abstraction.

- [ ] Define link lifecycle, peer identity mapping, delivery outcomes, capacity, MTU, cost and availability contracts.
- [ ] Decouple logical routing and message semantics from physical link selection.
- [ ] Complete Wi-Fi Direct discovery/link/forwarding support consistent with approved independent mesh requirements.
- [ ] Implement automatic selection using measured quality, payload size, connection setup cost, peer capabilities, congestion, battery and priority.
- [ ] Implement bounded scheduling, backpressure, cancellation, failover and duplicate-safe cross-transport retries.
- [ ] Qualify BLE-only, Wi-Fi-only where supported, and mixed paths; measure setup latency, throughput, energy and fallback behavior.

| Traffic class | Candidate policy (subject to benchmarks) |
|---|---|
| Discovery/control | Prefer low-overhead available links |
| Short messages | Use reliable, available link with acceptable latency |
| Voice/attachments | Prefer higher-throughput links where available |
| Emergency | Priority within bounded congestion and resource policy |
| No suitable link | Persist/defer within expiry and retry budgets |

**Exit gate:** Verified transport switching, cross-transport forwarding and recovery without silent loss or duplicate presentation. No transport is advertised as independently multi-hop until proven.

### Phase 06 — Channels and emergency communications

**Objective:** Complete higher-level communication workflows using the hardened core and reliable transport.

- [ ] Define public/private channel semantics, discovery, invitations, membership authority, key distribution and synchronization.
- [ ] Implement rotation, revocation and rejoin behavior; document that revocation cannot erase previously received keys/messages.
- [ ] Define authenticated emergency broadcast envelopes, confidentiality policy, TTL/expiry, deduplication, priority and abuse limits.
- [ ] Distinguish local broadcast acceptance, observed propagation and confirmed recipient receipt in UI and diagnostics.
- [ ] Verify channel create/join/leave/restart, unauthorized access rejection, partition/rejoin and emergency propagation under congestion and topology changes.

**Exit gate:** Approved channel security policy and emergency behavior pass positive, negative, topology and congestion tests. No guarantee of emergency delivery is implied.

### Phase 07 — Voice, attachments and identity recovery

**Objective:** Complete approved extended functionality without bypassing the core security and delivery infrastructure.

- [ ] Confirm which features are mandatory for v1.0; defer others explicitly and keep their entry points disabled or clearly unavailable.
- [ ] Implement voice recording, supported encoding, authenticated transmission, storage and playback.
- [ ] Implement bounded attachment chunking, integrity verification, resumable transfer, cancellation and safe file handling.
- [ ] Implement image compression, thumbnails and private storage if included.
- [ ] Define encrypted identity recovery or migration with explicit user authorization, backup threat model, restoration checks and compatibility.
- [ ] Complete QR contact verification and encrypted data export/retention workflows as approved.
- [ ] Test corruption, interruption, replay, oversize payloads, resource limits and unauthorized access.

**Exit gate:** Every enabled feature passes its security, reliability, storage and failure tests. Deferred features are not presented as functional or counted as completed capabilities.

### Phase 08 — Android lifecycle and power optimization

**Objective:** Maintain predictable behavior within Android and OEM background-execution restrictions.

- [ ] Define service lifecycle, permissions, foreground notification, reconnect and restart behavior.
- [ ] Implement adaptive scan/advertising duty cycles, appropriate wake-lock handling and resource cleanup.
- [ ] Define normal, active, power-saving, standby and bounded emergency-priority policies; tune from measurements, not assumed energy percentages.
- [ ] Validate Doze, screen-off, battery saver, Bluetooth/Wi-Fi toggles, process death, reboot, permission revocation and OEM restrictions.
- [ ] Measure active and standby battery consumption, latency/availability tradeoffs and thermal behavior across representative devices.
- [ ] Clearly document cases where Android prevents automatic recovery (including force-stop restrictions).

**Exit gate:** Approved energy and background-reliability targets met across the device matrix; lifecycle limitations surfaced truthfully.

### Phase 09 — UI/UX and product completion

**Objective:** Deliver a cohesive interface that reflects actual system state.

| Screen | Required behavior |
|---|---|
| Home | Real connectivity and network health |
| Chats | Accurate message state, retry, pending and expiry indicators |
| Network | Reachable peers, topology and measured link status; no fabricated data |
| Channels | Membership, key/sync state and access errors |
| Emergency | Explicit priority and propagation/receipt limitations |
| Contacts | Identity verification and trust status |
| Settings | Transport, privacy, power and approved recovery controls |
| Diagnostics | Actual operational metrics, redacted export and error context |
| Onboarding | Permission rationale, identity creation and recovery choices |

- [ ] Complete localization including Persian and Arabic RTL, with supported languages inventoried in Phase 00.
- [ ] Provide accessibility semantics, scalable text, contrast, responsive layouts and reduced-motion behavior.
- [ ] Use meaningful state-driven animations; implement loading, empty, offline, failure and permission-denied states.
- [ ] Conduct workflow, accessibility and usability tests; remove or label unsupported features.

**Exit gate:** All enabled user workflows pass acceptance testing; indicators reflect real application state; no critical accessibility or localization issues remain in scope.

### Phase 10 — Hardware and adversarial qualification

**Objective:** Consolidate continuous physical verification into formal production qualification.

- [ ] Qualify 2-, 3-, 5-, 10-node and larger feasible topologies according to approved scope; use enforced radio isolation for relay tests.
- [ ] Exercise linear, star, ring, distributed, partitioned and mobile networks.
- [ ] Measure delivery, latency, throughput, convergence, memory, CPU, battery, thermal behavior and queue pressure.
- [ ] Test interference, weak links, controlled packet loss, disconnect/reconnect, mixed transports and changing topology.
- [ ] Run process death, restart, reboot, database upgrades, permission changes and long-running soak tests.
- [ ] Run adversarial parser, authentication, replay and resource-budget regression tests in an authorized test environment.
- [ ] Record raw logs, device/OS versions, exact APK hashes, topology proof, test conditions, sample sizes and failures.

**Exit gate:** Approved physical and adversarial qualification matrix complete, with evidence traceable to the candidate commit. Missing equipment or failed tests block mandatory criteria, not merely documentation closure.

### Phase 11 — Production release engineering

**Objective:** Produce a reproducible, signed, supportable release.

- [ ] Pin build tools and dependencies; eliminate stale native binary packaging and verify source-to-binary provenance.
- [ ] Enable mandatory release lint/tests and dependency/advisory checks; produce SBOM and artifact integrity metadata.
- [ ] Establish signing-key management, controlled release pipeline, versioning and rollback/upgrade policy.
- [ ] Perform independent security assessment; remediate or explicitly defer only risks permitted by release policy.
- [ ] Validate database and wire-protocol migrations and release builds on supported devices.
- [ ] Complete user, developer, protocol, privacy and limitations documentation.
- [ ] Publish changelog, vulnerability reporting process, supported-version policy and release evidence bundle.

**Exit gate:** All mandatory criteria in Section 13 accepted against the same signed release candidate. Any post-qualification change requires impact analysis and relevant requalification.

## 7. Audit remediation traceability

All paths below refer to the [audited revision](https://github.com/SMozaff/RezvanMesh/tree/6b0dcd4c6bb8d63b4c0ebfd76a2cbe145a216130). Abbreviated paths `A/` = `android/app/src/main/java/com/rezvani/mesh/`; `R/` = `rust/rezvan-core/src/`. Findings must be reproduced or reconciled before closure.

| ID | Priority | Finding | Primary phase | Source evidence |
|---|---|---|---|---|
| RZ-001 | P0 | Incoming native relay actions discarded by Android | 01 | `A/radio/RezvanRadioService.kt:411–479`, `R/lib.rs:235–254`, `R/engine.rs:406–448` |
| RZ-002 | P0 | Remote route/key discovery incomplete | 02 | `R/engine.rs:110–157,374–409`, `R/routing.rs:400–466` |
| RZ-003 | P1 | Shared beacon trust does not establish individual identity | 03 | `R/session.rs:408–423`, `R/engine.rs:715–769` |
| RZ-004 | P1 | Signed relay TTL not decremented | 02/03 | `R/engine.rs:478–506` |
| RZ-005 | P1 | Insufficient bounds on replay and peer state | 03 | `R/routing.rs:157–162,489–572`, `R/session.rs:431–465` |
| RZ-006 | P1 | Cryptographic state durability gap | 04 | `A/radio/RezvanRadioService.kt:357–409`, `R/lib.rs:183–215` |
| RZ-007 | P1 | Secure storage commit/corruption handling | 03/04 | `A/data/DbKeyProvider.kt:38–59`, `A/backup/IdentityBackupHelper.kt:26–41` |
| RZ-008 | P1 | Wi-Fi socket resource exhaustion exposure | 03/05 | `A/radio/RadioControllerImpl.kt:928–982` |
| RZ-009 | P1 | Incomplete durable message delivery workflow | 01/04 | `A/ui/viewmodel/ChatDetailViewModel.kt:50–132`, `A/radio/BlePacketSender.kt:171–275` |
| RZ-010 | P1 | Advisory scan non-blocking | 00/03 | `.github/workflows/ci.yml:126–160` |
| RZ-011 | P2 | Inconsistent timestamp units | 01 | `A/radio/RezvanRadioService.kt:416`, `R/engine.rs:535–552` |
| RZ-012 | P2 | BLE packet/queue capacity mismatch | 01 | `A/radio/BleFragmenter.kt:49–84`, `A/radio/BlePacketSender.kt:60–138` |
| RZ-013 | P2 | Diagnostic metadata exposure | 03 | `A/utils/DiagLogger.kt` |
| RZ-014 | P2 | Checked-in native binaries and provenance risk | 00/11 | `android/app/src/main/jniLibs/`, `android/app/build.gradle.kts:132–149` |
| RZ-015 | P2 | Release validation and reproducibility gaps | 00/11 | `.github/workflows/ci.yml`, `android/app/build.gradle.kts` |

## 8. Dependencies and parallel workstreams

```mermaid
flowchart LR
    P00[00 Baseline] --> P01[01 Core]
    P01 --> P02[02 Routing]
    P02 --> P03[03 Security]
    P03 --> P04[04 Durability]
    P04 --> P05[05 Transport]
    P05 --> P06[06 Channels / emergency]
    P06 --> P07[07 Extended features]
    P07 --> P08[08 Lifecycle]
    P08 --> P09[09 UI/UX]
    P09 --> P10[10 Qualification]
    P10 --> P11[11 Release]
```

The diagram represents primary closure order, not a prohibition on parallel design and independent fixes. Security requirements must inform routing design before Phase 02 implementation; immediately actionable security defects should be fixed earlier where feasible. Power/lifecycle verification and hardware testing start in Phase 01, while UI contracts and documentation evolve alongside each subsystem. Do not depend on unapproved predecessor interfaces or claim dependent features closed while mandatory predecessor gates remain unresolved.

| Continuous workstream | Start | Responsibility |
|---|---|---|
| Threat modelling and security review | 00 | Every protocol and state change |
| Regression testing and CI | 00 | Every pull request |
| Physical device smoke testing | 01 | Every relevant transport/lifecycle change |
| Performance and energy measurement | 00/01 | Establish baseline; track regressions |
| Documentation and ADRs | 00 | Update alongside code |
| UI accessibility and localization | 01 | Verify features as enabled |
| Supply-chain integrity | 00 | Maintain through release |

## 9. Verification and qualification strategy

### Evidence levels

| Level | Evidence | What it establishes |
|---|---|---|
| L0 | Static inspection | Source-level reasoning and candidate defects |
| L1 | Rust unit/property/fuzz tests | Defined protocol and engine invariants under test |
| L2 | Android JVM/instrumentation/JNI tests | Application and native integration behavior in tested environment |
| L3 | Deterministic network simulation | Logical topology behavior and controlled failure cases |
| L4 | Physical Android RF tests | Actual radio and lifecycle behavior under recorded conditions |
| L5 | Release qualification and independent review | Evidence for approved production claims and release criteria |

Evidence levels complement one another. A higher-level passing test does not erase a failing lower-level invariant. A host or emulator result is never a substitute for missing physical RF evidence.

### Evidence record

Every test/benchmark record shall contain: unique case ID, linked requirement/finding, exact commit and artifact SHA-256, toolchain/device/OS versions, environment and topology, seed where applicable, command/procedure, expected result, observed result, raw artifact references, pass/fail/blocked status, timestamp, and known limitations.

### Reproducible baseline commands

Run from the appropriate working directory using approved pinned toolchains. These commands reflect the audited CI structure; Phase 00 must verify them and add missing gates.

```sh
cd rust
cargo fmt --all -- --check
cargo clippy --workspace --all-targets --locked -- -D warnings
cargo test --workspace --locked
cargo audit
cd ..
# Build approved Android native targets before Gradle packaging.
./gradlew :android:app:testDebugUnitTest --stacktrace
./gradlew assembleDebug --stacktrace
```

Add instrumentation, fuzzing, migration, release and hardware commands after establishing their actual harnesses. Do not present placeholder scripts as working tests.

### Physical test matrix

| Dimension | Cases |
|---|---|
| Node count/topology | 2, 3, 5, 10 and larger feasible counts; linear, ring, star, distributed |
| Mobility | Moving nodes, route interruption, reconvergence, partition and rejoin |
| Transport | BLE-only, Wi-Fi Direct where supported, mixed paths and failover |
| Android | Approved API levels, OEMs, ABIs, permissions and background policies |
| Lifecycle | Screen-off, Doze, battery saver, process death, reboot, force-stop limitations |
| Load | Concurrent messages, attachment traffic, queue saturation, controlled packet loss |
| Security | Authentication failures, replay, malformed data, bounded resource use |
| Endurance | Extended active/idle cycles, memory, battery and thermal measurement |

## 10. Autonomous engineering execution

Each phase shall receive its own detailed **Autonomous Engineering Execution Specification** derived from this master plan, scoped to a verified repository state. This document governs the program; it is not permission to make unrelated changes or bypass user/repository controls.

### Standard execution cycle

1. **Inspect:** Identify the current branch/commit, existing PRs, prior evidence, relevant code and documented constraints.
2. **Plan:** Map work packages to concrete files, interface contracts, test cases, risks and dependencies; preserve working features.
3. **Implement:** Use a dedicated branch and focused commits. Add regression tests and update docs with the implementation.
4. **Verify:** Execute relevant unit, integration, security and regression suites. Diagnose failures instead of suppressing them.
5. **Measure:** Capture raw evidence with exact-commit provenance. Report missing hardware/tool access as blocked.
6. **Review:** Compare results with every acceptance criterion; inspect security, compatibility, resource bounds and unintended changes.
7. **Integrate:** Open or update a PR with evidence, obtain required review, and merge only through authorized repository controls.
8. **Close:** Publish a closure report and assess all exit gates before dependent work proceeds.

### Required phase specification sections

- Mission, scope, non-goals and prerequisites.
- Baseline commit and inherited findings.
- Architecture decisions and affected modules.
- Functional, security and performance requirements with stable IDs.
- Implementation work packages and dependency ordering.
- Required tests, evidence schema and quantitative acceptance criteria.
- Migration, compatibility and rollback plan.
- Definition of done, blockers, prohibited shortcuts and closure-report format.

### Phase closure report template

```markdown
# Phase NN — Closure Report
- Status: PASS | BLOCKED | FAIL
- Baseline commit:
- Candidate / merged commit:
- PR(s):
- Scope completed:
- Requirements and findings closed:
- Required checks and exact evidence references:
- Physical-device evidence and limitations:
- Regressions or residual risks:
- Deferred scope / approved exceptions:
- Exit-gate decision and reviewer:
- Next eligible phase:
```

A successful PR, completed implementation or green CI alone is not sufficient to close a phase with unmet acceptance criteria.

## 11. Repository governance

Proposed repository structure (existing files should be reconciled, not blindly overwritten):

```text
RezvanMesh/
├── docs/
│   ├── MASTER_DEVELOPMENT_PLAN.md
│   ├── PRODUCT_REQUIREMENTS.md
│   ├── TARGET_ARCHITECTURE.md
│   ├── THREAT_MODEL.md
│   ├── PROTOCOL_SPECIFICATION.md
│   ├── RELEASE_ACCEPTANCE_CRITERIA.md
│   ├── architecture/decisions/
│   ├── audits/BASELINE_AUDIT.md
│   ├── phases/PHASE_00.md ... PHASE_11.md
│   └── verification/
│       ├── benchmarks/
│       ├── security/
│       ├── hardware/
│       └── evidence/
├── rust/
├── android/
├── integration-tests/
├── fuzz/
├── scripts/
└── .github/workflows/
```

Create a milestone for each phase, a traceable issue per independently verifiable work package, and dedicated implementation branches. Suggested naming: `phase-00/baseline-and-governance`, `phase-01/core-jni-correctness`, etc. Reuse an existing appropriate branch or PR rather than duplicating active work. Protect the main branch with required checks and review rules where repository policy permits.

Every PR should identify phase and requirement IDs, baseline, changes, tests and results, compatibility impact, security impact, unresolved limitations, and evidence references. Keep secrets, private messages, production signing keys and sensitive raw diagnostics out of committed artifacts.

## 12. Progress and phase gates

Use distinct states: `NOT_STARTED`, `IMPLEMENTING`, `TESTING`, `GATE_REVIEW`, `PASS`, `BLOCKED`, `FAIL`. A phase can be blocked even if its implementation is finished. Only `PASS` represents formal closure.

| Phase | Weight | Status | Closure evidence |
|---|---:|---|---|
| 00 | 5% | IMPLEMENTING | [Phase 00 execution specification](phases/PHASE_00.md) |
| 01 | 10% | NOT_STARTED | — |
| 02 | 15% | NOT_STARTED | — |
| 03 | 12% | NOT_STARTED | — |
| 04 | 10% | NOT_STARTED | — |
| 05 | 10% | NOT_STARTED | — |
| 06 | 8% | NOT_STARTED | — |
| 07 | 7% | PASS | [Phase 07 closure: software CI passed; physical qualification deferred by owner](phases/PHASE_07_CLOSURE.md) |
| 08 | 5% | IMPLEMENTING | [Phase 08 implementation and remaining work](phases/PHASE_08_IMPLEMENTATION.md) |
| 09 | 5% | NOT_STARTED | — |
| 10 | 9% | NOT_STARTED | — |
| 11 | 4% | NOT_STARTED | — |

`NOT_STARTED` refers to this proposed remediation program, not the absence of existing implementation. Reconcile statuses during Phase 00.

Formal closure progress = sum of weights for phases with approved `PASS` status. Optional planning progress may use 0/25/60/90/100% for not started/implementing/testing/gate review/pass; blocked or failed phases must retain their explicit state and must never be treated as closed. Planning percentages are estimates, not measured completeness. The initial proposed program closure progress is 0%; the separate audit maturity score is 53.8/100.

## 13. Production acceptance criteria

The following thresholds are **proposed**, pending owner approval and Phase 00 measurement design. Define sample sizes, topology, delivery window, payload sizes, RF conditions, operating modes, denominator and confidence criteria before evaluating the rates. Missing measurements are not passes.

| Metric | Proposed target |
|---|---|
| Unresolved P0/P1 findings in release scope | 0 |
| Direct delivery under approved controlled conditions | ≥99.5% |
| Controlled multi-hop delivery | ≥99% |
| Incorrect receipt confirmations in test corpus | 0 |
| Duplicate messages presented to users in test corpus | 0 |
| Unauthorized message acceptance in security corpus | 0 |
| Parser crashes in defined fuzz campaign | 0 |
| Continuous operational soak | ≥72 hours under defined workload |
| Required signed release build runs | 100% successful |
| Unapproved high/critical dependency vulnerabilities | 0 |
| Battery, latency, throughput and resource ceilings | Set and approve in Phase 00 |

### Final release checklist

- [ ] All mandatory phases closed against accepted evidence.
- [ ] Architecture and wire protocol documented and compatible or migrated.
- [ ] No unresolved P0/P1 defects in release scope.
- [ ] Authenticated remote discovery, routing and direct/relayed delivery proven.
- [ ] Approved transport selection, backpressure and failover validated.
- [ ] Durable storage, restart and crash recovery verified.
- [ ] Security and privacy controls verified and independently reviewed.
- [ ] Real-device hardware/OEM qualification matrix completed.
- [ ] All enabled product features and UI claims supported by evidence.
- [ ] Signed reproducible build, SBOM, artifact integrity and upgrade path verified.
- [ ] User/developer documentation and support/security reporting process published.
- [ ] Release approval recorded for the exact candidate artifact.

## 14. Risks and open decisions

| Risk / decision | Required resolution |
|---|---|
| Physical devices and RF test environment unavailable | Establish hardware access; mark dependent evidence blocked until obtained |
| Routing architecture/protocol choice | Approve ADR with requirements and deterministic test results |
| Wire-format compatibility | Decide supported versions and migration/negotiation policy |
| First release scope | Decide whether voice, attachments and identity recovery are mandatory or deferred |
| Supported hardware | Approve Android API/OEM/ABI and topology matrix |
| Performance requirements | Approve measurement conditions and thresholds, including energy budget |
| Cryptographic trust and group membership policy | Approve threat model, independent review and security invariants |
| Storage migration and recovery | Define behavior for corruption, key loss and incompatible databases |
| Supply-chain/signing ownership | Assign release authority, signing management and independent security reviewer |
| Project staffing and schedule | Estimate only after scope, hardware and baseline are established |

This plan is based on a targeted read-only audit, not a full independent source review, penetration test, fresh build, dependency database scan or physical-device campaign. Phase 00 must verify current repository state before execution. No hardware results, phase closure, delivery metrics or release certification are asserted here.

## 15. Immediate next action

Adopt this document as the proposed canonical `docs/MASTER_DEVELOPMENT_PLAN.md`. Create the detailed **Phase 00 — Baseline and Engineering Governance Autonomous Engineering Execution Specification**, reconcile the audit at the pinned baseline, establish evidence infrastructure, reproduce RZ-001 and RZ-002, and approve release scope and acceptance criteria. Do not proceed to dependent feature implementation before its prerequisites have been satisfied.

---

**Program outcome:** A verified, maintainable and security-reviewed offline communication platform whose capabilities and limitations are demonstrated by traceable evidence rather than inferred from feature presence or green CI alone.
