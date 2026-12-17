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

## Independent clean build evidence (PR #8)

Run [49943179357](https://github.com/SMozaff/RezvanMesh/actions/runs/49943179357), tested merge `bb02b7e37c66e94ef9347fa8bb773b5d084cc7b4`: both independent builds passed JNI provenance. Comparison failed correctly because APKs differ. Independently downloaded and checked archive SHA-256 values against GitHub metadata:

| Artifact | Archive SHA-256 |
|---|---|
| A 17065572804 | `39c753b7d2116565ab9faf3ce13352b9a138ce652638b21343c6cb625aa21560` |
| B 17067116145 | `f1e12b1f93614d3366693fd0f6e48192919a5dcef3743b086f83d4cc55d572a9` |
| Comparison 17066586061 | `abb2c2514e534741faca34822b0760213fbe7394fff11da4dd7308589501da5d` |

- A APK SHA-256 `d2ec8cdbbaa651f0d9e795b05c5ad8d5501de50f8f1f29a7643e5562f1609849` (33,090,596 bytes).
- B APK SHA-256 `81dc1f2987074f0489c86c2bd0b4d48bf885bc306ce7ba66da4a71bf81bcf3b8` (33,090,588 bytes).
- Both ARM64 library hashes `0d4a8374b07bb4de2d8d9aa0fbb34285e2daed8762612b5b65e3591934a6265c`; both ARMv7 hashes `564c029873807cf0a4694af7f638582c4cc88c595271851747b7a4bd38d648b6`.
- Only changed ZIP entry contents: `classes3.dex`, `classes6.dex`. Both respective DEX lengths and class sets are equal. Independent DEX inspection located `com.rezvani.mesh.BuildConfig.BUILD_TIME` in classes3.dex: A=1797468028148, B=1797468010839 (both milliseconds). The respective 64-bit constants also occur in classes6.dex at identical offsets. Other hex-string bytes differ too; their cause is not yet established. Header checksums/signatures necessarily differ for changed DEX content.

The follow-up experiment sets unsigned qualification-only BUILD_TIME to git checkout commit time in milliseconds and records source epoch. Normal debug/release wall-clock timestamps unchanged. Re-run independent builds before claiming a fix; if differences persist, diagnose residual DEX or ZIP metadata. Native reproducibility is demonstrated for this exact two-run pair, not the general release pipeline. Android dependency candidate job still running at time of record; scan step failed but no claim about cause until report is available.

Follow-up also uploads audit/checksum artifacts before network-dependent PGP keyserver work and bounds the signature-generation and strict-replay steps. This prevents a slow signature trial from withholding previously collected evidence.

## Dependency audit and strict candidate evidence

[PR #8 qualification run 49943179357](https://github.com/SMozaff/RezvanMesh/actions/runs/49943179357), artifact [17066906957](https://github.com/SMozaff/RezvanMesh/actions/runs/49943179357/artifacts/17066906957), independently downloaded and archive SHA-256 verified: `04b8e681cdfb4c0fbfccf5b6d540893ea17dbd7d8c4ba67b46aeec337853f755`. Locked inventory SHA-256 `7524e3a008912013e17a041c9421be9437bd832854ab39195c2ac4582adb42f9` matches audit report. 324 resolved Maven coordinate/version records, 648 ecosystem queries; 61 package-advisory pairs / 60 unique IDs across 15 coordinates. All affected selected versions are scoped to root buildscript classpath, none in the four scanned application compile/runtime configurations. This is not a reachability determination, and does not prove packaged APK safety. The scan correctly returned FINDINGS.

| Affected coordinate family | Affected modules | Advisory matches |
|---|---:|---:|
| Netty 4.1.93.Final | 6 | 41 |
| Bouncy Castle 1.77 | 2 | 12 |
| Guava 32.0.1-jre | 1 | 1 |
| protobuf-java 3.22.3 | 1 | 1 |
| commons-io 2.13.0 | 1 | 1 |
| commons-compress 1.21 | 1 | 2 |
| jose4j 0.9.5 | 1 | 1 |
| JDOM 2.0.6 | 1 | 1 |
| Kotlin Gradle plugin 2.2.20 | 1 | 1 |

A separate [issue #10](https://github.com/SMozaff/RezvanMesh/issues/10) tracks remediation. No version override, advisory suppression or severity/reachability claim before reading full records and actual dependency paths.

Checksum candidate SHA-256 `455ac6e8a0a68adecaa731a79a59ea141c3392d8ed5bce8000306d7afaf01563`, 586 components and 1,017 artifact checksum entries. Signature candidate SHA-256 `d88ed36f858a2e60c4e9a02ad5508da47033bcf87d6e8968e5ec606f808199dc`; exact artifact checksum sets match between both candidates. Signature metadata includes 61 trusted-key entries, 33 scoped trusting entries, 11 artifact PGP entries and nine ignored keys (all reason: could not download key from keyserver). Strict trial log `d543ea98c3f2d3d78df6de103123b03fa60c42db0971b655f2dbd4d9b3336b90`: fresh Gradle home, 46 tasks executed, BUILD SUCCESSFUL. Not a publisher trust approval. No ignored keys approved.

PR #9 [run 49944583952](https://github.com/SMozaff/RezvanMesh/actions/runs/49944583952) independently downloaded artifact 17065793259 SHA-256 `da98ddd612d0245c55c5ba5f2f95e7cf2f8f984e0f8bcad32ea397b73b21b707`: same inventory digest, same exact set of 61 package/version/advisory matches (60 unique IDs) and identical checksum candidate hash. Build A passed with source epoch 1797468424, APK SHA-256 reported `71b702042045118eed5a632fb53bc40a6fd9f86c2b6c6aac99a8889de030e62f`; downloaded archive 17065453693 matched GitHub digest; APK and both JNI digests independently recalculated. Build B failed resolving KSP 2.2.20-2.0.2 before compile; comparator skipped, so determinism retest is inconclusive.

## Follow-up triage implementation

New isolated workflow downloads the exact previous artifact, verifies four inner file digests, retrieves each complete OSV advisory and extracts package-specific fixed events, references/severity/raw affected ranges for review. A separate Gradle graph job exports actual resolved parent/requested/selected edges to identify upgrade ownership. Structural checksum vs signature review reports ignored/scoped keys and checks publisher SHA-256 sidecars on Maven Central for the affected versions. Unavailable checksums remain unverified; mismatches fail; a match is repository consistency only, not independent publisher identity assurance. No auto-trust or forced upgrades. Five synthetic tests passed locally and YAML parsed. Real data collection pending.
