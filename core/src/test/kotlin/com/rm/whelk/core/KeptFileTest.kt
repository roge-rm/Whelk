package com.rm.whelk.core

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class KeptFileTest {
    private val dir = Files.createTempDirectory("kept").toFile()
    private val file = File(dir, "vault.bin")

    @AfterTest
    fun clean() {
        dir.deleteRecursively()
    }

    /** Marks each file with the key that wrote it. */
    private class FakeSeal : DeviceSeal {
        var key: String? = "k1"
        var failures = 0
        var failWrites = false
        /** Keys that exist but can't be read. */
        val broken = mutableSetOf<String>()

        override fun open(data: ByteArray): ByteArray {
            if (failures > 0) { failures--; throw IOException("Keystore busy") }
            val k = key ?: throw KeyGoneException()
            val text = data.toString(Charsets.UTF_8)
            if (broken.any { text.startsWith("$it:") }) throw IOException("Can't read the key")
            if (!text.startsWith("$k:")) throw DamagedFileException("bad tag")
            return text.removePrefix("$k:").toByteArray()
        }

        override fun write(file: File, plain: ByteArray) {
            if (failWrites) throw IOException("Keystore busy")
            if (key in broken) throw IOException("Can't read the key")
            if (key == null) key = "k2"
            file.writeText("$key:" + plain.toString(Charsets.UTF_8))
        }

        override fun newKey() {
            if (failWrites) throw IOException("Keystore busy")
            key = "k2"
        }
    }

    private val seal = FakeSeal()
    private var waited = 0L
    private fun vaultFile() = VaultFile(file, seal) { waited += it }
    private val old = Vault().put(Identity(id = "i", username = "dan", privateKey = "PEM", updated = 100))
        .put(Connection(id = "c", host = "old", updated = 100))

    private fun aside(vault: Vault, n: Int = 1) =
        File(dir, "vault-unreadable-$n.bin").also { seal.write(it, vault.toJson().toByteArray()) }

    @Test
    fun errorThatPassesIsRetried() {
        vaultFile().save(old)
        seal.failures = 3
        assertEquals(old, vaultFile().open())
        assertEquals(500, waited)
        assertTrue(vaultFile().asides().isEmpty())
    }

    @Test
    fun errorThatStaysLeavesTheFileAcrossRestarts() {
        vaultFile().save(old)
        val before = file.readBytes()
        seal.failures = Int.MAX_VALUE
        repeat(3) { assertFailsWith<IOException> { vaultFile().open() } }
        assertContentEquals(before, file.readBytes())
        assertEquals(1, dir.list()!!.size)
        seal.failures = 0
        assertEquals(old, vaultFile().open())
    }

    @Test
    fun damagedFileIsSetAsideWhole() {
        file.writeText("k1:{not json")
        assertEquals(Vault(), vaultFile().open())
        assertFalse(file.exists())
        assertEquals("k1:{not json", vaultFile().asides().single().readText())
        assertEquals(0, waited)
    }

    @Test
    fun missingKeySetsAsideAndTheNextVaultStays() {
        vaultFile().save(old)
        seal.key = null
        assertEquals(Vault(), vaultFile().open())
        // Killed here, then started again.
        assertEquals(Vault(), vaultFile().open())
        val new = Vault().put(Connection(id = "n", host = "new", updated = 200))
        vaultFile().save(new)
        assertEquals(new, vaultFile().open())
        assertEquals(1, vaultFile().asides().size)
    }

    @Test
    fun setAsideNeverReplacesAnother() {
        val kept = KeptFile(file, seal) { it }
        file.writeText("one")
        kept.setAside(at = 5)
        file.writeText("two")
        kept.setAside(at = 5)
        assertEquals(listOf("one", "two"), kept.asides().map { it.readText() })
    }

    @Test
    fun failedMoveThrows() {
        assertFailsWith<IOException> { KeptFile(file, seal) { it }.setAside() }
    }

    @Test
    fun readableAsideIsMergedAndRemoved() {
        aside(old)
        vaultFile().save(Vault().put(Connection(id = "c", host = "new", updated = 200)))
        val v = vaultFile().open()
        assertEquals("new", v.connection("c")!!.host)
        assertEquals("PEM", v.identity("i")!!.privateKey)
        assertTrue(vaultFile().asides().isEmpty())
        assertEquals(v, vaultFile().open())
    }

    @Test
    fun asideStaysUntilTheMergeIsSaved() {
        aside(old)
        vaultFile().save(Vault().put(Connection(id = "n", host = "new", updated = 200)))
        seal.failWrites = true
        val v = vaultFile().open()
        assertEquals("PEM", v.identity("i")!!.privateKey)
        assertEquals(1, vaultFile().asides().size)
        seal.failWrites = false
        assertEquals(v, vaultFile().open())
        assertTrue(vaultFile().asides().isEmpty())
    }

    @Test
    fun killedAfterSavingAndBeforeRemovingTheAside() {
        aside(old)
        val merged = vaultFile().open()
        aside(old)
        assertEquals(merged, vaultFile().open())
        assertTrue(vaultFile().asides().isEmpty())
    }

    @Test
    fun onlyAnAsideThatMayStillOpenDoesNotStartEmpty() {
        aside(old)
        seal.failures = Int.MAX_VALUE
        assertFailsWith<IOException> { vaultFile().open() }
        seal.failures = 0
        assertEquals(old, vaultFile().open())
    }

    @Test
    fun damagedAsideDoesNotStopAGoodOne() {
        File(dir, "vault-unreadable-0.bin").writeText("junk")
        aside(old)
        assertEquals(old, vaultFile().open())
        assertEquals("junk", vaultFile().asides().single().readText())
    }

    @Test
    fun recoveryIsToldBeforeItIsSaved() {
        aside(old)
        val main = Vault().put(Connection(id = "n", host = "new", updated = 200))
        vaultFile().save(main)
        // If it can't be noted, the vault opens without it and the file waits.
        assertEquals(main, vaultFile().open { _, _ -> throw IOException("no") })
        assertEquals(1, vaultFile().asides().size)
        var told: Pair<Vault, Vault>? = null
        val v = vaultFile().open { before, after ->
            told = before to after
            assertEquals(1, vaultFile().asides().size)
            assertFalse("PEM" in file.readText())
        }
        assertEquals(main to v, told)
        assertTrue(vaultFile().asides().isEmpty())
    }

    @Test
    fun recoverPutsBackSecretsASyncLeftOut() {
        // The empty vault synced twice from a file without secrets before the old one opened.
        val fromSync = old.withoutSecrets()
        var now = Vault()
        repeat(2) { now = now.merge(fromSync).withSecretsFrom(now) }
        assertTrue(now.identity("i")!!.secretsKept)
        assertEquals("PEM", now.recover(old).identity("i")!!.privateKey)
        // Renamed since: the new name and the old key.
        val renamed = now.put(now.identity("i")!!.copy(name = "x", updated = 200)).recover(old).identity("i")!!
        assertEquals("x" to "PEM", renamed.name to renamed.privateKey)
        assertTrue(renamed.secretsKept)
        // An older version lost the mark.
        val unmarked = now.put(now.identity("i")!!.copy(secretsKept = false))
        assertEquals("PEM", unmarked.recover(old).identity("i")!!.privateKey)
    }

    @Test
    fun startingEmptyLastsWhileTheOldFileStillFails() {
        vaultFile().save(old)
        val before = file.readBytes()
        seal.broken += "k1"
        assertFailsWith<IOException> { vaultFile().open() }
        assertEquals(Vault(), vaultFile().startEmpty())
        repeat(2) { assertEquals(Vault(), vaultFile().open()) }
        assertContentEquals(before, vaultFile().asides().single().readBytes())
        val new = Vault().put(Connection(id = "n", host = "new", updated = 200))
        vaultFile().save(new)
        assertEquals(new, vaultFile().open())
    }

    @Test
    fun startingEmptyIsRecoveredOnceTheOldFileOpens() {
        vaultFile().save(old)
        vaultFile().startEmpty()
        assertEquals(old, vaultFile().open())
        assertTrue(vaultFile().asides().isEmpty())
    }

    @Test
    fun startingEmptyWithOnlyAnAsideThatFails() {
        aside(old)
        seal.broken += "k1"
        assertFailsWith<IOException> { vaultFile().open() }
        vaultFile().startEmpty()
        assertEquals(Vault(), vaultFile().open())
        assertEquals(1, vaultFile().asides().size)
    }

    @Test
    fun startingEmptyPutsTheFileBackWhenNothingCanBeSaved() {
        vaultFile().save(old)
        seal.failWrites = true
        assertFailsWith<IOException> { vaultFile().startEmpty() }
        assertTrue(vaultFile().asides().isEmpty())
        assertEquals(old, vaultFile().open())
    }

    @Test
    fun recoverKeepsLaterRemovals() {
        val v = Vault().put(Identity(id = "i", username = "dan", updated = 200))
        assertNull(v.recover(old).identity("i")!!.privateKey)
    }
}
