package org.bleconnect.app

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * Pattern: Transparent focus-trampoline Activity
 * Where: ClipboardSendActivity.kt (this file); invoked from the notification
 *        action in service/BleConnectService.kt or from BackgroundClipboardWatcher.
 * Why: Android 10+ (API 29+) blocks reading ClipboardManager from background
 *      services and BroadcastReceivers; only a focused Activity (or active IME)
 *      can read the primary clip. Launching this translucent Activity briefly
 *      acquires window focus, reads and sends the clipboard via SessionController,
 *      and finishes immediately.
 * Rejected alternative: reading ClipboardManager inside a BroadcastReceiver
 *     attached to the notification action - getPrimaryClip() returns null on
 *     Android 10+ without focus.
 */
class ClipboardSendActivity : Activity() {
    private var handled = false
    private val mainHandler = Handler(Looper.getMainLooper())
    private val safetyFinish = Runnable {
        if (!handled) {
            handled = true
            finishWithoutAnimation()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Ensure we never stay invisibly stuck if focus is blocked (e.g. lockscreen).
        mainHandler.postDelayed(safetyFinish, 1_000L)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        mainHandler.removeCallbacks(safetyFinish)
        val automatic = intent?.getBooleanExtra(EXTRA_AUTOMATIC, false) == true
        val graph = (application as BleConnectApp).graph
        val snapshot = graph.clipboard.readSnapshot()
        graph.session.sendClipboard(snapshot?.text, snapshot?.sensitive ?: false, automatic = automatic)
        finishWithoutAnimation()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(safetyFinish)
        super.onDestroy()
    }

    private fun finishWithoutAnimation() {
        finish()
        if (Build.VERSION.SDK_INT >= 34) {
            overrideActivityTransition(OVERRIDE_TRANSITION_CLOSE, 0, 0)
        } else {
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        }
    }

    companion object {
        const val EXTRA_AUTOMATIC = "org.bleconnect.app.EXTRA_AUTOMATIC"
    }
}
