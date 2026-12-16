package org.bleconnect.app.rfcomm

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import org.bleconnect.app.protocol.Packet
import org.bleconnect.app.protocol.RFCOMM_SERVICE_UUID
import org.bleconnect.app.protocol.encodePacket
import org.bleconnect.app.protocol.readPacket
import org.bleconnect.app.transfer.PacketLink

/**
 * Pattern: Adapter (blocking I/O behind a port)
 * Where: rfcomm/RfcommLink.kt (this file)
 * Why: BluetoothSocket is a blocking stream API; wrapping it in the pure
 *      PacketLink port with a dedicated IO dispatcher keeps the file state
 *      machine coroutine-based and testable, and confines socket lifecycle to
 *      one class. Writes are serialized with a lock because a socket has one
 *      output stream shared by sender and control messages.
 * Rejected alternative: NIO-style non-blocking sockets - Android exposes no
 *     RFCOMM selector API, so the choice is blocking I/O or nothing.
 */
class RfcommLink private constructor() : PacketLink {
    private var socket: BluetoothSocket? = null
    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null
    private val writeLock = Any()

    @Volatile
    var closed: Boolean = false
        private set

    override val isClosed: Boolean
        get() = closed

    companion object {
        /**
         * Connect to the peer's RFCOMM server. The channel is resolved through
         * SDP by the service UUID (specification 9.1: never hardcode a channel).
         */
        suspend fun connect(device: BluetoothDevice): RfcommLink =
            withContext(Dispatchers.IO) {
                val socket = device.createRfcommSocketToServiceRecord(
                    UUID.fromString(RFCOMM_SERVICE_UUID),
                )
                suspendCancellableCoroutine { cont ->
                    cont.invokeOnCancellation {
                        runCatching { socket.close() }
                    }
                    try {
                        socket.connect()
                        val link = RfcommLink().also {
                            it.socket = socket
                            it.input = DataInputStream(socket.inputStream)
                            it.output = DataOutputStream(socket.outputStream)
                        }
                        if (cont.isActive) {
                            cont.resume(link)
                        } else {
                            link.closeBlocking()
                        }
                    } catch (error: IOException) {
                        runCatching { socket.close() }
                        if (cont.isActive) {
                            cont.resumeWithException(error)
                        }
                    }
                }
            }
    }

    override suspend fun send(packet: Packet) {
        val frame = encodePacket(packet)
        withContext(Dispatchers.IO) {
            synchronized(writeLock) {
                val stream = output ?: throw IOException("RFCOMM link is closed")
                stream.write(frame)
                stream.flush()
            }
        }
    }

    override suspend fun receive(): Packet = withContext(Dispatchers.IO) {
        if (closed) throw IOException("RFCOMM link is closed")
        val stream = input ?: throw IOException("RFCOMM link is closed")
        readPacket(stream)
    }

    override suspend fun close() {
        withContext(Dispatchers.IO) { closeBlocking() }
    }

    /** Close without suspending; safe from any thread. */
    fun closeBlocking() {
        if (closed) return
        closed = true
        runCatching { socket?.close() }
        socket = null
        input = null
        output = null
    }
}
