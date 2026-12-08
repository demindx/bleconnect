package org.bleconnect.app

import android.app.Activity
import android.os.Bundle

/**
 * Pattern: Transparent focus-trampoline Activity
 * Where: ClipboardSendActivity.kt (this file); invoked from the notification
 *        action in service/BleConnectService.kt.
 * Why: Android 10+ (API 29+) blocks reading ClipboardManager from background
 *      services and BroadcastReceivers; only a focused Activity (or active IME)
 *      can read the primary clip. Launching this translucent Activity from the
 *      notification action briefly acquires window focus, reads and sends the
 *      clipboard via SessionController, and finishes immediately.
 * Rejected alternative: reading ClipboardManager inside a BroadcastReceiver
 *     attached to the notification action - getPrimaryClip() returns null on
 *     Android 10+ without focus.
 */
class ClipboardSendActivity : Activity() {
    private var handled = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!hasFocus || handled) return
        handled = true
        val graph = (application as BleConnectApp).graph
        val snapshot = graph.clipboard.readSnapshot()
        graph.session.sendClipboard(snapshot?.text, snapshot?.sensitive ?: false)
        finish()
        overridePendingTransition(0, 0)
    }
}
