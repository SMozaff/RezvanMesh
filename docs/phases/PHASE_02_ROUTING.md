# Phase 02 routing and forwarding

## Wire behavior

Discovery announcements (0x05) are signed by the identity they describe. A
relay forwards the original bytes inside a signed 0x08 envelope. The receiver
checks both signatures and the original identity binding. A route hint is
installed through the envelope signer only when that signer has a recent direct
route. Route hints have the existing route aging and candidate limits. Signed
relay sequence numbers and a bounded cache suppress ordinary repeats.

Signed broadcasts, channel messages and delivery acknowledgements are
forwarded in a signed 0x09 envelope. The original signed packet remains intact.
The receiver verifies both layers and enforces a decreasing budget for honest
relays. Nested forwarding envelopes are rejected. Direct Olm messages retain
their existing wire format and endpoint authentication.

## Limitations

These envelopes require upgraded relays and previously discovered relay keys.
A direct route is based on the existing shared-epoch beacon mechanism and is
not proof of physical proximity. A malicious member can misrepresent routes or
reset a forwarding budget within the origin's ceiling. The bounded replay
cache does not survive process death or guarantee indefinite replay resistance.
Route convergence, key rotation, restart behavior and mixed-version operation
require further qualification and independent protocol review.

## Qualification

The line topology regression exercises discovery, routed direct delivery and a
signed acknowledgement without manually seeding routes. Additional tests cover
tampering, duplicate discovery and forwarding budget exhaustion. Ring, star,
partition recovery, physical 3-node and 5-node qualification, and the approved
delivery, latency and energy measurements remain release gates. CI results and
hardware evidence must be recorded before declaring Phase 02 complete.
