package org.bleconnect.app.ble

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelUuid
import java.util.ArrayDeque
import java.util.UUID
import org.bleconnect.app.protocol.BLE_CLIPBOARD_CHARACTERISTIC_UUID
import org.bleconnect.app.protocol.BLE_CONTROL_CHARACTERISTIC_UUID
import org.bleconnect.app.protocol.BLE_INFO_CHARACTERISTIC_UUID
import org.bleconnect.app.protocol.BLE_SERVICE_UUID

/**
 * Pattern: Adapter (foreign API isolation)
 * Where: ble/BlePeripheral.kt (this file)
 * Why: BluetoothLeAdvertiser and BluetoothGattServer are callback-driven,
 *      threaded Android APIs; the peripheral wraps them behind a small
 *      callback interface so the session logic stays free of GATT details and
 *      all callbacks are serialized onto one handler thread.
 * Rejected alternative: letting the session talk to BluetoothGattServer
 *     directly - callback ordering and threading would leak into protocol
 *     logic that must be unit testable.
 */
class BlePeripheral(
    context: Context,
    private val infoValue: ByteArray,
    private val callback: Callback,
) {
    enum class State { STOPPED, ADVERTISING, CONNECTED }

    interface Callback {
        fun onStateChanged(state: State)
        fun onCentralConnected(device: BluetoothDevice)
        fun onCentralDisconnected(device: BluetoothDevice)
        fun onMtuChanged(device: BluetoothDevice, mtu: Int)
        fun onControlFrame(device: BluetoothDevice, value: ByteArray)
        fun onClipboardFrame(device: BluetoothDevice, value: ByteArray)

        /**
         * Subscription state of the central's CCCD. Reported so the interface
         * can show it; frames queued while unsubscribed are kept, not dropped.
         */
        fun onSubscriptionChanged(device: BluetoothDevice, subscribed: Boolean)

        fun onError(message: String)
    }

    private val appContext = context.applicationContext
    private val thread = HandlerThread("ble-peripheral").apply { start() }
    private val handler = Handler(thread.looper)

    private var gattServer: BluetoothGattServer? = null
    private var advertiser: BluetoothLeAdvertiser? = null
    private var running = false
    private var nameFallbackPending = false
    private var state = State.STOPPED

    private var infoCharacteristic: BluetoothGattCharacteristic? = null
    private var controlCharacteristic: BluetoothGattCharacteristic? = null
    private var clipboardCharacteristic: BluetoothGattCharacteristic? = null

    private val connectedDevices = mutableMapOf<String, BluetoothDevice>()
    private val mtus = mutableMapOf<String, Int>()
    private val indicationQueues = IndicationQueues<Indication>()

    private data class Indication(val characteristic: BluetoothGattCharacteristic, val value: ByteArray)

    /** Start the GATT server and advertise; idempotent. */
    fun start() {
        handler.post {
            if (running) return@post
            running = true
            openServer()
        }
    }

    /** Stop advertising, disconnect centrals, and close the server. */
    fun stop() {
        handler.post {
            if (!running && gattServer == null) return@post
            running = false
            stopAdvertisingInternal()
            val server = gattServer
            gattServer = null
            if (server != null) {
                for (device in connectedDevices.values) {
                    runCatching { server.cancelConnection(device) }
                }
                runCatching { server.close() }
            }
            connectedDevices.clear()
            mtus.clear()
            indicationQueues.clearAll()
            setState(State.STOPPED)
        }
    }

    /** Queue control frames as confirmed indications, in order. */
    fun sendControl(device: BluetoothDevice, values: List<ByteArray>) {
        handler.post { enqueue(device, controlCharacteristic, values) }
    }

    /** Queue clipboard frames as confirmed indications, in order. */
    fun sendClipboard(device: BluetoothDevice, values: List<ByteArray>) {
        handler.post { enqueue(device, clipboardCharacteristic, values) }
    }

    /** Drop the central without restarting advertising (unsupported version). */
    fun closeCentral(device: BluetoothDevice) {
        handler.post {
            runCatching { gattServer?.cancelConnection(device) }
        }
    }

    fun mtuFor(device: BluetoothDevice): Int = mtus[device.address] ?: DEFAULT_MTU

    // --- internals (all on the handler thread) ----------------------------

    private fun openServer() {
        val manager = appContext.getSystemService(BluetoothManager::class.java)
        if (manager?.adapter == null) {
            callback.onError("Bluetooth adapter unavailable")
            return
        }
        val server = try {
            manager.openGattServer(appContext, gattCallback)
        } catch (error: SecurityException) {
            callback.onError("missing BLUETOOTH_CONNECT permission")
            return
        }
        if (server == null) {
            callback.onError("could not open the GATT server")
            return
        }
        gattServer = server
        if (!server.addService(buildService())) {
            callback.onError("could not register the GATT service")
        }
    }

    private fun buildService(): BluetoothGattService {
        val service = BluetoothGattService(
            UUID.fromString(BLE_SERVICE_UUID),
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )

        val info = BluetoothGattCharacteristic(
            UUID.fromString(BLE_INFO_CHARACTERISTIC_UUID),
            BluetoothGattCharacteristic.PROPERTY_READ,
            BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED,
        )
        info.value = infoValue
        service.addCharacteristic(info)
        infoCharacteristic = info

        val control = encryptedIndicatableCharacteristic(BLE_CONTROL_CHARACTERISTIC_UUID)
        val clipboard = encryptedIndicatableCharacteristic(BLE_CLIPBOARD_CHARACTERISTIC_UUID)
        service.addCharacteristic(control)
        service.addCharacteristic(clipboard)
        controlCharacteristic = control
        clipboardCharacteristic = clipboard
        return service
    }

    private fun encryptedIndicatableCharacteristic(uuid: String): BluetoothGattCharacteristic {
        val characteristic = BluetoothGattCharacteristic(
            UUID.fromString(uuid),
            BluetoothGattCharacteristic.PROPERTY_WRITE or
                BluetoothGattCharacteristic.PROPERTY_INDICATE,
            BluetoothGattCharacteristic.PERMISSION_WRITE_ENCRYPTED or
                BluetoothGattCharacteristic.PERMISSION_READ_ENCRYPTED,
        )
        val cccd = BluetoothGattDescriptor(
            UUID.fromString(CLIENT_CHARACTERISTIC_CONFIG_UUID),
            BluetoothGattDescriptor.PERMISSION_WRITE_ENCRYPTED,
        )
        characteristic.addDescriptor(cccd)
        return characteristic
    }

    private fun startAdvertisingInternal(withName: Boolean = true) {
        if (!running || state == State.CONNECTED) return
        val manager = appContext.getSystemService(BluetoothManager::class.java)
        val adv = manager?.adapter?.bluetoothLeAdvertiser
        if (adv == null) {
            callback.onError("BLE advertising unavailable")
            return
        }
        advertiser = adv
        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_BALANCED)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(true)
            .setTimeout(0)
            .build()
        val data = AdvertiseData.Builder()
            .addServiceUuid(ParcelUuid(UUID.fromString(BLE_SERVICE_UUID)))
            .setIncludeDeviceName(withName)
            .build()
        nameFallbackPending = withName
        try {
            adv.startAdvertising(settings, data, advertiseCallback)
        } catch (error: SecurityException) {
            callback.onError("missing BLUETOOTH_ADVERTISE permission")
        }
    }

    private fun stopAdvertisingInternal() {
        val adv = advertiser ?: return
        advertiser = null
        try {
            adv.stopAdvertising(advertiseCallback)
        } catch (error: SecurityException) {
            // Nothing to stop without the permission.
        }
    }

    private fun setState(newState: State) {
        if (state == newState) return
        state = newState
        callback.onStateChanged(newState)
    }

    private fun enqueue(
        device: BluetoothDevice,
        characteristic: BluetoothGattCharacteristic?,
        values: List<ByteArray>,
    ) {
        if (characteristic == null) {
            callback.onError("GATT service is not registered")
            return
        }
        val address = device.address
        if (!indicationQueues.isSubscribed(address)) {
            // Report the unsubscribed state, but keep the frames: they go
            // out as soon as the central writes its CCCD (specification 8.7
            // expects delivery, not silent discards).
            callback.onSubscriptionChanged(device, false)
        }
        var dropped = 0
        for (value in values) {
            dropped += indicationQueues.enqueue(address, Indication(characteristic, value))
        }
        if (dropped > 0) {
            callback.onError("indication queue overflow; dropped $dropped frame(s)")
        }
        pump(device)
    }

    private fun pump(device: BluetoothDevice) {
        // pollNext enforces the subscription and the one-in-flight rule:
        // nothing new starts until the previous frame is confirmed.
        val next = indicationQueues.pollNext(device.address) ?: return
        val gatt = gattServer
        if (gatt == null) {
            indicationQueues.failDelivery(device.address)
            return
        }
        next.characteristic.value = next.value
        val accepted = try {
            gatt.notifyCharacteristicChanged(device, next.characteristic, true)
        } catch (error: SecurityException) {
            false
        }
        if (!accepted) {
            indicationQueues.failDelivery(device.address)
            callback.onError("indication delivery failed")
        }
    }

    private val gattCallback = object : BluetoothGattServerCallback() {
        override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
            handler.post {
                when (newState) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        if (device.bondState != BluetoothDevice.BOND_BONDED) {
                            // Specification 15.1: only bonded peers are accepted.
                            runCatching { gattServer?.cancelConnection(device) }
                            callback.onError("rejected an unbonded peer")
                            return@post
                        }
                        stopAdvertisingInternal()
                        connectedDevices[device.address] = device
                        indicationQueues.remove(device.address)
                        mtus[device.address] = DEFAULT_MTU
                        setState(State.CONNECTED)
                        callback.onCentralConnected(device)
                    }
                    BluetoothProfile.STATE_DISCONNECTED -> {
                        connectedDevices.remove(device.address)
                        mtus.remove(device.address)
                        indicationQueues.remove(device.address)
                        callback.onCentralDisconnected(device)
                        if (running) {
                            setState(State.ADVERTISING)
                            startAdvertisingInternal()
                        } else {
                            setState(State.STOPPED)
                        }
                    }
                }
            }
        }

        override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
            handler.post {
                mtus[device.address] = mtu
                callback.onMtuChanged(device, mtu)
            }
        }

        override fun onServiceAdded(status: Int, service: BluetoothGattService) {
            handler.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    callback.onError("adding the GATT service failed")
                    return@post
                }
                startAdvertisingInternal()
            }
        }

        override fun onCharacteristicReadRequest(
            device: BluetoothDevice,
            requestId: Int,
            offset: Int,
            characteristic: BluetoothGattCharacteristic,
        ) {
            handler.post {
                if (
                    characteristic.uuid.toString() == BLE_INFO_CHARACTERISTIC_UUID &&
                    offset == 0 &&
                    device.bondState == BluetoothDevice.BOND_BONDED
                ) {
                    val value = characteristic.value ?: ByteArray(0)
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, value)
                } else {
                    gattServer?.sendResponse(
                        device,
                        requestId,
                        BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED,
                        offset,
                        null,
                    )
                }
            }
        }

        override fun onCharacteristicWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            characteristic: BluetoothGattCharacteristic,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            handler.post {
                val uuid = characteristic.uuid.toString()
                val status = when {
                    device.bondState != BluetoothDevice.BOND_BONDED ->
                        BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                    offset != 0 || value == null ->
                        BluetoothGatt.GATT_INVALID_OFFSET
                    uuid == BLE_CONTROL_CHARACTERISTIC_UUID -> {
                        callback.onControlFrame(device, value)
                        BluetoothGatt.GATT_SUCCESS
                    }
                    uuid == BLE_CLIPBOARD_CHARACTERISTIC_UUID -> {
                        callback.onClipboardFrame(device, value)
                        BluetoothGatt.GATT_SUCCESS
                    }
                    else -> BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, status, offset, value)
                }
            }
        }

        override fun onDescriptorWriteRequest(
            device: BluetoothDevice,
            requestId: Int,
            descriptor: BluetoothGattDescriptor,
            preparedWrite: Boolean,
            responseNeeded: Boolean,
            offset: Int,
            value: ByteArray?,
        ) {
            handler.post {
                val owner = descriptor.characteristic?.uuid?.toString()
                val expected = owner == BLE_CONTROL_CHARACTERISTIC_UUID ||
                    owner == BLE_CLIPBOARD_CHARACTERISTIC_UUID
                val status = if (descriptor.uuid.toString() == CLIENT_CHARACTERISTIC_CONFIG_UUID && expected) {
                    val enabled = value != null &&
                        value.size == 2 &&
                        (value[0].toInt() and 0x03) != 0
                    val wasSubscribed = indicationQueues.isSubscribed(device.address)
                    indicationQueues.setSubscribed(device.address, enabled)
                    if (wasSubscribed != enabled) {
                        callback.onSubscriptionChanged(device, enabled)
                    }
                    if (enabled) {
                        // Flush anything queued before the subscription.
                        pump(device)
                    }
                    BluetoothGatt.GATT_SUCCESS
                } else {
                    BluetoothGatt.GATT_REQUEST_NOT_SUPPORTED
                }
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, status, offset, value)
                }
            }
        }

        override fun onNotificationSent(device: BluetoothDevice, status: Int) {
            handler.post {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    indicationQueues.failDelivery(device.address)
                    callback.onError("indication was not confirmed")
                    return@post
                }
                // The in-flight frame is confirmed; continue with the next.
                if (indicationQueues.markConfirmed(device.address)) {
                    pump(device)
                }
            }
        }
    }

    private val advertiseCallback = object : AdvertiseCallback() {
        override fun onStartSuccess(settingsInEffect: AdvertiseSettings) {
            handler.post {
                if (!running) return@post
                setState(State.ADVERTISING)
            }
        }

        override fun onStartFailure(errorCode: Int) {
            handler.post {
                if (nameFallbackPending && errorCode == AdvertiseCallback.ADVERTISE_FAILED_DATA_TOO_LARGE) {
                    // Specification 8.3: include the shortened name when it fits.
                    startAdvertisingInternal(withName = false)
                    return@post
                }
                callback.onError("advertising failed with code $errorCode")
            }
        }
    }

    companion object {
        const val DEFAULT_MTU = 23
        private const val CLIENT_CHARACTERISTIC_CONFIG_UUID =
            "00002902-0000-1000-8000-00805f9b34fb"
    }
}
