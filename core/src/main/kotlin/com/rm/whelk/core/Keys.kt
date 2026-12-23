package com.rm.whelk.core

import com.hierynomus.sshj.common.KeyDecryptionFailedException
import com.hierynomus.sshj.userauth.fido.SecurityKeySigner
import com.hierynomus.sshj.userauth.keyprovider.OpenSSHKeyV1KeyFile
import net.schmizz.sshj.DefaultConfig
import net.schmizz.sshj.common.Base64Decoder
import net.schmizz.sshj.common.Buffer
import net.schmizz.sshj.common.Factory
import net.schmizz.sshj.common.KeyType
import net.schmizz.sshj.userauth.keyprovider.FileKeyProvider
import net.schmizz.sshj.userauth.keyprovider.KeyFormat
import net.schmizz.sshj.userauth.keyprovider.KeyProvider
import net.schmizz.sshj.userauth.keyprovider.KeyProviderUtil
import net.schmizz.sshj.userauth.keyprovider.PKCS8KeyFile
import net.schmizz.sshj.userauth.password.PasswordFinder
import net.schmizz.sshj.userauth.password.Resource
import org.bouncycastle.crypto.AsymmetricCipherKeyPair
import org.bouncycastle.crypto.generators.ECKeyPairGenerator
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.generators.RSAKeyPairGenerator
import org.bouncycastle.crypto.params.ECKeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters
import org.bouncycastle.crypto.params.ECNamedDomainParameters
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.params.RSAKeyParameters
import org.bouncycastle.crypto.params.RSAPrivateCrtKeyParameters
import org.bouncycastle.crypto.util.OpenSSHPublicKeyUtil
import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.x9.ECNamedCurveTable
import org.bouncycastle.math.ec.FixedPointCombMultiplier
import java.io.IOException
import java.io.InputStream
import java.math.BigInteger
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey
import java.security.SecureRandom
import java.util.Base64

enum class KeyKind(val label: String) {
    ED25519("Ed25519"),
    ECDSA_256("ECDSA 256"),
    ECDSA_384("ECDSA 384"),
    ECDSA_521("ECDSA 521"),
    RSA_2048("RSA 2048"),
    RSA_3072("RSA 3072"),
    RSA_4096("RSA 4096"),
}

/** A private key as text an SSH client can read, and its OpenSSH public key line. */
class KeyText(val privateKey: String, val publicKey: String)

object Keys {
    private val random = SecureRandom()

    fun generate(kind: KeyKind, comment: String): KeyText {
        val gen = when (kind) {
            KeyKind.ED25519 -> Ed25519KeyPairGenerator().apply { init(Ed25519KeyGenerationParameters(random)) }
            KeyKind.ECDSA_256, KeyKind.ECDSA_384, KeyKind.ECDSA_521 -> {
                val curve = when (kind) {
                    KeyKind.ECDSA_256 -> "P-256"
                    KeyKind.ECDSA_384 -> "P-384"
                    else -> "P-521"
                }
                val domain = ECNamedDomainParameters(ECNamedCurveTable.getOID(curve), ECNamedCurveTable.getByName(curve))
                ECKeyPairGenerator().apply { init(ECKeyGenerationParameters(domain, random)) }
            }
            KeyKind.RSA_2048, KeyKind.RSA_3072, KeyKind.RSA_4096 -> {
                val bits = when (kind) {
                    KeyKind.RSA_2048 -> 2048
                    KeyKind.RSA_3072 -> 3072
                    else -> 4096
                }
                RSAKeyPairGenerator().apply { init(RSAKeyGenerationParameters(BigInteger.valueOf(65537), random, bits, 100)) }
            }
        }
        val pair = gen.generateKeyPair()
        val publicBlob = OpenSSHPublicKeyUtil.encodePublicKey(pair.public)
        return KeyText(openSshPrivate(pair, publicBlob, comment), publicLine(publicBlob, comment))
    }

    /** The unencrypted "openssh-key-v1" format that ssh-keygen writes, for any of the key types. */
    private fun openSshPrivate(pair: AsymmetricCipherKeyPair, publicBlob: ByteArray, comment: String): String {
        val check = random.nextInt()
        val secret = Buffer.PlainBuffer().putUInt32(check.toLong() and 0xFFFFFFFFL).putUInt32(check.toLong() and 0xFFFFFFFFL)
        when (val priv = pair.private) {
            is Ed25519PrivateKeyParameters -> {
                val pub = (pair.public as Ed25519PublicKeyParameters).encoded
                secret.putString("ssh-ed25519").putBytes(pub).putBytes(priv.encoded + pub)
            }
            is ECPrivateKeyParameters -> {
                val pub = pair.public as ECPublicKeyParameters
                val name = Buffer.PlainBuffer(publicBlob).readString()
                secret.putString(name).putString(name.substringAfterLast('-'))
                    .putBytes(pub.q.getEncoded(false)).putMPInt(priv.d)
            }
            is RSAPrivateCrtKeyParameters -> {
                secret.putString("ssh-rsa").putMPInt(priv.modulus).putMPInt(priv.publicExponent)
                    .putMPInt(priv.exponent).putMPInt(priv.qInv).putMPInt(priv.p).putMPInt(priv.q)
            }
            else -> throw IllegalArgumentException("Unknown key type")
        }
        secret.putString(comment)
        var pad = 1
        while (secret.available() % 8 != 0) secret.putByte((pad++).toByte())
        val body = Buffer.PlainBuffer()
            .putRawBytes("openssh-key-v1".toByteArray() + byteArrayOf(0))
            .putString("none").putString("none").putString("")
            .putUInt32(1)
            .putBytes(publicBlob)
            .putBytes(secret.compactData)
        return pem("OPENSSH PRIVATE KEY", body.compactData)
    }

    /**
     * Reads a private key (OpenSSH, PEM, PKCS#8 or PuTTY) and returns its public key line. Throws
     * if the key can't be read, including for a wrong passphrase.
     */
    fun publicLineFor(privateKey: String, passphrase: String?, comment: String): String {
        val key = provider(privateKey, passphrase).public
        return publicLine(blob(key), comment)
    }

    /** Whether the private key needs a passphrase to read. */
    fun isEncrypted(privateKey: String): Boolean {
        if (privateKey.contains("ENCRYPTED") || privateKey.contains("Proc-Type: 4,ENCRYPTED")) return true
        if (privateKey.contains("Encryption:") && !privateKey.contains("Encryption: none")) return true
        // A damaged file isn't a locked one, so this goes by what the header says.
        return privateKey.contains("BEGIN OPENSSH PRIVATE KEY") && openSshHeader(privateKey)?.let { it.cipher != "none" } == true
    }

    /** Text from a picked key or certificate file, or null if it's too long to be one. */
    fun readText(input: InputStream): String? {
        val buf = ByteArray(MAX_FILE + 1)
        var n = 0
        while (n < buf.size) {
            val r = input.read(buf, n, buf.size - n)
            if (r < 0) break
            n += r
        }
        return if (n > MAX_FILE) null else String(buf, 0, n, Charsets.UTF_8)
    }

    /**
     * A key provider for sshj. The passphrase is only used if the key needs one. With a
     * [certificate], logging in offers the certificate in place of the bare public key.
     */
    fun provider(
        privateKey: String,
        passphrase: String?,
        certificate: String? = null,
        securityKey: SecurityKeySigner? = null,
    ): KeyProvider {
        if (Pkcs8.isEncrypted(privateKey)) {
            return Guarded(EncryptedPkcs8(privateKey, passphrase, certificate)) { checkWork(KeyFormat.PKCS8, privateKey) }
        }
        val format = KeyProviderUtil.detectKeyFileFormat(privateKey, false)
        val fkp: FileKeyProvider = Factory.Named.Util.create(config.fileKeyProviderFactories, format.toString())
            ?: throw IllegalArgumentException("Not a key Whelk can read")
        val finder = object : PasswordFinder {
            override fun reqPassword(resource: Resource<*>?): CharArray =
                passphrase?.toCharArray() ?: throw IllegalArgumentException("The key needs its passphrase")
            override fun shouldRetry(resource: Resource<*>?) = false
        }
        // A security key's file says how to find the credential; the signing happens on the key.
        if (securityKey != null && fkp is OpenSSHKeyV1KeyFile) fkp.setSecurityKeySigner(securityKey)
        fkp.init(privateKey, certificate?.trim()?.ifEmpty { null }, finder)
        return Guarded(fkp) { checkWork(format, privateKey) }
    }

    /** The key file is the trouble here, so another passphrase won't help. */
    class UnusableKey(message: String) : IOException(message)

    /** An encrypted PKCS#8 key, decrypted when it's first needed and then handed to sshj in memory. */
    private class EncryptedPkcs8(text: String, passphrase: String?, certificate: String?) : KeyProvider {
        private val key: KeyProvider by lazy {
            val info = usable {
                Pkcs8.decrypt(Pkcs8.read(text)) {
                    passphrase?.toCharArray() ?: throw MissingPassphrase()
                }
            }
            usable { plainProvider(info, certificate) }
        }

        override fun getPrivate(): PrivateKey = key.let { usable { it.private } }
        override fun getPublic(): PublicKey = key.let { usable { it.public } }
        override fun getType(): KeyType = key.let { usable { it.type } }

        private fun <T> usable(read: () -> T): T = try {
            read()
        } catch (e: KeyDecryptionFailedException) {
            throw e
        } catch (e: MissingPassphrase) {
            throw e
        } catch (e: UnusableKey) {
            throw e
        } catch (e: Exception) {
            throw UnusableKey(UNREADABLE)
        }
    }

    private class MissingPassphrase : IllegalArgumentException("The key needs its passphrase")

    /**
     * sshj can't read Ed25519 keys from PKCS#8, or use a certificate with one, so the kinds Whelk
     * can write go to it in OpenSSH's format. The rest, like DSA, stay as they are.
     */
    private fun plainProvider(info: PrivateKeyInfo, certificate: String?): KeyProvider {
        val private = PrivateKeyFactory.createKey(info)
        val public = when (private) {
            is Ed25519PrivateKeyParameters -> private.generatePublicKey()
            is ECPrivateKeyParameters -> ECPublicKeyParameters(FixedPointCombMultiplier().multiply(private.parameters.g, private.d), private.parameters)
            is RSAPrivateCrtKeyParameters -> RSAKeyParameters(false, private.modulus, private.publicExponent)
            else -> return PKCS8KeyFile().apply { init(pem("PRIVATE KEY", info.encoded), null, null) }
        }
        val pair = AsymmetricCipherKeyPair(public, private)
        val text = openSshPrivate(pair, OpenSSHPublicKeyUtil.encodePublicKey(public), "")
        return OpenSSHKeyV1KeyFile().apply { init(text, certificate?.trim()?.ifEmpty { null }, null) }
    }

    /**
     * Reads the key when it's first needed, after [check]. sshj's errors can quote the whole key
     * file, so those are replaced, and a file made to use up the stack or memory is an ordinary error.
     */
    private class Guarded(private val key: KeyProvider, private val check: () -> Unit) : KeyProvider {
        private var checked = false

        override fun getPrivate(): PrivateKey = guard { key.private }
        override fun getPublic(): PublicKey = guard { key.public }
        override fun getType(): KeyType = guard { key.type }
        override fun toString() = "the private key"

        private fun <T> guard(read: () -> T): T = try {
            if (!checked) check()
            checked = true
            read()
        } catch (e: StackOverflowError) {
            throw UnusableKey(UNREADABLE)
        } catch (e: OutOfMemoryError) {
            throw UnusableKey(UNREADABLE)
        } catch (e: IOException) {
            throw if (e.message.orEmpty().contains("-----")) UnusableKey(UNREADABLE) else e
        }
    }

    private class OpenSshHeader(val cipher: String, val rounds: Int)

    /** What an openssh-key-v1 file says about its encryption, or null if it can't be read. */
    private fun openSshHeader(text: String): OpenSshHeader? = try {
        val lines = text.lines().dropWhile { !it.startsWith("-----BEGIN ") }.drop(1).takeWhile { !it.startsWith("-----END ") }
        val b = Buffer.PlainBuffer(Base64Decoder.decode(lines.joinToString("")))
        b.readRawBytes(ByteArray(15)) // "openssh-key-v1" and a zero
        val cipher = b.readString()
        val kdf = b.readString()
        val options = Buffer.PlainBuffer(b.readBytes())
        OpenSshHeader(cipher, if (kdf == "bcrypt") { options.readBytes(); options.readUInt32AsInt() } else 0)
    } catch (e: Exception) {
        null
    }

    /** Turns down a key file whose passphrase settings would tie the phone up or run it out of memory. */
    private fun checkWork(format: KeyFormat, text: String) {
        val ok = when (format) {
            KeyFormat.OpenSSHv1 -> (openSshHeader(text) ?: throw UnusableKey(UNREADABLE)).rounds <= MAX_BCRYPT_ROUNDS
            KeyFormat.PuTTY -> {
                fun most(name: String): Long = text.lines().filter { it.startsWith("$name: ") }
                    .maxOfOrNull { it.substringAfter(": ").toLongOrNull() ?: Long.MAX_VALUE } ?: 0
                val memory = most("Argon2-Memory")
                val passes = most("Argon2-Passes")
                memory <= MAX_ARGON2_KIB && passes <= MAX_ARGON2_WORK / maxOf(memory, 1) && most("Argon2-Parallelism") <= 16
            }
            KeyFormat.PKCS8 -> !Pkcs8.isEncrypted(text) || try {
                val info = Pkcs8.read(text)
                biggest(info.encryptionAlgorithm) <= MAX_PBKDF2.toBigInteger() && Pkcs8.scrypt(info)?.let(::scryptFits) != false
            } catch (e: RuntimeException) {
                throw UnusableKey(UNREADABLE)
            }
            else -> true
        }
        if (!ok) throw UnusableKey("The key's passphrase settings are too heavy for a phone")
    }

    /** scrypt takes 128 * r bytes for each of n and p, and goes over n of them p times. */
    private fun scryptFits(s: Pkcs8.Scrypt): Boolean {
        val block = s.r * 128.toBigInteger()
        val kib = 1024.toBigInteger()
        return block * (s.n + s.p) <= MAX_SCRYPT_KIB.toBigInteger() * kib && block * s.n * s.p <= MAX_SCRYPT_WORK.toBigInteger() * kib
    }

    /** The biggest number in some ASN.1, which for a key's encryption settings is its iterations. */
    private fun biggest(e: ASN1Encodable): BigInteger = when (val o = e.toASN1Primitive()) {
        is ASN1Integer -> o.positiveValue
        is ASN1Sequence -> o.maxOfOrNull { biggest(it) } ?: BigInteger.ZERO
        else -> BigInteger.ZERO
    }

    /** A key for the forwarded agent, or null if it can't be read without asking for a passphrase. */
    fun agentKey(privateKey: String, passphrase: String?, certificate: String?, comment: String): AgentKey? = try {
        val p = provider(privateKey, passphrase, certificate)
        AgentKey(blob(p.public), comment, p.private, p.public)
    } catch (e: Exception) {
        null
    }

    /** The public key blob in SSH wire format. */
    fun blob(key: PublicKey): ByteArray = Buffer.PlainBuffer().putPublicKey(key).compactData

    fun typeName(key: PublicKey): String = KeyType.fromKey(key).toString()

    /** OpenSSH style SHA-256 fingerprint, "SHA256:..." */
    fun fingerprint(blob: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(blob)
        return "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
    }

    fun fingerprintOfLine(publicLine: String): String? {
        val parts = publicLine.trim().split(Regex("\\s+"))
        if (parts.size < 2) return null
        return try {
            fingerprint(Base64.getDecoder().decode(parts[1]))
        } catch (e: IllegalArgumentException) {
            null
        }
    }

    private fun publicLine(blob: ByteArray, comment: String): String {
        val type = Buffer.PlainBuffer(blob).readString()
        val b64 = Base64.getEncoder().encodeToString(blob)
        return if (comment.isEmpty()) "$type $b64" else "$type $b64 $comment"
    }

    private fun pem(type: String, der: ByteArray): String {
        val b64 = Base64.getEncoder().encodeToString(der)
        return buildString {
            append("-----BEGIN ").append(type).append("-----\n")
            b64.chunked(70).forEach { append(it).append('\n') }
            append("-----END ").append(type).append("-----\n")
        }
    }

    private const val UNREADABLE = "Not a key Whelk can read"
    private const val MAX_FILE = 64_000

    // Limits on what a key file may ask for. ssh-keygen's default is 24 rounds, puttygen's 8 MiB.
    private const val MAX_BCRYPT_ROUNDS = 4096
    private const val MAX_ARGON2_KIB = 128 * 1024L
    /** Memory in KiB times passes. */
    private const val MAX_ARGON2_WORK = 2 * 1024 * 1024L
    private const val MAX_PBKDF2 = 2_000_000
    /** openssl's default is 16 MiB, once over. */
    private const val MAX_SCRYPT_KIB = 128 * 1024L
    private const val MAX_SCRYPT_WORK = 1024 * 1024L

    private val config by lazy { DefaultConfig() }
}
