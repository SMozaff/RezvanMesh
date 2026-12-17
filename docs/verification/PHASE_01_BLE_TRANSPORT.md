# Phase 01 — BLE packet transport remediation (RZ-012)

Implementation, not physical qualification. Phase 00 baseline evidence remains historical.

## Capacity contract

* Per outgoing GATT session: 64 logical packets and 256 KiB of owned payload (including the head currently being sent). The worker fragments only the active head; fragment allocation is separately bounded to 4096 pieces and 64 KiB of logical payload.
* MTU is clamped to 23–517; characteristic writes are at most min(MTU − 3, 512) bytes (GATT attribute value limit). The existing eight-byte fragment header is unchanged.
* Maximum logical packet size is min(64 KiB, (maxWriteBytes − 8) × 4096). Before service discovery, use the conservative MTU 23 limit; pending FIFO has the same 64-packet/256-KiB bounds and is transferred before publishing the ready sender.
* At most 32 outgoing connecting/connected client links; 30-second connection/discovery timeout. These are engineering defaults, not measured hardware limits.
* Incoming partials: at most eight globally, each at most 4096 chunks/64 KiB. Expire after 15 seconds without new progress; do not evict an admitted partial to accept another. Clear by sender on server-side disconnect.

| ATT MTU | Max write | Fragment payload | Max logical packet |
|---:|---:|---:|---:|
| 23 | 20 | 12 | 49,152 |
| 247 | 244 | 236 | 65,536 |
| 517 | 512 | 504 | 65,536 |

## Operation and failure semantics

Queue admission copies the entire packet under lock, rejects overflow without dropping previous entries, and returns before background transmission. The worker preserves FIFO order and retains the head's capacity until its final characteristic write succeeds. Only one write is outstanding. Explicit failures may be retried up to three attempts; a missing callback is ambiguous, so timeout closes the sender and retires the connection rather than reusing it for an ambiguous retry. Any terminal fragment failure stops the remaining fragments and discards the queued connection backlog. Callback identity is scoped to the current GATT and characteristic.

Receive rejects malformed fragment headers, invalid offset/prepared writes, exceeding limits and conflicting duplicates; an incomplete valid write receives success, a rejected write receives failure. Reassembly uses a monotonic progress clock and serializes capacity checks and mutation. This preserves existing wire encoding. GATT success is **not** authenticated delivery; the upper layer must still reconcile durable sends and authenticated end-to-end acknowledgments. Connection loss can still leave an incomplete packet on the other device until disconnect or expiry. No physical qualification, throughput, latency, or energy claims.

Android reference: [BluetoothGatt](https://developer.android.com/reference/android/bluetooth/BluetoothGatt), [BluetoothGattServer](https://developer.android.com/reference/android/bluetooth/BluetoothGattServer).

Existing boundary assertions updated to the new admission contract; dedicated execution deferred at owner request. Standard repository CI remains unchanged.
