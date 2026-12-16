# Phase 00 — Characterization evidence and dependency resolution experiment

## Confirmed runtime characterization

[CI #758](https://github.com/SMozaff/RezvanMesh/actions/runs/49933970485), exact head `7fc556ee55be80bd90edb07eccaaf64e9a4f2b20`.

- P00-T01: BASELINE_DEFECT_OBSERVED (L2, JVM). Downloaded test-report archive [17061558406](https://github.com/SMozaff/RezvanMesh/actions/runs/49933970485/artifacts/17061558406), calculated archive SHA-256 `595517d4153dc5cd099f9302a33887368770fae5d5f6cbfd74748878bc116ac7`, matching GitHub metadata. ActionDispatcherTest HTML reports both phase00IncomingRelayLossCharacterization and phase00IncomingMalformedFramesDoNotNotify successful. Raw output: `P00-T01 BASELINE_DEFECT_OBSERVED: outgoing=1 incoming=0 UI=1 ACK=1`. Service uses the extracted receive-dispatch seam; no JNI/native or RF device involved.
- P00-T02: BASELINE_DEFECT_OBSERVED (L3, host). Rust job [153904542481](https://github.com/SMozaff/RezvanMesh/actions/runs/49933970485/job/153904542481) log reports `engine::phase00_topology::phase00_line_discovery_characterization ... ok`: 16 common, 61 crypto, 85 core tests passed, zero format/Clippy diagnostics. Test proves adjacent authenticated message and ACK positive control, no remote key/route/send on a fixed A-B-C topology without seeding. Does not prove physical multi-hop or actual Android integration.
- P00-T03: FAIL. Advisory job 153904543080 again output six vulnerabilities, three allowed warnings, process exit 1 despite green job.

## Issue #4: dependency candidate evaluation

No dependency upgrade or exception approved yet. CI experiment generates lockfiles using Cargo, captures original and candidate dependency graphs, and runs compile, lint, test and audit. It has read-only repository permissions and cannot push. Candidate files are uploaded for review; do not merge experimental workflow as permanent policy or claim success until exact result is checked.

Candidates:
1. Serde candidate: JSON 1.0.157 and serde 1.0.230 target versions to resolve three JSON advisories and yanked serde-family entries. Candidate resolution may fail; cargo-audit verifies the actual result.
2. Crypto candidate: same serde targets, vodozemac 0.11.2, direct ed25519-dalek/x25519-dalek 3.x, as an experiment to resolve legacy curve25519-dalek 4.x transitive graph. Upstream [vodozemac 0.11.2 manifest](https://github.com/matrix-org/vodozemac/blob/0.11.2/Cargo.toml) uses dalek 3.x and curve25519-dalek 5.x. [RustSec advisory](https://rustsec.org/advisories/RUSTSEC-2026-0620) identifies fixed curve25519-dalek >=5.1.0 and affected x86_64 AVX-512 backend; ARM reachability must not be inferred. Audit must verify no affected duplicate version remains. Major-version migration requires compatibility review; no protocol or cryptographic API changes done in experiment.

Context7 consulted Cargo Book, GitHub Actions and vodozemac documentation. The version-specific vodozemac result did not establish pickle compatibility. Before merging a crypto update, prove existing 0.10 account/session pickle load, encrypted state compatibility, real message/ACK round trip between old/new peers and both Android ABIs. Preserve data on incompatible or corrupt state. No unsupported claim of migration compatibility.

Follow-up: retrieve candidate artifact and verify its digest, inspect graph and lock delta before committing a resolver-generated lockfile. If candidate build fails, fix migration in separate focused commit, rerun. No blanket exclusions, no fabricated lock checksums, no security-gate waiver. Phase 00 remains open.
