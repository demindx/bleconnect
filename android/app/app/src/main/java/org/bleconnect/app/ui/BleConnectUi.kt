package org.bleconnect.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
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
import org.bleconnect.app.protocol.SESSION_ENDING_ERROR_CODES
import org.bleconnect.app.service.BleConnectService
import org.bleconnect.app.state.ConnectionStatus
import org.bleconnect.app.transfer.ClipboardSendOutcome
import org.bleconnect.app.transfer.TransferState

/*
Pattern: Observer (StateFlow collection in Compose)
Where: ui/BleConnectUi.kt (this file)
Why: the UI renders only state from the shared AppState and sends commands
     back through SessionController; it never touches BlePeripheral or the
     RFCOMM link, so transport ownership stays with the foreground service
     (specification 12.2: same process, no Binder, no IPC socket).
Rejected alternative: binding the Activity to the service with a Binder - it
     adds IPC machinery inside one process and still needs flows for progress.
*/

private val destinations = listOf("Status", "Clipboard", "Files", "Find phone", "Log")

@Composable
fun BleConnectUi(graph: AppGraph) {
    var tab by remember { mutableIntStateOf(0) }

    MaterialTheme(colorScheme = darkColorScheme()) {
        Scaffold(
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
                    .padding(16.dp),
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
    val ready by graph.appState.sessionReady.collectAsState()
    val serviceRunning by graph.appState.serviceRunning.collectAsState()
    val clipboardEnabled by graph.appState.clipboardEnabled.collectAsState()
    val lastError by graph.appState.lastError.collectAsState()
    val context = LocalContext.current

    Text("Status", style = MaterialTheme.typography.titleLarge)
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Connection: ${connection.display()}")
            Text("Session ready: ${if (ready) "yes" else "no"}")
            Text("Peer: ${peer ?: "none"}")
            Text("Foreground service: ${if (serviceRunning) "running" else "stopped"}")
            Text("Clipboard sync: ${if (clipboardEnabled) "on" else "paused"}")
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("Permissions", style = MaterialTheme.typography.titleMedium)
            Text("BLUETOOTH_CONNECT: ${context.granted(Manifest.permission.BLUETOOTH_CONNECT, needsRuntime = Build.VERSION.SDK_INT >= 31)}")
            Text("BLUETOOTH_ADVERTISE: ${context.granted(Manifest.permission.BLUETOOTH_ADVERTISE, needsRuntime = Build.VERSION.SDK_INT >= 31)}")
            Text("POST_NOTIFICATIONS: ${context.granted(Manifest.permission.POST_NOTIFICATIONS, needsRuntime = Build.VERSION.SDK_INT >= 33)}")
        }
    }

    lastError?.let { code ->
        Card(modifier = Modifier.fillMaxWidth()) {
            Row(
                Modifier.padding(12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // A session-ending code means the session is over; any other
                // code is reported while the session stays up (spec 9.3/14).
                val label = if (code in SESSION_ENDING_ERROR_CODES) {
                    "Session ended: $code"
                } else {
                    "Reported error: $code"
                }
                Text(label, modifier = Modifier.weight(1f))
                TextButton(onClick = { graph.appState.clearError() }) { Text("Dismiss") }
            }
        }
    }

    if (!serviceRunning) {
        Button(onClick = { BleConnectService.start(context) }) {
            Text("Start service")
        }
    }
}

@Composable
private fun ClipboardScreen(graph: AppGraph) {
    val enabled by graph.appState.clipboardEnabled.collectAsState()
    val outcome by graph.appState.clipboardOutcome.collectAsState()
    val connection by graph.appState.connection.collectAsState()

    Text("Clipboard", style = MaterialTheme.typography.titleLarge)

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Clipboard sync")
        Switch(
            checked = enabled,
            onCheckedChange = { graph.session.setClipboardEnabled(it) },
        )
    }

    Button(
        onClick = {
            // Reading is allowed while the Activity has focus (specification 10.3).
            val snapshot = graph.clipboard.readSnapshot()
            graph.session.sendClipboard(snapshot?.text, snapshot?.sensitive ?: false)
        },
        enabled = connection == ConnectionStatus.CONNECTED,
    ) {
        Text("Send clipboard")
    }
    if (connection != ConnectionStatus.CONNECTED) {
        Text("Connect to the peer to send clipboard text.")
    }

    outcome?.let { current ->
        Text(outcomeText(current), style = MaterialTheme.typography.bodyMedium)
    }

    Text(
        "Android only shares the clipboard while an app has focus. " +
            "Received text is written by the foreground service in the background.",
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun FilesScreen(graph: AppGraph) {
    val transfer by graph.appState.transfer.collectAsState()
    val context = LocalContext.current
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val selected = SafFiles.resolve(context.contentResolver, uri)
            if (selected == null) {
                graph.appState.log("files", "could not read the selected file")
                graph.appState.setError("invalid_size")
            } else {
                graph.session.sendFile(selected.uri, selected.name, selected.size)
            }
        }
    }

    Text("Files", style = MaterialTheme.typography.titleLarge)
    Button(onClick = { picker.launch(arrayOf("*/*")) }) {
        Text("Send file…")
    }

    transfer?.let { progress ->
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // File names are shown to the user but never logged (15.2).
                Text(progress.name, style = MaterialTheme.typography.titleMedium)
                Text(progress.state.display())
                Text("${progress.transferred} / ${progress.total} bytes")
                if (progress.state in setOf(
                        TransferState.OFFERING,
                        TransferState.AWAITING_ACCEPT,
                        TransferState.SENDING,
                        TransferState.RECEIVING,
                        TransferState.VERIFYING,
                    )
                ) {
                    OutlinedButton(onClick = { graph.session.cancelTransfer() }) {
                        Text("Cancel transfer")
                    }
                }
            }
        }
    }

    Text(
        "Files are saved to Downloads/bleconnect. Received files are kept " +
            "pending until SHA-256 verification succeeds.",
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
private fun FindPhoneScreen(graph: AppGraph) {
    val ringing by graph.appState.findPhoneRinging.collectAsState()

    Text("Find phone", style = MaterialTheme.typography.titleLarge)
    if (ringing) {
        Card(modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                Text("The phone is ringing.")
                Button(onClick = { graph.session.stopFindPhone() }) {
                    Text("Stop")
                }
            }
        }
    } else {
        Text("Play a sound from the Linux tray with Find phone.")
    }
}

@Composable
private fun LogScreen(graph: AppGraph) {
    val entries by graph.appState.log.collectAsState()
    val timeFormat = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("Log", style = MaterialTheme.typography.titleLarge)
        TextButton(onClick = { graph.appState.log("ui", "log cleared") }) { Text("Add marker") }
    }
    HorizontalDivider()
    LazyColumn(modifier = Modifier.fillMaxWidth()) {
        items(entries.asReversed()) { entry ->
            Text(
                "${timeFormat.format(Date(entry.timeMs))} ${entry.tag}: ${entry.message}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

private fun ConnectionStatus.display(): String = when (this) {
    ConnectionStatus.OFFLINE -> "offline"
    ConnectionStatus.ADVERTISING -> "advertising"
    ConnectionStatus.CONNECTED -> "connected"
    ConnectionStatus.ERROR -> "error"
}

private fun TransferState.display(): String = name.lowercase().replace('_', ' ')

private fun ClipboardSendOutcome.asText(): String = name

private fun outcomeText(outcome: ClipboardSendOutcome): String = when (outcome) {
    ClipboardSendOutcome.SENT -> "Clipboard sent to the peer."
    ClipboardSendOutcome.NOTHING_TO_SEND -> "Nothing to send: the clipboard is empty."
    ClipboardSendOutcome.SENSITIVE_SKIPPED -> "Skipped: sensitive clipboard content is never sent."
    ClipboardSendOutcome.TOO_LARGE -> "Ignored: text larger than 64 KiB UTF-8."
    ClipboardSendOutcome.PAUSED -> "Clipboard sync is paused."
    ClipboardSendOutcome.NOT_CONNECTED -> "Not connected to the peer."
}

private fun android.content.Context.granted(permission: String, needsRuntime: Boolean): String {
    if (!needsRuntime) return "granted (install time)"
    return if (ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED) {
        "granted"
    } else {
        "denied"
    }
}
