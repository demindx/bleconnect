package org.bleconnect.app.ble

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class IndicationQueuesTest {
    @Test
    fun frameQueuedWhileUnsubscribedIsDeliveredAfterSubscription() {
        val queues = IndicationQueues<String>()
        assertFalse(queues.isSubscribed("dev"))

        // The greeting is queued before the CCCD write arrives...
        assertEquals(0, queues.enqueue("dev", "hello"))
        assertNull(queues.pollNext("dev"))
        assertEquals(1, queues.pendingCount("dev"))

        // ...and goes out as soon as the central subscribes.
        assertTrue(queues.setSubscribed("dev", true))
        assertEquals("hello", queues.pollNext("dev"))
        assertNull(queues.pollNext("dev"))
        assertEquals(0, queues.pendingCount("dev"))
    }

    @Test
    fun queueIsBoundedAndDropsTheOldest() {
        val queues = IndicationQueues<String>(capacity = 3)
        queues.setSubscribed("dev", true)
        assertEquals(0, queues.enqueue("dev", "a"))
        assertEquals(0, queues.enqueue("dev", "b"))
        assertEquals(0, queues.enqueue("dev", "c"))
        assertEquals(3, queues.pendingCount("dev"))

        // Beyond the bound the oldest frames are dropped and reported.
        assertEquals(1, queues.enqueue("dev", "d"))
        assertEquals(3, queues.pendingCount("dev"))
        assertEquals(1, queues.enqueue("dev", "e"))
        assertEquals(3, queues.pendingCount("dev"))

        // The survivors drain in order.
        val drained = mutableListOf<String>()
        while (true) {
            val next = queues.pollNext("dev") ?: break
            drained.add(next)
            queues.markConfirmed("dev")
        }
        assertEquals(listOf("c", "d", "e"), drained)
    }

    @Test
    fun unsubscribeRemovesTheDevice() {
        val queues = IndicationQueues<String>()
        queues.enqueue("dev", "frame")
        queues.setSubscribed("dev", true)
        assertTrue(queues.isSubscribed("dev"))

        queues.setSubscribed("dev", false)
        assertFalse(queues.isSubscribed("dev"))
        assertEquals(0, queues.pendingCount("dev"))
        assertNull(queues.pollNext("dev"))

        // A disconnect removes everything about the device as well.
        val other = IndicationQueues<String>()
        other.enqueue("dev2", "frame")
        other.setSubscribed("dev2", true)
        other.remove("dev2")
        assertFalse(other.isSubscribed("dev2"))
        assertEquals(0, other.pendingCount("dev2"))
    }

    @Test
    fun oneFrameIsConfirmedBeforeTheNextStartsAndBothDirectionsFlow() {
        val queues = IndicationQueues<String>()
        // Queued before the subscription...
        queues.enqueue("dev", "pre")
        queues.setSubscribed("dev", true)
        assertEquals("pre", queues.pollNext("dev"))
        // ...and queued after it.
        queues.enqueue("dev", "post")

        // Nothing new starts while the first frame awaits confirmation.
        assertNull(queues.pollNext("dev"))
        assertTrue(queues.markConfirmed("dev"))
        assertEquals("post", queues.pollNext("dev"))
        assertFalse(queues.markConfirmed("dev"))
        assertNull(queues.pollNext("dev"))
    }

    @Test
    fun failedDeliveryDropsTheRemainingFrames() {
        val queues = IndicationQueues<String>()
        queues.setSubscribed("dev", true)
        queues.enqueue("dev", "a")
        queues.enqueue("dev", "b")
        assertEquals("a", queues.pollNext("dev"))
        queues.failDelivery("dev")
        assertEquals(0, queues.pendingCount("dev"))
        assertNull(queues.pollNext("dev"))
    }
}
