# Phase 00 — Fresh advisory and CI evidence

## P00-T03: FAIL (actual advisory process exit code 1)

Evidence: [kickoff CI run 49932425399](https://github.com/SMozaff/RezvanMesh/actions/runs/49932425399), head c680ddcda887495b1f7c8f24947d890187928d95; [advisory job 153899210946](https://github.com/SMozaff/RezvanMesh/actions/runs/49932425399/job/153899210946), 2026-12-16 23:35:07 UTC. Raw logs show cargo-audit 0.23.0, Rust 1.100.1, 1654 advisory DB entries and 115 locked crate dependencies. Exact advisory database revision was not captured. The scanner returned exit 1 despite the enclosing job's success conclusion (continue-on-error).

| Advisory | Locked crate | Minimum fixed release reported by scan |
|---|---|---|
| RUSTSEC-2026-0620 | curve25519-dalek 4.1.3 | >=5.1.0 |
| RUSTSEC-2026-0650 | serde_json 1.0.151 | >=1.0.157 |
| RUSTSEC-2026-0659 | serde_json 1.0.151 | >=1.0.156 |
| RUSTSEC-2026-0649 | serde_json 1.0.151 | >=1.0.157 |
| RUSTSEC-2026-0510 | vodozemac 0.10.0 | >=0.11.2 |
| RUSTSEC-2026-0451 | vodozemac 0.10.0 | >=0.11.2 |

Additionally serde, serde_core and serde_derive 1.0.229 were reported yanked. Six vulnerabilities and three allowed warnings were reported. Scope, exploitability, target-specific reachability, and severity have not been independently assessed; do not infer exposure on ARM from an AVX-512 advisory alone. Minimum upgrade versions are the scanner's recommendations, not compatibility-tested resolutions. No acceptance or exception approved.

Next: resolve dependency tree with cargo tree -i per affected crate, verify upstream fixed versions/compatibility, update in focused commits with regenerated lockfile, exercise known-answer vectors, ratchet state compatibility, persistence and both Android ABIs. Record exact advisory DB revision and fresh exit code. Enable effective blocking policy after review; no blanket ignore. Treat RZ-010 as confirmed runtime evidence; Phase 00 cannot close on green job conclusion.

## Build and regression results

- Kickoff run 49932425399 on c680ddc: Rust fmt/Clippy/tests, Android crossbuild/JVM tests/debug APK jobs completed success; advisory process **failed** as described above. Observed toolchain Rust 1.100.1, cargo-audit 0.23.0, NDK 30.0.16248370 and Gradle 8.9 from raw logs. These are observed versions, not a fully reproducible pinned manifest.
- Characterization run [49933697521](https://github.com/SMozaff/RezvanMesh/actions/runs/49933697521) on e51f577f558a02bd829648810fa71a51edb62b95: Rust formatting gate failed, Android job skipped. Neither characterization test has yet been confirmed. Correction applied exactly as indicated in rustfmt output; re-run on the corrected branch.
- No physical device testing performed; no production release qualification.
