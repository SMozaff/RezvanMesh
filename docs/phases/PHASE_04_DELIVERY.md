# Phase 04 — Reliable messaging and durable persistence

The existing Room outbox remains authoritative. Schema 5 adds a retry-campaign
start timestamp without changing stable wire IDs or message creation timestamps.
A campaign is bounded to 64 attempts or seven days, whichever is reached
first. Deadline checks occur in the foreground delivery worker. Existing queued
rows with no campaign timestamp receive a new window at worker startup.
Explicit retry of a failed or expired message resets the campaign while keeping
its protocol ID. The user can stop scheduled retries. Cancellation cannot recall
radio writes already dispatched; an authenticated late receipt still changes
the persisted state to remote received.

ACK matching requires the exact bound local identity, expected peer and managed
outbox ID. Expired and cancelled rows retain their IDs for late ACK reconciliation.
Database opening no longer automatically moves or deletes unreadable history.
Native authenticated state writes sync the containing directory on Unix after
atomic replacement.

## Qualification boundary

Existing receiver ledger transactions and deduplication are preserved. The
ledger retains tombstones indefinitely; capacity and retention policy require
review. Native state and Room are separate durable stores, so cross-store
atomicity, process-death behavior and rollback resistance need fault injection.
Priority scheduling for additional traffic types, relay store-and-forward,
physical retries and end-to-end migration testing remain incomplete.
