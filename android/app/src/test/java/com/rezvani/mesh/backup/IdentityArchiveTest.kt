package com.rezvani.mesh.backup

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class IdentityArchiveTest {
    @Test fun roundTripAndRejectInvalidArchives() {
        val seed = ByteArray(32) { it.toByte() }
        val node = ByteArray(8) { (it + 1).toByte() }
        val password = "correct recovery password".toCharArray()
        val out = ByteArrayOutputStream()
        IdentityArchive.write(seed, node, password, out)
        val bytes = out.toByteArray()
        val recovered = IdentityArchive.read(ByteArrayInputStream(bytes), password)
        assertArrayEquals(seed, recovered.seed)
        assertArrayEquals(node, recovered.nodeId)
        assertTrue(runCatching { IdentityArchive.read(ByteArrayInputStream(bytes), "incorrect recovery password".toCharArray()) }.isFailure)
        val tampered = bytes.copyOf().apply { this[lastIndex] = (this[lastIndex].toInt() xor 1).toByte() }
        assertTrue(runCatching { IdentityArchive.read(ByteArrayInputStream(tampered), password) }.isFailure)
        assertTrue(runCatching { IdentityArchive.read(ByteArrayInputStream(bytes + byteArrayOf(0)), password) }.isFailure)
        assertTrue(runCatching { IdentityArchive.read(ByteArrayInputStream(bytes.copyOf(bytes.size - 1)), password) }.isFailure)
    }
}
