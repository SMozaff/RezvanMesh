# Phase 00 — Qualified dependency candidate and migration gate

Candidate input: experiment head c3e017c7cfe4fc0addc9cf7edb591641c3d00a18, [run 49935059285](https://github.com/SMozaff/RezvanMesh/actions/runs/49935059285), crypto job 153908274362. Artifact [17063310219](https://github.com/SMozaff/RezvanMesh/actions/runs/49935059285/artifacts/17063310219), archive SHA-256 `5042d05f62d7afd4cdea248d8379850cfa0e9923fee717f8aaa4479f94695cf8` was independently calculated and matched GitHub metadata. Candidate Cargo.lock SHA-256 `0a23e97359654572097ba2a78935722a03ceec3cbd1803e55b131575309ad752`. 131 package records and 131 metadata packages; no duplicate affected dalek, vodozemac, serde or serde_json versions.

| Dependency | Prior | Candidate |
|---|---|---|
| curve25519-dalek | 4.1.3 | 5.1.0 |
| ed25519-dalek | 2.2.0 | 3.0.0 |
| x25519-dalek | 2.0.1 | 3.0.0 |
| vodozemac | 0.10.0 | 0.11.2 |
| serde / serde_core / serde_derive | 1.0.229 | 1.0.230 |
| serde_json | 1.0.151 | 1.0.157 |

Host fmt, Clippy, workspace tests: PASS (16+61+85). Actual cargo-audit exit code 0, 1654 advisory database entries, database revision `34c4348eb368207fb6b5322181ae126a39881ce6`. The crypto candidate is selected on that observed evidence, not on assumed compatibility. Repo receives the exact Cargo-generated manifest/lock files. Other dependency changes are transitive effects of the resolver. Raw logs remain in the artifact.

## Candidate gates outstanding

- P00-T08: the new CI job alternates old and candidate dependency graphs with the same test source. Old build produces real encrypted state with established ratchets; new build restores the old account/session/channel key, decrypts old wire message and emits signed ACK and direct message; old build consumes new packets and sends ACK; new build restores its own state and checks final old ACK. No fresh handshake between stages. Fixed synthetic identities; fixtures only in temporary directory. This is host compatibility evidence, not Android migration or proof of arbitrary production-state compatibility.
- CI now makes the actual advisory exit code blocking and records database revision. Rust version pinned to observed 1.100.1. Remaining toolchain/NDK/action/checksum pinning, Android dependency audit, reproducibility and owner approval remain outstanding.
- Fresh Android ABI builds and JVM tests must pass against the actual committed graph. Validate physical upgrade/rollback and lifecycle with test devices before release. Never initialize over incompatible production state or silently discard user history.
- Experiment workflow removed; no "temporary" allowlist or bypass introduced. No production code changes except updated dependencies and test-only code. Gate remains open until fresh exact-commit CI results reviewed. Do not equate candidate scan with production qualification.
