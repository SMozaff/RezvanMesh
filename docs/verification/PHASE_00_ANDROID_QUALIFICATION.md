# Phase 00 — Android integrity, advisory scan and independent build experiment

State: submitted candidate. Real execution and review pending.

## Dependency verification

The isolated workflow resolves debug/release compile/runtime graphs and root/app buildscript classpaths. It fails on unresolved dependencies or empty inventory. The OSV query covers selected external Maven GAV versions, not just direct declarations, with Maven and Google Maven ecosystem names; pagination is mandatory and incomplete/API failure is not a clean scan. Records include exact queries and replies, per-coordinate scope in the inventory, inventory SHA-256, timestamp and result. OSV coverage is limited to known database matches; non-Maven native binaries, actual repository provenance, SDK, Gradle itself, OS image and unresolved plugin internals are outside this report. Findings block this experimental job and will be independently triaged, not auto-upgraded.

Gradle 8.9 generates SHA-256 metadata first, then PGP plus SHA-256 and exported public keyrings. Both snapshots remain artifact-only. The strict replay uses a fresh Gradle user home with task reruns. This tests technical completeness, not authenticity: bootstrapping can trust an already-compromised artifact, accept ignored keys, or group trust too broadly. Independently verify publishers, key fingerprints, artifact checksums and any ignored key/alternative checksum; then commit a reviewed allowlist in a separate PR. Do not copy candidate metadata into ordinary builds automatically.

References: [Gradle dependency verification](https://docs.gradle.org/8.9/userguide/dependency_verification.html), [OSV querybatch](https://google.github.io/osv.dev/post-v1-querybatch/), [OSV ecosystem names](https://ossf.github.io/osv-schema/).

## Independent builds

Two separate hosted-runner jobs perform fresh Rust builds and assemble unsigned debug APKs through explicit opt-in property `phase00UnsignedDebug=true`. No release keys; existing ordinary debug signing remains unchanged. Each verifies exact JNI bytes before uploading APK and source/lock/toolchain manifest. A downstream job independently recalculates both APK hashes, compares native hashes and all ZIP entry contents, rejects evident signatures, fails on differences, and preserves the report.

Known possible nondeterminism: wall-clock BUILD_TIME in BuildConfig; mutable runner/SDK packages; temporary paths; ZIP metadata. Do not modify these before the initial measurements. A difference is valid evidence, not proof of reproducibility. Actual requested Java input selected runtime Temurin 17.0.21.1+2 in PR #7; this candidate asserts that exact observed runtime before compilation. The experimental workflow is intentionally scoped to experiment paths/manual invocation rather than making every Rust change run three extra Android jobs. Promote approved checks into normal CI after review.

## Remaining gate decisions

This experiment does not authorize release, change the wire protocol, alter cryptographic storage, or close Phase 00. Owner-approved scope, provisional release metrics, threat-model direction, review policy, hardware availability and narrow Phase 00-only deferral are recorded separately. Reconcile results, approve verification metadata, fix findings/nondeterminism or document reviewed exceptions, and close remaining governance decisions before Phase 01.

Local validation: 9 synthetic OSV and artifact comparison tests passed, including incomplete responses, pagination, mismatched source, content differences and signature rejection. YAML parsed. Gradle execution requires actual CI and is not locally validated.
