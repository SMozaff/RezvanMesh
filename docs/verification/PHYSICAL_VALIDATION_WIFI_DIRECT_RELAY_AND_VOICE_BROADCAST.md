# Physical validation runbook — Wi-Fi Direct relay + voice broadcast

Status: **runbook ready; physical execution pending** (cannot be executed in this Linux/container environment).

Covers the two highest-risk recently landed software features:
- **Wi-Fi Direct direct-message relay** (signed hop envelope `0x09`, inner 0x03/0x04/0x06), item 1.
- **Mesh voice broadcast** (signed chunked packets type `0x10`, digest-verified reassembly, Room log playback), item 2.

## Build under test

- Use the CI green `RezvanMesh-debug` APK artifact from the `Rezvan Mesh CI` run for the commit under test (latest green: `26a44f8a19b1f1c6555d2e6980c31632b8fff545`, run 50596685971). Do **not** sideload a locally patched APK without recording its SHA-256.
- Record: commit SHA, APK SHA-256, device models, Android versions, OEMs, radio settings, build/install time.

## Preconditions (all cases)

- 2+ physical Android devices (3 preferred for relay). Real BLE + Wi-Fi Direct radios; no emulator.
- Fresh install or documented migration-from-v5 install (to exercise DB migration 5→6 for `voice_broadcast_logs`).
- App permissions granted (Bluetooth/nearby, Wi-Fi, notifications, microphone for record). Battery optimization disabled for the app during test.
- Nodes exchanged identity/key announcements (normal discovery) before relay/voice cases.
- Capture `adb logcat` (filtered to `Rezvan*`/`DiagLogger` tags) and in-app diagnostic export (`DiagnosticSnapshot` / logs screen) per case.

## A. Wi-Fi Direct direct-message relay (item 1)

Goal: a direct signed message/ack/media frame relayed over a Wi-Fi Direct hop is authenticated, replay-safe, and delivered once.

### A1. Direct link baseline (2 devices, A <-> B)
1. Discover/connect A and B over Wi-Fi Direct (normal flow).
2. Send a direct text A→B and B→A.
3. **Pass:** both delivered; no duplicate; sender/recipient UI state truthful. Logs show normal signed direct handling (0x03/0x04).

### A2. Relay over Wi-Fi Direct hop (3 devices, A - B - C, A-C not directly linked)
1. Arrange topology so B is the Wi-Fi Direct relay between A and C (A↔B and B↔C connected; A↔C not directly connected). Confirm via Network screen / diagnostics.
2. Send direct text A→C.
3. **Pass:** C receives exactly once; A gets delivery/ack state consistent with existing semantics; B does not surface the message as its own.
4. **Observe:** relay uses signed envelope (type 0x09) carrying inner signed 0x03/0x04; receiver accepts inner packet; no unsigned/raw payload acceptance.
5. Repeat C→A.

### A3. Replay / tamper resistance
1. Capture/log an in-flight relayed frame if tooling allows (or use debug build logs); attempt replay / observe duplicate.
2. **Pass:** duplicate/replayed relay envelope or inner message is not delivered twice; dedup/rate-limit/replay guards hold.

### A4. Link loss / restart
1. During A→C relay, drop Wi-Fi Direct on B or move out of range; retry after reconnect.
2. Kill/restart app process on relay node; repeat.
3. **Pass:** no crash, no duplicate delivery, state recovers per existing durability guarantees.

## B. Voice broadcast (item 2)

Goal: a recorded voice broadcast is chunked, signed, flooded, reassembled with digest verification, persisted, and playable; replays/corruption are rejected.

### B1. Local send/receive baseline (2 devices)
1. On A, open Voice, record a short clip (>=2s), severity 2, send.
2. **Pass on A:** UI shows "Queued for N nearby mesh peers" (or honest failure state), not "delivered to everyone".
3. **Pass on B:** broadcast appears in Voice log with correct sender/severity/codec/duration; audio plays back.
4. Verify DB/file: `voice_broadcast_logs` row exists; audio file exists in app cache (`voice_<id>.<amr|m4a>`).

### B2. Multi-hop broadcast (3 devices)
1. A sends voice broadcast; B relays mesh traffic; C out of direct range of A but reachable via B.
2. **Pass:** C receives and plays the broadcast once; B also receives (broadcast) once. No duplicates after replay window.

### B3. Replay suppression
1. Re-deliver/replay the same broadcast frames (or re-enter range causing retransmit).
2. **Pass:** receiving node does not create a second log entry / second playback item; broadcast id dedup holds.

### B4. Corruption / partial delivery
1. Interrupt transfer mid-way (toggle radio / move out of range) so only some chunks arrive; then reconnect.
2. **Pass:** no partial/corrupt clip is surfaced as playable; incomplete session does not produce a log entry. (If sender resends a new broadcast, the new one can complete.)
3. If possible with debug tooling, inject a corrupted chunk: **Pass:** digest mismatch drops session (matches engine test `voice_broadcast_corrupted_chunk_is_rejected`).

### B5. Large clip / chunking
1. Record/send a clip near the 30s / 512 KiB limit.
2. **Pass:** send accepted; receiver reassembles all chunks; playback works; no OOM/crash.

### B6. App lifecycle / migration
1. Receive a broadcast, force-stop app, reopen.
2. **Pass:** voice log entry and audio file still present; playback works.
3. Upgrade install from DB v5 build to this build.
4. **Pass:** migration 5→6 succeeds; existing data intact; voice log table created.

### B7. Severity/UX sanity (non-safety claim)
1. Send severity 5 broadcast.
2. **Pass:** clip is received and playable; UI shows severity. (No claim of guaranteed emergency delivery.)

## Evidence to capture per case

- Pass/fail, timestamp, operator, devices/OS.
- Screen recording or screenshots (send state, receive log, playback).
- `adb logcat` snippet showing relevant engine/service lines (packet type, relay, journal event, voice broadcast handled/rejected).
- DB row count/query for `voice_broadcast_logs` and message duplicates.
- For failures: full logcat + diagnostic export + steps to reproduce.

## Exit criteria (to mark gap #1 closed for these two features)

- A1-A4 pass on at least one 3-device Wi-Fi Direct-capable matrix.
- B1-B6 pass on at least one 2-device and one 3-device matrix.
- No duplicate delivery, no crash/ANR, no corrupt playback surfaced.
- Results recorded in a dated report alongside build SHA and APK hash.

Until the above is executed on physical hardware, status remains: **software implemented, hardware validation pending**.
