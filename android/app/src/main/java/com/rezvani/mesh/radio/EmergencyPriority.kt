package com.rezvani.mesh.radio

/** Called only on locally produced native actions. Never trust a radio frame
 * as priority before Rust's signature, expiry, and abuse checks. */
internal fun isEmergencyPacket(packet: ByteArray): Boolean =
    packet.size >= 34 && ((packet[1].toInt() and 255) == 0x03 ||
        ((packet[1].toInt() and 255) == 0x09 && packet.size >= 68 && (packet[35].toInt() and 255) == 0x03))
