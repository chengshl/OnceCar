package io.github.shaonialife.cardeck.bt

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class InboundSessionSlotTest {
    @Test fun rejectsDuplicateAndStaleRelease() {
        val slot = InboundSessionSlot<Any>()
        val first = Any()
        val second = Any()
        assertTrue(slot.claim(first))
        assertFalse(slot.claim(second))
        assertFalse(slot.release(second))
        assertTrue(slot.owns(first))
        assertTrue(slot.release(first))
        assertTrue(slot.claim(second))
        assertFalse(slot.release(first))
        assertSame(second, slot.current())
    }
    @Test fun concurrentClaimsHaveExactlyOneWinner() {
        val slot = InboundSessionSlot<Any>()
        val gate = CountDownLatch(1)
        val winners = AtomicInteger()
        val threads = (1..16).map {
            Thread {
                gate.await()
                if (slot.claim(Any())) winners.incrementAndGet()
            }.apply { start() }
        }
        gate.countDown()
        threads.forEach { it.join(3000); assertFalse(it.isAlive) }
        assertEquals(1, winners.get())
    }
}
