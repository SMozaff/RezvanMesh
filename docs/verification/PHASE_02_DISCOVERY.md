# Phase 02 discovery prototype

Adds signed relay envelopes for key announcements (packet type 0x08). Original announcements are independently verified and retained unchanged. Relay envelopes carry a decreasing hop budget bounded by the signed origin announcement. A bounded signature cache suppresses repeats.

This requires upgraded relays and prior authentication of the immediate relay key. It does not establish reverse routes, provide durable replay protection, or implement forwarding for general signed messages. A malicious relay can misrepresent remaining hops. Review protocol compatibility and threat model before release. CI and physical qualification remain pending.
