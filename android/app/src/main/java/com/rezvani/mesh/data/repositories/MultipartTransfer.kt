package com.rezvani.mesh.data.repositories

import java.nio.ByteBuffer
import java.security.MessageDigest

/** Manifest and chunk payloads inside the authenticated RZM1 direct envelope. */
object MultipartTransfer {
    const val MANIFEST = 10
    const val CHUNK = 11
    const val FILE = 1
    const val IMAGE = 2
    const val VOICE = 3
    const val MAX_BYTES = 512 * 1024
    const val CHUNK_BYTES = DirectMedia.MAX_PAYLOAD_BYTES - 18
    private const val MANIFEST_BYTES = 53
    private const val CHUNK_HEADER = 18

    data class Manifest(val id: String, val mediaKind: Int, val size: Int, val digest: ByteArray) {
        val count: Int get() = (size + CHUNK_BYTES - 1) / CHUNK_BYTES
        fun expectedBytes(index: Int): Int {
            require(index in 0 until count)
            return minOf(CHUNK_BYTES, size - index * CHUNK_BYTES)
        }
    }

    data class Chunk(val id: String, val index: Int, val bytes: ByteArray)

    fun isPart(kind: Int): Boolean = kind == MANIFEST || kind == CHUNK

    fun manifest(id: String, mediaKind: Int, bytes: ByteArray): ByteArray {
        require(mediaKind in FILE..VOICE && bytes.size in 1..MAX_BYTES)
        val rawId = ProtocolMessageId.toBytes(id) ?: error("Invalid transfer ID")
        return ByteBuffer.allocate(MANIFEST_BYTES).put(rawId).put(mediaKind.toByte())
            .putInt(bytes.size).put(MessageDigest.getInstance("SHA-256").digest(bytes)).array()
    }

    fun parseManifest(payload: ByteArray): Manifest? {
        if (payload.size != MANIFEST_BYTES) return null
        val buf = ByteBuffer.wrap(payload)
        val id = ProtocolMessageId.fromBytes(ByteArray(16).also { buf.get(it) })?.takeUnless { it.all { c -> c == '0' } } ?: return null
        val kind = buf.get().toInt()
        val size = buf.int
        if (kind !in FILE..VOICE || size !in 1..MAX_BYTES) return null
        return Manifest(id, kind, size, ByteArray(32).also { buf.get(it) })
    }

    fun chunk(manifest: Manifest, index: Int, bytes: ByteArray): ByteArray {
        require(bytes.size == manifest.expectedBytes(index))
        return ByteBuffer.allocate(CHUNK_HEADER + bytes.size)
            .put(ProtocolMessageId.toBytes(manifest.id)!!).putShort(index.toShort()).put(bytes).array()
    }

    fun parseChunk(payload: ByteArray): Chunk? {
        if (payload.size !in (CHUNK_HEADER + 1)..DirectMedia.MAX_PAYLOAD_BYTES) return null
        val buf = ByteBuffer.wrap(payload)
        val id = ProtocolMessageId.fromBytes(ByteArray(16).also { buf.get(it) })?.takeUnless { it.all { c -> c == '0' } } ?: return null
        val index = buf.short.toInt() and 0xffff
        if (index >= (MAX_BYTES + CHUNK_BYTES - 1) / CHUNK_BYTES) return null
        return Chunk(id, index, ByteArray(buf.remaining()).also { buf.get(it) })
    }

    fun validPayload(kind: Int, bytes: ByteArray): Boolean = when (kind) {
        MANIFEST -> parseManifest(bytes) != null
        CHUNK -> parseChunk(bytes) != null
        else -> false
    }

    fun transferId(bytes: ByteArray): String = ProtocolMessageId.fromBytes(bytes.copyOfRange(0, 16))
        ?: error("Invalid transfer ID")

    fun chunkId(id: String, index: Int): String {
        require(index in 0 until (MAX_BYTES + CHUNK_BYTES - 1) / CHUNK_BYTES)
        val hash = MessageDigest.getInstance("SHA-256")
        hash.update("rezvan-chunk-v1".toByteArray(Charsets.US_ASCII))
        hash.update(ProtocolMessageId.toBytes(id) ?: error("Invalid transfer ID"))
        val digest = hash.digest(ByteBuffer.allocate(2).putShort(index.toShort()).array())
        return ProtocolMessageId.fromBytes(digest.copyOf(16)) ?: error("Invalid chunk identity")
    }

    fun manifestFromStored(stored: String): Manifest? =
        DirectMedia.toWire(MANIFEST, stored)?.let { DirectMedia.payload(MANIFEST, it) }?.let(::parseManifest)

    fun chunkFromStored(stored: String): Chunk? =
        DirectMedia.toWire(CHUNK, stored)?.let { DirectMedia.payload(CHUNK, it) }?.let(::parseChunk)

    fun verify(manifest: Manifest, chunks: List<Chunk>): ByteArray? {
        if (chunks.size != manifest.count) return null
        val sorted = chunks.sortedBy { it.index }
        val bytes = ByteArray(manifest.size)
        sorted.forEachIndexed { index, chunk ->
            if (chunk.id != manifest.id || chunk.index != index || chunk.bytes.size != manifest.expectedBytes(index)) return null
            chunk.bytes.copyInto(bytes, index * CHUNK_BYTES)
        }
        return bytes.takeIf { MessageDigest.isEqual(manifest.digest, MessageDigest.getInstance("SHA-256").digest(it)) }
    }
}
