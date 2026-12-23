package com.rm.whelk.core

import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.Factory
import net.schmizz.sshj.common.Message
import net.schmizz.sshj.common.SSHPacket
import net.schmizz.sshj.connection.ConnectionImpl
import net.schmizz.sshj.transport.Transport
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AgentTest {
    private val keys = listOf(KeyKind.ED25519, KeyKind.ECDSA_256, KeyKind.RSA_2048).map { kind ->
        val k = Keys.generate(kind, kind.label)
        Keys.agentKey(k.privateKey, null, null, kind.label)!!
    }

    private var asked = 0
    private var allow = true
    private val agent = AgentProtocol(object : AgentKeys {
        override fun keys() = keys
        override fun allow(key: AgentKey): Boolean {
            asked++
            return allow
        }
    })

    @Test
    fun listsKeys() {
        val r = Buffer.PlainBuffer(agent.handle(byteArrayOf(AgentProtocol.REQUEST_IDENTITIES.toByte())))
        assertEquals(AgentProtocol.IDENTITIES_ANSWER, r.readByte().toInt())
        assertEquals(3, r.readUInt32AsInt())
        assertTrue(r.readBytes().contentEquals(keys[0].blob))
        assertEquals("Ed25519", r.readString())
    }

    private fun sign(key: AgentKey, flags: Int): ByteArray {
        val req = Buffer.PlainBuffer().putByte(AgentProtocol.SIGN_REQUEST.toByte())
            .putBytes(key.blob).putBytes("session data".toByteArray()).putUInt32(flags.toLong()).compactData
        return agent.handle(req)
    }

    @Test
    fun signaturesVerify() {
        for ((key, flags) in keys.map { it to 0 } + (keys[2] to AgentProtocol.RSA_SHA2_512)) {
            val r = Buffer.PlainBuffer(sign(key, flags))
            assertEquals(AgentProtocol.SIGN_RESPONSE, r.readByte().toInt())
            val sig = r.readBytes()
            val name = Buffer.PlainBuffer(sig).readString()
            if (flags != 0) assertEquals("rsa-sha2-512", name)
            val algorithm = Factory.Named.Util.create(SshConnection.config(false, legacy = true).keyAlgorithms, name)
            assertNotNull(algorithm, name)
            val verifier = algorithm.newSignature()
            verifier.initVerify(key.publicKey)
            verifier.update("session data".toByteArray())
            assertTrue(verifier.verify(sig), name)
        }
    }

    @Test
    fun refusedWhenNotAllowed() {
        allow = false
        assertEquals(AgentProtocol.FAILURE, sign(keys[0], 0)[0].toInt())
        assertEquals(1, asked)
        // Adding keys and the like is refused.
        assertEquals(AgentProtocol.FAILURE, agent.handle(byteArrayOf(17))[0].toInt())
    }

    @Test
    fun onlySoManyChannels() {
        val sent = java.util.Collections.synchronizedList(ArrayList<Message>())
        val config = SshConnection.config(false)
        val transport = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Transport::class.java)) { _, m, args ->
            when (m.name) {
                "getConfig" -> config
                "getTimeoutMs" -> 1000
                "isRunning" -> true
                "write" -> {
                    sent += Message.fromByte((args[0] as SSHPacket).let { it.array()[it.rpos()] })
                    1L
                }
                else -> null
            }
        } as Transport
        val conn = ConnectionImpl(transport, config.keepAliveProvider)
        val forwarder = AgentForwarder(conn, object : AgentKeys {
            override fun keys() = keys
            override fun allow(key: AgentKey) = false
        })
        conn.attach(forwarder)
        fun open(id: Int) = conn.handle(Message.CHANNEL_OPEN, SSHPacket(Buffer.PlainBuffer()
            .putString(AgentForwarder.TYPE).putUInt32(id.toLong()).putUInt32(65536).putUInt32(32768).compactData))
        fun wait(what: String, done: () -> Boolean) {
            val end = System.currentTimeMillis() + 5000
            while (!done()) {
                assertTrue(System.currentTimeMillis() < end, what)
                Thread.sleep(10)
            }
        }
        repeat(AgentForwarder.MAX_OPEN + 5) { open(it) }
        wait("opened") { sent.count { it == Message.CHANNEL_OPEN_CONFIRMATION } == AgentForwarder.MAX_OPEN }
        assertEquals(5, sent.count { it == Message.CHANNEL_OPEN_FAILURE })
        // Once they're gone there's room again.
        conn.notifyError(net.schmizz.sshj.common.SSHException("gone"))
        wait("room again") {
            open(100)
            sent.count { it == Message.CHANNEL_OPEN_CONFIRMATION } > AgentForwarder.MAX_OPEN
        }
    }
}
