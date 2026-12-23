package com.rm.whelk.core

import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/** The file itself is bad: too short, changed since it was sealed, or not what it should hold. */
class DamagedFileException(what: String) : Exception(what)

/** The key the file was sealed with is really gone, so it can't be opened again. */
class KeyGoneException : Exception("The key is gone")

/** Encryption for files kept on this device. Any error other than the two above may pass, so the file has to be left alone. */
interface DeviceSeal {
    /** Throws [DamagedFileException] or [KeyGoneException] only when that's certain. */
    fun open(data: ByteArray): ByteArray

    /** Seals and replaces the file whole. */
    fun write(file: File, plain: ByteArray)

    /** Makes a new key for later writes. Files sealed with the old ones can still be opened. */
    fun newKey()
}

/** A sealed file holding text that [parse] reads. Not thread safe. */
class KeptFile<T>(
    private val file: File,
    private val seal: DeviceSeal,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    private val parse: (String) -> T,
) {
    /** The contents, or null when there's no file. Errors that may pass are tried again after short waits, half a second in all. */
    fun read(retry: Boolean = true): T? = if (file.exists()) read(file, retry) else null

    fun read(from: File, retry: Boolean): T = retrying(retry) {
        val text = seal.open(from.readBytes()).toString(Charsets.UTF_8)
        // The parser's own error would quote the decrypted text.
        try {
            parse(text)
        } catch (e: IllegalArgumentException) {
            throw DamagedFileException("Can't parse ${from.name}")
        }
    }

    fun write(text: String) = retrying(true) { seal.write(file, text.toByteArray(Charsets.UTF_8)) }

    /** Moves the file out of the way under a name no other file has. Throws if it can't, as the next save would replace it. */
    fun setAside(at: Long = now()): File {
        var n = at
        while (aside(n).exists()) n++
        val to = aside(n)
        if (!file.renameTo(to)) throw IOException("Can't move ${file.name}")
        return to
    }

    private fun aside(n: Long) = File(file.parentFile, "$prefix$n.bin")
    private val prefix = file.nameWithoutExtension + "-unreadable-"

    /** Files set aside now or earlier, oldest first. */
    fun asides(): List<File> =
        file.parentFile?.listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(".bin") }.orEmpty().sortedBy { it.name }

    private fun <R> retrying(retry: Boolean, block: () -> R): R {
        if (retry) for (wait in WAITS) {
            try {
                return block()
            } catch (e: DamagedFileException) {
                throw e
            } catch (e: KeyGoneException) {
                throw e
            } catch (e: Exception) {
                pause(wait)
            }
        }
        return block()
    }

    private companion object {
        val WAITS = longArrayOf(50, 150, 300)
    }
}

/** The vault's file, with what to do when it won't open. */
class VaultFile(private val file: File, private val seal: DeviceSeal, pause: (Long) -> Unit = { Thread.sleep(it) }) {
    private val kept = KeptFile(file, seal, pause, Vault::fromJson)

    /** Files that were set aside and still don't open. */
    fun asides(): List<File> = kept.asides()

    fun save(vault: Vault) = kept.write(vault.toJson())

    /**
     * Reads the vault. A damaged file, or one whose key is gone, is set aside and the vault starts
     * empty. Files set aside earlier are tried again and merged in. Any other error is thrown with
     * every file left as it was, and nothing may be saved until a later call works.
     *
     * [recovered] gets the vault before and after merging those files, before it's saved. If it
     * throws they're left for the next time.
     */
    fun open(recovered: (Vault, Vault) -> Unit = { _, _ -> }): Vault {
        val earlier = kept.asides()
        val main = try {
            kept.read()
        } catch (e: DamagedFileException) {
            kept.setAside()
            Vault()
        } catch (e: KeyGoneException) {
            kept.setAside()
            Vault()
        }
        var vault = main ?: Vault()
        val merged = mutableListOf<File>()
        for (f in earlier) {
            val old = try {
                kept.read(f, retry = main == null)
            } catch (e: DamagedFileException) {
                continue
            } catch (e: KeyGoneException) {
                continue
            } catch (e: Exception) {
                // With no vault besides this one, starting empty would look like everything was lost.
                if (main == null) throw e
                continue
            }
            vault = vault.recover(old)
            merged += f
        }
        if (merged.isNotEmpty()) {
            try {
                recovered(main ?: Vault(), vault)
            } catch (e: Exception) {
                if (main == null) throw e
                return main
            }
            // The set aside files go only once the merged vault is on disk and reads back the same.
            val saved = runCatching {
                save(vault)
                kept.read() == vault && syncFolder()
            }.getOrDefault(false)
            if (saved) merged.forEach { it.delete() }
        }
        return vault
    }

    /**
     * Sets the vault aside, though it may still open one day, and saves an empty one in its place so
     * later starts open that. Makes a new key if the old one can't write either. If nothing can be
     * saved the vault is put back and the error thrown.
     */
    fun startEmpty(): Vault {
        val moved = if (file.exists()) kept.setAside() else null
        try {
            try {
                save(Vault())
            } catch (e: Exception) {
                seal.newKey()
                save(Vault())
            }
        } catch (e: Exception) {
            if (!file.exists()) moved?.renameTo(file)
            throw e
        }
        return Vault()
    }

    /** Makes the rename of a saved file last through a power cut. */
    private fun syncFolder(): Boolean {
        FileChannel.open(file.absoluteFile.parentFile.toPath(), StandardOpenOption.READ).use { it.force(true) }
        return true
    }
}
