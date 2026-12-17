// android/app/src/main/java/com/rezvani/mesh/ui/viewmodel/ChatDetailViewModel.kt

package com.rezvani.mesh.ui.viewmodel

import android.app.Application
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

    fun retryMessage(message: MessageEntity) {
        if (!message.isOutgoing || message.status != MessageStatus.FAILED) return
        viewModelScope.launch {
            if (_isSending.value) return@launch
            _isSending.value = true
            _sendError.value = null
            try {
                val owner = MeshServiceConnection.ownNodeId.value?.joinToString("") { "%02x".format(it) }
                    ?: throw IllegalStateException("Start the mesh service to establish your local identity.")
                if (!messageRepo.retryDirect(message.id, owner)) {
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
