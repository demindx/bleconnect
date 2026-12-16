package org.bleconnect.app.service

import android.Manifest
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.bleconnect.app.AppGraph
import org.bleconnect.app.ClipboardSendActivity
import org.bleconnect.app.state.ConnectionStatus

private const val TAG = "clipboard-watch"
private const val TRIGGER_DEBOUNCE_MS = 600L

/**
 * Pure logcat line matcher for AOSP `ClipboardService` background denial logs
 * (testable in JVM unit tests without Android hardware).
 */
internal fun isClipboardDeniedLogLine(line: String, packageName: String): Boolean =
    line.contains("Denying clipboard access to $packageName")

/**
 * Pattern: Background Clipboard Watcher (`OnPrimaryClipChangedListener` + `READ_LOGS` + Focus Trampoline)
 * Where: service/BackgroundClipboardWatcher.kt
 * Why: On Android 10+, `ClipboardManager.OnPrimaryClipChangedListener` is suppressed in the
 *      background, causing AOSP `ClipboardService` to emit a standard denial log in `logcat -b system`.
 *      When the user grants `READ_LOGS` and `SYSTEM_ALERT_WINDOW`, this watcher catches that event
 *      with zero polling and launches the translucent `ClipboardSendActivity` for ~20ms to read and
 *      sync the new clip over RFCOMM.
 * Rejected alternative: Shizuku `IClipboard` (requires a third-party daemon restarted after every reboot).
 */
class BackgroundClipboardWatcher(
    private val context: Context,
    private val graph: AppGraph,
    private val scope: CoroutineScope,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lastTriggerMs = AtomicLong(0L)
    private val permissionWake = Channel<Unit>(Channel.CONFLATED)
    private var logcatJob: Job? = null

    @Volatile
    private var logcatProcess: Process? = null

    @Volatile
    private var stopped = false
    private var registered = false

    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        // Fires directly when our app is in the foreground.
        if (!shouldSyncNow()) return@OnPrimaryClipChangedListener
        val snap = graph.clipboard.readSnapshot() ?: return@OnPrimaryClipChangedListener
        graph.session.sendClipboard(snap.text, snap.sensitive, automatic = true)
    }

    fun start() {
        stopped = false
        mainHandler.post {
            if (!registered && !stopped) {
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.addPrimaryClipChangedListener(clipListener)
                registered = true
            }
        }

        if (logcatJob?.isActive == true) {
            recheckPermissions()
            return
        }
        logcatJob = scope.launch(Dispatchers.IO) {
            while (isActive && !stopped) {
                if (!hasReadLogs(context) || !Settings.canDrawOverlays(context)) {
                    permissionWake.receive()
                    continue
                }
                graph.appState.log(TAG, "starting seamless clipboard logcat watcher")
                runLogcatLoop()
                if (!stopped) delay(2_000L)
            }
        }
    }

    /** Wake the watcher after permissions may have been granted (e.g. on app resume). */
    fun recheckPermissions() {
        permissionWake.trySend(Unit)
    }

    fun stop() {
        stopped = true
        permissionWake.close()
        logcatJob?.cancel()
        logcatJob = null
        runCatching { logcatProcess?.destroyForcibly() }
        logcatProcess = null
        mainHandler.post {
            if (registered) {
                val cm = context.getSystemService(ClipboardManager::class.java)
                cm?.removePrimaryClipChangedListener(clipListener)
                registered = false
            }
        }
    }

    private fun runLogcatLoop() {
        val pkg = context.packageName
        var process: Process? = null
        try {
            process = ProcessBuilder(
                "logcat", "-b", "system", "-T", "1", "-s", "ClipboardService:E",
            ).redirectErrorStream(true).start()
            logcatProcess = process
            if (stopped) {
                process.destroyForcibly()
                return
            }
            BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                while (!stopped) {
                    val line = reader.readLine() ?: break
                    if (isClipboardDeniedLogLine(line, pkg)) {
                        onBackgroundClipDetected()
                    }
                }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (!stopped) {
                graph.appState.log(TAG, "logcat watcher stopped: ${err.message ?: err.javaClass.simpleName}")
            }
        } finally {
            runCatching { process?.destroyForcibly() }
            if (logcatProcess === process) logcatProcess = null
        }
    }

    private fun onBackgroundClipDetected() {
        if (!shouldSyncNow()) return
        val now = System.currentTimeMillis()
        val prev = lastTriggerMs.get()
        if (now - prev < TRIGGER_DEBOUNCE_MS) return
        if (!lastTriggerMs.compareAndSet(prev, now)) return

        val intent = Intent(context, ClipboardSendActivity::class.java).apply {
            addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS,
            )
            putExtra(ClipboardSendActivity.EXTRA_AUTOMATIC, true)
        }
        mainHandler.post {
            runCatching { context.startActivity(intent) }.onFailure { err ->
                graph.appState.log(TAG, "trampoline launch failed: ${err.message}")
            }
        }
    }

    private fun shouldSyncNow(): Boolean {
        if (!graph.appState.clipboardEnabled.value) return false
        if (graph.appState.connection.value != ConnectionStatus.CONNECTED) return false
        if (graph.session.wasRecentlyWrittenFromPc()) return false
        return true
    }

    companion object {
        fun hasReadLogs(context: Context): Boolean =
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_LOGS) ==
                PackageManager.PERMISSION_GRANTED

        fun hasOverlay(context: Context): Boolean = Settings.canDrawOverlays(context)
    }
}
