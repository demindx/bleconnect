package org.bleconnect.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NotificationFilterTest {
    @Test
    fun forwardsNormalAppNotifications() {
        assertTrue(
            shouldForwardNotification(
                packageName = "org.telegram.messenger",
                ownPackageName = "org.bleconnect.app",
                isOngoing = false,
                isGroupSummary = false,
                title = "Alex",
                text = "Hello!",
            ),
        )
    }

    @Test
    fun forwardsTitleOnlyOrTextOnlyNotifications() {
        assertTrue(
            shouldForwardNotification(
                packageName = "com.example.app",
                ownPackageName = "org.bleconnect.app",
                isOngoing = false,
                isGroupSummary = false,
                title = "Download finished",
                text = "",
            ),
        )
        assertTrue(
            shouldForwardNotification(
                packageName = "com.example.app",
                ownPackageName = "org.bleconnect.app",
                isOngoing = false,
                isGroupSummary = false,
                title = null,
                text = "New alert",
            ),
        )
    }

    @Test
    fun ignoresOwnOngoingSummaryAndBlankNotifications() {
        assertFalse(
            shouldForwardNotification(
                packageName = "org.bleconnect.app",
                ownPackageName = "org.bleconnect.app",
                isOngoing = false,
                isGroupSummary = false,
                title = "BLEConnect",
                text = "Connected",
            ),
        )
        assertFalse(
            shouldForwardNotification(
                packageName = "com.spotify.music",
                ownPackageName = "org.bleconnect.app",
                isOngoing = true,
                isGroupSummary = false,
                title = "Playing",
                text = "Track",
            ),
        )
        assertFalse(
            shouldForwardNotification(
                packageName = "org.telegram.messenger",
                ownPackageName = "org.bleconnect.app",
                isOngoing = false,
                isGroupSummary = true,
                title = "Telegram",
                text = "3 new messages",
            ),
        )
        assertFalse(
            shouldForwardNotification(
                packageName = "com.example.app",
                ownPackageName = "org.bleconnect.app",
                isOngoing = false,
                isGroupSummary = false,
                title = "   ",
                text = "",
            ),
        )
        assertFalse(
            shouldForwardNotification(
                packageName = "com.instagram.android",
                ownPackageName = "org.bleconnect.app",
                isOngoing = false,
                isGroupSummary = false,
                title = "Instagram",
                text = "Someone liked your photo",
                mutedPackages = setOf("com.instagram.android"),
            ),
        )
    }
}
