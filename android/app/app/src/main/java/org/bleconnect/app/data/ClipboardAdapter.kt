package org.bleconnect.app.data

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context

/**
 * Thin ClipboardManager adapter (specification 10.3 and 10.4).
 *
 * Reading happens from the focused Activity; writing happens from the
 * foreground service and works without focus. Sensitivity is carried by
 * [ClipDescription.EXTRA_IS_SENSITIVE] (the literal
 * "android.content.extra.IS_SENSITIVE", available on every supported API).
 */
class ClipboardAdapter(context: Context) {
    private val clipboard: ClipboardManager? =
        context.applicationContext.getSystemService(ClipboardManager::class.java)

    data class Snapshot(val text: String?, val sensitive: Boolean)

    /** Read the current primary clip; null when there is no readable clip. */
    fun readSnapshot(): Snapshot? {
        val manager = clipboard ?: return null
        val clip = manager.primaryClip ?: return null
        if (clip.itemCount == 0) return null
        val text = clip.getItemAt(0)?.text?.toString()
        val sensitive = clip.description.extras
            ?.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false) == true
        return Snapshot(text, sensitive)
    }

    /** Write received text; allowed while the service runs, without focus. */
    fun writeText(text: String) {
        clipboard?.setPrimaryClip(ClipData.newPlainText(CLIPBOARD_LABEL, text))
    }

    private companion object {
        const val CLIPBOARD_LABEL = "BLEConnect"
    }
}
