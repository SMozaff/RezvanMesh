package com.rezvani.mesh.ui.viewmodel

import android.app.Application
import android.util.Base64
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rezvani.mesh.MeshServiceConnection
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer

data class ManagedChannelView(
    val id: Int, val name: String, val description: String, val isPrivate: Boolean,
    val owner: String, val epoch: Long, val members: Int, val joined: Boolean,
    val isOwner: Boolean, val retired: Boolean, val synced: Int
)

class ChannelsViewModel(application: Application) : AndroidViewModel(application) {
    private val _channels = MutableStateFlow<List<ManagedChannelView>>(emptyList())
    val channels = _channels.asStateFlow()
    private val _error = MutableStateFlow<String?>(null)
    val error = _error.asStateFlow()
    private val _busy = MutableStateFlow(false)
    val busy = _busy.asStateFlow()

    init {
        viewModelScope.launch {
            while (true) {
                try { refresh() } catch (e: kotlinx.coroutines.CancellationException) { throw e }
                catch (_: Exception) { _channels.value = emptyList() }
                delay(2000)
            }
        }
    }

    private suspend fun command(op: Int, data: ByteArray = ByteArray(0)): ByteArray? =
        MeshServiceConnection.activeService?.managedChannelCommand(op, data)

    private suspend fun refresh() {
        val bytes = command(0) ?: run { _channels.value = emptyList(); return }
        val list = JSONArray(String(bytes, Charsets.UTF_8))
        _channels.value = (0 until list.length()).map { index ->
            val item = list.getJSONObject(index)
            ManagedChannelView(item.getInt("id"), item.getString("name"), item.getString("description"),
                item.getBoolean("private"), item.getString("owner"), item.getLong("epoch"),
                item.getInt("members"), item.getBoolean("joined"), item.getBoolean("isOwner"), item.optBoolean("retired"), item.optInt("synced"))
        }
    }

    private fun runCommand(op: Int, data: ByteArray, success: (ByteArray) -> Unit = {}) {
        if (_busy.value) return
        _busy.value = true
        _error.value = null
        viewModelScope.launch {
            try {
                val result = command(op, data)
                if (result == null) _error.value = "Channel operation rejected. Check peer identity, membership, epoch and mesh availability."
                else { refresh(); success(result) }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { _error.value = "Channel operation failed." }
            finally { _busy.value = false }
        }
    }

    fun create(name: String, description: String, privateChannel: Boolean, done: () -> Unit) {
        val data = JSONObject().put("name", name).put("description", description)
            .put("private", privateChannel).toString().toByteArray()
        runCommand(1, data) { done() }
    }

    private fun fingerprint(hex: String): ByteArray? {
        val clean = hex.trim()
        if (!clean.matches(Regex("[0-9a-fA-F]{64}"))) {
            _error.value = "Compare and enter the full 64-character Ed25519 public key."
            return null
        }
        return ByteArray(32) { clean.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    private fun idBytes(id: Int) = ByteBuffer.allocate(4).putInt(id).array()
    fun grant(id: Int, peer: String, done: (String) -> Unit) {
        val node = fingerprint(peer) ?: return
        runCommand(2, idBytes(id) + node) { done(Base64.encodeToString(it, Base64.NO_WRAP)) }
    }
    fun revoke(id: Int, peer: String) {
        val key = fingerprint(peer) ?: return
        val node = java.security.MessageDigest.getInstance("SHA-256").digest(key).copyOf(8)
        runCommand(3, idBytes(id) + node)
    }
    fun accept(owner: String, token: String, done: () -> Unit) {
        val node = fingerprint(owner) ?: return
        if (token.length > 22000) { _error.value = "Invitation too large."; return }
        val bytes = runCatching { Base64.decode(token.trim(), Base64.DEFAULT) }.getOrNull()
        if (bytes == null || bytes.size > 16352) { _error.value = "Invalid invitation."; return }
        runCommand(4, node + bytes) { done() }
    }
    fun leave(id: Int) = runCommand(5, idBytes(id))
    fun rotate(id: Int) = runCommand(6, idBytes(id))
    fun retire(id: Int) = runCommand(7, idBytes(id))
    fun transfer(id: Int, peer: String) {
        val key = fingerprint(peer) ?: return
        runCommand(8, idBytes(id) + key)
    }
}
