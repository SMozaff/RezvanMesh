// android/app/src/main/java/com/rezvani/mesh/ui/viewmodel/ChatDetailViewModel.kt

package com.rezvani.mesh.ui.viewmodel

import android.app.Application
import android.net.Uri
import com.rezvani.mesh.data.repositories.DirectMedia
import com.rezvani.mesh.data.repositories.MultipartTransfer
import com.rezvani.mesh.data.repositories.ImagePreparation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.rezvani.mesh.MeshServiceConnection
import com.rezvani.mesh.data.DbKeyProvider
import com.rezvani.mesh.data.entities.MessageEntity
import com.rezvani.mesh.data.entities.MessageStatus
import com.rezvani.mesh.data.repositories.MessageRepository
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException

class ChatDetailViewModel(application: Application) : AndroidViewModel(application) {

    private val dbPassphrase = DbKeyProvider.getOrCreateKey(application)
    private val messageRepo = MessageRepository(application, dbPassphrase)

    private val _messages = MutableStateFlow<List<MessageEntity>>(emptyList())
    val messages: StateFlow<List<MessageEntity>> = _messages.asStateFlow()

    private val _isSending = MutableStateFlow(false)
    val isSending: StateFlow<Boolean> = _isSending.asStateFlow()

    private val _sendError = MutableStateFlow<String?>(null)
    val sendError: StateFlow<String?> = _sendError.asStateFlow()

    data class IdentityInfo(val fingerprint: String?, val changed: Boolean, val verified: Boolean)
    private val _identity = MutableStateFlow(IdentityInfo(null, false, false))
    val identity = _identity.asStateFlow()
    private val identityPrefs = application.getSharedPreferences("peer_identity_verification", android.content.Context.MODE_PRIVATE)

    private fun peerBytes(id: String): ByteArray? {
        if (!id.matches(Regex("^[0-9a-f]{16}$"))) return null
        return ByteArray(8) { id.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun refreshIdentity(id: String) {
        val peer = peerBytes(id) ?: return
        val info = MeshServiceConnection.activeService?.peerIdentity(peer) ?: (null to false)
        val fingerprint = info.first?.joinToString("") { "%02x".format(it) }
        _identity.value = IdentityInfo(fingerprint, info.second,
            fingerprint != null && identityPrefs.getString(id, null) == fingerprint && !info.second)
    }

    /** User confirms the full fingerprint through an independent channel. */
    fun verifyIdentity(id: String, displayedFingerprint: String) {
        refreshIdentity(id)
        val current = _identity.value
        if (!current.changed && current.fingerprint == displayedFingerprint) {
            identityPrefs.edit().putString(id, displayedFingerprint).apply()
            refreshIdentity(id)
        }
    }

    fun resetIdentity(id: String) {
        val peer = peerBytes(id) ?: return
        if (MeshServiceConnection.activeService?.setPeerAllowed(peer, true) == true) {
            identityPrefs.edit().remove(id).apply()
            refreshIdentity(id)
        }
    }

    fun revokeIdentity(id: String) {
        val peer = peerBytes(id) ?: return
        if (MeshServiceConnection.activeService?.setPeerAllowed(peer, false) == true) {
            identityPrefs.edit().remove(id).apply()
            refreshIdentity(id)
        }
    }

    fun loadMessages(conversationId: String) {
        viewModelScope.launch {
            messageRepo.getMessages(conversationId).collect {
                _messages.value = it
            }
        }
    }

    fun clearSendError() {
        _sendError.value = null
    }

    /** UI only commits the outbox row. The foreground service owns all retries. */
    fun sendMessage(conversationId: String, text: String) {
        viewModelScope.launch {
            if (_isSending.value) return@launch
            _isSending.value = true
            _sendError.value = null
            try {
                val owner = MeshServiceConnection.ownNodeId.value?.joinToString("") { "%02x".format(it) }
                    ?: throw IllegalStateException("Start the mesh service to establish your local identity.")
                messageRepo.insertDirectTextMessage(
                    conversationId = conversationId,
                    recipientNodeId = conversationId.lowercase(),
                    text = text,
                    localNodeId = owner
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _sendError.value = e.message ?: "Message could not be queued"
            } finally {
                _isSending.value = false
            }
        }
    }

    fun sendAttachment(conversationId: String, uri: Uri, compressImage: Boolean = false) {
        viewModelScope.launch {
            if (_isSending.value) return@launch
            _isSending.value = true
            _sendError.value = null
            try {
                val owner = MeshServiceConnection.ownNodeId.value?.joinToString("") { "%02x".format(it) }
                    ?: error("Start the mesh service to establish your local identity.")
                val bytes = withContext(Dispatchers.IO) {
                    val resolver = getApplication<Application>().contentResolver
                    if (compressImage) ImagePreparation.compress(resolver, uri)
                    else {
                        val stream = resolver.openInputStream(uri) ?: error("Cannot open attachment")
                        stream.use { DirectMedia.readBounded(it, MultipartTransfer.MAX_BYTES) }
                    }
                }
                if (!compressImage && bytes.size <= DirectMedia.MAX_PAYLOAD_BYTES) {
                    messageRepo.insertDirectMediaMessage(conversationId.lowercase(), owner, DirectMedia.ATTACHMENT, bytes)
                } else {
                    messageRepo.insertMultipart(conversationId.lowercase(), owner, if (compressImage) MultipartTransfer.IMAGE else MultipartTransfer.FILE, bytes)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _sendError.value = e.message ?: "Attachment could not be queued"
            } finally {
                _isSending.value = false
            }
        }
    }

    /** Explicit export only; no supplied path or file type is trusted. */
    fun saveMedia(message: MessageEntity, uri: Uri) {
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val payload = if (message.type == MultipartTransfer.MANIFEST) {
                        messageRepo.completedMultipart(message)
                    } else {
                        val wire = DirectMedia.toWire(message.type, message.content) ?: error("Invalid stored media")
                        DirectMedia.payload(message.type, wire) ?: error("Invalid stored media")
                    }
                    val stream = getApplication<Application>().contentResolver.openOutputStream(uri, "w")
                        ?: error("Cannot open destination")
                    stream.use { it.write(payload); it.flush() }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _sendError.value = "Could not save media. Discard any partial export."
            }
        }
    }

    fun cancelMessage(message: MessageEntity) {
        viewModelScope.launch {
            try {
                val owner = MeshServiceConnection.ownNodeId.value?.joinToString("") { "%02x".format(it) }
                    ?: return@launch
                if (message.type == MultipartTransfer.MANIFEST) messageRepo.cancelMultipart(message, owner)
                else messageRepo.cancelDirect(message.id, owner)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _sendError.value = "Could not cancel scheduled retries."
            }
        }
    }

    fun retryMessage(message: MessageEntity) {
        if (!message.isOutgoing || (message.type != MultipartTransfer.MANIFEST && message.status !in listOf(MessageStatus.FAILED, MessageStatus.EXPIRED))) return
        viewModelScope.launch {
            if (_isSending.value) return@launch
            _isSending.value = true
            _sendError.value = null
            try {
                val owner = MeshServiceConnection.ownNodeId.value?.joinToString("") { "%02x".format(it) }
                    ?: throw IllegalStateException("Start the mesh service to establish your local identity.")
                val retried = if (message.type == MultipartTransfer.MANIFEST) messageRepo.retryMultipart(message, owner)
                    else messageRepo.retryDirect(message.id, owner)
                if (!retried) {
                    _sendError.value = "Message is not retryable or the outbound queue is full."
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _sendError.value = e.message ?: "Message could not be queued"
            } finally {
                _isSending.value = false
            }
        }
    }
}
