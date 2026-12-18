package com.rezvani.mesh.ui.screens

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material.icons.filled.AttachFile
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.Mic
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.core.content.ContextCompat
import android.Manifest
import android.content.pm.PackageManager
import com.rezvani.mesh.data.repositories.DirectMedia
import com.rezvani.mesh.data.repositories.MultipartTransfer
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rezvani.mesh.R
import com.rezvani.mesh.data.entities.MessageStatus
import com.rezvani.mesh.data.entities.MessageEntity
import com.rezvani.mesh.ui.viewmodel.ChatDetailViewModel
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.*

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatDetailScreen(
    conversationId: String,
    contactName: String,
    onNavigateBack: () -> Unit,
    viewModel: ChatDetailViewModel = viewModel()
) {
    val allRows by viewModel.messages.collectAsState(initial = emptyList())
    val messages = remember(allRows) { allRows.filter { it.type != MultipartTransfer.CHUNK } }
    val chunkGroups = remember(allRows) { allRows.filter { it.type == MultipartTransfer.CHUNK }.groupBy { it.senderId to it.content.take(32) } }
    val isSending by viewModel.isSending.collectAsState()
    val voiceState by viewModel.voiceState.collectAsState()
    val playing by viewModel.playing.collectAsState()
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val microphonePermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) viewModel.startVoice()
        else if (!granted) viewModel.microphoneDenied()
    }
    DisposableEffect(lifecycle, conversationId) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                viewModel.discardVoice()
                viewModel.stopPlayback()
            }
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            viewModel.discardVoice()
            viewModel.stopPlayback()
        }
    }
    val sendError by viewModel.sendError.collectAsState()
    val snackbarHostState = remember { SnackbarHostState() }
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    var messageText by remember { mutableStateOf("") }
    var previewMessage by remember(conversationId) { mutableStateOf<MessageEntity?>(null) }
    previewMessage?.let { message ->
        val preview by produceState<Result<android.graphics.Bitmap>?>(null, message.id) {
            value = try {
                Result.success(viewModel.imageThumbnail(message))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Result.failure(failure)
            }
        }
        AlertDialog(
            onDismissRequest = { previewMessage = null },
            title = { Text("Image preview") },
            text = {
                val result = preview
                val bitmap = result?.getOrNull()
                when {
                    bitmap != null -> androidx.compose.foundation.Image(
                        bitmap = bitmap.asImageBitmap(),
                        contentDescription = "Received image thumbnail",
                        modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp)
                    )
                    result == null -> CircularProgressIndicator()
                    else -> Text("Image preview is unavailable.")
                }
            },
            confirmButton = { TextButton(onClick = { previewMessage = null }) { Text("Close") } }
        )
    }
    var pendingSave by remember { mutableStateOf<MessageEntity?>(null) }
    val attachmentPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.sendAttachment(conversationId, uri)
    }
    val imagePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) viewModel.sendAttachment(conversationId, uri, compressImage = true)
    }
    val savePicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val message = pendingSave
        pendingSave = null
        if (uri != null && message != null) viewModel.saveMedia(message, uri)
    }
    val identity by viewModel.identity.collectAsState()
    var showIdentity by remember { mutableStateOf(false) }
    var confirmRevoke by remember { mutableStateOf(false) }
    var confirmReset by remember { mutableStateOf(false) }
    LaunchedEffect(conversationId) {
        while (true) {
            viewModel.refreshIdentity(conversationId)
            kotlinx.coroutines.delay(3000)
        }
    }
    if (showIdentity) {
        AlertDialog(onDismissRequest = { showIdentity = false },
            title = { Text("Peer identity") },
            text = { Column {
                Text(if (identity.changed) "Identity changed. Communication is blocked." else if (identity.verified) "Verified" else if (identity.pending) "Pinned; awaiting authenticated discovery" else "Unverified")
                Text(identity.fingerprint ?: "Signing key unavailable")
                Text("Compare the full fingerprint with your contact through a trusted channel.")
            } },
            confirmButton = {
                TextButton(enabled = identity.fingerprint != null && !identity.changed, onClick = {
                    identity.fingerprint?.let { viewModel.verifyIdentity(conversationId, it) }
                    showIdentity = false
                }) { Text("Confirm comparison") }
            },
            dismissButton = { Row {
                TextButton(onClick = { showIdentity = false; confirmReset = true }) { Text("Reset peer") }
                TextButton(onClick = { showIdentity = false; confirmRevoke = true }) { Text("Revoke peer") }
            } })
    }
    if (confirmReset) {
        AlertDialog(onDismissRequest = { confirmReset = false }, title = { Text("Reset peer identity?") },
            text = { Text("This removes the pinned session and permits a fresh announcement. Verify the fingerprint again before trusting the peer.") },
            confirmButton = { TextButton(onClick = { viewModel.resetIdentity(conversationId); confirmReset = false }) { Text("Reset") } },
            dismissButton = { TextButton(onClick = { confirmReset = false }) { Text("Cancel") } })
    }
    if (confirmRevoke) {
        AlertDialog(onDismissRequest = { confirmRevoke = false }, title = { Text("Revoke peer?") },
            text = { Text("This blocks the peer and removes its local session.") },
            confirmButton = { TextButton(onClick = { viewModel.revokeIdentity(conversationId); confirmRevoke = false }) { Text("Revoke") } },
            dismissButton = { TextButton(onClick = { confirmRevoke = false }) { Text("Cancel") } })
    }

    LaunchedEffect(conversationId) { viewModel.loadMessages(conversationId) }
    LaunchedEffect(messages.size) {
        if (messages.isNotEmpty()) listState.animateScrollToItem(0)
    }
    LaunchedEffect(sendError) {
        sendError?.let {
            snackbarHostState.showSnackbar(it)
            viewModel.clearSendError()
        }
    }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = contactName,
                        style = MaterialTheme.typography.titleMedium
                    )
                },
                actions = {
                    TextButton(onClick = { viewModel.refreshIdentity(conversationId); showIdentity = true }) {
                        Text(if (identity.changed) "Key changed" else if (identity.verified) "Verified" else "Verify")
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.back))
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    titleContentColor = MaterialTheme.colorScheme.onPrimaryContainer
                )
            )
        },
        bottomBar = {
            Surface(modifier = Modifier.fillMaxWidth(), tonalElevation = 3.dp) {
                Column {
                    if (voiceState != ChatDetailViewModel.VoiceState.IDLE) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text(when (voiceState) {
                                ChatDetailViewModel.VoiceState.RECORDING -> "Recording · up to 30 seconds"
                                ChatDetailViewModel.VoiceState.READY -> "Voice clip ready"
                                else -> "Queuing voice clip"
                            }, modifier = Modifier.weight(1f))
                            if (voiceState == ChatDetailViewModel.VoiceState.RECORDING) {
                                TextButton(onClick = viewModel::finishVoice) { Text("Stop") }
                            }
                            if (voiceState == ChatDetailViewModel.VoiceState.READY) {
                                TextButton(onClick = { viewModel.sendVoice(conversationId) }) { Text("Send") }
                            }
                            if (voiceState != ChatDetailViewModel.VoiceState.QUEUING) {
                                TextButton(onClick = viewModel::discardVoice) { Text("Discard") }
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    IconButton(enabled = !isSending, onClick = { attachmentPicker.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Default.AttachFile, contentDescription = "Attach file (up to 512 KiB)")
                    }
                    IconButton(enabled = !isSending, onClick = { imagePicker.launch(arrayOf("image/*")) }) {
                        Icon(Icons.Default.Image, contentDescription = "Compress and attach image")
                    }
                    IconButton(enabled = !isSending && voiceState == ChatDetailViewModel.VoiceState.IDLE, onClick = {
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) viewModel.startVoice()
                        else microphonePermission.launch(Manifest.permission.RECORD_AUDIO)
                    }) {
                        Icon(Icons.Default.Mic, contentDescription = "Record voice clip")
                    }
                    }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                        .navigationBarsPadding()
                        .imePadding(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedTextField(
                        value = messageText,
                        onValueChange = { messageText = it },
                        modifier = Modifier.weight(1f),
                        placeholder = { Text(stringResource(R.string.type_message)) },
                        shape = RoundedCornerShape(24.dp),
                        maxLines = 4,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.outline.copy(alpha = 0.5f)
                        )
                    )
                    FilledIconButton(
                        onClick = {
                            if (messageText.isNotBlank() && !isSending) {
                                coroutineScope.launch {
                                    viewModel.sendMessage(conversationId, messageText)
                                    messageText = ""
                                }
                            }
                        },
                        enabled = messageText.isNotBlank() && !isSending
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Send, contentDescription = stringResource(R.string.send))
                    }
                }
                }
            }
        }
    ) { paddingValues ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
        ) {
            if (messages.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        text = stringResource(R.string.no_messages_yet),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    reverseLayout = true,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(messages, key = { it.id }) { message ->
                        val transfer = if (message.type == MultipartTransfer.MANIFEST) {
                            MultipartTransfer.manifestFromStored(message.content)?.let { manifest ->
                                val chunks = chunkGroups[message.senderId to manifest.id].orEmpty()
                                val received = if (message.isOutgoing) chunks.count { it.remoteReceivedAtMs != null }
                                    else chunks.count { MultipartTransfer.chunkFromStored(it.content) != null }
                                val parts = listOf(message) + chunks
                                TransferProgress(received, manifest.count,
                                    parts.any { it.status in listOf(MessageStatus.FAILED, MessageStatus.EXPIRED) },
                                    parts.any { it.status == MessageStatus.CANCELLED },
                                    message.isOutgoing && parts.any { it.status in listOf(MessageStatus.QUEUED, MessageStatus.LOCAL_TRANSPORT_ACCEPTED) })
                            }
                        } else null
                        MessageBubble(
                            message = message,
                            onRetry = if (!isSending) {
                                { viewModel.retryMessage(message) }
                            } else {
                                null
                            },
                            onCancel = { viewModel.cancelMessage(message) },
                            transfer = transfer,
                            voicePlaying = playing == message.id,
                            onPreviewImage = if (message.type == MultipartTransfer.MANIFEST &&
                                MultipartTransfer.manifestFromStored(message.content)?.mediaKind == MultipartTransfer.IMAGE &&
                                (message.isOutgoing || transfer?.complete == true)) {
                                { previewMessage = message }
                            } else null,
                            onPlayVoice = if (message.type == DirectMedia.VOICE ||
                                (message.type == MultipartTransfer.MANIFEST &&
                                    MultipartTransfer.manifestFromStored(message.content)?.mediaKind == MultipartTransfer.VOICE &&
                                    (message.isOutgoing || transfer?.complete == true))) {
                                { viewModel.playVoice(message) }
                            } else null,
                            onSaveMedia = if (DirectMedia.isMedia(message.type) &&
                                (message.type != MultipartTransfer.MANIFEST || message.isOutgoing || transfer?.complete == true)) {
                                {
                                    pendingSave = message
                                    val mediaKind = MultipartTransfer.manifestFromStored(message.content)?.mediaKind
                                    savePicker.launch(when {
                                        message.type == DirectMedia.VOICE || mediaKind == MultipartTransfer.VOICE -> "voice.m4a"
                                        mediaKind == MultipartTransfer.IMAGE -> "image.jpg"
                                        else -> "attachment.bin"
                                    })
                                }
                            } else null
                        )
                    }
                }
            }
        }
    }
}

data class TransferProgress(val received: Int, val total: Int, val failed: Boolean, val cancelled: Boolean, val active: Boolean) {
    val complete: Boolean get() = received == total && total > 0
}

@Composable
fun MessageBubble(
    message: MessageEntity,
    onRetry: (() -> Unit)? = null,
    onCancel: (() -> Unit)? = null,
    onSaveMedia: (() -> Unit)? = null,
    transfer: TransferProgress? = null,
    voicePlaying: Boolean = false,
    onPlayVoice: (() -> Unit)? = null,
    onPreviewImage: (() -> Unit)? = null
) {
    val isOutgoing = message.isOutgoing
    val dateFormat = remember { SimpleDateFormat("HH:mm", Locale.getDefault()) }
    val timeString = dateFormat.format(Date(message.timestamp))

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isOutgoing) Arrangement.End else Arrangement.Start
    ) {
        Surface(
            shape = RoundedCornerShape(
                topStart = 16.dp, topEnd = 16.dp,
                bottomStart = if (isOutgoing) 16.dp else 4.dp,
                bottomEnd = if (isOutgoing) 4.dp else 16.dp
            ),
            color = if (isOutgoing)
                MaterialTheme.colorScheme.primaryContainer
            else
                MaterialTheme.colorScheme.secondaryContainer,
            modifier = Modifier.widthIn(max = 280.dp)
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text(
                    text = if (DirectMedia.isMedia(message.type)) DirectMedia.label(message.type, message.content) else message.content,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isOutgoing)
                        MaterialTheme.colorScheme.onPrimaryContainer
                    else
                        MaterialTheme.colorScheme.onSecondaryContainer
                )
                if (transfer != null) {
                    LinearProgressIndicator(
                        progress = { transfer.received.toFloat() / transfer.total.coerceAtLeast(1) },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Text(when {
                        transfer.complete -> if (isOutgoing) "File received" else "File verified"
                        transfer.cancelled -> "Transfer cancelled locally"
                        transfer.failed -> "Transfer interrupted"
                        else -> "${transfer.received}/${transfer.total} chunks"
                    }, style = MaterialTheme.typography.labelSmall)
                    Row {
                        if (transfer.active && onCancel != null) TextButton(onClick = onCancel) { Text("Cancel") }
                        if (transfer.failed && !transfer.cancelled && onRetry != null) TextButton(onClick = onRetry) { Text("Retry") }
                    }
                }
                if (onPlayVoice != null) TextButton(onClick = onPlayVoice) { Text(if (voicePlaying) "Stop voice" else "Play voice") }
                if (onPreviewImage != null) TextButton(onClick = onPreviewImage) { Text("Preview image") }
                if (onSaveMedia != null) {
                    TextButton(onClick = onSaveMedia) { Text("Save file") }
                }
                Spacer(modifier = Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = timeString,
                        style = MaterialTheme.typography.labelSmall,
                        color = if (isOutgoing)
                            MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
                        else
                            MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.7f)
                    )
                    if (isOutgoing && transfer == null) {
                        Spacer(modifier = Modifier.width(4.dp))
                        MessageStatusIndicator(status = message.status)
                        if (message.deliveryManaged && message.status in listOf(MessageStatus.QUEUED, MessageStatus.LOCAL_TRANSPORT_ACCEPTED) && onCancel != null) {
                            IconButton(onClick = onCancel, modifier = Modifier.size(48.dp)) {
                                Icon(Icons.Default.Close, contentDescription = stringResource(R.string.cancel_retries), modifier = Modifier.size(16.dp))
                            }
                        }
                        if (message.status in listOf(MessageStatus.FAILED, MessageStatus.EXPIRED) && onRetry != null) {
                            IconButton(
                                onClick = onRetry,
                                modifier = Modifier.size(48.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Refresh,
                                    contentDescription = stringResource(R.string.retry_message),
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MessageStatusIndicator(status: Int) {
    if (status == com.rezvani.mesh.data.entities.MessageStatus.QUEUED) {
        val queuedDescription = stringResource(R.string.status_queued)
        CircularProgressIndicator(
            modifier = Modifier
                .size(14.dp)
                .semantics { contentDescription = queuedDescription },
            strokeWidth = 1.5.dp,
            color = MaterialTheme.colorScheme.outline
        )
        return
    }
    val (icon, tint, description) = when (status) {
        MessageStatus.CANCELLED ->
            Triple(Icons.Default.Close, MaterialTheme.colorScheme.outline, stringResource(R.string.status_retries_cancelled))
        MessageStatus.EXPIRED ->
            Triple(Icons.Default.Warning, MaterialTheme.colorScheme.error, stringResource(R.string.status_retry_expired))
        com.rezvani.mesh.data.entities.MessageStatus.REMOTE_RECEIVED ->
            Triple(Icons.Default.DoneAll, MaterialTheme.colorScheme.primary, stringResource(R.string.status_remote_received))
        com.rezvani.mesh.data.entities.MessageStatus.READ ->
            Triple(Icons.Default.DoneAll, MaterialTheme.colorScheme.primary, stringResource(R.string.status_remote_received))
        com.rezvani.mesh.data.entities.MessageStatus.FAILED ->
            Triple(Icons.Default.Warning, MaterialTheme.colorScheme.error, stringResource(R.string.status_failed_to_queue))
        else -> Triple(Icons.Default.Check, MaterialTheme.colorScheme.outline, stringResource(R.string.status_local_transport_accepted))
    }
    Icon(imageVector = icon, contentDescription = description, modifier = Modifier.size(14.dp), tint = tint)
}
