package org.bleconnect.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.bleconnect.app.BleConnectApp
import org.bleconnect.app.MainActivity
import org.bleconnect.app.R
import org.bleconnect.app.ble.BlePeripheral
import org.bleconnect.app.protocol.ProtocolJson
import org.bleconnect.app.protocol.SESSION_PROTOCOL_VERSION
import org.bleconnect.app.state.ConnectionStatus

private const val CHANNEL_ID = "bleconnect_status"
private const val NOTIFICATION_ID = 1
private const val TICK_MS = 5_000L

/**
 * Pattern: Composition-root helper + Foreground service ownership
 * Where: service/BleConnectService.kt (this file)
 * Why: specification 12.2 requires one long-lived foreground service that
 *      owns the BLE peripheral and the RFCOMM client while the app runs; the
 *      service starts the peripheral, feeds its callbacks into the shared
 *      session, and keeps the persistent status notification in sync through
 *      StateFlow collection. The Activity never binds - UI and service share
 *      one process and one state object.
 * Rejected alternative: an Activity-owned peripheral - it would stop every
 *     time the UI goes to the background, breaking clipboard receive and
 *     find-phone (specification 10.4 and 4.5).
 */
class BleConnectService : android.app.Service() {
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var peripheral: BlePeripheral? = null
    private var tickJob: Job? = null
    private var notificationJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        val graph = (application as BleConnectApp).graph
        createNotificationChannel()

        val infoValue = buildInfoValue()
        val created = BlePeripheral(this, infoValue, object : BlePeripheral.Callback {
            override fun onStateChanged(state: BlePeripheral.State) {
                graph.session.onStateChanged(state)
            }

            override fun onCentralConnected(device: android.bluetooth.BluetoothDevice) {
                graph.session.onCentralConnected(device)
            }

            override fun onCentralDisconnected(device: android.bluetooth.BluetoothDevice) {
                graph.session.onCentralDisconnected(device)
            }

            override fun onMtuChanged(device: android.bluetooth.BluetoothDevice, mtu: Int) {
                graph.session.onMtuChanged(device, mtu)
            }

            override fun onControlFrame(device: android.bluetooth.BluetoothDevice, value: ByteArray) {
                graph.session.onControlFrame(device, value)
            }

            override fun onClipboardFrame(device: android.bluetooth.BluetoothDevice, value: ByteArray) {
                graph.session.onClipboardFrame(device, value)
            }

            override fun onSubscriptionChanged(device: android.bluetooth.BluetoothDevice, subscribed: Boolean) {
                graph.session.onSubscriptionChanged(device, subscribed)
            }

            override fun onError(message: String) {
                graph.session.onPeripheralError(message)
            }
        })
        peripheral = created
        graph.session.attachPeripheral(created)
        created.start()

        startForeground(
            NOTIFICATION_ID,
            buildNotification(statusText(graph)),
            if (Build.VERSION.SDK_INT >= 29) {
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            } else {
                0
            },
        )

        graph.appState.setServiceRunning(true)

        notificationJob = serviceScope.launch {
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
                    buildNotification(statusText(graph, connection, clipboardEnabled, ready)),
                )
            }
        }

        tickJob = serviceScope.launch {
            while (true) {
                delay(TICK_MS)
                graph.session.tick()
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        val graph = (application as BleConnectApp).graph
        tickJob?.cancel()
        notificationJob?.cancel()
        serviceScope.cancel()
        peripheral?.stop()
        peripheral = null
        graph.session.detachPeripheral()
        graph.transfers.close()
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

    private fun buildNotification(text: String): Notification {
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_notify)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(contentIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
    }

    private fun statusText(
        graph: org.bleconnect.app.AppGraph,
        connection: ConnectionStatus = graph.appState.connection.value,
        clipboardEnabled: Boolean = graph.appState.clipboardEnabled.value,
        ready: Boolean = graph.appState.sessionReady.value,
    ): String = when (connection) {
        ConnectionStatus.CONNECTED ->
            if (ready) "Connected" else "Connected (handshake pending)"
        ConnectionStatus.ADVERTISING -> "Advertising"
        ConnectionStatus.OFFLINE -> "Offline"
        ConnectionStatus.ERROR -> "Bluetooth error"
    } + if (!clipboardEnabled) " · clipboard paused" else ""

    private fun buildInfoValue(): ByteArray {
        val body = JsonObject().apply {
            addProperty("protocol", SESSION_PROTOCOL_VERSION)
            addProperty("app_version", BuildConfigCompat.APP_VERSION)
            addProperty("device_name", Build.MODEL)
            add(
                "capabilities",
                JsonArray().apply {
                    add("clipboard")
                    add("file")
                    add("find_phone")
                    add("ime")
                },
            )
        }
        return ProtocolJson.encode(body)
    }

    private object BuildConfigCompat {
        const val APP_VERSION = "0.1.0"
    }

    companion object {
        /** Start the foreground service from an Activity or boot path. */
        fun start(context: Context) {
            val intent = Intent(context, BleConnectService::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }
    }
}
