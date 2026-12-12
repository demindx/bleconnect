package org.bleconnect.app.service

import android.app.Notification
import android.content.Context
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.bleconnect.app.BleConnectApp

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

        val appName = resolveAppName(pkg)
        app.graph.session.sendNotification(
            id = sbn.key,
            appName = appName,
            pkg = pkg,
            title = title,
            text = text,
        )
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        if (sbn == null) return
        val pkg = sbn.packageName ?: return
        if (pkg == packageName || sbn.isOngoing) return
        val app = application as? BleConnectApp ?: return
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
        fun hasNotificationAccess(context: Context): Boolean {
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                "enabled_notification_listeners",
            ) ?: return false
            return enabled.contains(context.packageName)
        }
    }
}
