package org.bleconnect.app

import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.content.Context
import java.io.IOException
import org.bleconnect.app.data.ClipboardAdapter
import org.bleconnect.app.data.ContentUriFileSource
import org.bleconnect.app.data.FindPhonePlayer
import org.bleconnect.app.data.MediaStoreFileStore
import org.bleconnect.app.rfcomm.RfcommLink
import org.bleconnect.app.rfcomm.TransferController
import org.bleconnect.app.session.SessionController
import org.bleconnect.app.state.AppState

/**
 * Pattern: Composition Root
 * Where: BleConnectApp.kt (this file)
 * Why: the shared state, the adapters, the transfer controller, and the
 *      session are constructed exactly once, in one place, and handed to both
 *      the foreground service and the Activity - no singletons, no service
 *      binding, no hidden wiring.
 * Rejected alternative: constructing adapters inside the service and reaching
 *     them through a Binder - unnecessary IPC inside one process, and the UI
 *     could not observe state when the Activity restarts.
 */
class AppGraph(context: Context) {
    private val appContext = context.applicationContext

    val appState = AppState()
    val clipboard = ClipboardAdapter(appContext)
    val fileStore = MediaStoreFileStore(appContext)
    val findPhone = FindPhonePlayer(
        appContext,
        onRingingChanged = { ringing ->
            appState.setFindPhoneRinging(ringing)
            appState.log("find_phone", if (ringing) "sound started" else "sound stopped")
        },
    )

    // The transfer controller takes the platform pieces as factories so its
    // lifecycle stays unit testable without a Context or an adapter.
    val transfers = TransferController(
        appState = appState,
        sinkFactory = fileStore,
        linkFactory = { address ->
            val manager = appContext.getSystemService(BluetoothManager::class.java)
                ?: throw IOException("Bluetooth adapter unavailable")
            val adapter = manager.adapter ?: throw IOException("Bluetooth adapter unavailable")
            val device = adapter.getRemoteDevice(address)
            if (device.bondState != BluetoothDevice.BOND_BONDED) {
                throw IOException("peer is not bonded")
            }
            RfcommLink.connect(device)
        },
        sourceFactory = { uri, name, size ->
            ContentUriFileSource(appContext.contentResolver, uri, name, size)
        },
    )
    val session = SessionController(appContext, appState, clipboard, findPhone, fileStore, transfers)
}

class BleConnectApp : Application() {
    lateinit var graph: AppGraph
        private set

    override fun onCreate() {
        super.onCreate()
        graph = AppGraph(this)
    }
}
