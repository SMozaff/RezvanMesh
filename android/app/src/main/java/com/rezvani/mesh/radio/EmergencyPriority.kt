package com.rezvani.mesh.radio

/** Called only on locally produced native actions. Never treat a raw radio
 * frame as priority before Rust's verification and abuse checks. */
internal fun isEmergencyPacket(packet: ByteArray): Boolean {
    if (packet.size !in 34..1024) return false
    val kind = packet[1].toInt() and 255
    val inner = if (kind == 0x09 && packet.size >= 68) packet[35].toInt() and 255 else kind
    return inner == 0x03 || inner == 0x0D
}
