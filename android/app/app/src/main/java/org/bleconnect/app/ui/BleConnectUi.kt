package org.bleconnect.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.bleconnect.app.AppGraph
import org.bleconnect.app.data.SafFiles
import org.bleconnect.app.service.BleConnectService
import org.bleconnect.app.state.ConnectionStatus
import org.bleconnect.app.transfer.ClipboardSendOutcome
import org.bleconnect.app.transfer.TransferState

private val destinations = listOf("Status", "Clipboard", "Files", "Find", "Log")

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BleConnectUi(graph: AppGraph) {
    var tab by remember { mutableIntStateOf(0) }
    val context = LocalContext.current
    val dark = isSystemInDarkTheme()
    val colorScheme = when {
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && dark -> dynamicDarkColorScheme(context)
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !dark -> dynamicLightColorScheme(context)
        dark -> darkColorScheme()
        else -> lightColorScheme()
    }

    MaterialTheme(colorScheme = colorScheme) {
        Scaffold(
            topBar = {
                TopAppBar(
                    title = { Text("BLEConnect") },
                )
            },
            bottomBar = {
                NavigationBar {
                    destinations.forEachIndexed { index, label ->
                        NavigationBarItem(
                            selected = tab == index,
                            onClick = { tab = index },
                            label = { Text(label) },
                            icon = { Text(label.take(1)) },
                        )
                    }
                }
            },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                when (tab) {
                    0 -> StatusScreen(graph)
                    1 -> ClipboardScreen(graph)
                    2 -> FilesScreen(graph)
                    3 -> FindPhoneScreen(graph)
                    else -> LogScreen(graph)
                }
            }
        }
    }
}

@Composable
private fun StatusScreen(graph: AppGraph) {
    val connection by graph.appState.connection.collectAsState()
    val peer by graph.appState.peerAddress.collectAsState()
    val peerName by graph.appState.peerName.collectAsState()
    val selectedPeer by graph.appState.selectedPeerAddress.collectAsState()
    val bondedPeers by graph.appState.bondedPeers.collectAsState()
    val ready by graph.appState.sessionReady.collectAsState()
    val serviceRunning by graph.appState.serviceRunning.collectAsState()
    val lastError by graph.appState.lastError.collectAsState()
    val context = LocalContext.current

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("RFCOMM Connection", style = MaterialTheme.typography.titleMedium)
                AssistChip(
                    onClick = {},
                    label = { Text(connection.display()) },
                )
            }
            Text(
                text = if (peer != null) "${peerName ?: peer} ($peer)" else "No active peer",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "Session ready: ${if (ready) "yes" else "no"} · Service: ${if (serviceRunning) "running" else "stopped"}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilledTonalButton(
                    onClick = {
                        if (serviceRunning) BleConnectService.stop(context) else BleConnectService.start(context)
                    },
                ) {
                    Text(if (serviceRunning) "Stop service" else "Start service")
                }
                OutlinedButton(onClick = { graph.session.refreshBondedPeers() }) {
                    Text("Refresh PCs")
                }
            }
        }
    }

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Paired PC (select target)", style = MaterialTheme.typography.titleMedium)
            if (bondedPeers.isEmpty()) {
                Text(
                    "No paired Bluetooth devices found. Pair your PC in Android Bluetooth settings first.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                bondedPeers.forEach { dev ->
                    FilterChip(
                        selected = dev.address.equals(selectedPeer, ignoreCase = true),
                        onClick = {
                            graph.session.selectPeer(dev.address)
                            graph.session.disconnectCurrent()
                        },
                        label = { Text("${dev.name} (${dev.address})") },
                    )
                }
            }
        }
    }

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Permissions", style = MaterialTheme.typography.titleMedium)
            Text("BLUETOOTH_CONNECT: ${context.granted(Manifest.permission.BLUETOOTH_CONNECT, needsRuntime = Build.VERSION.SDK_INT >= 31)}")
            Text("POST_NOTIFICATIONS: ${context.granted(Manifest.permission.POST_NOTIFICATIONS, needsRuntime = Build.VERSION.SDK_INT >= 33)}")
        }
    }

    lastError?.let { code ->
        ElevatedCard(modifier = Modifier.fillMaxWidth()) {
            Row(
                Modifier.padding(16.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Last error: $code", color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                TextButton(onClick = { graph.appState.clearError() }) { Text("Dismiss") }
            }
        }
    }
}

@Composable
private fun ClipboardScreen(graph: AppGraph) {
    val enabled by graph.appState.clipboardEnabled.collectAsState()
    val connection by graph.appState.connection.collectAsState()
    val outcome by graph.appState.clipboardOutcome.collectAsState()

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text("Clipboard sync", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Receive clipboard from PC even when screen is off",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(checked = enabled, onCheckedChange = { graph.session.setClipboardEnabled(it) })
            }
            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = connection == ConnectionStatus.CONNECTED && enabled,
                onClick = {
                    val snapshot = graph.clipboard.readSnapshot()
                    graph.session.sendClipboard(snapshot?.text, snapshot?.sensitive ?: false)
                },
            ) {
                Text("Send clipboard to PC")
            }
            outcome?.let {
                Text(
                    "Last action: ${it.display()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun FilesScreen(graph: AppGraph) {
    val connection by graph.appState.connection.collectAsState()
    val transfer by graph.appState.transfer.collectAsState()
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val info = SafFiles.resolve(context.contentResolver, uri)
            if (info != null) {
                graph.session.sendFile(uri, info.name, info.size)
            }
        }
    }

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("File transfer", style = MaterialTheme.typography.titleMedium)
            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = connection == ConnectionStatus.CONNECTED,
                onClick = { picker.launch(arrayOf("*/*")) },
            ) {
                Text("Pick and send file to PC")
            }
            transfer?.let { tx ->
                Spacer(Modifier.height(4.dp))
                Text("${tx.direction} · ${tx.state}", style = MaterialTheme.typography.labelLarge)
                val progress = if (tx.total > 0) tx.transferred.toFloat() / tx.total.toFloat() else 0f
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
                Text("${tx.transferred} / ${tx.total} bytes", style = MaterialTheme.typography.bodySmall)
                if (tx.state == TransferState.SENDING || tx.state == TransferState.RECEIVING) {
                    OutlinedButton(onClick = { graph.session.cancelTransfer() }) {
                        Text("Cancel transfer")
                    }
                }
            }
        }
    }
}

@Composable
private fun FindPhoneScreen(graph: AppGraph) {
    val ringing by graph.appState.findPhoneRinging.collectAsState()

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Find phone", style = MaterialTheme.typography.titleMedium)
            Text(
                if (ringing) "Phone is currently ringing!" else "Idle — trigger Find Phone from your Linux PC.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = ringing,
                onClick = { graph.session.stopFindPhone() },
            ) {
                Text("Stop ringing")
            }
        }
    }
}

@Composable
private fun LogScreen(graph: AppGraph) {
    val entries by graph.appState.log.collectAsState()
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    ElevatedCard(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier.fillMaxSize().padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            items(entries.asReversed()) { entry ->
                Text(
                    text = "${fmt.format(Date(entry.timeMs))} [${entry.tag}] ${entry.message}",
                    fontFamily = FontFamily.Monospace,
                    style = MaterialTheme.typography.bodySmall,
                )
                HorizontalDivider()
            }
        }
    }
}

private fun ConnectionStatus.display(): String = when (this) {
    ConnectionStatus.OFFLINE -> "Waiting for PC"
    ConnectionStatus.CONNECTING -> "Connecting"
    ConnectionStatus.CONNECTED -> "Connected"
    ConnectionStatus.ERROR -> "Error"
}

private fun ClipboardSendOutcome.display(): String = when (this) {
    ClipboardSendOutcome.SENT -> "Sent to PC"
    ClipboardSendOutcome.NOTHING_TO_SEND -> "Clipboard is empty"
    ClipboardSendOutcome.SENSITIVE_SKIPPED -> "Skipped (sensitive)"
    ClipboardSendOutcome.TOO_LARGE -> "Too large (> 64 KiB)"
    ClipboardSendOutcome.PAUSED -> "Clipboard sync is paused"
    ClipboardSendOutcome.NOT_CONNECTED -> "Not connected to PC"
}

private fun android.content.Context.granted(permission: String, needsRuntime: Boolean): String {
    if (!needsRuntime) return "granted"
    return if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
        "granted"
    } else {
        "missing"
    }
}
