# Phase 00 — Native build provenance candidate (P00-T04, RZ-014/015)

**State: implementation submitted; actual new workflow execution pending.** This is a source-to-debug-APK integrity gate, not a fully reproducible build or a signed attestation.

## Pinned toolchain and trust inputs

Observed in [CI run 49936080490](https://github.com/SMozaff/RezvanMesh/actions/runs/49936080490), Android job 153912311348 (tested merge SHA 3707f51d64dfd08c8888accb6b0c1619fa005fbe):

| Item | Selection |
|---|---|
| Rust | 1.100.1 |
| cargo-ndk | 4.1.2, locked installation |
| cargo-audit | 0.23.0, locked installation |
| Android NDK | 30.0.16248370, exact source.properties revision |
| JDK | Temurin 17.0.21+2 |
| Gradle | 8.9 complete distribution |
| CI actions | Immutable revisions resolved by the previous successful workflow logs |
| ABIs | arm64-v8a and armeabi-v7a |

Gradle 8.9 -all.zip SHA-256: `258e722ec21e955201e31447b0aed14201765a3bfbae296a46cf60b70e66db70` ([official Gradle checksums](https://gradle.org/release-checksums/)).
The repository's existing wrapper JAR bytes were fetched and independently hashed: `cb0da6751c2b753a16ac168bb354870ebb1e162e9083f116729cec9c781156b8`, matching the official 8.7/8.8 wrapper JAR checksum, not the 8.9 wrapper JAR. Preserve the observed working JAR in this change, explicitly verify it before execution, and pin the actual distribution separately. An official 8.9 wrapper refresh remains a follow-up. No Gradle wrapper distribution cache is restored in the Android job.

## Gate design

1. Require clean checkout, log exact checkout SHA, tool versions, runner/SDK inventory and NDK revision, verify wrapper JAR and download checksum.
2. Remove both checked-in Rust libraries in the CI workspace before compilation. Compile from locked Rust sources in a new temporary Cargo target directory. Do not silently use cached target products. The local build script stages both outputs before copying them into jniLibs. This change intentionally leaves historical tracked binaries in Git until local developer/release build migration is reviewed.
3. Snapshot SHA-256, byte count and ELF class/machine of the fresh libraries immediately after build. Require ELF shared object type and architecture; this is a header sanity check, not a complete ELF validator.
4. Run existing JVM tests and build debug APK. Configure only the debug variant to preserve the Rust library bytes without AGP stripping ([AGP 8.7 variant API](https://developer.android.com/reference/tools/gradle-api/8.7/com/android/build/api/variant/JniLibsPackaging)). Existing release symbol policy remains unchanged.
5. Reject missing, duplicate, unexpected, swapped or changed Rust JNI entries and require exact equality of fresh snapshots, final source bytes and APK entries. Record APK digest, tested checkout SHA, lock and wrapper digests; upload manifest and toolchain report. Any check failure blocks APK publication.
6. Offline synthetic verifier tests: exact match, missing ABI, unexpected ABI, duplicate path, incorrect ELF class, changed APK bytes, changed source after snapshot, invalid magic, incorrect machine. All nine passed locally; shell syntax and YAML parse passed. This does not constitute a real APK test.

## Remaining work

- Inspect exact-commit new workflow results and independently verify uploaded provenance/archive.
- Generate Gradle dependency verification metadata as an isolated candidate, review trusted signatures/checksums rather than treating self-generated hashes as trust. Add Android dependency vulnerability assessment. Existing Rust advisory scan is not an Android audit.
- Pin SDK build-tools packages and runner image or account for mutable hosted image. NDK currently fails if the pinned package is absent; provisioning the verified exact package is separate.
- Remove tracked prebuilt Rust binaries after local/release source-build path is verified and approved.
- Run two independently clean builds and compare native and unsigned APK digests. Current debug build timestamp and signing keys may create nondeterminism, so a single debug APK equality check is not bitwise reproducibility. Release qualification remains separate.
- Physical device testing, branch protection, owner scope decisions, and Phase 00 closure remain outstanding.

## Verified PR #7 CI evidence

PR head `76e554dd35d8bbfd175cf4c2a2f1a44b1b18aaee`, tested merge `c2ee03c3eee1c332bcdc2240465f79af2d27cadf`, [run 49941694361](https://github.com/SMozaff/RezvanMesh/actions/runs/49941694361): all four jobs passed. Independently downloaded both artifacts and recalculated SHA-256 against GitHub metadata:
- Provenance archive 17063834761: `4a27730ca100394fb996a4558bbd4a5be1731bf72ef419725d979dcb47dd33b2`.
- APK archive 17064133980: `fcc7bc0c442bc126f082e713f783255a0640e191577fad2f467aaaad186e1e75`.

APK SHA-256 `f419679d6546cb92e94806a3b166867675a15ea3e60952f590d19b44e0d2b209` (33,094,700 bytes), matched downloaded APK bytes. Native snapshots and APK manifest match; recalculated both APK entry hashes:
- arm64-v8a: `0d4a8374b07bb4de2d8d9aa0fbb34285e2daed8762612b5b65e3591934a6265c` (1,838,168 bytes).
- armeabi-v7a: `564c029873807cf0a4694af7f638582c4cc88c595271851747b7a4bd38d648b6` (1,359,844 bytes).

Actual runtime: Rust/cargo 1.100.1, cargo-ndk 4.1.2, Gradle 8.9, NDK r30 30.0.16248370. Requested setup-java 17.0.21+2 yielded actual Temurin **17.0.21.1+2** per toolchain report. This discrepancy must not be described as exact Java version pinning. New experiment asserts the actual observed runtime patch before build. Runner Ubuntu 26.04.1, image 20261129.15.1. This validates fresh source-to-APK byte provenance; reproducibility across runners is still a separate test. PR #7 was open when checked.

Subsequent repository check: PR #6 and PR #7 merged. Main commit `74af6a8d3c204448276e04a68604145a136b1a97` has tree `942c220a19540a2a5ab1cb9b2edff7c7f2d77451`, identical to PR #7 head tree. The previously verified PR run is not a substitute for checking subsequent main CI.
