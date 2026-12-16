package org.bleconnect.app.service

import java.util.concurrent.Flow
import org.bleconnect.app.state.RemoteCommand
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandTileAndControlsTest {

    @Test
    fun resolveSlotCommandTracksPinnedIdAcrossReorderAndDeletion() {
        val lock = RemoteCommand("cmd-lock", "Lock screen")
        val sleep = RemoteCommand("cmd-sleep", "Sleep")
        val reboot = RemoteCommand("cmd-reboot", "Reboot")

        // Unpinned falls back to positional index.
        assertEquals(sleep, resolveSlotCommand(1, null, listOf(lock, sleep, reboot)))

        // Pinned ID follows the command when reordered.
        assertEquals(sleep, resolveSlotCommand(1, "cmd-sleep", listOf(reboot, lock, sleep)))

        // Pinned ID returns null if deleted rather than firing a different PC command.
        assertNull(resolveSlotCommand(1, "cmd-sleep", listOf(lock, reboot)))
    }

    @Test
    fun pagedPublisherHonorsDemandAndReentrantRequests() {
        val publisher = BleConnectControlsService.PagedPublisher(listOf("a", "b", "c"))
        val received = mutableListOf<String>()
        var completed = false
        var subscription: Flow.Subscription? = null

        publisher.subscribe(object : Flow.Subscriber<String> {
            override fun onSubscribe(s: Flow.Subscription) {
                subscription = s
                s.request(1)
            }

            override fun onNext(item: String) {
                received += item
                // Re-entrantly request the next item from inside onNext.
                if (received.size < 3) {
                    subscription?.request(1)
                }
            }

            override fun onError(throwable: Throwable) {
                throw AssertionError("unexpected error", throwable)
            }

            override fun onComplete() {
                completed = true
            }
        })

        assertEquals(listOf("a", "b", "c"), received)
        assertTrue(completed)
    }

    @Test
    fun pagedPublisherStopsOnCancelAndErrorsOnNonPositiveDemand() {
        val publisher = BleConnectControlsService.PagedPublisher(listOf("a", "b", "c"))
        val received = mutableListOf<String>()
        var completed = false

        publisher.subscribe(object : Flow.Subscriber<String> {
            private lateinit var sub: Flow.Subscription

            override fun onSubscribe(s: Flow.Subscription) {
                sub = s
                s.request(1)
            }

            override fun onNext(item: String) {
                received += item
                sub.cancel()
                sub.request(10)
            }

            override fun onError(throwable: Throwable) {
                throw AssertionError("unexpected error", throwable)
            }

            override fun onComplete() {
                completed = true
            }
        })

        assertEquals(listOf("a"), received)
        assertTrue(!completed)

        var gotError = false
        BleConnectControlsService.PagedPublisher(listOf("x")).subscribe(object : Flow.Subscriber<String> {
            override fun onSubscribe(s: Flow.Subscription) {
                s.request(0)
            }

            override fun onNext(item: String) = Unit
            override fun onError(throwable: Throwable) {
                gotError = throwable is IllegalArgumentException
            }

            override fun onComplete() = Unit
        })
        assertTrue(gotError)
    }
}
