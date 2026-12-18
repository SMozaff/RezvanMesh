# Phase 06 — Channels and emergency communications

## Managed channels

New channels use native, encrypted-persisted owner authority, random positive
32-bit local channel handles, a bounded roster (32 members), and monotonically
increasing key epochs. Private metadata is not advertised. Public metadata is
signed and periodically flooded with a four-hop budget; public does **not** mean
unauthenticated posting. Both require explicit owner approval. An owner enters
the recipient's independently compared Node ID and issues an outer-signed,
pairwise Olm-encrypted grant token; the recipient enters the independently
compared owner Node ID and imports it. No group key is shown or copied in plaintext.
The grant carries the roster, metadata, epoch, lease and group key. Adding,
revoking or rotating changes the epoch and generates a new key. Current
members must individually receive refreshed grants; revoked members are absent
from the new roster. Local leave keeps an epoch tombstone. A new epoch is
required for rejoin. Membership is persisted in native encrypted state; Room
continues to store chat history. Legacy bearer-key channels remain on disk but
are not exposed in the managed channel UI. No automatic legacy migration.
The 24-hour lease bounds honest stale partition use; partitioned revoked peers
may still read old-epoch traffic until recipients update or the lease expires.
Revocation cannot erase previously received keys/messages. No group key forward
secrecy against compromise of a current member or owner is promised.
Manual token distribution is a recovery path, not automatic reliable in-band
membership synchronization. Full fingerprint verification, automatic durable
grant delivery, collision-resistant channel identifiers, owner transfer,
retirement/tombstone capacity and independent review remain open.

## Emergency

Public signed RZE1 envelope contains random stable ID, creation/expiry and
bounded UTF-8 body. Eight-hop budget, 120-second expiry, 30-second future-clock
tolerance, two admissions per origin/minute and 32 global/minute; bounded
persistent replay evidence. Reject malformed, expired or over-quota alerts
before relaying. No implicit ciphertext-to-plaintext downgrade. Existing mesh
signatures authenticate immediate and original senders; not an emergency
authority credential. BLE/Wi-Fi local queues reserve bounded emergency capacity
and prioritize alerts behind the in-flight head without interrupting it.
Local admission, propagation and recipient confirmation are distinct: UI
reports local queue acceptance and distinct signed peer receipt claims per
active local alert. RZE receipt type 0x0D binds the signed peer to the original
sender, alert ID and expiration; receivers emit only after Room storage.
Relays admit receipts only for locally observed alerts and cap distinct receipt
senders to 64 per alert. Receipts are best effort and authenticated peer claims,
not proof of human reading or total recipient population. No guaranteed delivery,
no durable broadcast outbox or receipt retransmission after process death. Device clock integrity and physical tests remain required.

Phase 06 is an implementation increment, not a release qualification result.


## Follow-up: durable synchronization and crash recovery

The native desired-state pump reconstructs membership sync work from the
encrypted checkpoint. It rotates owner leases before expiry, sends only
pairwise-encrypted signed unicast snapshots to known members, and records
signed per-epoch acknowledgments. Initial invitations still require explicit
out-of-band comparison of the full 32-byte Ed25519 public key (64 hex digits).
A locally left channel is not silently rejoined. Retirement preserves a
keyless tombstone; revocation schedules a keyless update to the removed peer.
Ownership transfer is initiated by the current owner to a fingerprint-checked
member that confirmed the current epoch; the former owner remains a member
and persists the transfer snapshot until recipients acknowledge it.
Transfer propagation depends on the former owner becoming reachable again;
no distributed consensus or guaranteed owner failover is claimed.

Emergency alert storage uses the native Room journal with a domain-separated
ID. A successful Room insert arms a persisted receipt retry flag; the bounded
worker retries up to eight times before alert expiry. Confirmation packets
include a signed observation flag for alerts received through a verified relay
wrapper. The sender displays distinct recipient claims and the subset claiming
relayed reception, not a census of radio transmissions or intermediate nodes.
The receipt retry horizon is the 120-second alert lifetime, not indefinite.
Further independent security review and physical partition tests remain required.

The receipt can also carry the last relay's signed wrapper header and signature. The origin verifies it against the retained original signed alert and counts distinct verified relay identities separately. This establishes that a relay signed a forwarding envelope, not that every physical transmission or complete path was observed.

## Post-merge review hardening

Eight native Room journal slots are reserved for emergency events. Ordinary
endpoint ciphertext is refused before ratchet mutation at the normal admission
limit, including signed relay envelopes. A completely full journal no longer
prevents emergency relay propagation; the node cannot claim local receipt until
Room has actually accepted an event. Existing checkpoints are restored using
the original full journal capacity, avoiding upgrade-related event loss.

Keyless revocation notification jobs expire after the bounded stale lease plus
30 seconds, and a newer acknowledged epoch can supersede an older revocation
job after explicit re-authorization. Expiration is not a delivery receipt.
Authority-transfer jobs remain durable across lease expiry. Permanent previous-
owner loss, clock failures, and physical topology qualification remain open.
