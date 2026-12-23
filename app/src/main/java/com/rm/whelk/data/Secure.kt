package com.rm.whelk.data

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.rm.whelk.core.DamagedFileException
import com.rm.whelk.core.DeviceSeal
import com.rm.whelk.core.KeyGoneException
import com.rm.whelk.core.now
import java.io.File
import java.security.KeyStore
import java.security.KeyStoreException
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encryption for files kept on this device, with an AES key in the Android Keystore that never
 * leaves it. Layout: the 12 byte nonce, then AES-GCM ciphertext and tag.
 */
object Secure : DeviceSeal {
    private const val KEY_ALIAS = "whelk-vault"
    private const val CHECK_ALIAS = "whelk-check"
    private const val NONCE = 12
    private const val TAG = 16

    fun seal(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyOrNew())
        return cipher.iv + cipher.doFinal(plain)
    }

    /** Never makes a key. Errors other than [DamagedFileException] and [KeyGoneException] may pass. */
    override fun open(data: ByteArray): ByteArray {
        if (data.size < NONCE + TAG) throw DamagedFileException("Too short")
        val ks = keyStore()
        val aliases = aliases(ks)
        if (aliases.isEmpty()) throw KeyGoneException()
        var error: Exception? = null
        for (alias in aliases) {
            try {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, read(ks, alias), GCMParameterSpec(TAG * 8, data, 0, NONCE))
                return cipher.doFinal(data, NONCE, data.size - NONCE)
            } catch (e: AEADBadTagException) {
                // Damaged, or sealed with another of the keys.
            } catch (e: Exception) {
                error = e
            }
        }
        throw error ?: DamagedFileException("Doesn't match its tag")
    }

    /** Seals and writes the file whole, through a temporary file so a crash can't leave half of it. */
    override fun write(file: File, plain: ByteArray) {
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.outputStream().use {
            it.write(seal(plain))
            it.fd.sync()
        }
        if (!tmp.renameTo(file)) throw IllegalStateException("Can't replace ${file.name}")
    }

    private fun keyStore() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    @Synchronized
    private fun keyOrNew(): SecretKey {
        val ks = keyStore()
        return aliases(ks).firstOrNull()?.let { read(ks, it) } ?: make(KEY_ALIAS)
    }

    @Synchronized
    override fun newKey() {
        val newest = present(keyStore()).firstOrNull()?.let(::number) ?: 0
        make("$KEY_ALIAS-${maxOf(now(), newest + 1)}")
    }

    /**
     * Our keys, newest first, or none when they're really gone. There's more than one only after
     * [newKey]. The Keystore can report a missing key when it's only failing, so that's believed once
     * it has made and found another key and still doesn't have ours.
     */
    @Synchronized
    private fun aliases(ks: KeyStore): List<String> {
        present(ks).ifEmpty { null }?.let { return it }
        try {
            make(CHECK_ALIAS)
            if (ks.getKey(CHECK_ALIAS, null) == null) throw KeyStoreException("The Keystore isn't working")
            return present(ks)
        } finally {
            runCatching { ks.deleteEntry(CHECK_ALIAS) }
        }
    }

    private fun present(ks: KeyStore): List<String> =
        ks.aliases().toList().filter { it.startsWith("$KEY_ALIAS-") }.sortedByDescending(::number) +
            listOf(KEY_ALIAS).filter { runCatching { ks.getKey(it, null) != null }.getOrDefault(true) || ks.containsAlias(it) }

    private fun number(alias: String) = alias.removePrefix("$KEY_ALIAS-").toLongOrNull() ?: 0

    /** Uses getKey, which throws when the key can't be read, where getEntry may return null. */
    private fun read(ks: KeyStore, alias: String): SecretKey =
        ks.getKey(alias, null) as? SecretKey ?: throw KeyStoreException("Can't read the key")

    /** Replaces any key already under [alias]. */
    private fun make(alias: String): SecretKey {
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
        )
        return gen.generateKey()
    }
}
