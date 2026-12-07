package org.bleconnect.app.rfcomm

import android.net.Uri
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.bleconnect.app.protocol.ERROR
import org.bleconnect.app.protocol.SESSION_ENDING_ERROR_CODES
import org.bleconnect.app.protocol.coerceErrorCode
import org.bleconnect.app.protocol.coerceErrorCodeMember
import org.bleconnect.app.state.AppState
import org.bleconnect.app.transfer.FileSinkFactory
import org.bleconnect.app.transfer.FileSource
import org.bleconnect.app.transfer.FileTransferMachine
import org.bleconnect.app.transfer.PacketLink
import org.bleconnect.app.transfer.TransferError
import org.bleconnect.app.transfer.TransferState

/*
Pattern: Concurrent reader/sender split (two coroutines on one link)
Where: rfcomm/TransferController.kt (this file)
Why: file_accept and file_result answers arrive on the same socket the sender
     is writing to. With a blocking RFCOMM socket, running receive and send
     sequentially deadlocks: the sender would wait for a response that only a
     running reader can deliver. Two coroutines on the multi-threaded IO
     dispatcher give real concurrency, while connectMutex keeps link
     replacement serialized. The link and the source are injected as
     factories so this lifecycle - including the session-ending error close -
     is unit testable without a Context or a Bluetooth adapter.
Rejected alternative: a single loop that alternates read and write - it
     cannot await a response while streaming chunks, so every transfer would
     deadlock after the first chunk.
*/

private const val TAG = "rfcomm"
private const val IDLE_CLOSE_MS = 60_000L

private val ACTIVE_TRANSFER_STATES = setOf(
    TransferState.OFFERING,
    TransferState.AWAITING_ACCEPT,
    TransferState.SENDING,
    TransferState.RECEIVING,
    TransferState.VERIFYING,
)

/**
 * Owns the RFCOMM link and the file state machine.
 *
 * Tolerates the Linux server's 60 second idle close (specification 9.1) as a
 * normal disconnect: no error is surfaced and the next transfer reconnects on
 * demand. A peer `error` with a session-ending code (9.3) closes the link
 * after the error has been delivered; every other code keeps it open.
 */
class TransferController(
    private val appState: AppState,
    private val sinkFactory: FileSinkFactory,
    private val linkFactory: suspend (address: String) -> PacketLink,
    private val sourceFactory: (uri: Uri, name: String, size: Long) -> FileSource,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val connectMutex = Mutex()

    private var generation = 0
    private var link: PacketLink? = null
    private var machine: FileTransferMachine? = null
    private var readerJob: Job? = null
    private var sendJob: Job? = null
    private var idleCloseJob: Job? = null

    /** Set while a session-ending error tears the link down: suppresses the
     *  later `transfer_failed`/`closed` codes the dying send may raise, so
     *  the session-ending code stays the one the interface shows. */
    @Volatile
    private var sessionEndingClose = false

    /** Start sending one file to the bonded peer (specification 9.4, phone to PC). */
    fun sendFile(address: String, uri: Uri, name: String, size: Long) {
        scope.launch {
            try {
                ensureLink(address)
                val activeMachine = machine ?: return@launch
                val source = sourceFactory(uri, name, size)
                val job = currentCoroutineContext().job
                sendJob = job
                try {
                    activeMachine.send(source)
                } finally {
                    if (sendJob === job) sendJob = null
                    scheduleIdleClose()
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: TransferError) {
                appState.log(TAG, "transfer failed: ${error.code}")
                if (!sessionEndingClose) appState.setError(error.code)
            } catch (error: Exception) {
                appState.log(TAG, "transfer failed: ${error.javaClass.simpleName}")
                if (!sessionEndingClose) appState.setError("closed")
            }
        }
    }

    /** Open the link for an incoming transfer (BLE `file_incoming` wake hint). */
    fun receiveFrom(address: String) {
        scope.launch {
            try {
                ensureLink(address)
                scheduleIdleClose()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                appState.log(TAG, "cannot open RFCOMM: ${error.javaClass.simpleName}")
                if (!sessionEndingClose) appState.setError("closed")
            }
        }
    }

    /** Cancel the active send; the machine reports `cancelled` to the peer. */
    fun cancelTransfer() {
        sendJob?.cancel()
    }

    /**
     * A peer `error` (either transport): abort the active transfer with the
     * section 14 code and surface it in the UI (specification 9.3). For the
     * session-ending codes the link is closed after the delivery; every other
     * code keeps the link open.
     */
    fun onPeerError(rawCode: String) {
        // 9.3: coerce into the shared vocabulary; an unknown code from a
        // newer peer becomes transfer_failed and never leaves the vocabulary.
        val code = coerceErrorCode(rawCode, "transfer_failed")
        appState.log(TAG, "peer reported error: $code")
        appState.setError(code)

        val sessionEnding = code in SESSION_ENDING_ERROR_CODES
        if (sessionEnding) {
            sessionEndingClose = true
        }
        val activeSend = sendJob
        if (activeSend != null) {
            machine?.abortWithCode(code)
            activeSend.cancel()
        }

        scope.launch {
            val activeMachine = machine
            if (activeMachine != null) {
                runCatching { activeMachine.abortFromPeer(code) }
            }
            if (sessionEnding) {
                closeAfterSessionEnd()
            }
        }
    }

    /** Stop everything; called when the foreground service is destroyed. */
    fun close() {
        idleCloseJob?.cancel()
        sendJob?.cancel()
        scope.launch {
            connectMutex.withLock {
                generation++
                val lostLink = link
                val lostMachine = machine
                machine = null
                link = null
                readerJob = null
                runCatching { lostLink?.close() }
                runCatching { lostMachine?.close() }
            }
            scope.coroutineContext[Job]?.cancel()
        }
    }

    // --- link lifecycle ---------------------------------------------------

    private suspend fun closeAfterSessionEnd() {
        connectMutex.withLock {
            generation++
            readerJob?.cancel()
            val lostLink = link
            val lostMachine = machine
            machine = null
            link = null
            readerJob = null
            runCatching { lostLink?.close() }
            runCatching { lostMachine?.close() }
        }
    }

    private suspend fun ensureLink(address: String): Unit = connectMutex.withLock {
        val existing = link
        if (existing != null && !existing.isClosed) {
            idleCloseJob?.cancel()
            sessionEndingClose = false
            return
        }
        // Stale link from a previous session: drop it and unblock its reader.
        generation++
        sessionEndingClose = false
        readerJob?.cancel()
        val staleMachine = machine
        val staleLink = link
        machine = null
        link = null
        readerJob = null
        runCatching { staleLink?.close() }
        if (staleMachine != null) {
            scope.launch { runCatching { staleMachine.close() } }
        }

        val newLink = linkFactory(address)
        val myGeneration = generation
        val newMachine = FileTransferMachine(newLink, sinkFactory, onProgress = { progress ->
            appState.setTransfer(progress)
            if (progress.state in ACTIVE_TRANSFER_STATES) {
                idleCloseJob?.cancel()
            } else {
                scheduleIdleClose()
            }
        })
        link = newLink
        machine = newMachine
        readerJob = scope.launch { readLoop(myGeneration, newLink, newMachine) }
        idleCloseJob?.cancel()
    }

    private suspend fun readLoop(
        generation: Int,
        activeLink: PacketLink,
        activeMachine: FileTransferMachine,
    ) {
        try {
            while (currentCoroutineContext().isActive) {
                val packet = activeLink.receive()
                val handled = try {
                    activeMachine.handlePacket(packet)
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    appState.log(TAG, "packet handling failed: ${error.javaClass.simpleName}")
                    true
                }
                if (!handled && packet.type == ERROR) {
                    // Shared helper: non-string code -> protocol_error (link
                    // closes), unknown string -> transfer_failed (link stays).
                    onPeerError(coerceErrorCodeMember(packet.body.get("code")))
                } else if (!handled) {
                    appState.log(TAG, "unhandled RFCOMM packet dropped")
                }
            }
        } catch (error: CancellationException) {
            // Intentional shutdown; the closer owns the cleanup.
        } catch (error: Exception) {
            handleLinkLoss(generation, activeMachine)
        }
    }

    private suspend fun handleLinkLoss(generation: Int, lostMachine: FileTransferMachine) {
        try {
            connectMutex.withLock {
                if (generation != this.generation) {
                    // A newer link already replaced this one.
                    return@withLock
                }
                val active = lostMachine.currentState() in ACTIVE_TRANSFER_STATES
                if (active) {
                    // Link dropped mid-transfer: report and fail the transfer.
                    appState.log(TAG, "link lost during transfer")
                    if (!sessionEndingClose) appState.setError("closed")
                } else {
                    // The Linux server closes after 60s idle (specification
                    // 9.1); this is a normal disconnect, not an error.
                    appState.log(TAG, "link closed by peer; reconnecting on demand")
                }
                this.generation = generation + 1
                machine = null
                link = null
                readerJob = null
                runCatching { lostMachine.close() }
            }
        } catch (error: CancellationException) {
            // The scope is shutting down; nothing left to clean up here.
        }
    }

    private fun scheduleIdleClose() {
        idleCloseJob?.cancel()
        idleCloseJob = scope.launch {
            delay(IDLE_CLOSE_MS)
            connectMutex.withLock {
                val currentMachine = machine
                if (currentMachine == null || currentMachine.currentState() in ACTIVE_TRANSFER_STATES) {
                    return@withLock
                }
                // Close our side; the reader observes the EOF and cleans up.
                runCatching { link?.close() }
            }
        }
    }
}
