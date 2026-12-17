# Phase 02 routing and forwarding

## Implemented

Discovery announcements (0x05) are signed by the identity they describe.
Relays wrap the original bytes in signed 0x08 envelopes. Receivers verify the
bounded signature chain, require strictly decreasing hop budgets and reject
paths containing their own identity or a repeated relay. A route hint is
installed through the outer signer only when that signer has a recent direct
route. Candidate routes are ranked by estimated link cost and hop count,
limited to three per destination and aged by the routing table. Fresh copies
arriving via different authenticated paths can supply alternate candidates.
A bounded cache suppresses repeated forwarding.

Signed broadcasts, channel messages and delivery acknowledgements are
forwarded in a signed 0x09 envelope. The original signed packet remains intact.
The receiver verifies both layers. Forwarding envelopes cannot be nested.
Direct Olm messages retain their existing wire format and endpoint authentication.

## Verification

The simulated line topology exercises discovery, routed direct delivery and a
signed acknowledgement without manually seeding routes. Ring and star tests
exercise multi-hop delivery, first-hop loss, route aging, partition and
reconnection. Additional tests cover tampering, duplicate discovery and
forwarding budget exhaustion.

## Limitations and release gates

The envelopes require upgraded relays and previously discovered relay keys.
A direct route is based on the existing shared-epoch beacon mechanism and is
not proof of physical proximity. Malicious mesh members can misrepresent link
quality or reset a forwarding budget within the origin's ceiling. Replay caches
are bounded and volatile. Restart, key rotation and mixed-version behavior
require independent protocol review and further qualification.

Physical 3-node and 5-node qualification remains mandatory. Record device and
OS versions, topology, radio conditions, message attempts, timeouts, delivery
rate, p50/p95/p99 latency, energy, false acknowledgements, duplicates and
unauthorized acceptance. Use at least 2,000 direct and 1,000 multihop attempts
per device/topology condition. Finalize latency and energy budgets after the
initial hardware baseline. Do not pool failing conditions. Record the
72-hour soak and independent security review before release approval.
