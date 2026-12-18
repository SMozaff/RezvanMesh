# Phase 04 — Bounded durable relay forwarding

Signed direct messages (packet type 0x0A, capability bit 2) retain the existing
Olm-encrypted stable application envelope. Sources select the signed form when
both the destination and current next hop advertise the capability. Legacy
0x02 packets remain interoperable but are not durably buffered because their
origin cannot be authenticated by a relay. Mixed-version paths with an older
intermediate relay may fail and require an upgraded route; no wire downgrade
is performed by a relay.

Authenticated signed direct messages and signed receipts are admitted to a
bounded queue before forwarding. Original signed bytes and remaining hop
budget are persisted in the existing authenticated native snapshot. Each drain
re-resolves the route and signs one new forwarding wrapper, without spending
another hop for retries of the same relay. Eligible alternate next hops are rotated across retries. A missing route consumes no retry
attempt. A relay will not route back to its immediate predecessor or origin.
Old snapshots default to an empty queue; restored entries are reverified and
subject to current bounds and identity state.

The provisional bounds are 128 packets and 2 MiB of raw ciphertext, with up to
96 data packets and 1.5 MiB for data, leaving reserved ACK capacity. Data
packets are limited to 24 KiB and ACKs to 2 KiB. Each origin has eight slots
per class. Entries expire after 24 hours of wall-clock age or 16 forwarding
attempts with 30-second to five-minute backoff. Clock rollback beyond the
admission timestamp fails closed. Each drain allows at most one ACK and one
data packet; no unbounded retransmission or quota eviction occurs.

Android checkpoints admissions and retry batches before radio dispatch. Local
transport admission is not a custody or delivery receipt. Retained ciphertext
is retried even after local enqueue; endpoint receipt and Room deduplication
remain the delivery authority. There is no authenticated per-hop custody ACK
or end-to-end relay eviction signal yet, so the queue is best effort, bounded,
and may retain messages already delivered until expiry. The origin outbox
continues to retry fresh ciphertext. Physical multi-hop, long partitions,
clock changes, fault-injection, and mixed-version behavior require qualification.
