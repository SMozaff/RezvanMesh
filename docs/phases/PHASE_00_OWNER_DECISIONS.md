# Phase 00 — Owner decisions and hardware qualification status

Recorded 2026-12-17 from explicit owner selections in the RezvanMesh development conversation. This is a decision record, not a closure or signed release approval.

| Decision | Owner response | Status / limits |
|---|---|---|
| DEC-00-01 v1 scope | Require all currently planned features in v1. | Approved: includes voice, attachments and identity recovery alongside authenticated direct/multihop messaging, channels, emergency and durable queues. Individual acceptance criteria and staged feature sequencing still need review. |
| DEC-00-02 lab availability | No dedicated devices currently available. | Physical measurements blocked. No inference of OEM/API/device capability. API/ABI/OEM support policy remains to be approved. |
| DEC-00-03 provisional release metrics | Approve criteria; finalize measurement conditions before qualification. | Approved: ≥99.5% direct delivery, ≥99% multihop, zero false ACK/duplicates/unauthorized acceptance, crash-free parser corpus and 72-hour soak. Sample count, traffic conditions and latency/energy limits remain open. |
| DEC-00-04 threat-model direction | Approve direction; detailed trust/revocation/migration decisions remain open. | Approved: authenticated identities/receipts, bounded processing, protected keys, malformed input rejection, no guaranteed emergency availability or anonymity, and independent protocol/security review before release. Design decisions still pending. |
| DEC-00-05 main-branch governance | Approve the policy. | Approved policy: passing build/test/advisory checks, review before merge, explicitly documented exceptions. No actual repository settings changed; responsible release signer, exception approver, retention and hardware budget remain open. |
| DEC-00-06 narrow deferral | Yes, approve the Phase 00-only deferral of unavailable physical benchmarks, while preserving all mandatory physical release tests. | Deferral approved for missing Phase 00 physical measurements only. No waiver of eventual release criteria or later phase-specific mandatory hardware gates. |

## Physical qualification backlog (not run)

| Test environment | Required before claiming qualified capability |
|---|---|
| Two dedicated physical Android devices | Direct discovery, authenticated delivery/ACK, reconnect, screen-off, RSSI, latency, loss; upgrade/rollback and storage migration. |
| Three devices in controlled line topology | Real A↔B↔C relay and identity/route convergence with no direct A↔C path; verify end-to-end message and ACK. |
| Five or more devices | Multihop concurrency, topology churn, queue/replay boundaries, stress and soak with approved traffic/energy budget. |
| Supported platform matrix | Exact API/OEM/ABI and Bluetooth/Wi-Fi capability inventory, power/background states, permissions and transport availability. |

No physical test results are recorded. Host topology and JVM tests must never substitute for RF/physical qualification. Once lab devices become available, gather device models, OS/API levels, supported transports and measurements; run scripted tests only on approved dedicated devices.

Remaining detailed decisions: sample conditions and latency/energy budgets (DEC-00-03), threat/trust/revocation/migration policy and independent review (DEC-00-04), repository protection settings, release signer and exception ownership (DEC-00-05), exact supported device matrix (DEC-00-02).

## Subsequent owner approvals — 2026-12-17

- **DEC-00-02 support target:** Android API 26+ on ARM64 and ARMv7. Individual OEM and model compatibility remains unqualified until real lab tests.
- **DEC-00-04 identity lifecycle direction:** out-of-band verification (QR/fingerprint), clear unverified-peer indication, key-change warnings, no silent identity replacement. Detailed protocol design, trust/revocation/recovery/migration decisions and independent security review remain required.
- **DEC-00-03 sample plan:** at least 2,000 direct and 1,000 multihop attempted messages per tested device/topology condition. Count timeouts as failure; report p50/p95/p99 latency, loss, false ACKs, duplicates and per-hop conditions. No pooling to hide failing conditions. Determine latency and energy budgets after initial hardware baseline, before final qualification. Since no devices are available, do not claim approved numeric latency/energy limits or measured results.

Provisional percentage criteria correspond to at least 1,990/2,000 direct and 990/1,000 multihop successes per condition at those minimum sample sizes. This is an empirical acceptance criterion, not a statistical-confidence claim. Define timeout, payload mix, distance, interference, screen/power condition, OS/OEM, and repeat schedule before executing; record them in the evidence run. Hardware deferral is unchanged.
