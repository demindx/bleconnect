package org.bleconnect.app.ble

/*
Pattern: Bounded per-device queue (backpressure by eviction)
Where: ble/IndicationQueues.kt (this file); used by ble/BlePeripheral.kt
Why: specification 8.7 expects a sender to deliver a message rather than
     silently drop it, so frames must wait while the central has not yet
     written the client characteristic configuration descriptor - the window
     in which every greeting is sent. The queue also enforces the "one
     indication confirmed before the next starts" rule of 8.7 in one place,
     and it is bounded: a central that never subscribes can grow it only to
     [DEFAULT_CAPACITY] frames (about 0.5 MiB worst case - 1024 payloads of
     512 bytes, which still holds a complete 64 KiB clipboard message at the
     negotiated MTU); beyond that the oldest frames are dropped and the drop
     is reported.
Rejected alternative: discarding frames while unsubscribed - the greeting
     would be lost on every connection and the receiver could never reach
     the ready state; and an unbounded queue - a misbehaving central could
     exhaust memory.
 */
internal class IndicationQueues<T>(
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    private val queues = LinkedHashMap<String, ArrayDeque<T>>()
    private val subscribed = mutableSetOf<String>()
    private val confirming = mutableSetOf<String>()

    init {
        require(capacity > 0) { "indication queue capacity must be positive" }
    }

    fun isSubscribed(address: String): Boolean = address in subscribed

    /** Queue one frame; returns how many oldest frames had to be dropped. */
    fun enqueue(address: String, item: T): Int {
        val queue = queues.getOrPut(address) { ArrayDeque() }
        var dropped = 0
        while (queue.size >= capacity) {
            queue.removeFirst()
            dropped++
        }
        queue.addLast(item)
        return dropped
    }

    /**
     * Record a subscription change. Enabling returns true when the device is
     * newly subscribed (the caller should pump the queue); disabling removes
     * the device and its queued frames.
     */
    fun setSubscribed(address: String, value: Boolean): Boolean {
        if (value) {
            if (address in subscribed) return false
            subscribed.add(address)
            return true
        }
        subscribed.remove(address)
        queues.remove(address)
        confirming.remove(address)
        return false
    }

    /**
     * The next frame to send, or null when the device is not subscribed, an
     * earlier frame is still awaiting confirmation, or the queue is empty.
     * Polling marks the device as confirming.
     */
    fun pollNext(address: String): T? {
        if (address !in subscribed || address in confirming) return null
        val queue = queues[address] ?: return null
        val item = queue.removeFirstOrNull() ?: return null
        confirming.add(address)
        return item
    }

    /** The in-flight frame was confirmed; true when the next one may go. */
    fun markConfirmed(address: String): Boolean {
        confirming.remove(address)
        if (address !in subscribed) return false
        val queue = queues[address] ?: return false
        return queue.isNotEmpty()
    }

    /** Delivery failed: drop the device's remaining frames. */
    fun failDelivery(address: String) {
        confirming.remove(address)
        queues.remove(address)
    }

    /** The device is gone (disconnect): forget everything about it. */
    fun remove(address: String) {
        queues.remove(address)
        subscribed.remove(address)
        confirming.remove(address)
    }

    /** Forget every device (peripheral stop). */
    fun clearAll() {
        queues.clear()
        subscribed.clear()
        confirming.clear()
    }

    fun pendingCount(address: String): Int = queues[address]?.size ?: 0

    companion object {
        const val DEFAULT_CAPACITY = 1024
    }
}
