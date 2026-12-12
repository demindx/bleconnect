package org.bleconnect.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import org.bleconnect.app.BleConnectApp
import org.bleconnect.app.ClipboardSendActivity
import org.bleconnect.app.MainActivity
import org.bleconnect.app.R
import org.bleconnect.app.rfcomm.RfcommLink
import org.bleconnect.app.state.ConnectionStatus

private const val CHANNEL_ID = "bleconnect_status"
private const val NOTIFICATION_ID = 1
private val BACKOFF_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)

/**
 * Pattern: Foreground service owning the persistent RFCOMM client loop
 * Where: service/BleConnectService.kt (this file)
 * Why: Keeps a single bonded RFCOMM v2 connection to the Linux companion alive
 *      in the background with exponential backoff (1/2/5/10/30s) and updates
 *      the persistent Material notification via StateFlow.
 * Rejected alternative: BLE peripheral + GATT server (caused BlueZ 5.88
 *     dual-mode bearer and RPA reconnection issues).
 */
class BleConnectService : android.app.Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var connectJob: Job? = null
    private var notificationJob: Job? = null
    private var peerWatchJob: Job? = null
    private var clipboardWatcher: BackgroundClipboardWatcher? = null
    private var batteryReceiver: BroadcastReceiver? = null
    private var bluetoothReceiver: BroadcastReceiver? = null
    private val wakeSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var resetBackoff = false

    private fun wakeConnectLoop() {
        resetBackoff = true
        wakeSignal.trySend(Unit)
    }

    override fun onCreate() {
        super.onCreate()
        val graph = (application as BleConnectApp).graph
        createNotificationChannel()

        startForeground(
            NOTIFICATION_ID,
            buildNotification(
                statusText(graph),
                connected = graph.appState.connection.value == ConnectionStatus.CONNECTED,
            ),
            if (Build.VERSION.SDK_INT >= 29) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            },
        )

        graph.appState.setServiceRunning(true)
        clipboardWatcher = BackgroundClipboardWatcher(this, graph, serviceScope).also { it.start() }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action != Intent.ACTION_BATTERY_CHANGED) return
                val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
                val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
                if (level < 0 || scale <= 0) return
                val pct = ((level * 100) / scale).coerceIn(0, 100)
                val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
                val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL
                graph.session.updateBattery(pct, charging)
            }
        }
        batteryReceiver = receiver
        val sticky = registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (sticky != null) {
            receiver.onReceive(this, sticky)
        }

        val btReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    BluetoothDevice.ACTION_ACL_CONNECTED -> wakeConnectLoop()
                    BluetoothAdapter.ACTION_STATE_CHANGED -> {
                        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                        if (state == BluetoothAdapter.STATE_ON) {
                            wakeConnectLoop()
                        }
                    }
                }
            }
        }
        bluetoothReceiver = btReceiver
        registerReceiver(
            btReceiver,
            IntentFilter().apply {
                addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            },
        )

        peerWatchJob = serviceScope.launch {
            graph.appState.selectedPeerAddress.drop(1).collectLatest {
                wakeConnectLoop()
            }
        }

        notificationJob = serviceScope.launch(Dispatchers.Main.immediate) {
            combine(
                graph.appState.connection,
                graph.appState.clipboardEnabled,
                graph.appState.sessionReady,
            ) { connection, clipboardEnabled, ready ->
                Triple(connection, clipboardEnabled, ready)
            }.collectLatest { (connection, clipboardEnabled, ready) ->
                val manager = getSystemService(NotificationManager::class.java)
                manager?.notify(
                    NOTIFICATION_ID,
                    buildNotification(
                        statusText(graph, connection, clipboardEnabled, ready),
                        connected = connection == ConnectionStatus.CONNECTED,
                    ),
                )
            }
        }

        connectJob = serviceScope.launch {
            var backoffIdx = 0
            while (isActive) {
                if (resetBackoff) {
                    resetBackoff = false
                    backoffIdx = 0
                }
                graph.session.refreshBondedPeers()
                val targetAddress = graph.appState.selectedPeerAddress.value
                val device = findBondedDevice(targetAddress)
                if (device == null) {
                    graph.appState.setConnection(ConnectionStatus.OFFLINE)
                    withTimeoutOrNull(3_000L) { wakeSignal.receive() }
                    continue
                }

                graph.appState.setConnection(ConnectionStatus.CONNECTING)
                val link = try {
                    RfcommLink.connect(device)
                } catch (err: Exception) {
                    graph.appState.log("rfcomm", "connect failed: ${err.message ?: err.javaClass.simpleName}")
                    graph.appState.setConnection(ConnectionStatus.OFFLINE)
                    val waitMs = BACKOFF_MS[backoffIdx]
                    backoffIdx = (backoffIdx + 1).coerceAtMost(BACKOFF_MS.lastIndex)
                    withTimeoutOrNull(waitMs) { wakeSignal.receive() }
                    continue
                }

                backoffIdx = 0
                graph.session.runSession(device, link)
                withTimeoutOrNull(1_000L) { wakeSignal.receive() }
            }
        }
    }

    private fun findBondedDevice(address: String?): BluetoothDevice? {
        if (address.isNullOrBlank()) return null
        val manager = getSystemService(BluetoothManager::class.java) ?: return null
        val adapter = manager.adapter ?: return null
        if (!adapter.isEnabled) return null
        return try {
            val device = adapter.getRemoteDevice(address)
            if (device.bondState == BluetoothDevice.BOND_BONDED) device else null
        } catch (_: Exception) {
            null
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        wakeConnectLoop()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        val graph = (application as BleConnectApp).graph
        batteryReceiver?.let { runCatching { unregisterReceiver(it) } }
        batteryReceiver = null
        bluetoothReceiver?.let { runCatching { unregisterReceiver(it) } }
        bluetoothReceiver = null
        clipboardWatcher?.stop()
        clipboardWatcher = null
        peerWatchJob?.cancel()
        connectJob?.cancel()
        notificationJob?.cancel()
        wakeSignal.close()
        graph.session.disconnectCurrent()
        serviceScope.cancel()
        graph.appState.setServiceRunning(false)
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.notification_channel_description)
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String, connected: Boolean): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
        if (connected) {
            val sendClipIntent = PendingIntent.getActivity(
                this,
                1,
                Intent(this, ClipboardSendActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(0, "Send clipboard", sendClipIntent)
        }
        return builder.build()
    }

    private fun statusText(
        graph: org.bleconnect.app.AppGraph,
        connection: ConnectionStatus = graph.appState.connection.value,
        clipboardEnabled: Boolean = graph.appState.clipboardEnabled.value,
        ready: Boolean = graph.appState.sessionReady.value,
    ): String = when (connection) {
        ConnectionStatus.CONNECTED ->
            if (ready) "Connected (RFCOMM)" else "Connected (handshake)"
        ConnectionStatus.CONNECTING -> "Connecting to PC..."
        ConnectionStatus.OFFLINE -> "Waiting for PC"
        ConnectionStatus.ERROR -> "Bluetooth error"
    } + if (!clipboardEnabled) " · clipboard paused" else ""

    companion object {
        fun start(context: Context) {
            val intent = Intent(context, BleConnectService::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, BleConnectService::class.java))
        }
    }
}
