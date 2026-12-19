package su.svwin.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LogRingBufferTest {

    @Test
    fun keepsInsertionOrderBelowCapacity() {
        val buffer = LogRingBuffer(capacity = 3)
        buffer.add("one")
        buffer.add("two")
        assertEquals(listOf("one", "two"), buffer.snapshot())
    }

    @Test
    fun dropsTheOldestLineOnOverflow() {
        val buffer = LogRingBuffer(capacity = 3)
        listOf("one", "two", "three", "four", "five").forEach(buffer::add)
        assertEquals(3, buffer.size())
        assertEquals(listOf("three", "four", "five"), buffer.snapshot())
    }

    @Test
    fun respectsTheByteBudget() {
        // Each line takes 4 bytes plus its separator.
        val buffer = LogRingBuffer(capacity = 100, budgetBytes = 10)
        buffer.add("aaaa")
        buffer.add("bbbb")
        buffer.add("cccc")
        assertTrue(buffer.bytes() <= 10)
        assertEquals(listOf("bbbb", "cccc"), buffer.snapshot())
    }

    @Test
    fun truncatesLongLines() {
        val buffer = LogRingBuffer(capacity = 10)
        buffer.add("x".repeat(LogRingBuffer.MAX_LINE_BYTES * 2))
        val stored = buffer.snapshot().single()
        assertTrue(stored.length <= LogRingBuffer.MAX_LINE_BYTES + 1)
        assertTrue(stored.endsWith("…"))
    }

    @Test
    fun truncatesWithoutSplittingSurrogatePairs() {
        val buffer = LogRingBuffer(capacity = 10)
        buffer.add("😀".repeat(4_000))
        val stored = buffer.snapshot().single()
        assertTrue(
            stored.toByteArray(Charsets.UTF_8).size <= LogRingBuffer.MAX_LINE_BYTES + 3,
        )
        assertTrue(stored.endsWith("…"))
        val beforeEllipsis = stored[stored.length - 2]
        assertTrue(!Character.isHighSurrogate(beforeEllipsis))
    }

    @Test
    fun stripsLineBreaks() {
        val buffer = LogRingBuffer(capacity = 10)
        buffer.add("first\nsecond\r\nthird")
        assertEquals(listOf("firstsecondthird"), buffer.snapshot())
    }

    @Test
    fun clearEmptiesTheBuffer() {
        val buffer = LogRingBuffer(capacity = 2)
        buffer.add("line")
        buffer.clear()
        assertTrue(buffer.snapshot().isEmpty())
    }

    @Test
    fun rejectsNonPositiveCapacity() {
        assertThrows(IllegalArgumentException::class.java) { LogRingBuffer(capacity = 0) }
    }
}
