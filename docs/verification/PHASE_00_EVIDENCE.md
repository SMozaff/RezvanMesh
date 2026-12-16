# Phase 00 — Evidence and CI policy (proposed)

## Mandatory evidence record

Use one record per execution, including a failed or blocked attempt; record raw artifacts without production secrets, device serials, real messages or raw contact identifiers.

```json
{
  "case_id": "P00-T01",
  "requirement_ids": ["REQ-00-02", "RZ-001"],
  "source_commit": null,
  "candidate_commit": null,
  "artifact_sha256": [],
  "evidence_level": "L2",
  "utc_timestamp": null,
  "environment": {"toolchains": {}, "device_aliases": [], "topology": null, "seed": null},
  "command_or_procedure": null,
  "expected": null,
  "observed": null,
  "exit_code": null,
  "artifact_references": [],
  "status": "NOT_RUN",
  "limitations": ["Template only; no execution asserted"],
  "reviewer": null
}
```

Allowed execution statuses: NOT_RUN, PASS, FAIL, BLOCKED. Evidence level L0 static, L1 Rust host, L2 Android JVM/JNI/instrumentation, L3 deterministic simulation, L4 physical RF, L5 release/independent review. PASS needs exact source and candidate where relevant, timestamp, procedure, expected/observed data, raw reference and applicable hashes; BLOCKED records actual constraint and next action. Use sanitized synthetic payloads and pseudonymous device IDs. Capture raw output, command exit code and environment separately; retain logs and provenance using approved artifact storage and record expiry. Do not confuse archive digest with contained binary hash.

## Proposed CI governance

- Required: Rust fmt, Clippy -D warnings, lock consistency, workspace test, Android Rust cross-build, Android JVM tests, debug package, required regression suite as phases remediate.
- Advisory: replace advisory-only behavior with blocking policy for unapproved high/critical and other owner-defined risk; establish tooling for Rust and Android dependency ecosystems. Do not downgrade warnings, hide tool failures or mark a scan successful when unavailable.
- Exception record requires finding/advisory ID, affected dependency and version, justification, mitigation, risk owner, approval date, expiry and fix issue. No blanket ignore; expired exceptions fail.
- Pin toolchain and immutable actions, Gradle checksum, NDK and installed components; record lock files and SBOM; build native from source and verify packaged ABI digests. Pin only after confirming working versions; no version guessing.
- Protect main with required checks/reviews after owner approval. Never merge from a misleading green advisory status. Preserve existing functional test assertions.
- Host/emulator tests cannot substitute for physical radio evidence; device tests run on dedicated authorized lab hardware.
- Keep expected-failure characterization evidence distinct from passing product CI; unexpected passes/failures are investigated.
- Retain exact-commit job links and artifact digests. Historical evidence expiry 2026-12-25 UTC (see ledger); obtain archive copies and hashes before expiry if access permits.

## Baseline measurements plan

Record topology adjacency proof, device aliases/OEM/model/API/ABI, APK hash, radio settings, MTU, environment, number of attempts/seed, payload class, send-to-authenticated-ACK latency p50/p95/p99, delivery numerator/denominator, duplicate/error counts, memory/battery/thermal condition, and start/end timestamps. For multihop, prove direct endpoint transport is impossible and relay traffic occurred through required intermediates. Distinguish host simulation from RF. Owner must approve matrix and thresholds before acceptance. No measurement has been collected at kickoff.

## Phase closure record

Current: IMPLEMENTING; gate NOT ASSESSED. Pinned baseline `6b0dcd4c6bb8d63b4c0ebfd76a2cbe145a216130`. Candidate/merge SHA, PR review, exact evidence, owner decisions, exceptions, residual risk and gate reviewer are outstanding. Publish completed closure report only after the actual work and review. Phase 01 remains held.
