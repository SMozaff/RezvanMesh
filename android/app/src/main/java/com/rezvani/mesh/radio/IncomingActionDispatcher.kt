package com.rezvani.mesh.radio

import com.rezvani.mesh.rust.DecryptedMessage

/** Dispatches both transport actions and authenticated application events. */
internal suspend fun dispatchIncomingActions(
    result: ByteArray?,
    radio: RadioController?,
    onMessage: suspend (DecryptedMessage) -> Unit,
    onAck: suspend (ByteArray, ByteArray) -> Unit
) {
    if (result != null && result.size >= 1) {
        val actionCount = result[0].toInt() and 0xFF
        var offset = 1
        // Validate the complete framing before emitting any side effects.
        repeat(actionCount) {
            if (offset + 3 > result.size) return
            val length = ((result[offset + 1].toInt() and 0xFF) shl 8) or (result[offset + 2].toInt() and 0xFF)
            offset += 3
            if (length > result.size - offset) return
            offset += length
        }
        if (offset != result.size) return
        offset = 1
        for (i in 0 until actionCount) {
            if (offset + 3 > result.size) break
            val actionType = result[offset].toInt() and 0xFF
            val payloadLen = ((result[offset + 1].toInt() and 0xFF) shl 8) or (result[offset + 2].toInt() and 0xFF)
            offset += 3
            if (offset + payloadLen > result.size) break
            val payload = result.copyOfRange(offset, offset + payloadLen)
            offset += payloadLen
            when (actionType) {
                in 0x01..0x04 -> if (radio != null) {
                    // Reuse the outgoing dispatcher rather than duplicating transport logic.
                    val single = byteArrayOf(1, actionType.toByte(), (payloadLen ushr 8).toByte(), payloadLen.toByte()) + payload
                    ActionDispatcher.dispatch(single, radio)
                }
                0x05 -> {
                    if (payload.size < 38) continue
                    val contentLen = ((payload[33].toInt() and 0xFF) shl 24) or
                            ((payload[34].toInt() and 0xFF) shl 16) or
                            ((payload[35].toInt() and 0xFF) shl 8) or
                            (payload[36].toInt() and 0xFF)
                    val contentEnd = 37L + contentLen.toLong()
                    if (contentLen < 0 || contentEnd + 1 > payload.size) continue
                    val idFlagOffset = contentEnd.toInt()
                    val protocolMessageId = when (payload[idFlagOffset].toInt() and 0xFF) {
                        0 -> if (idFlagOffset + 1 == payload.size) null else continue
                        1 -> if (idFlagOffset + 17 == payload.size) {
                            payload.copyOfRange(idFlagOffset + 1, idFlagOffset + 17)
                        } else continue
                        else -> continue
                    }
                    val msg = com.rezvani.mesh.rust.DecryptedMessage(
                        conversationId = payload.copyOfRange(0, 16),
                        senderId = payload.copyOfRange(16, 24),
                        timestamp = ((payload[24].toLong() and 0xFF) shl 56) or
                                ((payload[25].toLong() and 0xFF) shl 48) or
                                ((payload[26].toLong() and 0xFF) shl 40) or
                                ((payload[27].toLong() and 0xFF) shl 32) or
                                ((payload[28].toLong() and 0xFF) shl 24) or
                                ((payload[29].toLong() and 0xFF) shl 16) or
                                ((payload[30].toLong() and 0xFF) shl 8) or
                                (payload[31].toLong() and 0xFF),
                        messageType = payload[32],
                        protocolMessageId = protocolMessageId,
                        content = payload.copyOfRange(37, idFlagOffset)
                    )
                    onMessage(msg)
                }
                0x07 -> if (payload.size == 24) {
                    onAck(payload.copyOfRange(0, 16), payload.copyOfRange(16, 24))
                }
            }
        }
    }
}
