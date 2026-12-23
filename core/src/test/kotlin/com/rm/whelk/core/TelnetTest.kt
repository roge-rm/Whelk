package com.rm.whelk.core

import java.io.IOException
import java.net.ServerSocket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class TelnetTest {
    private val iac = 255
    private val sb = 250
    private val se = 240
    private val ttype = 24

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    /** Sends [data] to a client and closes, then gives what the client read and what it answered. */
    private fun talk(data: ByteArray, read: (Telnet) -> String): Pair<String, ByteArray> {
        ServerSocket(0).use { server ->
            var answered = ByteArray(0)
            val other = thread {
                server.accept().use { s ->
                    s.getOutputStream().write(data)
                    s.shutdownOutput()
                    answered = s.getInputStream().readBytes()
                }
            }
            val text = Telnet("127.0.0.1", server.localPort, "xterm").use(read)
            other.join(5000)
            return text to answered
        }
    }

    // The three offers made on connecting.
    private val offers = 9

    @Test
    fun hugeSubnegotiationIsDroppedAndTextFollows() {
        val data = bytes(iac, sb, ttype, 1) + ByteArray(100_000) { 'a'.code.toByte() } + bytes(iac, iac, iac, se) + "hello".toByteArray()
        val (text, answered) = talk(data) { it.input.readBytes().decodeToString() }
        assertEquals("hello", text)
        assertEquals(offers, answered.size)
    }

    @Test
    fun shortSubnegotiationIsAnswered() {
        val (text, answered) = talk(bytes(iac, sb, ttype, 1, iac, se) + "hi".toByteArray()) { it.input.readBytes().decodeToString() }
        assertEquals("hi", text)
        assertEquals(offers + 4 + "XTERM".length + 2, answered.size)
    }

    @Test
    fun endAfterIacInSubnegotiationThrows() {
        talk(bytes(iac, sb, ttype, 1, iac)) {
            assertFailsWith<IOException> { it.input.readBytes() }
            ""
        }
    }
}
