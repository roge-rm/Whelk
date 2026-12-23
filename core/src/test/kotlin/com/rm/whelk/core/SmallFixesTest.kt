package com.rm.whelk.core

import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SmallFixesTest {
    @Test
    fun emptyReadsAreTriedAgain() {
        val results = ArrayDeque(listOf(0, 0, 5))
        assertEquals(5, readSome(1) { results.removeFirst() })
        var reads = 0
        assertFailsWith<IOException> { readSome(1) { if (++reads < 3) 0 else throw IOException("Connection closed") } }
    }

    @Test
    fun loopbackAddresses() {
        for (h in listOf("127.0.0.1", "127.1.2.3", "localhost", "LocalHost", "::1", "[::1]")) assertTrue(isLoopback(h), h)
        for (h in listOf("0.0.0.0", "::", "192.168.1.5", "*", "127.example.com", "")) assertFalse(isLoopback(h), h)
    }
}
