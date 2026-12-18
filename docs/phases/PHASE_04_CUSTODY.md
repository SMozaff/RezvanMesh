# Phase 04 — Custody, receipt capacity, and cross-store handoff

The signed one-hop custody packet (0x0B) contains SHA-256 over a domain
separator and the exact signed forwarding wrapper. It is addressed to the
previous relay, is not forwarded, and is verified against the pinned
Ed25519 identity, local destination, and current persisted attempt's peer
and digest. It does not update the originating Room message's delivery state.
Relays send it only after successfully admitting a signed original, or when
a matching original from the same upstream remains in their live queue.
Android saves the native snapshot before dispatching it. On valid receipt the
previous relay removes the matching entry and checkpoints the removal. Old
peers ignore the new packet and retain bounded retries. A lost proof after
downstream eviction may still lead to expiry at the upstream relay.

An authenticated endpoint event is staged in the encrypted native snapshot
together with the ratchet, before Room can observe it. A bounded journal of
128 reliable message/receipt events (16 KiB body maximum) rejects additional
endpoint input before decryption while full. The service peeks an event,
checkpoints, commits Room's stable-ID transaction, confirms the exact event
key, and checkpoints removal. Permanent rejection never emits a custody
proof. A transient Room exception leaves the journal entry for retry.
For a final-hop forwarded message or end-to-end receipt, a terminal custody
proof is generated only after Room accepts the exact event. The origin still
requires its authenticated end-to-end receipt, not custody.

Receipt tombstones have a provisional global 100,000 and per-origin 10,000
entry admission cap. Existing receipts (including duplicates) work at the
cap; new receipts are rejected with no visible row or ACK. No tombstones
are pruned, since explicit retries can reuse stable wire IDs indefinitely.
Existing oversized databases are preserved rather than truncated.

Crash recovery is an idempotent native-to-Room journal, not a distributed
atomic transaction. The encrypted snapshot is still susceptible to device
rollback or loss. Terminal proof loss, malicious relay behavior, physical
partition recovery, and failure injection remain to be qualified. Database
recovery/export must not copy a live SQLite database unsafely or erase
deduplication history.
