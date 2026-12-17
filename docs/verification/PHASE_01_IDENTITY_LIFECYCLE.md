# Identity and session lifecycle

The session manager retains up to two sessions per peer during simultaneous initiation and selects the lexicographically smaller session ID for outgoing traffic. Existing snapshots remain readable through defaulted fields. Changed identity keys are blocked until an explicit reset. The chat identity dialog shows the pinned Ed25519 public key for independent comparison and supports local revocation and reset. Verification is a local user record and is not required for sending.

Sessions expire after 30 days in the Android service. Expired sessions require a refreshed one-time key before reuse. Revocation and key-change flags are persisted. Incoming actions are checkpointed before application dispatch. Unreadable state now prevents native initialization, preserving the original file for recovery.

## Limitations

State restoration requires the original seed and a valid state file. There is no automated recovery UI for a corrupt state file. Restoring a known-good backup or explicitly archiving the file while the service is stopped is required. Restoring an old ratchet snapshot can cause replay or session rollback and needs coordinated re-establishment. Resetting a peer permits a new first-use binding and clears the local verification record. Key changes are detected when a conflicting bundle is accepted for inspection. Verification and rotation require independent security review. No physical or automated qualification was run in this change.
