package com.rezvani.mesh.utils

import android.content.Context
import com.rezvani.mesh.MeshCore
import com.rezvani.mesh.backup.IdentityBackupHelper
import java.util.Base64

/** Native Ed25519 verification, not a claim that the card's owner is a particular person. */
object ContactQr {
    private const val PREFIX = "RZQ1:"
    private const val SIZE = 108
    private val encoder = Base64.getUrlEncoder().withoutPadding()

    data class Card(val nodeId: String, val fingerprint: String, val wire: ByteArray)

    fun parse(text: String): Card? {
        if (!text.startsWith(PREFIX) || text.length != PREFIX.length + 144) return null
        val wire = runCatching { Base64.getUrlDecoder().decode(text.substring(PREFIX.length)) }.getOrNull() ?: return null
        if (wire.size != SIZE || PREFIX + encoder.encodeToString(wire) != text) return null
        if (!runCatching { MeshCore.nativeVerifyContactCard(wire) }.getOrDefault(false)) return null
        return Card(hex(wire.copyOfRange(4, 12)), hex(wire.copyOfRange(12, 44)), wire)
    }

    fun own(context: Context, expectedNodeId: String): String? {
        val seed = IdentityBackupHelper.loadSeed(context) ?: return null
        try {
            val card = MeshCore.nativeIdentityContactCard(seed) ?: return null
            val text = PREFIX + encoder.encodeToString(card)
            return text.takeIf { parse(it)?.nodeId == expectedNodeId }
        } finally {
            seed.fill(0)
        }
    }

    private fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
}
