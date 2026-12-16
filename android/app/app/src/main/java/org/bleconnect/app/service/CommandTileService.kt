package org.bleconnect.app.service

import android.app.StatusBarManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import org.bleconnect.app.BleConnectApp
import org.bleconnect.app.R
import org.bleconnect.app.state.ConnectionStatus
import org.bleconnect.app.state.RemoteCommand

private const val TILE_PREFS = "bleconnect_prefs"
private const val KEY_TILE_SLOT_PREFIX = "qs_tile_slot_"

/**
 * Resolves which PC command backs a Quick Settings tile slot.
 * If the slot is pinned to a specific [pinnedCommandId], only that command ID
 * matches (preventing a deleted/reordered command from silently triggering a
 * different PC shell command). Falls back to positional index when unpinned.
 */
internal fun resolveSlotCommand(
    slotIndex: Int,
    pinnedCommandId: String?,
    commands: List<RemoteCommand>,
): RemoteCommand? = if (!pinnedCommandId.isNullOrBlank()) {
    commands.firstOrNull { it.id == pinnedCommandId }
} else {
    commands.getOrNull(slotIndex)
}

/**
 * Pattern: Fixed-Slot Quick Settings Tile Pool (`TileService`)
 * Where: service/CommandTileService.kt
 * Why: Android requires every Quick Settings tile to be declared statically in
 *      AndroidManifest.xml. Providing 6 reusable slots whose label/state bind
 *      dynamically to the user's synced PC commands — while disabling unused
 *      slots via PackageManager — keeps the Quick Settings picker clean and
 *      lets users pin commands directly beside Torch/NFC via
 *      `StatusBarManager.requestAddTileService` on Android 13+ (API 33+).
 * Rejected alternative: single tile opening an Activity picker (adds an extra
 *      tap instead of one-tap execution directly from the notification shade).
 */
abstract class BaseCommandTileService(private val slotIndex: Int) : TileService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private var clearSubtitleTask: Runnable? = null

    override fun onTileAdded() {
        super.onTileAdded()
        val graph = (application as? BleConnectApp)?.graph
        if (CommandTileHelper.getPinnedCommandId(this, slotIndex) == null) {
            val fallback = graph?.appState?.remoteCommands?.value?.getOrNull(slotIndex)
            if (fallback != null) {
                CommandTileHelper.pinCommandId(this, slotIndex, fallback.id)
            }
        }
        syncTileState()
    }

    override fun onTileRemoved() {
        clearSubtitleTask?.let { mainHandler.removeCallbacks(it) }
        clearSubtitleTask = null
        CommandTileHelper.clearPinnedCommandId(this, slotIndex)
        super.onTileRemoved()
    }

    override fun onStartListening() {
        super.onStartListening()
        syncTileState()
    }

    override fun onStopListening() {
        clearSubtitleTask?.let { mainHandler.removeCallbacks(it) }
        clearSubtitleTask = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        val graph = (application as? BleConnectApp)?.graph ?: return
        val cmd = resolveCurrentCommand(graph.appState.remoteCommands.value) ?: return
        val connected = graph.appState.connection.value == ConnectionStatus.CONNECTED
        if (!connected) {
            BleConnectService.start(this)
            showTransientSubtitle("Connecting...")
            return
        }
        val sent = graph.session.runRemoteCommand(cmd.id)
        showTransientSubtitle(if (sent) "Sent!" else "Failed")
    }

    private fun resolveCurrentCommand(commands: List<RemoteCommand>): RemoteCommand? =
        resolveSlotCommand(
            slotIndex = slotIndex,
            pinnedCommandId = CommandTileHelper.getPinnedCommandId(this, slotIndex),
            commands = commands,
        )

    private fun showTransientSubtitle(text: String) {
        clearSubtitleTask?.let { mainHandler.removeCallbacks(it) }
        syncTileState(overrideSubtitle = text)
        val task = Runnable { syncTileState() }
        clearSubtitleTask = task
        mainHandler.postDelayed(task, 1_800L)
    }

    private fun syncTileState(overrideSubtitle: String? = null) {
        val tile = qsTile ?: return
        val graph = (application as? BleConnectApp)?.graph
        val cmd = graph?.appState?.remoteCommands?.value?.let { resolveCurrentCommand(it) }
        val connected = graph?.appState?.connection?.value == ConnectionStatus.CONNECTED

        tile.icon = Icon.createWithResource(this, R.drawable.ic_tile_command)
        if (cmd != null) {
            tile.label = cmd.name
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                // Keep subtitle null when ready so One UI / Android renders the
                // primary label cleanly like native Torch/NFC tiles.
                tile.subtitle = overrideSubtitle ?: if (connected) null else "Offline"
            }
            tile.state = if (connected) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
        } else {
            tile.label = "PC Command ${slotIndex + 1}"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                tile.subtitle = null
            }
            tile.state = Tile.STATE_UNAVAILABLE
        }
        tile.updateTile()
    }
}

class CommandTile1Service : BaseCommandTileService(0)
class CommandTile2Service : BaseCommandTileService(1)
class CommandTile3Service : BaseCommandTileService(2)
class CommandTile4Service : BaseCommandTileService(3)
class CommandTile5Service : BaseCommandTileService(4)
class CommandTile6Service : BaseCommandTileService(5)

object CommandTileHelper {
    val SLOT_CLASSES: List<Class<out TileService>> = listOf(
        CommandTile1Service::class.java,
        CommandTile2Service::class.java,
        CommandTile3Service::class.java,
        CommandTile4Service::class.java,
        CommandTile5Service::class.java,
        CommandTile6Service::class.java,
    )

    const val MAX_SLOTS: Int = 6

    fun requestAddTile(context: Context, slotIndex: Int, cmd: RemoteCommand): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
        val cls = SLOT_CLASSES.getOrNull(slotIndex) ?: return false
        pinCommandId(context, slotIndex, cmd.id)
        setSlotEnabled(context, cls, enabled = true)
        val sbm = context.getSystemService(StatusBarManager::class.java) ?: return false
        return runCatching {
            sbm.requestAddTileService(
                ComponentName(context, cls),
                cmd.name,
                Icon.createWithResource(context, R.drawable.ic_tile_command),
                context.mainExecutor,
            ) { _ ->
                requestListeningState(context, cls)
            }
            true
        }.getOrDefault(false)
    }

    fun getPinnedCommandId(context: Context, slotIndex: Int): String? =
        context.getSharedPreferences(TILE_PREFS, Context.MODE_PRIVATE)
            .getString("$KEY_TILE_SLOT_PREFIX$slotIndex", null)

    fun pinCommandId(context: Context, slotIndex: Int, commandId: String) {
        context.getSharedPreferences(TILE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString("$KEY_TILE_SLOT_PREFIX$slotIndex", commandId)
            .apply()
    }

    fun clearPinnedCommandId(context: Context, slotIndex: Int) {
        context.getSharedPreferences(TILE_PREFS, Context.MODE_PRIVATE)
            .edit()
            .remove("$KEY_TILE_SLOT_PREFIX$slotIndex")
            .apply()
    }

    /**
     * Enables only the slots backed by a synced PC command (hiding unused
     * slots from the Quick Settings picker) and refreshes active tiles.
     */
    fun syncSlots(context: Context, commandCount: Int) {
        val activeCount = commandCount.coerceIn(0, MAX_SLOTS)
        SLOT_CLASSES.forEachIndexed { idx, cls ->
            val enabled = idx < activeCount
            setSlotEnabled(context, cls, enabled)
            if (enabled) {
                requestListeningState(context, cls)
            }
        }
    }

    fun refreshAllTiles(context: Context) {
        for (cls in SLOT_CLASSES) {
            requestListeningState(context, cls)
        }
    }

    private fun setSlotEnabled(context: Context, cls: Class<out TileService>, enabled: Boolean) {
        val desired = if (enabled) {
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED
        } else {
            PackageManager.COMPONENT_ENABLED_STATE_DISABLED
        }
        runCatching {
            val component = ComponentName(context, cls)
            if (context.packageManager.getComponentEnabledSetting(component) != desired) {
                context.packageManager.setComponentEnabledSetting(
                    component,
                    desired,
                    PackageManager.DONT_KILL_APP,
                )
            }
        }
    }

    private fun requestListeningState(context: Context, cls: Class<out TileService>) {
        runCatching {
            TileService.requestListeningState(context, ComponentName(context, cls))
        }
    }
}
