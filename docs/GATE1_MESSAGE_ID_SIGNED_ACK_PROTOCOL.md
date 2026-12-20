# RezvanMesh — Message delivery and acknowledgement protocol

**Status:** Implemented for Gate 1 direct messages (text/media) and emergency receipts; channel receipts intentionally not implemented.  
**Last reviewed:** 2026-12-20

## 1. Current state

RezvanMesh has an active **authenticated remote receipt** protocol for Gate 1 direct messages (`0x03` signed direct, kinds including text/media). A remote receipt is emitted only after the recipient durably commits the inbound message.

Local queue/transport acceptance is distinct from remote receipt:

| State | Evidence |
|---|---|
| `QUEUED` | Outbound message persisted locally, not yet accepted by local transport |
| `LOCAL_TRANSPORT_ACCEPTED` | Local radio/engine accepted the packet for local transmission/queue handoff |
| `REMOTE_RECEIVED` | Sender received a valid signed receipt bound to the same message id/sender/recipient |
| `FAILED` / `CANCELLED` / `EXPIRED` | Local send/queue/retry outcome (not remote proof) |
| `READ` | Reserved; not implemented |

`SendResult.Queued` means local submission only (not remote delivery).

## 2. Direct-message identity and send path

- Outbound direct messages carry a stable 16-byte `protocolMessageId` (Gate 1) persisted in Room (`messages.protocolMessageId`) and reused across retries.
- Native send: `MeshCore.nativeSendReliableMessage(...)` builds a signed direct packet (`PACKET_TYPE_SIGNED_DIRECT`, `0x03`) containing the `MessageEnvelopeV1` (message id, sender, recipient, timestamp, kind, body).
- Android durable outbox (`MessageRepository` delivery-managed rows + `RezvanRadioService` worker) claims due rows, dispatches, and marks `LOCAL_TRANSPORT_ACCEPTED` only after `SendResult.Queued`. Transient failures remain retry-eligible; expiry/failure are explicit.

## 3. Receipt path (direct)

- Receiver validates/decrypts the signed direct message, commits it durably (Room/journal path), then requests a receipt.
- Receipt is built by `MeshEngine.build_received_ack` / `nativeBuildMessageReceivedAck` as a signed mesh packet (`PACKET_TYPE_MESSAGE_ACK`, `0x07`) containing an encrypted `MessageAckEnvelopeV1`:
  - `message_id` (16 bytes)
  - `original_sender` (8 bytes)
  - `original_recipient` (8 bytes)
  - `created_at_ms`
- Sender-side verification (`engine.process_incoming`): signature verified at packet layer, payload decrypted by sender session, then binding checked (`original_sender == self`, `original_recipient == ack sender`). Only then emits `Action::MessageAcknowledged`.
- Android applies ack via `MessageRepository.markRemoteReceived(...)`: updates only the matching outgoing, delivery-managed row for the same `protocolMessageId` + recipient + local owner, and only if not already terminal/received. Receipt rows are deduped (`direct_receipts`).

## 4. Reliability / replay properties

- Stable logical message identity across retries.
- Recipient-side durable dedup for direct messages (`storeReceivedDirectMessage` / Room unique sender+protocol id) prevents duplicate commits/acks for already-accepted duplicates.
- ACKs are authenticated (Ed25519 packet signature) and bound (encrypted envelope fields checked).
- ACK send is best-effort with bounded retries (service retries send up to 3 attempts with backoff); it is not a durable ACK outbox.
- Sender-side ACK application is idempotent (`remoteReceivedAtMs IS NULL` guard / receipt table).

## 5. Emergency and channel semantics

- **Emergency:** separate signed receipt path exists (`nativeBuildEmergencyReceipt` / `emergencyReceiptStatus`); UI reports receipt counts as signed peer claims only, not network-wide delivery.
- **Channels:** no per-recipient delivery receipt protocol (fan-out/cost/privacy tradeoff). Channel send is local queue/transport submission only.
- **Voice broadcast:** no delivery receipt (broadcast/flood). UI reports local queue submission only.

## 6. Known limits (not closed by this protocol)

- No durable ACK outbox (receiver may need to resend on next receipt opportunity; sender may miss ACK if offline).
- No read receipts (`READ` reserved).
- No channel delivery receipts.
- No guarantee of remote delivery, display, or network-wide propagation.
- Physical radio/OEM validation still required.
