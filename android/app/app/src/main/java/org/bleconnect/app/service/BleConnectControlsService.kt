package org.bleconnect.app.service

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.controls.Control
import android.service.controls.ControlsProviderService
import android.service.controls.DeviceTypes
import android.service.controls.actions.ControlAction
import android.service.controls.templates.StatelessTemplate
import androidx.annotation.RequiresApi
import java.util.concurrent.Flow
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.function.Consumer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import org.bleconnect.app.BleConnectApp
import org.bleconnect.app.MainActivity
import org.bleconnect.app.state.ConnectionStatus
import org.bleconnect.app.state.RemoteCommand

/**
 * Pattern: Android Device Controls Provider (`ControlsProviderService`, API 30+)
 * Where: service/BleConnectControlsService.kt
 * Why: Exposes each allowlisted PC shell command synced over RFCOMM as a native
 *      Android SmartHome / Device Control quick tile in the notification shade.
 *      Respects Reactive Streams `request(n)` backpressure and keeps stateful
 *      subscriptions live so Samsung SmartThings / Android Device Controls
 *      reliably discovers newly added commands.
 * Rejected alternative: custom QuickSettings TileService (limited to one fixed
 *      tile per declared service, cannot dynamically list user-defined PC commands).
 */
@RequiresApi(Build.VERSION_CODES.R)
class BleConnectControlsService : ControlsProviderService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun currentCommands(): List<RemoteCommand> =
        (application as BleConnectApp).graph.appState.remoteCommands.value

    override fun createPublisherForAllAvailable(): Flow.Publisher<Control> {
        val controls = currentCommands().map { cmd -> buildStatelessControl(this, cmd) }
        return PagedPublisher(controls)
    }

    override fun createPublisherFor(controlIds: MutableList<String>): Flow.Publisher<Control> {
        val graph = (application as BleConnectApp).graph
        val requestedIds = controlIds.toList()

        return Flow.Publisher { subscriber ->
            var job: Job? = null
            val cancelled = AtomicBoolean(false)
            val started = AtomicBoolean(false)
            val demand = AtomicLong(0L)

            subscriber.onSubscribe(object : Flow.Subscription {
                override fun request(n: Long) {
                    if (cancelled.get() || n <= 0L) return
                    addDemandCapped(demand, n)
                    if (!started.compareAndSet(false, true)) return
                    job = serviceScope.launch {
                        combine(
                            graph.appState.connection,
                            graph.appState.peerName,
                            graph.appState.remoteCommands,
                        ) { connection, peerName, commands ->
                            Triple(connection, peerName, commands)
                        }.collect { (connection, peerName, commands) ->
                            if (cancelled.get()) return@collect
                            val connected = connection == ConnectionStatus.CONNECTED
                            val subtitle = peerName ?: "BLEConnect PC"
                            val byId = commands.associateBy { it.id }
                            for (id in requestedIds) {
                                if (cancelled.get()) break
                                if (!consumeOneDemand(demand)) break
                                val cmd = byId[id]
                                val control = if (cmd != null) {
                                    Control.StatefulBuilder(cmd.id, appPendingIntent(this@BleConnectControlsService, cmd.id))
                                        .setTitle(cmd.name)
                                        .setSubtitle(subtitle)
                                        .setStructure("BLEConnect")
                                        .setDeviceType(DeviceTypes.TYPE_ROUTINE)
                                        .setStatus(if (connected) Control.STATUS_OK else Control.STATUS_DISABLED)
                                        .setStatusText(if (connected) "Ready" else "PC offline")
                                        .setControlTemplate(StatelessTemplate(cmd.id))
                                        .build()
                                } else {
                                    Control.StatefulBuilder(id, appPendingIntent(this@BleConnectControlsService, id))
                                        .setTitle("Removed command")
                                        .setSubtitle("BLEConnect PC")
                                        .setStructure("BLEConnect")
                                        .setDeviceType(DeviceTypes.TYPE_ROUTINE)
                                        .setStatus(Control.STATUS_NOT_FOUND)
                                        .setStatusText("Removed")
                                        .setControlTemplate(StatelessTemplate(id))
                                        .build()
                                }
                                subscriber.onNext(control)
                            }
                        }
                    }
                }

                override fun cancel() {
                    if (cancelled.compareAndSet(false, true)) {
                        job?.cancel()
                    }
                }
            })
        }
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

    /**
     * Reactive Streams compliant finite publisher that honors `request(n)` counts
     * strictly with serialized, re-entrancy-safe emission (required by Samsung
     * SmartThings / Android Device Controls).
     */
    internal class PagedPublisher<T>(
        private val items: List<T>,
    ) : Flow.Publisher<T> {
        override fun subscribe(subscriber: Flow.Subscriber<in T>) {
            subscriber.onSubscribe(object : Flow.Subscription {
                private val demand = AtomicLong(0L)
                private val draining = AtomicBoolean(false)
                private val finished = AtomicBoolean(false)
                private var index = 0

                override fun request(n: Long) {
                    if (finished.get()) return
                    if (n <= 0L) {
                        if (finished.compareAndSet(false, true)) {
                            subscriber.onError(IllegalArgumentException("request(n) must be positive"))
                        }
                        return
                    }
                    addDemandCapped(demand, n)
                    drain()
                }

                private fun drain() {
                    if (!draining.compareAndSet(false, true)) return
                    try {
                        while (!finished.get()) {
                            if (index >= items.size) {
                                if (finished.compareAndSet(false, true)) {
                                    subscriber.onComplete()
                                }
                                return
                            }
                            if (!consumeOneDemand(demand)) return
                            val item = items[index++]
                            subscriber.onNext(item)
                            if (index >= items.size && finished.compareAndSet(false, true)) {
                                subscriber.onComplete()
                                return
                            }
                        }
                    } finally {
                        draining.set(false)
                        if (!finished.get() && (demand.get() > 0L || index >= items.size)) {
                            drain()
                        }
                    }
                }

                override fun cancel() {
                    finished.set(true)
                }
            })
        }
    }

    companion object {
        private fun addDemandCapped(demand: AtomicLong, n: Long) {
            while (true) {
                val cur = demand.get()
                val next = if (Long.MAX_VALUE - cur <= n) Long.MAX_VALUE else cur + n
                if (demand.compareAndSet(cur, next)) return
            }
        }

        private fun consumeOneDemand(demand: AtomicLong): Boolean {
            while (true) {
                val cur = demand.get()
                if (cur <= 0L) return false
                if (cur == Long.MAX_VALUE) return true
                if (demand.compareAndSet(cur, cur - 1L)) return true
            }
        }
        private fun appPendingIntent(context: Context, controlId: String): PendingIntent =
            PendingIntent.getActivity(
                context,
                controlId.hashCode(),
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

        private fun buildStatelessControl(context: Context, cmd: RemoteCommand): Control =
            Control.StatelessBuilder(cmd.id, appPendingIntent(context, cmd.id))
                .setTitle(cmd.name)
                .setSubtitle("BLEConnect PC")
                .setStructure("BLEConnect")
                .setDeviceType(DeviceTypes.TYPE_ROUTINE)
                .build()

        /**
         * Prompts Android / Samsung SmartThings to add a command directly to
         * Device Controls from the BLEConnect Commands screen (API 30+).
         */
        fun requestAddCommand(context: Context, cmd: RemoteCommand): Boolean {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
            return runCatching {
                val component = ComponentName(context, BleConnectControlsService::class.java)
                val control = buildStatelessControl(context, cmd)
                requestAddControl(context, component, control)
                true
            }.getOrDefault(false)
        }
    }
}
