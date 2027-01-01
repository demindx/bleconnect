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
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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

private enum class NavDestination(val title: String) {
    HOME("Home"),
    COMMANDS("Commands"),
    FILES("Files"),
    SETTINGS("Settings"),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun BleConnectUi(graph: AppGraph) {
    val destinations = remember { NavDestination.entries }
    val pagerState = rememberPagerState(initialPage = 0, pageCount = { destinations.size })
    val scope = rememberCoroutineScope()
    var showDeviceSheet by rememberSaveable { mutableStateOf(false) }
    val connection by graph.appState.connection.collectAsState()
    val peerName by graph.appState.peerName.collectAsState()
    val lastError by graph.appState.lastError.collectAsState()
    val current = destinations[pagerState.currentPage]

    BleConnectTheme {
        val ext = LocalExtendedColors.current
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(ext.canvasTop, ext.canvasBottom),
                        ),
                    )
                    .drawBehind {
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(ext.glowPrimary, Color.Transparent),
                                center = Offset(size.width * 0.15f, size.height * 0.08f),
                                radius = size.width * 0.78f,
                            ),
                            radius = size.width * 0.78f,
                            center = Offset(size.width * 0.15f, size.height * 0.08f),
                        )
                        drawCircle(
                            brush = Brush.radialGradient(
                                colors = listOf(ext.glowAccent, Color.Transparent),
                                center = Offset(size.width * 0.88f, size.height * 0.72f),
                                radius = size.width * 0.70f,
                            ),
                            radius = size.width * 0.70f,
                            center = Offset(size.width * 0.88f, size.height * 0.72f),
                        )
                    },
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding(),
                ) {
                    // Floating Top Glass Bar
                    TopGlassBar(
                        current = current,
                        connection = connection,
                        peerName = peerName,
                        onOpenDevices = {
                            graph.session.refreshBondedPeers()
                            showDeviceSheet = true
                        },
                    )

                    lastError?.let { code ->
                        Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                            ErrorBanner(
                                message = code,
                                onDismiss = { graph.appState.clearError() },
                            )
                        }
                    }

                    // Carousel Pager between tabs (supports both swipe & animated tab tap)
                    HorizontalPager(
                        state = pagerState,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 16.dp),
                        pageSpacing = 16.dp,
                    ) { page ->
                        when (destinations[page]) {
                            NavDestination.HOME -> HomeBentoScreen(
                                graph = graph,
                                onOpenFiles = {
                                    scope.launch { pagerState.animateScrollToPage(NavDestination.FILES.ordinal) }
                                },
                                onOpenCommands = {
                                    scope.launch { pagerState.animateScrollToPage(NavDestination.COMMANDS.ordinal) }
                                },
                            )
                            NavDestination.COMMANDS -> CommandsScreen(graph)
                            NavDestination.FILES -> FilesScreen(graph)
                            NavDestination.SETTINGS -> SettingsScreen(graph)
                        }
                    }

                    // Floating 4-Tab Bottom Glass Dock
                    BottomGlassDock(
                        destinations = destinations,
                        selectedIndex = pagerState.currentPage,
                        onSelect = { idx ->
                            scope.launch { pagerState.animateScrollToPage(idx) }
                        },
                    )
                }

                if (showDeviceSheet) {
                    ModalBottomSheet(
                        onDismissRequest = { showDeviceSheet = false },
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        contentColor = MaterialTheme.colorScheme.onSurface,
                    ) {
                        DevicesSheetContent(
                            graph = graph,
                            onClose = { showDeviceSheet = false },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TopGlassBar(
    current: NavDestination,
    connection: ConnectionStatus,
    peerName: String?,
    onOpenDevices: () -> Unit,
) {
    val ext = LocalExtendedColors.current
    val (pillBg, pillDot, pillFg) = connectionPillColors(connection, ext)
    val pillText = when (connection) {
        ConnectionStatus.CONNECTED -> "${peerName ?: "PC"} ▾"
        else -> "${connection.display()} ▾"
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        shape = RoundedCornerShape(26.dp),
        color = ext.glassFill,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(
            1.dp,
            Brush.verticalGradient(
                listOf(
                    if (ext.isDark) Color.White.copy(alpha = 0.28f) else ext.glassBorderStrong,
                    if (ext.isDark) Color.White.copy(alpha = 0.06f) else ext.glassBorder,
                ),
            ),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (current == NavDestination.HOME) {
                IconBadge(
                    icon = BleConnectIcons.Bluetooth,
                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    size = 34.dp,
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    text = "BLEConnect",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.weight(1f),
                )
            } else {
                Text(
                    text = current.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 6.dp),
                )
            }

            Surface(
                modifier = Modifier
                    .clip(RoundedCornerShape(16.dp))
                    .clickable(onClick = onOpenDevices),
                shape = RoundedCornerShape(16.dp),
                color = pillBg,
                border = BorderStroke(1.dp, pillDot.copy(alpha = 0.35f)),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(pillDot),
                    )
                    Text(
                        text = pillText,
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.Medium,
                        color = pillFg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun BottomGlassDock(
    destinations: List<NavDestination>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
) {
    val ext = LocalExtendedColors.current
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        shape = RoundedCornerShape(31.dp),
        color = ext.glassFillStrong,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(
            1.dp,
            Brush.verticalGradient(
                listOf(
                    if (ext.isDark) Color.White.copy(alpha = 0.28f) else ext.glassBorderStrong,
                    if (ext.isDark) Color.White.copy(alpha = 0.06f) else ext.glassBorder,
                ),
            ),
        ),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            destinations.forEachIndexed { idx, dest ->
                val selected = idx == selectedIndex
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(46.dp)
                        .clip(RoundedCornerShape(23.dp))
                        .then(
                            if (selected) {
                                Modifier
                                    .background(ext.glassFillStrong)
                                    .border(1.dp, ext.glassBorderStrong, RoundedCornerShape(23.dp))
                            } else {
                                Modifier
                            },
                        )
                        .clickable { onSelect(idx) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = dest.title,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (selected) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeBentoScreen(
    graph: AppGraph,
    onOpenFiles: () -> Unit,
    onOpenCommands: () -> Unit,
) {
    val connection by graph.appState.connection.collectAsState()
    val clipboardEnabled by graph.appState.clipboardEnabled.collectAsState()
    val notificationsEnabled by graph.appState.notificationsEnabled.collectAsState()
    val serviceRunning by graph.appState.serviceRunning.collectAsState()
    val outcome by graph.appState.clipboardOutcome.collectAsState()
    val transfer by graph.appState.transfer.collectAsState()
    val ringing by graph.appState.findPhoneRinging.collectAsState()
    val commands by graph.appState.remoteCommands.collectAsState()
    val entries by graph.appState.log.collectAsState()
    val context = LocalContext.current
    val ext = LocalExtendedColors.current
    val isConnected = connection == ConnectionStatus.CONNECTED
    val fmt = remember { SimpleDateFormat("HH:mm", Locale.US) }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // High-priority Find Phone ringing alert
        if (ringing) {
            GlassCard(
                fill = MaterialTheme.colorScheme.errorContainer,
                border = MaterialTheme.colorScheme.error.copy(alpha = 0.45f),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    IconBadge(
                        icon = BleConnectIcons.Bell,
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError,
                        size = 40.dp,
                    )
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Find phone is ringing",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                        Text(
                            text = "Triggered from your PC",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.85f),
                        )
                    }
                }
                Spacer(Modifier.height(12.dp))
                Button(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(22.dp),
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

        // Primary Hero Card: Clipboard Sync
        GlassCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Clipboard sync",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Text(
                        text = if (clipboardEnabled) {
                            "Seamless auto-sync active"
                        } else {
                            "Clipboard sync is paused"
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

            outcome?.let { last ->
                Spacer(Modifier.height(10.dp))
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = ext.glassFill,
                    border = BorderStroke(1.dp, ext.glassBorder),
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Text(
                            text = "LAST CLIPBOARD ACTION",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = last.display(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            Button(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp),
                shape = RoundedCornerShape(23.dp),
                enabled = isConnected && clipboardEnabled,
                onClick = {
                    val snapshot = graph.clipboard.readSnapshot()
                    graph.session.sendClipboard(snapshot?.text, snapshot?.sensitive ?: false)
                },
            ) {
                Text("Send current clipboard to PC", fontWeight = FontWeight.SemiBold)
            }
        }

        // Bento 2x2 Quick Tiles Row 1: Send file + Notifications
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            BentoTile(
                modifier = Modifier.weight(1f),
                title = "Send file",
                subtitle = "Pick from phone",
                icon = BleConnectIcons.Upload,
                fill = ext.glassTintBlue,
                border = ext.glassTintBlueBorder,
                accentColor = MaterialTheme.colorScheme.primary,
                onClick = onOpenFiles,
            )
            BentoTile(
                modifier = Modifier.weight(1f),
                title = "Notifications",
                subtitle = if (notificationsEnabled) "Forwarding On" else "Paused",
                icon = BleConnectIcons.Bell,
                fill = if (notificationsEnabled) ext.glassTintGreen else ext.glassFill,
                border = if (notificationsEnabled) ext.glassTintGreenBorder else ext.glassBorder,
                accentColor = if (notificationsEnabled) ext.success else MaterialTheme.colorScheme.onSurfaceVariant,
                onClick = { graph.session.setNotificationsEnabled(!notificationsEnabled) },
            )
        }

        // Bento 2x2 Quick Tiles Row 2: First 2 synced PC commands (or Service + Commands)
        val firstCmd = commands.getOrNull(0)
        val secondCmd = commands.getOrNull(1)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (firstCmd != null) {
                BentoTile(
                    modifier = Modifier.weight(1f),
                    title = firstCmd.name,
                    subtitle = if (isConnected) "Quick PC command" else "PC offline",
                    icon = BleConnectIcons.Commands,
                    fill = ext.glassFill,
                    border = ext.glassBorder,
                    accentColor = MaterialTheme.colorScheme.primary,
                    enabled = isConnected,
                    onClick = { graph.session.runRemoteCommand(firstCmd.id) },
                )
            } else {
                BentoTile(
                    modifier = Modifier.weight(1f),
                    title = if (serviceRunning) "Service On" else "Service Off",
                    subtitle = if (serviceRunning) "Tap to stop" else "Tap to start",
                    icon = BleConnectIcons.Bluetooth,
                    fill = ext.glassFill,
                    border = ext.glassBorder,
                    accentColor = MaterialTheme.colorScheme.primary,
                    onClick = {
                        if (serviceRunning) BleConnectService.stop(context) else BleConnectService.start(context)
                    },
                )
            }

            if (secondCmd != null) {
                BentoTile(
                    modifier = Modifier.weight(1f),
                    title = secondCmd.name,
                    subtitle = if (isConnected) "Quick PC command" else "PC offline",
                    icon = BleConnectIcons.Commands,
                    fill = ext.glassFill,
                    border = ext.glassBorder,
                    accentColor = MaterialTheme.colorScheme.primary,
                    enabled = isConnected,
                    onClick = { graph.session.runRemoteCommand(secondCmd.id) },
                )
            } else {
                BentoTile(
                    modifier = Modifier.weight(1f),
                    title = "Commands",
                    subtitle = "Open PC actions",
                    icon = BleConnectIcons.Commands,
                    fill = ext.glassFill,
                    border = ext.glassBorder,
                    accentColor = MaterialTheme.colorScheme.primary,
                    onClick = onOpenCommands,
                )
            }
        }

        // Active transfer summary if running
        transfer?.takeIf { isTransferActive(it.state) }?.let { tx ->
            ActiveTransferCard(
                tx = tx,
                onCancel = { graph.session.cancelTransfer() },
            )
        }

        // Recent Activity Glass Card
        val latestLogs = remember(entries) { entries.asReversed().take(3) }
        GlassCard {
            Text(
                text = "Recent activity",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            HorizontalDivider(
                modifier = Modifier.padding(vertical = 10.dp),
                color = ext.glassBorder,
            )
            if (latestLogs.isEmpty()) {
                Text(
                    text = "No activity yet in this session.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                latestLogs.forEachIndexed { idx, entry ->
                    if (idx > 0) Spacer(Modifier.height(10.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = entry.message,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${entry.tag} · ${fmt.format(Date(entry.timeMs))}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(4.dp))
    }
}

@Composable
private fun BentoTile(
    modifier: Modifier = Modifier,
    title: String,
    subtitle: String,
    icon: ImageVector,
    fill: Color,
    border: Color,
    accentColor: Color,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val ext = LocalExtendedColors.current
    Surface(
        modifier = modifier
            .height(98.dp)
            .clip(RoundedCornerShape(22.dp))
            .clickable(enabled = enabled, onClick = onClick),
        shape = RoundedCornerShape(22.dp),
        color = if (enabled) fill else fill.copy(alpha = 0.5f),
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = BorderStroke(1.dp, border),
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color.White.copy(alpha = if (ext.isDark) 0.08f else 0.35f),
                            Color.Transparent,
                        ),
                    ),
                )
                .padding(14.dp),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    tint = if (enabled) accentColor else accentColor.copy(alpha = 0.45f),
                    modifier = Modifier.size(18.dp),
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (enabled) {
                        MaterialTheme.colorScheme.onSurface
                    } else {
                        MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f)
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
                },
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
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
                shape = RoundedCornerShape(16.dp),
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

        GlassCard(fill = ext.glassTintBlue, border = ext.glassTintBlueBorder) {
            Text(
                text = "Synced PC shell commands",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = "Tap Run or pin any command to Quick Settings (+ Tile)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        if (commands.isEmpty()) {
            GlassCard {
                Text(
                    text = "No commands synced yet. Connect to your PC running BLEConnect to receive your command list.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            commands.forEachIndexed { idx, cmd ->
                GlassCard {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = cmd.name,
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = if (connected) "Ready on PC" else "Connect PC to run",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && idx < CommandTileHelper.MAX_SLOTS) {
                            OutlinedButton(
                                onClick = { CommandTileHelper.requestAddTile(context, idx, cmd) },
                                shape = RoundedCornerShape(18.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text("+ Tile", style = MaterialTheme.typography.labelMedium)
                            }
                        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            OutlinedButton(
                                onClick = { BleConnectControlsService.requestAddCommand(context, cmd) },
                                shape = RoundedCornerShape(18.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            ) {
                                Text("Pin", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        Button(
                            enabled = connected,
                            shape = RoundedCornerShape(18.dp),
                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                            onClick = { graph.session.runRemoteCommand(cmd.id) },
                        ) {
                            Text("Run", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        GlassCard {
            Text(
                text = "Quick Settings & SmartHome",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Only commands allowlisted on your PC can execute. Pinned tiles stay bound by command ID across reorders.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }

        Spacer(Modifier.height(4.dp))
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
        GlassCard {
            Text(
                text = "Send a file to PC",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                text = "Any file up to 1 GB · saved to Download/bleconnect",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(14.dp))
            Button(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp),
                shape = RoundedCornerShape(23.dp),
                enabled = connection == ConnectionStatus.CONNECTED && !transferActive,
                onClick = { picker.launch(arrayOf("*/*")) },
            ) {
                Text(
                    text = if (transferActive) "Transfer in progress..." else "Pick and send file",
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        if (transfer != null) {
            ActiveTransferCard(
                tx = transfer!!,
                onCancel = { graph.session.cancelTransfer() },
            )
        } else {
            GlassCard {
                Text(
                    text = "Transfer status",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "No transfers yet in this session. Pick a file above or send one from your PC.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        Spacer(Modifier.height(4.dp))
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
    val dirLabel = if (tx.direction == TransferDirection.SEND) "Sending to PC" else "Receiving from PC"

    GlassCard(
        fill = if (isActive) ext.glassTintBlue else ext.glassFill,
        border = if (isActive) ext.glassTintBlueBorder else ext.glassBorder,
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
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
            if (isActive) {
                OutlinedButton(
                    onClick = onCancel,
                    shape = RoundedCornerShape(16.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                ) {
                    Text("Cancel", style = MaterialTheme.typography.labelMedium)
                }
            } else {
                val (bg, dot, fg, label) = when (tx.state) {
                    TransferState.COMPLETED -> Quad(ext.successContainer, ext.success, ext.onSuccessContainer, "Done")
                    TransferState.FAILED -> Quad(MaterialTheme.colorScheme.errorContainer, MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onErrorContainer, "Failed")
                    TransferState.CANCELLED -> Quad(MaterialTheme.colorScheme.secondaryContainer, MaterialTheme.colorScheme.outline, MaterialTheme.colorScheme.onSecondaryContainer, "Canceled")
                    else -> Quad(MaterialTheme.colorScheme.primaryContainer, MaterialTheme.colorScheme.primary, MaterialTheme.colorScheme.onPrimaryContainer, "Active")
                }
                StatusPill(bg = bg, dot = dot, fg = fg, text = label)
            }
        }

        Spacer(Modifier.height(12.dp))
        LinearProgressIndicator(
            progress = { progress },
            modifier = Modifier
                .fillMaxWidth()
                .height(8.dp)
                .clip(RoundedCornerShape(4.dp)),
            strokeCap = StrokeCap.Round,
            trackColor = ext.glassFillStrong,
        )
    }
}

@Composable
private fun DevicesSheetContent(
    graph: AppGraph,
    onClose: () -> Unit,
) {
    val bondedPeers by graph.appState.bondedPeers.collectAsState()
    val selectedPeer by graph.appState.selectedPeerAddress.collectAsState()
    val activePeer by graph.appState.peerAddress.collectAsState()
    val connection by graph.appState.connection.collectAsState()
    val serviceRunning by graph.appState.serviceRunning.collectAsState()
    val context = LocalContext.current
    val ext = LocalExtendedColors.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Paired PCs",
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

        if (bondedPeers.isEmpty()) {
            Text(
                text = "No paired Bluetooth devices found. Pair your PC in Android Bluetooth settings first, then tap refresh.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        } else {
            bondedPeers.forEach { dev ->
                val isSelected = dev.address.equals(selectedPeer, ignoreCase = true)
                val isConnected = connection == ConnectionStatus.CONNECTED &&
                    dev.address.equals(activePeer, ignoreCase = true)

                Surface(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .clickable {
                            graph.session.selectPeer(dev.address)
                            graph.session.disconnectCurrent()
                            onClose()
                        },
                    color = if (isSelected) ext.glassTintBlue else ext.glassFill,
                    border = BorderStroke(1.dp, if (isSelected) ext.glassTintBlueBorder else ext.glassBorder),
                    shape = RoundedCornerShape(16.dp),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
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

        HorizontalDivider(color = ext.glassBorder)

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            FilledTonalButton(
                modifier = Modifier.weight(1f),
                shape = RoundedCornerShape(20.dp),
                onClick = {
                    if (serviceRunning) BleConnectService.stop(context) else BleConnectService.start(context)
                },
            ) {
                Text(if (serviceRunning) "Stop background service" else "Start background service")
            }
        }
    }
}

@Composable
private fun SettingsScreen(graph: AppGraph) {
    val entries by graph.appState.log.collectAsState()
    val ringing by graph.appState.findPhoneRinging.collectAsState()
    val notificationsEnabled by graph.appState.notificationsEnabled.collectAsState()
    val mutedPackages by graph.appState.mutedNotificationPackages.collectAsState()
    var showAppFilterDialog by rememberSaveable { mutableStateOf(false) }
    var showFullLog by rememberSaveable { mutableStateOf(false) }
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
        contentPadding = PaddingValues(bottom = 12.dp),
    ) {
        // Consolidated Permissions & Seamless Sync Glass Card
        item {
            GlassCard {
                Text(
                    text = "Permissions & Seamless sync",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = ext.glassBorder)
                PermissionRow("Bluetooth Connect", btGranted, ext)
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = ext.glassBorder)
                PermissionRow("Notifications", notifGranted, ext)
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = ext.glassBorder)
                PermissionRow("Notification Access", notifAccessGranted, ext)
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = ext.glassBorder)
                PermissionRow("Seamless Clipboard (ADB)", readLogsGranted, ext)
                HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp), color = ext.glassBorder)
                PermissionRow("Background Overlay", overlayGranted, ext)

                if (!notifAccessGranted) {
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        onClick = {
                            val intent = Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            runCatching { context.startActivity(intent) }
                        },
                    ) {
                        Text("Open Notification access settings")
                    }
                }

                if (!readLogsGranted || !overlayGranted) {
                    Spacer(Modifier.height(10.dp))
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = ext.glassFillStrong,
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
                            shape = RoundedCornerShape(18.dp),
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

        // Notifications & App Filter Glass Card
        item {
            GlassCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Forward notifications to PC",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "Auto-skips apps open on PC",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Switch(
                        checked = notificationsEnabled,
                        onCheckedChange = { graph.session.setNotificationsEnabled(it) },
                    )
                }
                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp), color = ext.glassBorder)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { showAppFilterDialog = true }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Filter apps",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Choose apps to mute on PC",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = if (mutedPackages.isEmpty()) "All allowed ›" else "${mutedPackages.size} muted ›",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        // Find Phone Glass Card
        item {
            GlassCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Find phone",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = if (ringing) "Ringing built-in speaker" else "Ready · rings built-in speaker",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedButton(
                        enabled = ringing,
                        shape = RoundedCornerShape(18.dp),
                        onClick = { graph.session.stopFindPhone() },
                    ) {
                        Text("Stop")
                    }
                }
            }
        }

        // Activity Log Card (expandable)
        item {
            val lastEntry = recentEntries.firstOrNull()
            GlassCard {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { showFullLog = !showFullLog },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Activity log",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = lastEntry?.let {
                                "Last: ${it.message} · ${fmt.format(Date(it.timeMs))}"
                            } ?: "No events recorded yet",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = if (showFullLog) "▾" else "›",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (showFullLog && recentEntries.isNotEmpty()) {
            items(
                items = recentEntries,
                key = { entry -> "${entry.timeMs}-${entry.tag}-${entry.message.hashCode()}" },
            ) { entry ->
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    color = ext.glassFill,
                    border = BorderStroke(1.dp, ext.glassBorder),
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
private fun GlassCard(
    fill: Color? = null,
    border: Color? = null,
    content: @Composable () -> Unit,
) {
    val ext = LocalExtendedColors.current
    val rimBorder = if (border != null) {
        BorderStroke(1.dp, border)
    } else {
        BorderStroke(
            1.dp,
            Brush.verticalGradient(
                listOf(
                    if (ext.isDark) Color.White.copy(alpha = 0.26f) else ext.glassBorderStrong,
                    if (ext.isDark) Color.White.copy(alpha = 0.06f) else ext.glassBorder,
                ),
            ),
        )
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(24.dp),
        color = fill ?: ext.glassFill,
        contentColor = MaterialTheme.colorScheme.onSurface,
        border = rimBorder,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        listOf(
                            Color.White.copy(alpha = if (ext.isDark) 0.07f else 0.32f),
                            Color.Transparent,
                        ),
                    ),
                )
                .padding(18.dp),
        ) {
            content()
        }
    }
}

@Composable
private fun IconBadge(
    icon: ImageVector,
    containerColor: Color,
    contentColor: Color,
    size: Dp,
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
        border = BorderStroke(1.dp, dot.copy(alpha = 0.3f)),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dot),
            )
            Text(
                text = text,
                style = MaterialTheme.typography.labelSmall,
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
        shape = RoundedCornerShape(16.dp),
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
        ext.glassFillStrong,
        MaterialTheme.colorScheme.primary,
        MaterialTheme.colorScheme.onSurface,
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
