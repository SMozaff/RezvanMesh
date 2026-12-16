# Phase 00 — Characterization run instructions

Candidate tests are submitted, not yet verified by CI. The normal CI executes both suites.

- P00-T01: `./gradlew :android:app:testDebugUnitTest --tests '*ActionDispatcherTest.phase00Incoming*'`. Actual service calls extracted dispatchIncomingActions. The extraction preserves existing routing of UI and receipt actions and intentionally does not dispatch transport. The same relay action is dispatched through outgoing ActionDispatcher as a positive control; recording radio observes zero receive-path sends despite valid UI/ACK callbacks. Malformed input tests included.
- P00-T02: `cd rust && cargo test -p rezvan-core --locked phase00_line_discovery_characterization -- --nocapture`. Three real engines; ticks and actual BLE action delivery on A-B-C only; distinct fixed identity seeds, bounded event queue, no synthetic key or route injection. Adjacent message and ACK positive control; missing remote identities/routes and empty remote send are baseline observations expected by the test. Olm randomness is not seeded; only topology and scheduling are deterministic.

Both tests intentionally assert the predicted baseline defect, so a suite PASS with these specific assertions means the defect has been reproduced, **not fixed**. Unexpected behavior fails and requires review. For Phase 01/02 convert the baseline loss/absence assertions into positive functional requirements; the current tests do not establish working multihop, RF or production delivery. No device/JNI-native boundary exercised by the JVM test; Rust topology does not include Android. Exact CI result, logs and artifact provenance must be captured before accepting P00-W02.

The checkout environment available to the kickoff has no Rust or Android build toolchain and no attached devices. CI execution is required; no local compile or physical evidence is claimed.
