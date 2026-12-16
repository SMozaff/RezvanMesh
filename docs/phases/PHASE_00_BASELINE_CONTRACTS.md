# Phase 00 — Architecture and protocol baseline snapshot

L0 source review at `6b0dcd4c6bb8d63b4c0ebfd76a2cbe145a216130`; a starting contract, not an independently reviewed protocol specification. Do not treat implementation details as approved security design.

## Current state ownership

| Subsystem | Present owner and source | Required decision / invariant |
|---|---|---|
| UI/navigation | Compose, ViewModels | Render persisted delivery status; do not equate local queue acceptance with delivery |
| Direct records / channel membership | Room repositories, SQLCipher, Android application | Durable user-visible messages; DB authoritative on membership reconciliation |
| Native session, replay and routing | Rust MeshEngine, SessionManager, RoutingTable, native persistence | Single owner of cryptographic and protocol state; transactional state durability to design |
| JVM/native boundary | MeshCore JNI, Rust lib.rs, ActionDispatcher and service | Single validated execution contract; incoming path currently diverges |
| BLE + Wi-Fi Direct | RadioControllerImpl, BlePacketSender, WifiPacketSender, fragmenter | Link outcomes only; native NodeId distinct from physical address |
| Local secrets | DbKeyProvider, IdentityBackupHelper, Android Keystore-backed preferences | Explicit missing vs corrupt vs write failure; preserve recoverable existing data |
| Diagnostics | DiagLogger, ViewModels | Bound, redact and require deliberate export; no private data in test evidence |
| Power/lifecycle | native power state + foreground radio service | Define scheduling owner, cancellation, lifecycle loss/recovery |

Target logical path: UI → app service → typed JNI → Rust message/security/routing → adaptive link manager → BLE/Wi-Fi. Receive events travel the reverse path. See master plan §3. Design decisions open: JNI error model, scheduler owner, durable transaction boundary and route/key discovery. No architecture rewrite approved.

## Observed wire and JNI boundary

Source of truth: rust/rezvan-common/src/lib.rs, rust/rezvan-core/src/action.rs, engine.rs, session.rs, docs/GATE1_MESSAGE_ID_SIGNED_ACK_PROTOCOL.md, MeshCore.kt. Code takes precedence over stale comments.

- Mesh packet version 0x03; header length 34 bytes: version(1), type(1), TTL(1), originator(8), destination(8), sequence(4 BE), hop_count(1), next_hop(8), payload_len(2 BE). All-zero destination is broadcast. Signed packet trailer is 64 bytes; verify per-type requirements in engine.
- Packet types 0x01 OGM, 0x02 pairwise direct, 0x03 emergency, 0x04 handshake, 0x05 key announcement, 0x06 channel, 0x07 message receipt ACK. Distinguish packet type codes from JNI action type codes.
- JNI serialized actions: 1-byte count, repeat type(1), payload length(2 BE), payload(exact length). Rust max 255 actions; payload limit 65535 bytes; serializer can skip unrepresentable actions. No silent loss is the target, not a current guarantee.
- JNI actions: 1 BLE advertisement; 2 Wi-Fi (IPv4 4BE, port 2BE, bytes); 3 BLE (target NodeId 8, bytes); 4 scan duty interval/window u32 BE ms each; 5 UI decrypted message; 6 diagnostics; 7 message acknowledged (message ID 16, ACK sender 8). Kotlin receive path only handles 5 and 7 (RZ-001); ActionDispatcher handles 1–4, logs unknowns.
- Direct V1 plaintext: RM magic, version 1, message kind, message ID(16), creation timestamp u64 BE ms, body length u32 BE, body. ACK V1 plaintext: RA magic, version 1, receipt code, ID(16), original sender(8), original recipient(8), timestamp u64 BE ms. Preserve existing authentication and recipient/message correlation; remote receipt is not a read receipt.
- Native incoming timestamp parameter is named timestamp_us; Android passes currentTimeMillis multiplied by 1000; V1 created_at_ms is milliseconds; legacy fallback returns raw incoming time. Resolve unit conventions and persisted migration in Phase 01 (RZ-011).
- Shared beacon epoch MAC authenticates key possession, not individual identity; forwarding signed data currently preserves signed header instead of decrementing TTL. Neither claim of individual beacon authenticity nor effective bounded signed multi-hop may be made.
- BLE max packet 64 KiB and max fragments 4096 in fragmenter versus sender queue cap 128; Wi-Fi reads u16 BE frame length. Actual interoperable maximum depends on JNI, packet/auth overhead, MTU and queue. Define explicit negotiated maximum before expanding payload features.

## Threat-model seed (review pending)

Assets: private identity/ratchet/channel keys, message confidentiality/integrity, membership, receipt integrity, authenticated route identity, availability, local history and diagnostic metadata. Trust boundaries: untrusted RF peers, app/JNI byte boundary, local encrypted state, OS permissions, transport sockets, release build chain. Threat categories: spoofing and unauthenticated identity announcements; replay; mutable or unbounded forwarding; malicious/compromised channel members; malformed packets; socket/queue/storage exhaustion; crash rollback; accidental metadata exposure; stale or untrusted native binaries. Link each to RZ register and negative cases. Test only with authorized lab devices and synthetic data.

Invariants to review: validated origin and destination binding, no false receipts, finite replay/queue/transport budgets, explicit cryptographic state storage failure, no secret-bearing logs, authenticated key lifecycle and denial of unsupported versions, independent review of protocol changes. Out of scope to guarantee: availability under jamming, anonymity, safety of compromised OS, guaranteed emergency receipt. Scope and residual-risk acceptance are owner decisions, not assumed here.

## ADR backlog

- ADR-00-01: retain Kotlin/Rust boundary; select typed/versioned JNI action model and state ownership (proposed).
- ADR-00-02: route/identity discovery and immutable authenticated data vs forwarding metadata (decision pending).
- ADR-00-03: crash-consistent outbox/receipt and ratchet persistence, database-key recovery (decision pending).
- ADR-00-04: build provenance, pinning and reviewed advisory exceptions (decision pending).
- ADR-00-05: v1 features, hardware and compatibility support (owner decision pending).
