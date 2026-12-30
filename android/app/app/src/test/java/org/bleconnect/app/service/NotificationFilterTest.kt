package org.bleconnect.app.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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

    @Test
    fun coalescerPicksOnlyLatestNotificationFromTelegramBurst() {
        val coalescer = NotificationCoalescer()
        val pkg = "org.telegram.messenger"

        // Simulate Telegram reposting 4 stacked chats + 1 brand-new message in one burst.
        assertTrue(
            coalescer.enqueue(
                PendingNotification("k1", "Telegram", pkg, "Chat 1", "Old 1", eventTimeMs = 1_000L, postTimeMs = 5_000L),
            ),
        )
        assertFalse(
            coalescer.enqueue(
                PendingNotification("k2", "Telegram", pkg, "Chat 2", "Old 2", eventTimeMs = 2_000L, postTimeMs = 5_001L),
            ),
        )
        assertFalse(
            coalescer.enqueue(
                PendingNotification("k5", "Telegram", pkg, "Chat 5", "Newest!", eventTimeMs = 5_000L, postTimeMs = 5_002L),
            ),
        )
        assertFalse(
            coalescer.enqueue(
                PendingNotification("k3", "Telegram", pkg, "Chat 3", "Old 3", eventTimeMs = 3_000L, postTimeMs = 5_003L),
            ),
        )

        val latest = coalescer.flushPackage(pkg)
        assertEquals("k5", latest?.id)
        assertEquals("Newest!", latest?.text)

        // Subsequent unchanged repost of any of the 4 seen chats is suppressed.
        assertFalse(
            coalescer.enqueue(
                PendingNotification("k1", "Telegram", pkg, "Chat 1", "Old 1", eventTimeMs = 1_000L, postTimeMs = 6_000L),
            ),
        )
        assertFalse(
            coalescer.enqueue(
                PendingNotification("k5", "Telegram", pkg, "Chat 5", "Newest!", eventTimeMs = 5_000L, postTimeMs = 6_001L),
            ),
        )
        assertNull(coalescer.flushPackage(pkg))

        // Removing a notification clears dedup so a later post with the same key goes through.
        coalescer.onRemoved("k5", pkg)
        assertTrue(
            coalescer.enqueue(
                PendingNotification("k5", "Telegram", pkg, "Chat 5", "Newest!", eventTimeMs = 5_000L, postTimeMs = 7_000L),
            ),
        )
        assertEquals("k5", coalescer.flushPackage(pkg)?.id)
    }

    @Test
    fun coalescerIsolatesDifferentPackages() {
        val coalescer = NotificationCoalescer()
        assertTrue(
            coalescer.enqueue(
                PendingNotification("tg1", "Telegram", "org.telegram.messenger", "Alex", "Hi", 1_000L, 1_000L),
            ),
        )
        assertTrue(
            coalescer.enqueue(
                PendingNotification("gm1", "Gmail", "com.google.android.gm", "Boss", "Report", 900L, 1_001L),
            ),
        )
        assertEquals("tg1", coalescer.flushPackage("org.telegram.messenger")?.id)
        assertEquals("gm1", coalescer.flushPackage("com.google.android.gm")?.id)
    }
}
