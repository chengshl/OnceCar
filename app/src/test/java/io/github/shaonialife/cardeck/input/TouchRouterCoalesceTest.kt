package io.github.shaonialife.cardeck.input

import io.github.shaonialife.cardeck.input.TouchReports.Contact
import org.junit.Assert.assertEquals
import org.junit.Test

class TouchRouterCoalesceTest {
    @Test
    fun preservesFirstDownAndCoalescesMovesPerSlot() {
        val queue = ArrayDeque<Contact>()
        enqueueContact(queue, Contact(slot = 0, xPixels = 100, yPixels = 100, down = true))
        enqueueContact(queue, Contact(slot = 0, xPixels = 120, yPixels = 130, down = true))
        enqueueContact(queue, Contact(slot = 0, xPixels = 150, yPixels = 160, down = true))

        assertEquals(2, queue.size)
        assertEquals(100, queue[0].xPixels)
        assertEquals(150, queue[1].xPixels)
    }

    @Test
    fun upPreservesInitialDownAndFinalMove() {
        val queue = ArrayDeque<Contact>()
        enqueueContact(queue, Contact(slot = 0, xPixels = 10, yPixels = 20, down = true))
        enqueueContact(queue, Contact(slot = 0, xPixels = 30, yPixels = 40, down = true))
        enqueueContact(queue, Contact(slot = 0, xPixels = 50, yPixels = 60, down = false))

        assertEquals(3, queue.size)
        assertEquals(true, queue[0].down)
        assertEquals(10, queue[0].xPixels)
        assertEquals(30, queue[1].xPixels)
        assertEquals(false, queue[2].down)
        assertEquals(50, queue[2].xPixels)
    }

    @Test
    fun newDownNeverReplacesPreviousGestureAcrossUp() {
        val queue = ArrayDeque<Contact>()
        val first = Contact(0, 10, 20, true)
        val move = Contact(0, 11, 21, true)
        val up = Contact(0, 11, 21, false)
        val next = Contact(0, 80, 90, true)
        listOf(first, move, up, next).forEach { enqueueContact(queue, it) }
        assertEquals(listOf(first, move, up, next), queue.toList())
    }

    @Test
    fun keepsMultipleSlotsIndependent() {
        val queue = ArrayDeque<Contact>()
        enqueueContact(queue, Contact(slot = 0, xPixels = 100, yPixels = 100, down = true))
        enqueueContact(queue, Contact(slot = 1, xPixels = 300, yPixels = 300, down = true))
        enqueueContact(queue, Contact(slot = 0, xPixels = 110, yPixels = 110, down = true))
        enqueueContact(queue, Contact(slot = 1, xPixels = 320, yPixels = 320, down = true))

        assertEquals(4, queue.size)
        assertEquals(100, queue[0].xPixels)
        assertEquals(300, queue[1].xPixels)
        assertEquals(110, queue[2].xPixels)
        assertEquals(320, queue[3].xPixels)
    }
}
