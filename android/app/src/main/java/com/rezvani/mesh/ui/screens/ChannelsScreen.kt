package com.rezvani.mesh.ui.screens

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.rezvani.mesh.ui.viewmodel.ChannelsViewModel
import com.rezvani.mesh.ui.viewmodel.ManagedChannelView

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChannelsScreen(
    onChannelClick: (Int, String) -> Unit,
    onCreateChannel: () -> Unit,
    viewModel: ChannelsViewModel = viewModel()
) {
    val channels by viewModel.channels.collectAsState()
    val error by viewModel.error.collectAsState()
    val busy by viewModel.busy.collectAsState()
    var manage by remember { mutableStateOf<ManagedChannelView?>(null) }
    var leaving by remember { mutableStateOf<ManagedChannelView?>(null) }
    var peer by remember { mutableStateOf("") }
    var grant by remember { mutableStateOf("") }
    Scaffold(topBar = { TopAppBar(title = { Text("Channels") }, actions = {
        IconButton(onClick = onCreateChannel) { Icon(Icons.Default.Add, contentDescription = "Create or join") }
    }) }) { padding ->
        LazyColumn(Modifier.fillMaxSize().padding(padding), contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Text("Public channels are discoverable; all membership requires owner approval. Legacy shared-key channels are not shown here.")
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (channels.isEmpty()) Text("No managed channels discovered or joined.")
            }
            items(channels, key = { it.id }) { channel ->
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(channel.name, style = MaterialTheme.typography.titleMedium)
                        Text(channel.description)
                        Text("Owner: ${channel.owner}")
                        Text("${if (channel.isPrivate) "Private" else "Public"} · epoch ${channel.epoch} · " +
                            if (channel.joined) "${channel.members} authorized members" else "Invitation or updated epoch required")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (channel.joined) TextButton(onClick = { onChannelClick(channel.id, channel.name) }) { Text("Open") }
                            if (channel.isOwner) TextButton(onClick = { peer = ""; grant = ""; manage = channel }) { Text("Manage") }
                            if (channel.joined || channel.isOwner) TextButton(onClick = { leaving = channel }) { Text("Leave") }
                        }
                    }
                }
            }
        }
    }
    manage?.let { channel ->
        AlertDialog(onDismissRequest = { manage = null; grant = "" }, title = { Text("Manage ${channel.name}") },
            text = {
                Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Add or refresh a member using their verified Node ID. Adding or removing a member rotates the epoch; send updated invitations to remaining members.")
                    OutlinedTextField(peer, { peer = it.take(16); grant = "" }, label = { Text("Recipient Node ID") })
                    Row {
                        TextButton(enabled = !busy, onClick = { viewModel.grant(channel.id, peer) { grant = it } }) { Text("Issue grant") }
                        TextButton(enabled = !busy, onClick = { grant = ""; viewModel.revoke(channel.id, peer) }) { Text("Revoke") }
                    }
                    TextButton(enabled = !busy, onClick = { grant = ""; viewModel.rotate(channel.id) }) { Text("Rotate epoch") }
                    if (grant.isNotEmpty()) SelectionContainer { Text(grant, style = MaterialTheme.typography.bodySmall) }
                    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                }
            },
            confirmButton = { TextButton(onClick = { manage = null; grant = "" }) { Text("Done") } })
    }
    leaving?.let { channel ->
        AlertDialog(onDismissRequest = { leaving = null }, title = { Text("Leave ${channel.name}?") },
            text = { Text("Your local key will be removed. Rejoining requires a newer owner-authorized epoch. Leaving does not erase previously received messages.") },
            confirmButton = { TextButton(onClick = { viewModel.leave(channel.id); leaving = null }) { Text("Leave") } },
            dismissButton = { TextButton(onClick = { leaving = null }) { Text("Cancel") } })
    }
}
