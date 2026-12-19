# Phase 08 — Android lifecycle and power optimization

Status: IMPLEMENTING. Phase 07 software closure was integrated through PR #40. Its physical-test exception is not extended to Phase 08.

## Increment 1 — foreground lifecycle and adaptive discovery

- Start foreground service before radio initialization; foreground failure, missing identity and failed secure state initialization stop the service rather than advertising an unavailable engine. Scan/advertising starts only after a durable native engine checkpoint.
- Explicit notification Stop records a persistent user-stopped flag and returns NOT_STICKY. The activity uses an observation-only binding (no BIND_AUTO_CREATE), refuses background start, and exposes an explicit Start mesh action when stopped. An incidental binding loss cannot duplicate registered connections. Android's sticky process restart remains best effort, subject to actual permissions/storage and system policy.
- A single effective native power state combines battery, charging, requested mode, Android battery saver, Doze and API 29+ thermal status. Critical battery or thermal conditions cannot be bypassed by the user's mode or emergency lease. A local accepted emergency broadcast or newly selected emergency preference grants at most 120 seconds of priority at a time; a persisted emergency preference is not an indefinite boost on restart. This does not guarantee emergency delivery.
- BLE uses filtered manufacturer-ID scanning and maps policy to Android low-power/balanced/low-latency modes. Scan reconfiguration is serialized, with at least 15 seconds between registration attempts and at least 30 seconds on failure. Continuous configured scan mode does not imply a measured handset duty cycle. Bluetooth-off clears stale GATT resources and preserves intended discovery state for reenable.
- Advertising applies the appropriate Android coarse mode, stops in minimal/hibernation/dead and refreshes beacon bytes rather than retaining the first beacon indefinitely. Updates coalesce to at most one registration every five seconds; failures back off 30 seconds. Late callbacks cannot revive cancelled advertising.
- Wi-Fi discovery/new group connections are suppressed in constrained power modes without tearing down already authenticated in-group links. Existing links may persist even in critical modes; further resource policy is required. The durable outbox does not claim new sends in DEAD.
- No startup/idle wake lock. A non-reference-counted delivery wake lease has a five-second timeout and 30-second acquisition cooldown; only actual delivery attempts and local emergency submission may request it, and saver/thermal/idle policy suppresses it. Native tick and persisted receipt semantics are unchanged.
- Host unit checks cover state boundaries and safety floors. Physical BLE callback/filter behavior, codec/driver timing, wake lease behavior and real energy savings are not qualified. Numerical policies are provisional defaults, not benchmark results.

## Follow-up implementation

1. Harden explicit foreground start/error UI, permission revocation, service-instance recovery and start/stop race handling; define unlocked reboot restart opt-in and force-stop restrictions without circumventing Android policy.
2. Complete Android notification permission guidance and truthful service readiness/status. Review foreground service connected-device restrictions across API levels and OEMs.
3. Audit resource caps, peer map aging, GATT and Wi-Fi lifecycle, thermal handling of existing links, and backpressure/telemetry across JNI and Room. Add monotonic elapsed-time scheduling for delayed ticks without weakening route/session replay safety.
4. Implement bounded priority scheduling and policy visibility across Settings/Diagnostics; tune scan/advertising modes and wake policy only from physical measurements.
5. Qualify Doze, screen-off, battery saver, radio toggle, process death, reboot, permission revocation and OEM restrictions on representative API 26+ ARM64/ARMv7 devices. Record latency, availability, battery and thermal results with approved targets.

References: Android developer documentation for BluetoothLeScanner, ScanFilter, ScanSettings, Service lifecycle, PowerManager and timed wake locks. No hardware or production gate is claimed.
