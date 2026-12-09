package org.bleconnect.app.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.controls.Control
import android.service.controls.ControlsProviderService
import android.service.controls.DeviceTypes
import android.service.controls.actions.ControlAction
import android.service.controls.templates.StatelessTemplate
import androidx.annotation.RequiresApi
import java.util.concurrent.Flow
import java.util.function.Consumer
import org.bleconnect.app.BleConnectApp
import org.bleconnect.app.MainActivity
import org.bleconnect.app.state.ConnectionStatus
import org.bleconnect.app.state.RemoteCommand

/**
 * Pattern: Android Device Controls Provider (`ControlsProviderService`, API 30+)
 * Where: service/BleConnectControlsService.kt
 * Why: Exposes each allowlisted PC shell command synced over RFCOMM as a native
 *      Android SmartHome / Device Control quick tile in the notification shade.
 * Rejected alternative: custom QuickSettings TileService (limited to one fixed
 *      tile per declared service, cannot dynamically list user-defined PC commands).
 */
@RequiresApi(Build.VERSION_CODES.R)
class BleConnectControlsService : ControlsProviderService() {

    private fun appPendingIntent(): PendingIntent = PendingIntent.getActivity(
        this,
        0,
        Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun currentCommands(): List<RemoteCommand> =
        (application as BleConnectApp).graph.appState.remoteCommands.value

    override fun createPublisherForAllAvailable(): Flow.Publisher<Control> {
        val pi = appPendingIntent()
        val controls = currentCommands().map { cmd ->
            Control.StatelessBuilder(cmd.id, pi)
                .setTitle(cmd.name)
                .setSubtitle("BLEConnect PC")
                .setDeviceType(DeviceTypes.TYPE_ROUTINE)
                .build()
        }
        return SimplePublisher(controls)
    }

    override fun createPublisherFor(controlIds: MutableList<String>): Flow.Publisher<Control> {
        val graph = (application as BleConnectApp).graph
        val connected = graph.appState.connection.value == ConnectionStatus.CONNECTED
        val peerName = graph.appState.peerName.value ?: "BLEConnect PC"
        val pi = appPendingIntent()
        val byId = currentCommands().associateBy { it.id }

        val controls = controlIds.mapNotNull { id ->
            val cmd = byId[id] ?: return@mapNotNull null
            Control.StatefulBuilder(cmd.id, pi)
                .setTitle(cmd.name)
                .setSubtitle(peerName)
                .setDeviceType(DeviceTypes.TYPE_ROUTINE)
                .setStatus(if (connected) Control.STATUS_OK else Control.STATUS_DISABLED)
                .setStatusText(if (connected) "Ready" else "PC offline")
                .setControlTemplate(StatelessTemplate(cmd.id))
                .build()
        }
        return SimplePublisher(controls)
    }

    override fun performControlAction(
        controlId: String,
        action: ControlAction,
        consumer: Consumer<Int>,
    ) {
        val graph = (application as BleConnectApp).graph
        if (graph.appState.connection.value != ConnectionStatus.CONNECTED) {
            BleConnectService.start(this)
            consumer.accept(ControlAction.RESPONSE_FAIL)
            return
        }
        val sent = graph.session.runRemoteCommand(controlId)
        consumer.accept(if (sent) ControlAction.RESPONSE_OK else ControlAction.RESPONSE_FAIL)
    }

    private class SimplePublisher(
        private val items: List<Control>,
    ) : Flow.Publisher<Control> {
        override fun subscribe(subscriber: Flow.Subscriber<in Control>) {
            subscriber.onSubscribe(object : Flow.Subscription {
                private var done = false
                override fun request(n: Long) {
                    if (done || n <= 0) return
                    done = true
                    items.forEach { subscriber.onNext(it) }
                    subscriber.onComplete()
                }

                override fun cancel() {
                    done = true
                }
            })
        }
    }
}
