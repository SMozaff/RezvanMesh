package com.rezvani.mesh.data.repositories

import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64

/** Binary RZM1 on the wire, canonical Base64 only inside encrypted Room. */
object DirectMedia {
    const val TEXT = 0
    const val VOICE = 8
    const val ATTACHMENT = 9
    const val MAX_PAYLOAD_BYTES = 8 * 1024
    private const val HEADER = 41
    private val MAGIC = byteArrayOf(82, 90, 77, 49)
    private const val MAX_STORED_CHARS = ((HEADER + MAX_PAYLOAD_BYTES + 2) / 3) * 4

    fun isMedia(kind: Int): Boolean = kind == VOICE || kind == ATTACHMENT || MultipartTransfer.isPart(kind)
    private fun format(kind: Int): Byte = when (kind) {
        VOICE -> 1
        ATTACHMENT -> 2
        MultipartTransfer.MANIFEST -> 3
        MultipartTransfer.CHUNK -> 4
        else -> error("Invalid media type")
    }

    fun encode(kind: Int, payload: ByteArray): String {
        require(isMedia(kind) && payload.size in 1..MAX_PAYLOAD_BYTES)
        val wire = ByteBuffer.allocate(HEADER + payload.size)
            .put(MAGIC).put(format(kind)).putInt(payload.size)
            .put(MessageDigest.getInstance("SHA-256").digest(payload)).put(payload).array()
        return toStored(kind, wire) ?: error("Invalid media payload")
    }

    fun payload(kind: Int, wire: ByteArray): ByteArray? {
        if (!isMedia(kind) || wire.size !in (HEADER + 1)..(HEADER + MAX_PAYLOAD_BYTES)) return null
        val buf = ByteBuffer.wrap(wire)
        val magic = ByteArray(4).also { buf.get(it) }
        if (!magic.contentEquals(MAGIC) || buf.get() != format(kind) || buf.int != wire.size - HEADER) return null
        val digest = ByteArray(32).also { buf.get(it) }
        val payload = ByteArray(buf.remaining()).also { buf.get(it) }
        return payload.takeIf {
            MessageDigest.isEqual(digest, MessageDigest.getInstance("SHA-256").digest(it)) &&
                (!MultipartTransfer.isPart(kind) || MultipartTransfer.validPayload(kind, it))
        }
    }

    fun toStored(kind: Int, wire: ByteArray): String? {
        val bytes = payload(kind, wire) ?: return null
        val encoded = Base64.getEncoder().encodeToString(wire)
        return if (MultipartTransfer.isPart(kind)) MultipartTransfer.transferId(bytes) + ":" + encoded else encoded
    }

    /** Validate historic and retry rows too, not only new inserts. */
    fun toWire(kind: Int, stored: String): ByteArray? {
        if (kind == TEXT) {
            if (stored.length > MessageRepository.MAX_DIRECT_TEXT_BYTES) return null
            return stored.toByteArray(Charsets.UTF_8).takeIf {
                it.size in 1..MessageRepository.MAX_DIRECT_TEXT_BYTES && String(it, Charsets.UTF_8) == stored
            }
        }
        if (!isMedia(kind) || stored.length > MAX_STORED_CHARS + 33) return null
        val encoded = if (MultipartTransfer.isPart(kind)) {
            if (stored.length <= 33 || stored[32] != ':') return null
            stored.substring(33)
        } else stored
        if (encoded.length > MAX_STORED_CHARS) return null
        val bytes = runCatching { Base64.getDecoder().decode(encoded) }.getOrNull() ?: return null
        return bytes.takeIf { toStored(kind, it) == stored }
    }

    /** Keep legacy text receipts unchanged; 0xff cannot begin valid UTF-8. */
    fun receiptHash(kind: Int, wire: ByteArray): String {
        val hash = MessageDigest.getInstance("SHA-256")
        if (isMedia(kind)) hash.update(byteArrayOf(0xff.toByte(), kind.toByte()))
        return hash.digest(wire).joinToString("") { "%02x".format(it) }
    }

    fun readBounded(input: InputStream, limit: Int = MAX_PAYLOAD_BYTES): ByteArray {
        require(limit in 1..MultipartTransfer.MAX_BYTES)
        val bytes = ByteArray(limit + 1)
        var used = 0
        while (used < bytes.size) {
            val n = input.read(bytes, used, bytes.size - used)
            if (n < 0) break
            if (n == 0) error("Attachment stream did not advance")
            used += n
        }
        require(used in 1..limit) { "File must contain 1–$limit bytes" }
        return bytes.copyOf(used)
    }

    fun label(kind: Int, stored: String): String {
        if (kind == MultipartTransfer.MANIFEST) {
            val manifest = MultipartTransfer.manifestFromStored(stored) ?: return "Unavailable transfer"
            val label = when (manifest.mediaKind) {
                MultipartTransfer.IMAGE -> "Image"
                MultipartTransfer.VOICE -> "Voice clip"
                else -> "File"
            }
            return "$label · ${manifest.size} bytes"
        }
        val bytes = toWire(kind, stored)
        return if (bytes == null || !isMedia(kind)) "Unavailable media"
        else "${if (kind == VOICE) "Voice clip" else "Attachment"} · ${bytes.size - HEADER} bytes"
    }
}
