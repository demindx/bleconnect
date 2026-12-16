package org.bleconnect.app.data

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.bleconnect.app.R

/**
 * Find-phone playback (specification 12.2): a bundled asset played by
 * [MediaPlayer] on [AudioManager.STREAM_ALARM] with explicit routing to
 * [AudioDeviceInfo.TYPE_BUILTIN_SPEAKER] so Bluetooth A2DP (e.g. PC speakers
 * or headphones) never steals the ring. Current alarm stream volume is saved
 * and restored on stop; default 30 seconds, hard maximum 120 seconds.
 *
 * All MediaPlayer work is marshalled to the main thread because the player
 * posts its callbacks to the creating thread's looper.
 */
/*
Pattern: Adapter with policy note (resource lifecycle)
Where: data/FindPhonePlayer.kt (this file)
Why: specification 12.2 pins the find-phone audio policy - play a bundled
     asset on STREAM_MUSIC, save the current volume, raise it to the target,
     restore it on stop, default 30 s with a 120 s maximum - and the
     Do Not Disturb fallback (keep the current volume and report instead of
     failing). Wrapping MediaPlayer and AudioManager behind play/stop keeps
     that policy in one place, off the session thread, and lets the service
     and the UI share one instance without touching Android audio APIs.
Rejected alternative: setting the volume from SessionController - the
     save/restore pairing would be split across classes and a failure path
     could leave the user's volume changed.
 */
class FindPhonePlayer(
    context: Context,
    private val onRingingChanged: (Boolean) -> Unit,
    private val onVolumeFallback: () -> Unit = {},
) {
    private val appContext = context.applicationContext
    private val audioManager = context.applicationContext
        .getSystemService(android.media.AudioManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var player: MediaPlayer? = null
    private var savedVolume: Int = -1
    private var stopTask: Runnable? = null
    private var prepared = false
    private var audioFocusRequest: AudioFocusRequest? = null

    @Volatile
    private var ringing = false

    val isRinging: Boolean
        get() = ringing

    /** Start (or restart) the find-phone sound on the phone's built-in speaker. */
    fun play(durationSeconds: Double, volume: Double) {
        mainHandler.post {
            stopInternal()
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                    .setAudioAttributes(attrs)
                    .build()
                audioFocusRequest = req
                runCatching { audioManager?.requestAudioFocus(req) }
            }

            val maxVolume = audioManager?.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                ?: 0
            val target = (volume.coerceIn(0.0, 1.0) * maxVolume)
                .toInt()
                .coerceIn(0, maxVolume)
            savedVolume = audioManager?.getStreamVolume(AudioManager.STREAM_ALARM) ?: -1
            if (savedVolume >= 0) {
                try {
                    audioManager?.setStreamVolume(
                        AudioManager.STREAM_ALARM,
                        target,
                        0,
                    )
                } catch (error: SecurityException) {
                    // Do Not Disturb or policy may refuse; keep the current volume.
                    onVolumeFallback()
                }
            }

            val durationMs = durationSeconds.coerceIn(1.0, 120.0).toLong() * 1000
            val newPlayer = MediaPlayer()
            try {
                newPlayer.setAudioAttributes(attrs)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val speaker = audioManager
                        ?.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        ?.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (speaker != null) {
                        newPlayer.setPreferredDevice(speaker)
                    }
                }
                newPlayer.setDataSource(
                    appContext,
                    Uri.parse("android.resource://${appContext.packageName}/${R.raw.find_phone}"),
                )
                newPlayer.isLooping = true
                newPlayer.setOnPreparedListener { preparedPlayer ->
                    prepared = true
                    if (player === preparedPlayer) {
                        preparedPlayer.start()
                    }
                }
                newPlayer.setOnErrorListener { _, _, _ ->
                    stopInternal()
                    true
                }
                player = newPlayer
                prepared = false
                newPlayer.prepareAsync()
            } catch (_: Exception) {
                runCatching { newPlayer.release() }
                player = null
                prepared = false
                restoreVolumeAndFocus()
                return@post
            }

            ringing = true
            val stopRunnable = Runnable { stopInternal() }
            stopTask = stopRunnable
            mainHandler.postDelayed(stopRunnable, durationMs)
            onRingingChanged(true)
        }
    }

    /** Stop playback immediately and restore the saved volume. */
    fun stop() {
        mainHandler.post { stopInternal() }
    }

    private fun stopInternal() {
        val wasRinging = ringing || player != null
        ringing = false
        stopTask?.let { mainHandler.removeCallbacks(it) }
        stopTask = null
        player?.let { current ->
            player = null
            try {
                if (prepared) current.stop()
            } catch (ignored: IllegalStateException) {
                // Never prepared or already stopped.
            }
            runCatching { current.reset() }
            current.release()
        }
        prepared = false
        restoreVolumeAndFocus()
        if (wasRinging) {
            onRingingChanged(false)
        }
    }

    private fun restoreVolumeAndFocus() {
        val volume = savedVolume
        savedVolume = -1
        if (volume >= 0) {
            try {
                audioManager?.setStreamVolume(AudioManager.STREAM_ALARM, volume, 0)
            } catch (ignored: SecurityException) {
                // Nothing to restore if the policy refuses.
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            audioFocusRequest?.let { req ->
                audioFocusRequest = null
                runCatching { audioManager?.abandonAudioFocusRequest(req) }
            }
        }
    }
}
