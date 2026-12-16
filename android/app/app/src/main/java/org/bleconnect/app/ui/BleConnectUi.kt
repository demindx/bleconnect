package org.bleconnect.app.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.bleconnect.app.AppGraph
import org.bleconnect.app.data.SafFiles
import org.bleconnect.app.service.BackgroundClipboardWatcher
import org.bleconnect.app.service.BleConnectControlsService
import org.bleconnect.app.service.BleConnectNotificationListener
import org.bleconnect.app.service.BleConnectService
import org.bleconnect.app.service.CommandTileHelper
import org.bleconnect.app.state.ConnectionStatus
import org.bleconnect.app.transfer.ClipboardSendOutcome
import org.bleconnect.app.transfer.TransferDirection
import org.bleconnect.app.transfer.TransferProgress
import org.bleconnect.app.transfer.TransferState

private enum class NavDestination(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
) {
    OVERVIEW("Overview", "Connection status, quick clipboard, and phone finder", BleConnectIcons.Overview),
    COMMANDS("Commands", "Run PC shell commands or pin them to SmartHome controls", BleConnectIcons.Commands),
    FILES("Files", "Send files to your PC or monitor active transfers", BleConnectIcons.Files),
    DEVICES("Devices", "Select your paired Linux/Windows PC for RFCOMM sync", BleConnectIcons.Devices),
    SETTINGS("Settings", "Permissions, seamless clipboard, and activity log", BleConnectIcons.Settings),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BleConnectUi(graph: AppGraph) {
    var selectedTab by rememberSaveable { mutableIntStateOf(0) }
    val connection by graph.appState.connection.collectAsState()
    val lastError by graph.appState.lastError.collectAsState()
    val destinations = remember { NavDestination.entries }
    val current = destinations[selectedTab]

    BleConnectTheme {
        val ext = LocalExtendedColors.current
        Scaffold(
            containerColor = MaterialTheme.colorScheme.surface,
            topBar = {
                TopAppBar(
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                        titleContentColor = MaterialTheme.colorScheme.onSurface,
                    ),
                    title = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            IconBadge(
                                icon = BleConnectIcons.Bluetooth,
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                size = 34.dp,
                            )
                            Column {
                                Text(
                                    text = "BLEConnect",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = "RFCOMM v2",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    },
                    actions = {
                        val (bg, dot, fg) = connectionPillColors(connection, ext)
                        Box(modifier = Modifier.padding(end = 12.dp)) {
                            StatusPill(bg = bg, dot = dot, fg = fg, text = connection.display())
                        }
                    },
                )
            },
            bottomBar = {
                NavigationBar(
                    containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                ) {
                    destinations.forEachIndexed { index, dest ->
                        NavigationBarItem(
                            selected = selectedTab == index,
                            onClick = { selectedTab = index },
                            icon = {
                                Icon(
                                    imageVector = dest.icon,
                                    contentDescription = dest.title,
                                    modifier = Modifier.size(22.dp),
                                )
                            },
                            label = { Text(dest.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
            },
        ) { padding ->
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
                    .padding(horizontal = 16.dp),
            ) {
                // Consistent M3 Page Header matching Desktop
                Text(
                    text = current.title,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = current.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))

                lastError?.let { code ->
                    ErrorBanner(
                        message = code,
                        onDismiss = { graph.appState.clearError() },
                    )
                    Spacer(Modifier.height(12.dp))
                }

                when (current) {
                    NavDestination.OVERVIEW -> OverviewScreen(
                        graph = graph,
                        onOpenFiles = { selectedTab = NavDestination.FILES.ordinal },
                    )
                    NavDestination.COMMANDS -> CommandsScreen(graph)
                    NavDestination.FILES -> FilesScreen(graph)
                    NavDestination.DEVICES -> DevicesScreen(graph)
                    NavDestination.SETTINGS -> SettingsScreen(graph)
                }
            }
        }
    }
}

@Composable
private fun OverviewScreen(graph: AppGraph, onOpenFiles: () -> Unit) {
    val connection by graph.appState.connection.collectAsState()
    val peer by graph.appState.peerAddress.collectAsState()
    val peerName by graph.appState.peerName.collectAsState()
    val ready by graph.appState.sessionReady.collectAsState()
    val serviceRunning by graph.appState.serviceRunning.collectAsState()
    val clipboardEnabled by graph.appState.clipboardEnabled.collectAsState()
    val outcome by graph.appState.clipboardOutcome.collectAsState()
    val transfer by graph.appState.transfer.collectAsState()
    val ringing by graph.appState.findPhoneRinging.collectAsState()
    val context = LocalContext.current
    val ext = LocalExtendedColors.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // High-priority Find Phone ringing banner
        if (ringing) {
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(24.dp),
                colors = CardDefaults.cardColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                ),
            ) {
                Column(
                    modifier = Modifier.padding(18.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        IconBadge(
                            icon = BleConnectIcons.Bell,
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                            size = 42.dp,
                        )
                        Column {
                            Text(
                                text = "Find phone is ringing",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onErrorContainer,
                            )
                            Text(
                                text = "Triggered from your Linux PC",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f),
                            )
                        }
                    }
                    Button(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = { graph.session.stopFindPhone() },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = MaterialTheme.colorScheme.error,
                            contentColor = MaterialTheme.colorScheme.onError,
                        ),
                    ) {
                        Text("Stop ringing")
                    }
                }
            }
        }

        // Hero Connection Card
        val isConnected = connection == ConnectionStatus.CONNECTED
        val heroBorder = if (isConnected) {
            BorderStroke(1.dp, ext.success.copy(alpha = 0.4f))
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
        }
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
            ),
            border = heroBorder,
        ) {
            Column(
                modifier = Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    IconBadge(
                        icon = BleConnectIcons.Bluetooth,
                        containerColor = if (isConnected) ext.successContainer else MaterialTheme.colorScheme.primaryContainer,
                        contentColor = if (isConnected) ext.onSuccessContainer else MaterialTheme.colorScheme.onPrimaryContainer,
                        size = 44.dp,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = peerName ?: if (peer != null) "Paired PC" else "Waiting for PC",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (peer != null) {
                                "$peer · ${if (ready) "Session ready" else "Handshaking..."}"
                            } else {
                                if (serviceRunning) "Service running · scanning for paired PC" else "Background service is stopped"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    FilledTonalButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            if (serviceRunning) BleConnectService.stop(context) else BleConnectService.start(context)
                        },
                    ) {
                        Text(if (serviceRunning) "Stop service" else "Start service")
                    }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = isConnected,
                        onClick = onOpenFiles,
                    ) {
                        Text("Send file")
                    }
                }
            }
        }

        // Active transfer summary right on Overview
        transfer?.takeIf { isTransferActive(it.state) }?.let { tx ->
            ActiveTransferCard(
                tx = tx,
                onCancel = { graph.session.cancelTransfer() },
            )
        }

        // Quick Clipboard Card
        M3Card {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                IconBadge(
                    icon = BleConnectIcons.Clipboard,
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    size = 40.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Clipboard sync",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (clipboardEnabled) {
                            "Receive PC clipboard automatically"
                        } else {
                            "Clipboard synchronization is paused"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Switch(
                    checked = clipboardEnabled,
                    onCheckedChange = { graph.session.setClipboardEnabled(it) },
                )
            }

            Spacer(Modifier.height(12.dp))

            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = isConnected && clipboardEnabled,
                onClick = {
                    val snapshot = graph.clipboard.readSnapshot()
                    graph.session.sendClipboard(snapshot?.text, snapshot?.sensitive ?: false)
                },
            ) {
                Text("Send phone clipboard to PC")
            }

            outcome?.let { last ->
                Spacer(Modifier.height(6.dp))
                Text(
                    text = "Last action: ${last.display()}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun CommandsScreen(graph: AppGraph) {
    val connection by graph.appState.connection.collectAsState()
    val commands by graph.appState.remoteCommands.collectAsState()
    val lastResult by graph.appState.lastCommandResult.collectAsState()
    val ext = LocalExtendedColors.current
    val connected = connection == ConnectionStatus.CONNECTED
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        lastResult?.let { res ->
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                color = if (res.ok) ext.successContainer else MaterialTheme.colorScheme.errorContainer,
            ) {
                Row(
                    modifier = Modifier.padding(start = 14.dp, top = 6.dp, bottom = 6.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${res.commandId}: ${res.message.ifBlank { if (res.ok) "Executed" else "Failed" }}",
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Medium,
                        color = if (res.ok) ext.onSuccessContainer else MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { graph.appState.setCommandResult(null) },
                        modifier = Modifier.size(32.dp),
                    ) {
                        Icon(
                            imageVector = BleConnectIcons.Close,
                            contentDescription = "Dismiss",
                            tint = if (res.ok) ext.onSuccessContainer else MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                }
            }
        }

        M3Card {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                IconBadge(
                    icon = BleConnectIcons.Commands,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    size = 40.dp,
                )
                Column {
                    Text(
                        text = "PC Commands",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Configure commands on your PC. You can also pin them in Quick Settings → Device control.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            if (commands.isEmpty()) {
                Text(
                    text = "No commands synced yet. Connect to your PC running BLEConnect to receive your command list.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                commands.forEachIndexed { idx, cmd ->
                    if (idx > 0) {
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 8.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = cmd.name,
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && idx < CommandTileHelper.MAX_SLOTS) {
                            OutlinedButton(
                                onClick = {
                                    CommandTileHelper.requestAddTile(context, idx, cmd)
                                },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            ) {
                                Text("+ Tile")
                            }
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            OutlinedButton(
                                onClick = {
                                    BleConnectControlsService.requestAddCommand(context, cmd)
                                },
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                            ) {
                                Text("Pin")
                            }
                        }
                        FilledTonalButton(
                            enabled = connected,
                            onClick = { graph.session.runRemoteCommand(cmd.id) },
                        ) {
                            Text("Run")
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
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
            } else {
                graph.appState.setError("invalid_file")
                graph.appState.log("files", "selected document could not be read (unsupported or virtual file)")
            }
        }
    }
    val transferActive = transfer?.let { isTransferActive(it.state) } == true

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        M3Card {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                IconBadge(
                    icon = BleConnectIcons.Upload,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    size = 40.dp,
                )
                Column {
                    Text(
                        text = "Send file to PC",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Files received from PC are saved to Download/bleconnect",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            Spacer(Modifier.height(14.dp))
            Button(
                modifier = Modifier.fillMaxWidth(),
                enabled = connection == ConnectionStatus.CONNECTED && !transferActive,
                onClick = { picker.launch(arrayOf("*/*")) },
            ) {
                Text(if (transferActive) "Transfer in progress..." else "Pick and send file")
            }
        }

        if (transfer != null) {
            ActiveTransferCard(
                tx = transfer!!,
                onCancel = { graph.session.cancelTransfer() },
            )
        } else {
            M3Card {
                Text(
                    text = "Transfer status",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "No transfers yet in this session. Pick a file above or send one from your Linux PC.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(8.dp))
    }
}

private fun isTransferActive(state: TransferState): Boolean =
    state == TransferState.OFFERING ||
        state == TransferState.AWAITING_ACCEPT ||
        state == TransferState.SENDING ||
        state == TransferState.RECEIVING ||
        state == TransferState.VERIFYING

@Composable
private fun ActiveTransferCard(
    tx: TransferProgress,
    onCancel: () -> Unit,
) {
    val ext = LocalExtendedColors.current
    val isActive = isTransferActive(tx.state)
    val progress = if (tx.total > 0) (tx.transferred.toFloat() / tx.total.toFloat()).coerceIn(0f, 1f) else 0f
    val icon = if (tx.direction == TransferDirection.SEND) BleConnectIcons.Upload else BleConnectIcons.Download
    val dirLabel = if (tx.direction == TransferDirection.SEND) "Sending to PC" else "Receiving from PC"

    M3Card {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            IconBadge(
                icon = icon,
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                size = 40.dp,
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = tx.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = "$dirLabel · ${formatBytes(tx.transferred)} / ${formatBytes(tx.total)} (${(progress * 100).toInt()}%)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val (bg, dot, fg, label) = when (tx.state) {
                TransferState.COMPLETED -> Quad(ext.successContainer, ext.success, ext.onSuccessContainer, "Done")
                TransferState.FAILED -> Quad(MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onErrorContainer, "Failed")
                TransferState.CANCELLED -> Quad(MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.outline, MaterialTheme.colorScheme.onSecondaryContainer, "Canceled")
                else -> Quad(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimaryContainer, "Active")
            }
            StatusPill(bg = bg, dot = dot, fg = fg, text = label)
        }

        Spacer(Modifier.height(12.dp))
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp)),
            strokeCap = StrokeCap.Round,
            trackColor = MaterialTheme.colorScheme.surfaceContainerHighest,
        )

        if (isActive) {
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                modifier = Modifier.fillMaxWidth(),
                onClick = onCancel,
            ) {
                Text("Cancel transfer")
            }
        }
    }
}

@Composable
private fun DevicesScreen(graph: AppGraph) {
    val bondedPeers by graph.appState.bondedPeers.collectAsState()
    val selectedPeer by graph.appState.selectedPeerAddress.collectAsState()
    val activePeer by graph.appState.peerAddress.collectAsState()
    val connection by graph.appState.connection.collectAsState()
    val ext = LocalExtendedColors.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        M3Card {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                IconBadge(
                    icon = BleConnectIcons.Devices,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    size = 40.dp,
                )
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Paired Linux PCs",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = "Tap a device to set it as the RFCOMM target",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                IconButton(onClick = { graph.session.refreshBondedPeers() }) {
                    Icon(
                        imageVector = BleConnectIcons.Refresh,
                        contentDescription = "Refresh paired devices",
                        tint = MaterialTheme.colorScheme.primary,
                    )
                }
            }

            Spacer(Modifier.height(12.dp))

            if (bondedPeers.isEmpty()) {
                Text(
                    text = "No paired Bluetooth devices found. Pair your Linux PC in Android Bluetooth settings first, then tap refresh.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                bondedPeers.forEachIndexed { index, dev ->
                    if (index > 0) {
                        HorizontalDivider(
                            modifier = Modifier.padding(vertical = 6.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                        )
                    }
                    val isSelected = dev.address.equals(selectedPeer, ignoreCase = true)
                    val isConnected = connection == ConnectionStatus.CONNECTED &&
                        dev.address.equals(activePeer, ignoreCase = true)

                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable {
                                graph.session.selectPeer(dev.address)
                                graph.session.disconnectCurrent()
                            },
                        color = if (isSelected) {
                            MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f)
                        } else {
                            Color.Transparent
                        },
                        shape = RoundedCornerShape(14.dp),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = dev.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = dev.address,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (isConnected) {
                                StatusPill(
                                    bg = ext.successContainer,
                                    dot = ext.success,
                                    fg = ext.onSuccessContainer,
                                    text = "Connected",
                                )
                            } else if (isSelected) {
                                Icon(
                                    imageVector = BleConnectIcons.Check,
                                    contentDescription = "Selected target",
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
    }
}

@Composable
private fun SettingsScreen(graph: AppGraph) {
    val entries by graph.appState.log.collectAsState()
    val ringing by graph.appState.findPhoneRinging.collectAsState()
    val notificationsEnabled by graph.appState.notificationsEnabled.collectAsState()
    val mutedPackages by graph.appState.mutedNotificationPackages.collectAsState()
    var showAppFilterDialog by rememberSaveable { mutableStateOf(false) }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val ext = LocalExtendedColors.current
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.US) }
    var resumeTick by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                resumeTick++
                if (context.isGranted(Manifest.permission.BLUETOOTH_CONNECT, needsRuntime = Build.VERSION.SDK_INT >= 31)) {
                    BleConnectService.start(context)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val btGranted = remember(resumeTick) {
        context.isGranted(Manifest.permission.BLUETOOTH_CONNECT, needsRuntime = Build.VERSION.SDK_INT >= 31)
    }
    val notifGranted = remember(resumeTick) {
        context.isGranted(Manifest.permission.POST_NOTIFICATIONS, needsRuntime = Build.VERSION.SDK_INT >= 33)
    }
    val notifAccessGranted = remember(resumeTick) {
        BleConnectNotificationListener.hasNotificationAccess(context)
    }
    val readLogsGranted = remember(resumeTick) {
        BackgroundClipboardWatcher.hasReadLogs(context)
    }
    val overlayGranted = remember(resumeTick) {
        BackgroundClipboardWatcher.hasOverlay(context)
    }
    val recentEntries = remember(entries) { entries.asReversed().take(60) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(bottom = 16.dp),
    ) {
        item {
            M3Card {
                Text(
                    text = "Permissions",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(10.dp))
                PermissionRow("Bluetooth Connect", btGranted, ext)
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 8.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                )
                PermissionRow("Notifications", notifGranted, ext)
            }
        }

        item {
            M3Card {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Forward notifications to PC",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (notifAccessGranted && notificationsEnabled) {
                                "Active — new phone notifications appear on your PC"
                            } else if (!notifAccessGranted) {
                                "Grant Notification access so BLEConnect can mirror alerts to PC"
                            } else {
                                "Paused — toggle on to resume forwarding"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = notificationsEnabled,
                        onCheckedChange = { graph.session.setNotificationsEnabled(it) },
                    )
                }
                Spacer(Modifier.height(10.dp))
                PermissionRow("Notification access", notifAccessGranted, ext)
                Spacer(Modifier.height(10.dp))
                FilledTonalButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = { showAppFilterDialog = true },
                ) {
                    val label = if (mutedPackages.isEmpty()) {
                        "Filter apps (all allowed)"
                    } else {
                        "Filter apps (${mutedPackages.size} muted)"
                    }
                    Text(label)
                }
                if (!notifAccessGranted) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        onClick = {
                            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { context.startActivity(intent) }
                        },
                    ) {
                        Text("Open Notification access settings")
                    }
                }
            }
        }

        item {
            M3Card {
                Text(
                    text = "Seamless clipboard (Phone → PC)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = if (readLogsGranted && overlayGranted) {
                        "Active — copying text in any app syncs to PC automatically"
                    } else {
                        "Grant both permissions once via ADB for automatic background sync"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                PermissionRow("Read device logs (READ_LOGS)", readLogsGranted, ext)
                HorizontalDivider(
                    modifier = Modifier.padding(vertical = 8.dp),
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                )
                PermissionRow("Appear on top (Overlay)", overlayGranted, ext)
                if (!readLogsGranted || !overlayGranted) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Text(
                            text = "adb shell pm grant ${context.packageName} android.permission.READ_LOGS\n" +
                                "adb shell appops set ${context.packageName} SYSTEM_ALERT_WINDOW allow",
                            modifier = Modifier.padding(10.dp),
                            fontFamily = FontFamily.Monospace,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    if (!overlayGranted) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            onClick = {
                                val intent = Intent(
                                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:${context.packageName}"),
                                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                runCatching { context.startActivity(intent) }
                            },
                        ) {
                            Text("Open Appear on top settings")
                        }
                    }
                }
            }
        }

        item {
            M3Card {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    IconBadge(
                        icon = BleConnectIcons.Bell,
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        size = 40.dp,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Find phone",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (ringing) "Ringing now" else "Ready · trigger from Linux PC",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    FilledTonalButton(
                        enabled = ringing,
                        onClick = { graph.session.stopFindPhone() },
                    ) {
                        Text("Stop")
                    }
                }
            }
        }

        item {
            Text(
                text = "Activity log",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 4.dp, start = 4.dp),
            )
        }

        if (entries.isEmpty()) {
            item {
                M3Card {
                    Text(
                        text = "No events recorded yet.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        } else {
            items(
                items = recentEntries,
                key = { entry -> "${entry.timeMs}-${entry.tag}-${entry.message.hashCode()}" },
            ) { entry ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                ) {
                    Text(
                        text = "${fmt.format(Date(entry.timeMs))} [${entry.tag}] ${entry.message}",
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        fontFamily = FontFamily.Monospace,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    if (showAppFilterDialog) {
        NotificationAppsDialog(
            mutedPackages = mutedPackages,
            onToggleMuted = { pkg, muted -> graph.session.setNotificationPackageMuted(pkg, muted) },
            onDismiss = { showAppFilterDialog = false },
        )
    }
}

private data class InstalledAppEntry(val packageName: String, val label: String)

@Composable
private fun NotificationAppsDialog(
    mutedPackages: Set<String>,
    onToggleMuted: (String, Boolean) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var query by rememberSaveable { mutableStateOf("") }
    var apps by remember { mutableStateOf<List<InstalledAppEntry>>(emptyList()) }
    LaunchedEffect(context) {
        apps = withContext(Dispatchers.IO) {
            val pm = context.packageManager
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolved = pm.queryIntentActivities(launcherIntent, 0)
            resolved
                .mapNotNull { info ->
                    val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                    if (pkg == context.packageName) return@mapNotNull null
                    val label = info.loadLabel(pm)?.toString()?.trim().takeUnless { it.isNullOrEmpty() } ?: pkg
                    InstalledAppEntry(pkg, label)
                }
                .distinctBy { it.packageName }
                .sortedBy { it.label.lowercase(Locale.getDefault()) }
        }
    }
    val filtered = remember(apps, query) {
        val q = query.trim().lowercase(Locale.getDefault())
        if (q.isEmpty()) {
            apps
        } else {
            apps.filter {
                it.label.lowercase(Locale.getDefault()).contains(q) ||
                    it.packageName.lowercase(Locale.getDefault()).contains(q)
            }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Forwarded apps") },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "Turn off any app to ignore its notifications on PC.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = { Text("Search apps...") },
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 320.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    items(filtered, key = { it.packageName }) { app ->
                        val allowed = app.packageName !in mutedPackages
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onToggleMuted(app.packageName, allowed) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = app.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = app.packageName,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Switch(
                                checked = allowed,
                                onCheckedChange = { checked -> onToggleMuted(app.packageName, !checked) },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Done")
            }
        },
    )
}

@Composable
private fun PermissionRow(label: String, granted: Boolean, ext: BleConnectExtendedColors) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyMedium)
        StatusPill(
            bg = if (granted) ext.successContainer else MaterialTheme.colorScheme.errorContainer,
            dot = if (granted) ext.success else MaterialTheme.colorScheme.error,
            fg = if (granted) ext.onSuccessContainer else MaterialTheme.colorScheme.onErrorContainer,
            text = if (granted) "Granted" else "Missing",
        )
    }
}

@Composable
private fun M3Card(content: @Composable () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainer,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f)),
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            content()
        }
    }
}

@Composable
private fun IconBadge(
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    size: androidx.compose.ui.unit.Dp,
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(RoundedCornerShape(size * 0.34f))
            .background(containerColor),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(size * 0.54f),
        )
    }
}

@Composable
private fun StatusPill(
    bg: Color,
    dot: Color,
    fg: Color,
    text: String,
) {
    Surface(
        color = bg,
        shape = RoundedCornerShape(14.dp),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(dot),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
                color = fg,
            )
        }
    }
}

@Composable
private fun ErrorBanner(message: String, onDismiss: () -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.errorContainer,
        shape = RoundedCornerShape(14.dp),
    ) {
        Row(
            modifier = Modifier.padding(start = 14.dp, top = 6.dp, bottom = 6.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = message,
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onErrorContainer,
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
                Icon(
                    imageVector = BleConnectIcons.Close,
                    contentDescription = "Dismiss error",
                    tint = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
    }
}

private data class TripleColor(val bg: Color, val dot: Color, val fg: Color)
private data class Quad(val bg: Color, val dot: Color, val fg: Color, val label: String)

@Composable
private fun connectionPillColors(
    status: ConnectionStatus,
    ext: BleConnectExtendedColors,
): TripleColor = when (status) {
    ConnectionStatus.CONNECTED -> TripleColor(ext.successContainer, ext.success, ext.onSuccessContainer)
    ConnectionStatus.ERROR -> TripleColor(
        MaterialTheme.colorScheme.errorContainer,
        MaterialTheme.colorScheme.error,
        MaterialTheme.colorScheme.onErrorContainer,
    )
    else -> TripleColor(
        MaterialTheme.colorScheme.secondaryContainer,
        MaterialTheme.colorScheme.primary,
        MaterialTheme.colorScheme.onSecondaryContainer,
    )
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

private fun formatBytes(bytes: Long): String {
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    val b = bytes.toDouble()
    return when {
        b >= gb -> String.format(Locale.US, "%.2f GB", b / gb)
        b >= mb -> String.format(Locale.US, "%.1f MB", b / mb)
        b >= kb -> String.format(Locale.US, "%.1f KB", b / kb)
        else -> "$bytes B"
    }
}

private fun android.content.Context.isGranted(permission: String, needsRuntime: Boolean): Boolean {
    if (!needsRuntime) return true
    return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
}
