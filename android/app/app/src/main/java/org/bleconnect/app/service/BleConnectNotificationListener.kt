package org.bleconnect.app.service

import android.app.Notification
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationManagerCompat
import org.bleconnect.app.BleConnectApp

private const val COALESCE_WINDOW_MS = 300L
private const val MAX_TRACKED_KEYS = 256

/**
 * Pure filter deciding whether an Android status-bar notification should be
 * forwarded to the connected PC. Extracted so it stays unit-testable on the JVM.
 */
internal fun shouldForwardNotification(
    packageName: String,
    ownPackageName: String,
    isOngoing: Boolean,
    isGroupSummary: Boolean,
    title: String?,
    text: String?,
    mutedPackages: Set<String> = emptySet(),
): Boolean {
    if (packageName.isBlank() || packageName == ownPackageName) return false
    if (packageName in mutedPackages) return false
    if (isOngoing || isGroupSummary) return false
    if (title.isNullOrBlank() && text.isNullOrBlank()) return false
    return true
}

internal data class PendingNotification(
    val id: String,
    val appName: String,
    val pkg: String,
    val title: String,
    val text: String,
    val eventTimeMs: Long,
    val postTimeMs: Long,
)

private data class NotificationFingerprint(
    val title: String,
    val text: String,
    val eventTimeMs: Long,
)

/**
 * Pattern: Per-package burst coalescer + unchanged repost deduplicator
 * Where: service/BleConnectNotificationListener.kt
 * Why: Messaging apps (notably Telegram) repost all 4-5 stacked status-bar
 *      notifications whenever a single new message arrives. Deduplicating
 *      unchanged `(title, text, eventTimeMs)` by `sbn.key` and coalescing
 *      bursts within a 300 ms per-package window ensures only the single newest
 *      notification by timestamp is forwarded to the PC.
 * Rejected alternative: forwarding every `onNotificationPosted` immediately
 *      (floods the PC with 4-5 duplicate notifications on every Telegram message).
 */
internal class NotificationCoalescer(
    private val maxTrackedKeys: Int = MAX_TRACKED_KEYS,
) {
    private val lastSeenByKey = LinkedHashMap<String, NotificationFingerprint>()
    private val pendingByPackage = HashMap<String, MutableList<PendingNotification>>()

    /**
     * Records an incoming notification. Returns `true` if this is the first
     * pending notification for `item.pkg` (caller should schedule a flush
     * after `COALESCE_WINDOW_MS`), or `false` if it was deduplicated or merged
     * into an already-scheduled burst window.
     */
    fun enqueue(item: PendingNotification): Boolean {
        val fp = NotificationFingerprint(item.title, item.text, item.eventTimeMs)
        if (lastSeenByKey[item.id] == fp) {
            return false
        }
        val bucket = pendingByPackage[item.pkg]
        return if (bucket == null) {
            pendingByPackage[item.pkg] = mutableListOf(item)
            true
        } else {
            bucket.add(item)
            false
        }
    }

    /**
     * Flushes the pending burst for `pkg`, marking every item in the batch as
     * seen (so future unchanged reposts are suppressed) and returning only the
     * single latest notification by `(eventTimeMs, postTimeMs, arrivalOrder)`.
     */
    fun flushPackage(pkg: String): PendingNotification? {
        val batch = pendingByPackage.remove(pkg) ?: return null
        if (batch.isEmpty()) return null

        var latest = batch[0]
        for (i in batch.indices) {
            val item = batch[i]
            recordSeen(item)
            if (isNewerOrEqual(item, latest)) {
                latest = item
            }
        }
        return latest
    }

    /** Clears tracking for a dismissed notification so future posts with the same key are sent. */
    fun onRemoved(id: String, pkg: String) {
        lastSeenByKey.remove(id)
        pendingByPackage[pkg]?.removeAll { it.id == id }
        if (pendingByPackage[pkg]?.isEmpty() == true) {
            pendingByPackage.remove(pkg)
        }
    }

    private fun isNewerOrEqual(candidate: PendingNotification, current: PendingNotification): Boolean {
        if (candidate.eventTimeMs != current.eventTimeMs) {
            return candidate.eventTimeMs > current.eventTimeMs
        }
        return candidate.postTimeMs >= current.postTimeMs
    }

    private fun recordSeen(item: PendingNotification) {
        val fp = NotificationFingerprint(item.title, item.text, item.eventTimeMs)
        lastSeenByKey.remove(item.id)
        lastSeenByKey[item.id] = fp
        while (lastSeenByKey.size > maxTrackedKeys) {
            val oldestKey = lastSeenByKey.entries.firstOrNull()?.key ?: break
            lastSeenByKey.remove(oldestKey)
        }
    }
}

/**
 * Pattern: Adapter (Android NotificationListenerService -> SessionController)
 * Where: service/BleConnectNotificationListener.kt (this file)
 * Why: Android delivers status-bar notifications only to a bound
 *      NotificationListenerService granted access by the user in Settings.
 *      Keeping filtering pure and forwarding through SessionController keeps
 *      wire framing and connection state in one place.
 * Rejected alternative: AccessibilityService (far broader permissions and
 *      Play/system warnings than NotificationListenerService).
 */
class BleConnectNotificationListener : NotificationListenerService() {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val coalescerLock = Any()
    private val coalescer = NotificationCoalescer()
    private val flushRunnables = HashMap<String, Runnable>()

    override fun onDestroy() {
        synchronized(coalescerLock) {
            for (runnable in flushRunnables.values) {
                mainHandler.removeCallbacks(runnable)
            }
            flushRunnables.clear()
        }
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        val notif = sbn.notification ?: return
        val extras = notif.extras
        val title = extras?.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
        val bigText = extras?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.trim()
        val bodyText = extras?.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.trim()
        val text = if (!bigText.isNullOrBlank()) bigText else bodyText.orEmpty()
        val isGroupSummary = (notif.flags and Notification.FLAG_GROUP_SUMMARY) != 0

        val app = application as? BleConnectApp ?: return
        if (!shouldForwardNotification(
                packageName = pkg,
                ownPackageName = packageName,
                isOngoing = sbn.isOngoing,
                isGroupSummary = isGroupSummary,
                title = title,
                text = text,
                mutedPackages = app.graph.appState.mutedNotificationPackages.value,
            )
        ) {
            return
        }

        val eventTimeMs = notif.`when`.takeIf { it > 0L } ?: sbn.postTime
        val item = PendingNotification(
            id = sbn.key,
            appName = resolveAppName(pkg),
            pkg = pkg,
            title = title,
            text = text,
            eventTimeMs = eventTimeMs,
            postTimeMs = sbn.postTime,
        )

        val shouldSchedule = synchronized(coalescerLock) {
            coalescer.enqueue(item)
        }
        if (shouldSchedule) {
            val task = Runnable {
                val latest = synchronized(coalescerLock) {
                    flushRunnables.remove(pkg)
                    coalescer.flushPackage(pkg)
                }
                if (latest != null) {
                    app.graph.session.sendNotification(
                        id = latest.id,
                        appName = latest.appName,
                        pkg = latest.pkg,
                        title = latest.title,
                        text = latest.text,
                    )
                }
            }
            synchronized(coalescerLock) {
                flushRunnables.put(pkg, task)?.let { mainHandler.removeCallbacks(it) }
                mainHandler.postDelayed(task, COALESCE_WINDOW_MS)
            }
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName || sbn.isOngoing) return
        synchronized(coalescerLock) {
            coalescer.onRemoved(sbn.key, pkg)
        }
        val app = application as? BleConnectApp ?: return
        if (pkg in app.graph.appState.mutedNotificationPackages.value) return
        app.graph.session.sendNotificationRemoved(sbn.key)
    }

    private fun resolveAppName(pkg: String): String {
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString().ifBlank { pkg }
        } catch (_: Exception) {
            pkg
        }
    }

    companion object {
        fun hasNotificationAccess(context: Context): Boolean =
            NotificationManagerCompat.getEnabledListenerPackages(context)
                .contains(context.packageName)
    }
}
