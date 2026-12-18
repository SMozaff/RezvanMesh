# Phase 05 — Adaptive multi-transport engine

## Software contract

* Existing JNI action 0x03 remains wire-compatible: target NodeId and exact
  signed packet, independent of physical link. Rust owns routing, signed
  forwarding, durable custody, ratchets and end-to-end acknowledgements.
* BLE: existing packet-atomic queue and negotiated ATT limits remain intact.
  Wi-Fi Direct: DNS-SD identifies compatible applications; Android group
  formation remains subject to permissions, user/system approval and OEM behavior.
  The group owner's TCP listener is bound only to the group interface and clients
  bind their source to that interface before connecting to the owner.
* RZW1 handshake: independent 32-byte random nonces, a client/server role,
  domain-separated Ed25519 signatures over both ordered nonces, and derived
  NodeId. Both ends verify key ownership before mapping the socket; revoked or
  changed identities are rejected. This is a link hint, not contact verification,
  a new trusted session, or a confidentiality guarantee. Mesh packet authentication
  remains mandatory. Top-level packets must match the authenticated immediate hop;
  signed nested relay envelopes preserve end-to-end identity. Legacy unsigned
  forwarding with a different originator is excluded from Wi-Fi admission. It
  may still use the existing BLE path.
* Up to eight Wi-Fi sockets (including handshakes), 64 packets and 512 KiB per
  ready link including in-flight data, 65,535 bytes per frame, 10s handshake and
  write deadlines, existing bounded ingress framing/rates, 128 service ingress
  tasks across transports. Egress is paced to half the receive window limits;
  socket handshake duration, local write rate, and admission counters are
  observable. Link teardown closes sockets and discards volatile
  queues; native/Room retry owns durable messages. No local acceptance is a
  delivery acknowledgement. Do not retry an ambiguous socket write on another
  radio at the transport layer.
* Per-NodeId selection uses packet size, ready capacity, actual BLE RSSI,
  local TCP write rate, queue occupancy and battery. If first local admission
  fails, try the other link; after one accepts do not duplicate locally.
  Broadcasts select once per logical peer. Discovery is throttled and avoided
  below 10% battery when unplugged. Provisional costs and thresholds are not
  measured end-to-end performance or power consumption.
* Wi-Fi has no BLE RSSI: the existing Rust route interface receives a fixed
  conservative internal metric (-75), not an RF measurement or UI signal claim.
  Local TCP write rate measures buffer/write completion, not remote throughput.
* Entry permits BLE or Wi-Fi Direct where supported with the requisite
  permissions; trust, history and delivery guarantees are never bypassed.

## Remaining work and qualification

No hardware evidence exists. Android Wi-Fi Direct usually permits a single
group per device; one owner/client group plus BLE bridging is a candidate mixed
topology, not proof of independent Wi-Fi multi-group mesh. Qualification requires
BLE-only, Wi-Fi-only and mixed three/five-node scenarios, group loss/rejoin,
permission revocation, power and congestion, delivery/duplicate and custody
fault injection, and measured connection setup time, throughput, latency,
energy and fallback behavior. No release gate is waived.

Scheduling priorities continue to be provided by the native durable relay
queue (receipts before data with reserved data service). Emergency and attachment
semantics are later phases. No speculative numeric energy or throughput claim.
