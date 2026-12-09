package org.bleconnect.app.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackgroundClipboardWatcherTest {
    @Test
    fun matchesAospClipboardDeniedLogLineForOwnPackageOnly() {
        val own = "12-09 11:22:40.912  1503  2076 E ClipboardService: Denying clipboard access to org.bleconnect.app, application is not in focus nor is it a system service for user 0"
        val other = "12-09 11:22:40.912  1503  2076 E ClipboardService: Denying clipboard access to com.android.chrome, application is not in focus nor is it a system service for user 0"
        val unrelated = "12-09 11:22:40.912  1503  2076 I ClipboardService: something else for org.bleconnect.app"

        assertTrue(isClipboardDeniedLogLine(own, "org.bleconnect.app"))
        assertFalse(isClipboardDeniedLogLine(other, "org.bleconnect.app"))
        assertFalse(isClipboardDeniedLogLine(unrelated, "org.bleconnect.app"))
    }
}
