# Phase 03 — Security hardening

## Implemented controls

- Signed relay packets and fresh key announcements use bounded, wrap-aware
  sequence windows. Duplicate discovery paths can still contribute route hints
  without re-registering old key material.
- Unsigned Olm transit packets use a separate bounded ciphertext fingerprint
  cache. An unsigned header cannot advance a signed origin's sequence window.
- Ingress is limited to 1,024 packets per engine tick and a maximum wire size.
  The peer-key table admits at most 512 identities and bounds bundle size.
- State snapshots larger than 64 MiB are rejected on read and write. Missing
  state remains distinct from invalid state. Oversized restored peer tables
  fail closed.

## Threat model and boundaries

Untrusted peers can send malformed packets, replay captured traffic and flood
links. A compromised mesh member can sign its own traffic and misrepresent
routes. Shared-epoch beacons do not prove an individual identity or physical
proximity. Bounded caches can evict history and cannot guarantee indefinite
replay prevention. The global ingress budget can be exhausted by an attacker;
it bounds work and does not guarantee availability. Node IDs are truncated
hashes and require out-of-band verification for human identity assurance.

The existing Olm and signature primitives are retained. Direct transit
headers are unauthenticated, so relays cannot verify their origin; endpoint
Olm authentication remains mandatory. No anonymity or emergency-delivery
guarantee is made.

## Remaining acceptance work

- Wi-Fi Direct listeners bind to the group-owner address only while a group is
  formed. Client count, per-client frame/byte rate, idle time and frame read
  deadlines are bounded. Outbound connection establishment has a timeout.
- Diagnostics now use bounded app-private files and redact common MAC, IPv4,
  UUID and hexadecimal identifiers. Redaction is best effort; arbitrary payload
  text and IPv6 addresses are not comprehensively sanitized.

## Remaining acceptance work

- Independently review recipient/context binding, discovery freshness, relay
  hop-budget enforcement and restart/rotation/revocation behavior.
- Define and integrate channel membership distribution, rotation and
  revocation with Phase 06.
- Verify Wi-Fi link authentication and cancellation of blocked writes on
  real devices. Review diagnostic export consent and legacy external logs.
- Expand parser fuzzing, negative vectors and storage failure injection.
- Verify blocking dependency advisory results and reviewed exceptions on the
  exact candidate commit.
- Obtain physical qualification and independent security sign-off before
  production release. CI alone cannot close those gates.
