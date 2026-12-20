package com.rezvani.mesh.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rezvani.mesh.R
import com.rezvani.mesh.audio.VoicePlayer
import com.rezvani.mesh.ui.components.SeverityPicker
import com.rezvani.mesh.ui.theme.MeshDimens
import com.rezvani.mesh.ui.theme.SemCritical
import com.rezvani.mesh.ui.theme.SignalBlue
import com.rezvani.mesh.ui.viewmodel.VoiceViewModel
import com.rezvani.mesh.ui.viewmodel.VoiceSendStatus

/**
 * Voice broadcast screen: record a clip (AAC/MP4, the codec the mesh
 * voice broadcast carries), pick a severity, send it as a signed
 * chunked mesh broadcast, and play received broadcasts.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun VoiceScreen(viewModel: VoiceViewModel = viewModel()) {
    val uiState by viewModel.uiState.collectAsState()
    val logs by viewModel.logs.collectAsState(listOf())
    val context = LocalContext.current
    val voicePlayer = remember { VoicePlayer(context) }
    DisposableEffect(Unit) { onDispose { voicePlayer.stop() } }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.voice_title)) },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                    titleContentColor = MaterialTheme.colorScheme.onBackground
                )
            )
        }
    ) { paddingValues ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(paddingValues)
                .verticalScroll(rememberScrollState())
                .padding(
                    horizontal = MeshDimens.screenHorizontal,
                    vertical = MeshDimens.screenTop
                ),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(MeshDimens.itemGap)
        ) {
            SeverityPicker(
                selectedLevel = uiState.selectedSeverity,
                onLevelSelected = { viewModel.updateSeverity(it) },
                modifier = Modifier.fillMaxWidth()
            )

            Button(
                onClick = {
                    if (!uiState.recording) viewModel.startRecording() else viewModel.stopRecording()
                },
                enabled = !(uiState.sendStatus is VoiceSendStatus.Submitting),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(MeshDimens.primaryButtonHeight),
                colors = ButtonDefaults.buttonColors(containerColor = SemCritical)
            ) {
                Text(if (uiState.recording) stringResource(R.string.voice_stop_recording) else stringResource(R.string.voice_start_recording))
            }

            val status = uiState.sendStatus
            when (status) {
                is VoiceSendStatus.Submitting -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(stringResource(R.string.voice_sending), style = MaterialTheme.typography.bodySmall)
                }
                is VoiceSendStatus.Queued -> {
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        color = SignalBlue.copy(alpha = 0.14f),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(status.message, style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(MeshDimens.cardPadding))
                    }
                }
                is VoiceSendStatus.Failed -> {
                    Text(status.message, style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error)
                }
                else -> {}
            }

            uiState.recordedClip?.let { _ ->
                Button(
                    onClick = { viewModel.sendRecorded() },
                    enabled = !(uiState.sendStatus is VoiceSendStatus.Submitting),
                    modifier = Modifier.fillMaxWidth().height(MeshDimens.primaryButtonHeight)
                ) {
                    Text(stringResource(R.string.voice_send))
                }
            }

            if (logs.isEmpty()) {
                Text(stringResource(R.string.voice_no_broadcasts), style = MaterialTheme.typography.bodyMedium)
            } else {
                logs.forEach { entry ->
                    Surface(
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(MeshDimens.cardPadding),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text("severity=${entry.severity} codec=${entry.codec} duration=${entry.durationMs}ms sender=${entry.senderNodeId}")
                            val play = {
                                val bytes = java.io.File(entry.audioFilePath).readBytes()
                                voicePlayer.play(entry.severity, entry.codec.toByte(), bytes)
                            }
                            Button(onClick = play) {
                                Icon(Icons.Default.PlayArrow, null, Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}
