package com.lm3labs.calllogcompanion.domain

import org.junit.Assert.assertEquals
import org.junit.Test

class CallLogAggregatorTest {

    private val aggregator = CallLogAggregator()

    @Test
    fun `excludes calls without contact and maps a named call to one summary`() {
        val calls = listOf(
            Call(name = null, dateMillis = 1L, direction = CallDirection.INCOMING, durationSeconds = 10L),
            Call(name = "   ", dateMillis = 2L, direction = CallDirection.MISSED, durationSeconds = 30L),
            Call(name = "Alice", dateMillis = 3L, direction = CallDirection.OUTGOING, durationSeconds = 20L),
        )

        val result = aggregator.aggregate(calls)

        assertEquals(1, result.size)
        assertEquals("Alice", result[0].contactName)
    }

    @Test
    fun `groups calls of the same contact case-insensitively`() {
        val calls = listOf(
            Call(name = "Alice", dateMillis = 1L, direction = CallDirection.INCOMING, durationSeconds = 10L),
            Call(name = "ALICE", dateMillis = 2L, direction = CallDirection.OUTGOING, durationSeconds = 20L),
            Call(name = "alice", dateMillis = 3L, direction = CallDirection.MISSED, durationSeconds = 30L),
        )

        val result = aggregator.aggregate(calls)

        assertEquals(1, result.size)
        assertEquals(3, result[0].callCount)
    }

    @Test
    fun `uses the most recent call name as representative`() {
        val calls = listOf(
            Call(name = "alice", dateMillis = 1L, direction = CallDirection.INCOMING, durationSeconds = 10L),
            Call(name = "Alice", dateMillis = 2L, direction = CallDirection.OUTGOING, durationSeconds = 20L),
        )

        val result = aggregator.aggregate(calls)

        assertEquals("Alice", result[0].contactName)
    }

    @Test
    fun `tracks last date direction count and total duration from the most recent call`() {
        val calls = listOf(
            Call(name = "Bob", dateMillis = 100L, direction = CallDirection.MISSED, durationSeconds = 5L),
            Call(name = "Bob", dateMillis = 300L, direction = CallDirection.OUTGOING, durationSeconds = 40L),
            Call(name = "Bob", dateMillis = 200L, direction = CallDirection.INCOMING, durationSeconds = 15L),
        )

        val result = aggregator.aggregate(calls)

        assertEquals(300L, result[0].lastDateMillis)
        assertEquals(CallDirection.OUTGOING, result[0].lastDirection)
        assertEquals(3, result[0].callCount)
        assertEquals(60L, result[0].totalDurationSeconds)
    }

    @Test
    fun `sorts summaries by most recent call first`() {
        val calls = listOf(
            Call(name = "Alice", dateMillis = 100L, direction = CallDirection.INCOMING, durationSeconds = 10L),
            Call(name = "Bob", dateMillis = 500L, direction = CallDirection.OUTGOING, durationSeconds = 20L),
            Call(name = "Carol", dateMillis = 300L, direction = CallDirection.MISSED, durationSeconds = 30L),
        )

        val result = aggregator.aggregate(calls)

        assertEquals(listOf("Bob", "Carol", "Alice"), result.map { it.contactName })
    }
}
