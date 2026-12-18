package com.rezvani.mesh.backup

import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * RZI1 is an identity-only, password encrypted recovery file. It deliberately
 * excludes database keys, ratchets, peer trust, and unsent messages.
 */
internal object IdentityArchive {
    private val MAGIC = byteArrayOf(82, 90, 73, 49)
    private const val HEADER_SIZE = 32
    private const val SEED_SIZE = 32
    private const val NODE_SIZE = 8
    private const val ITERATIONS = 600_000
    private const val ENCRYPTED_SIZE = SEED_SIZE + NODE_SIZE + 16

    data class Recovered(val seed: ByteArray, val nodeId: ByteArray)

    private fun cipher(mode: Int, password: CharArray, header: ByteArray): Cipher {
        require(password.size in 12..256)
        val spec = PBEKeySpec(password, header.copyOfRange(4, 20), ITERATIONS, 256)
        val key = try {
            SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
        return try {
            Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, header.copyOfRange(20, HEADER_SIZE)))
                updateAAD(header)
            }
        } finally {
            key.fill(0)
        }
    }

    fun write(seed: ByteArray, nodeId: ByteArray, password: CharArray, output: OutputStream) {
        require(seed.size == SEED_SIZE && nodeId.size == NODE_SIZE && nodeId.any { it != 0.toByte() })
        val header = ByteArray(HEADER_SIZE).also { SecureRandom().nextBytes(it); MAGIC.copyInto(it) }
        val plain = seed + nodeId
        try {
            val encrypted = cipher(Cipher.ENCRYPT_MODE, password, header).doFinal(plain)
            output.write(header)
            output.write(encrypted)
            output.flush()
        } finally {
            plain.fill(0)
        }
    }

    fun read(input: InputStream, password: CharArray): Recovered {
        val stream = DataInputStream(input)
        val header = ByteArray(HEADER_SIZE)
        stream.readFully(header)
        require(header.copyOfRange(0, 4).contentEquals(MAGIC)) { "Unsupported identity archive" }
        val encrypted = ByteArray(ENCRYPTED_SIZE)
        stream.readFully(encrypted)
        require(stream.read() == -1) { "Unexpected archive content" }
        val plain = cipher(Cipher.DECRYPT_MODE, password, header).doFinal(encrypted)
        try {
            require(plain.size == SEED_SIZE + NODE_SIZE)
            return Recovered(plain.copyOfRange(0, SEED_SIZE), plain.copyOfRange(SEED_SIZE, plain.size))
        } finally {
            plain.fill(0)
        }
    }
}
