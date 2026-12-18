package com.rezvani.mesh.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rezvani.mesh.ui.viewmodel.ChannelsViewModel
import kotlinx.coroutines.flow.StateFlow

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CreateChannelScreen(
    onNavigateBack: () -> Unit,
    onChannelCreated: () -> Unit,
    onScanChannelQr: () -> Unit = {},
    channelQrScanResult: StateFlow<String?>? = null,
    viewModel: ChannelsViewModel = viewModel()
) {
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    var privateChannel by remember { mutableStateOf(false) }
    var owner by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    val error by viewModel.error.collectAsState()
    val busy by viewModel.busy.collectAsState()
    Scaffold(topBar = {
        TopAppBar(title = { Text("Create or join channel") }, navigationIcon = {
            IconButton(onClick = onNavigateBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
            }
        })
    }) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).padding(20.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            OutlinedTextField(name, { name = it.take(80) }, label = { Text("Channel name") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(description, { description = it.take(256) }, label = { Text("Description") }, modifier = Modifier.fillMaxWidth())
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Switch(privateChannel, { privateChannel = it })
                Text(if (privateChannel) "Private (not advertised)" else "Public (discoverable, owner approval required)")
            }
            Button(onClick = { viewModel.create(name, description, privateChannel, onChannelCreated) },
                enabled = !busy && name.isNotBlank(), modifier = Modifier.fillMaxWidth()) { Text("Create channel") }
            HorizontalDivider()
            Text("Accept owner invitation", style = MaterialTheme.typography.titleMedium)
            Text("Compare the owner's full Ed25519 public key independently before accepting. Only the intended recipient can decrypt the invitation.")
            OutlinedTextField(owner, { owner = it.take(64) }, label = { Text("Verified owner full Ed25519 public key") }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(token, { token = it.take(22000) }, label = { Text("Encrypted invitation") }, modifier = Modifier.fillMaxWidth(), maxLines = 5)
            Button(onClick = { viewModel.accept(owner, token, onChannelCreated) }, enabled = !busy && owner.length == 64 && token.isNotBlank(),
                modifier = Modifier.fillMaxWidth()) { Text("Accept invitation") }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
