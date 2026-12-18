package com.rezvani.mesh.data.repositories

import org.junit.Assert.*
import org.junit.Test

class MultipartTransferTest {
    @Test fun outOfOrderAssemblyAndFinalDigest() {
        val bytes = ByteArray(MultipartTransfer.CHUNK_BYTES * 2 + 19) { it.toByte() }
        val id = "0102030405060708090a0b0c0d0e0f10"
        val manifest = MultipartTransfer.parseManifest(MultipartTransfer.manifest(id, MultipartTransfer.FILE, bytes))!!
        assertEquals(3, manifest.count)
        val chunks = (0 until manifest.count).map { index ->
            val start = index * MultipartTransfer.CHUNK_BYTES
            val stored = DirectMedia.encode(MultipartTransfer.CHUNK, MultipartTransfer.chunk(manifest, index,
                bytes.copyOfRange(start, start + manifest.expectedBytes(index))))
            assertTrue(stored.startsWith("$id:"))
            MultipartTransfer.chunkFromStored(stored)!!
        }
        assertArrayEquals(bytes, MultipartTransfer.verify(manifest, chunks.reversed()))
        assertNull(MultipartTransfer.verify(manifest, chunks.dropLast(1)))
        assertNull(MultipartTransfer.verify(manifest, listOf(chunks[0], chunks[0], chunks[2])))
        assertNull(MultipartTransfer.verify(manifest, chunks.mapIndexed { i, chunk ->
            if (i == 1) chunk.copy(bytes = chunk.bytes.copyOf().apply { this[0] = 99 }) else chunk
        }))
        assertNotEquals(id, MultipartTransfer.chunkId(id, 0))
        assertNotEquals(MultipartTransfer.chunkId(id, 0), MultipartTransfer.chunkId(id, 1))
        assertNull(DirectMedia.toWire(MultipartTransfer.CHUNK, "$id:pending"))
    }
}
