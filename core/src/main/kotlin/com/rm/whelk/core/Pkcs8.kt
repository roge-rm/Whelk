package com.rm.whelk.core

import com.hierynomus.sshj.common.KeyDecryptionFailedException
import org.bouncycastle.asn1.ASN1Encodable
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.misc.MiscObjectIdentifiers
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.pkcs.EncryptedPrivateKeyInfo
import org.bouncycastle.asn1.pkcs.PBEParameter
import org.bouncycastle.asn1.pkcs.PBES2Parameters
import org.bouncycastle.asn1.pkcs.PBKDF2Params
import org.bouncycastle.asn1.pkcs.PKCS12PBEParams
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.crypto.BlockCipher
import org.bouncycastle.crypto.CipherParameters
import org.bouncycastle.crypto.Digest
import org.bouncycastle.crypto.InvalidCipherTextException
import org.bouncycastle.crypto.PBEParametersGenerator
import org.bouncycastle.crypto.digests.MD5Digest
import org.bouncycastle.crypto.digests.SHA1Digest
import org.bouncycastle.crypto.digests.SHA224Digest
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.digests.SHA384Digest
import org.bouncycastle.crypto.digests.SHA512Digest
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.engines.DESEngine
import org.bouncycastle.crypto.engines.DESedeEngine
import org.bouncycastle.crypto.generators.PKCS12ParametersGenerator
import org.bouncycastle.crypto.generators.PKCS5S1ParametersGenerator
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.generators.SCrypt
import org.bouncycastle.crypto.modes.CBCBlockCipher
import org.bouncycastle.crypto.paddings.PaddedBufferedBlockCipher
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import java.math.BigInteger
import java.util.Base64

/**
 * Opens "BEGIN ENCRYPTED PRIVATE KEY" files with BouncyCastle's own classes. sshj goes through the
 * platform's EncryptedPrivateKeyInfo, and Android's can't read the settings in these.
 */
internal object Pkcs8 {
    /** Whether the file's first private key is an encrypted PKCS#8 one. */
    fun isEncrypted(text: String): Boolean =
        text.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("-----BEGIN ") && "PRIVATE KEY-----" in it }?.startsWith(BEGIN) == true

    /** What's in the file, still encrypted. Throws a RuntimeException if it's damaged. */
    fun read(text: String): EncryptedPrivateKeyInfo {
        val lines = text.lines().map { it.trim() }.dropWhile { !it.startsWith(BEGIN) }.drop(1)
            .takeWhile { !it.startsWith("-----END") }.filter { ':' !in it }
        return EncryptedPrivateKeyInfo.getInstance(Base64.getDecoder().decode(lines.joinToString("")))
    }

    /** The scrypt settings in [info], or null if it uses something else. */
    fun scrypt(info: EncryptedPrivateKeyInfo): Scrypt? {
        val algorithm = info.encryptionAlgorithm
        if (algorithm.algorithm != PKCSObjectIdentifiers.id_PBES2) return null
        val kdf = PBES2Parameters.getInstance(algorithm.parameters).keyDerivationFunc
        return if (kdf.algorithm == MiscObjectIdentifiers.id_scrypt) Scrypt(kdf.parameters) else null
    }

    class Scrypt(parameters: ASN1Encodable) {
        private val s = ASN1Sequence.getInstance(parameters)
        val salt: ByteArray = ASN1OctetString.getInstance(s.getObjectAt(0)).octets
        val n = ASN1Integer.getInstance(s.getObjectAt(1)).positiveValue
        val r = ASN1Integer.getInstance(s.getObjectAt(2)).positiveValue
        val p = ASN1Integer.getInstance(s.getObjectAt(3)).positiveValue
    }

    /**
     * Decrypts the key. A wrong passphrase is a [KeyDecryptionFailedException], and so is damage to
     * the encrypted part, as they look the same. Settings that make no sense are a RuntimeException.
     */
    fun decrypt(info: EncryptedPrivateKeyInfo, passphrase: () -> CharArray): PrivateKeyInfo {
        val scheme = scheme(info)
        val data = info.encryptedData
        require(data.isNotEmpty() && data.size % scheme.engine.blockSize == 0)
        val cipher = PaddedBufferedBlockCipher(CBCBlockCipher.newInstance(scheme.engine))
        cipher.init(false, scheme.key(passphrase()))
        val out = ByteArray(cipher.getOutputSize(data.size))
        return try {
            val n = cipher.processBytes(data, 0, data.size, out, 0)
            PrivateKeyInfo.getInstance(out.copyOf(n + cipher.doFinal(out, n)))
        } catch (e: InvalidCipherTextException) {
            throw KeyDecryptionFailedException(WRONG)
        } catch (e: RuntimeException) {
            // The odd wrong passphrase leaves padding that looks right, but not a key.
            throw KeyDecryptionFailedException(WRONG)
        } finally {
            out.fill(0)
        }
    }

    /** A cipher, and how its key and IV come from the passphrase. */
    private class Scheme(val engine: BlockCipher, val key: (CharArray) -> CipherParameters)

    private fun scheme(info: EncryptedPrivateKeyInfo): Scheme {
        val algorithm = info.encryptionAlgorithm
        return when (algorithm.algorithm) {
            PKCSObjectIdentifiers.id_PBES2 -> pbes2(PBES2Parameters.getInstance(algorithm.parameters))
            // What openssl wrote before PBES2.
            PKCSObjectIdentifiers.pbeWithMD5AndDES_CBC -> pbes1(MD5Digest(), algorithm.parameters)
            PKCSObjectIdentifiers.pbeWithSHA1AndDES_CBC -> pbes1(SHA1Digest(), algorithm.parameters)
            PKCSObjectIdentifiers.pbeWithSHAAnd3_KeyTripleDES_CBC -> {
                val p = PKCS12PBEParams.getInstance(algorithm.parameters)
                Scheme(DESedeEngine()) { pass ->
                    PKCS12ParametersGenerator(SHA1Digest()).run {
                        init(PBEParametersGenerator.PKCS12PasswordToBytes(pass), p.iv, int(p.iterations))
                        generateDerivedParameters(192, 64)
                    }
                }
            }
            else -> unsupported(algorithm.algorithm)
        }
    }

    private fun pbes1(digest: Digest, parameters: ASN1Encodable): Scheme {
        val p = PBEParameter.getInstance(parameters)
        return Scheme(DESEngine()) { pass ->
            PKCS5S1ParametersGenerator(digest).run {
                init(utf8(pass), p.salt, int(p.iterationCount))
                generateDerivedParameters(64, 64)
            }
        }
    }

    private fun pbes2(p: PBES2Parameters): Scheme {
        val cipher = p.encryptionScheme
        val size = when (cipher.algorithm) {
            NISTObjectIdentifiers.id_aes128_CBC -> 16
            NISTObjectIdentifiers.id_aes192_CBC, PKCSObjectIdentifiers.des_EDE3_CBC -> 24
            NISTObjectIdentifiers.id_aes256_CBC -> 32
            else -> unsupported(cipher.algorithm)
        }
        val engine = if (cipher.algorithm == PKCSObjectIdentifiers.des_EDE3_CBC) DESedeEngine() else AESEngine.newInstance()
        val iv = ASN1OctetString.getInstance(cipher.parameters).octets
        require(iv.size == engine.blockSize)
        val derive = kdf(p, size)
        return Scheme(engine) { pass -> ParametersWithIV(KeyParameter(derive(utf8(pass))), iv) }
    }

    private fun kdf(p: PBES2Parameters, size: Int): (ByteArray) -> ByteArray {
        val kdf = p.keyDerivationFunc
        return when (kdf.algorithm) {
            PKCSObjectIdentifiers.id_PBKDF2 -> {
                val k = PBKDF2Params.getInstance(kdf.parameters)
                val digest = when (k.prf.algorithm) {
                    PKCSObjectIdentifiers.id_hmacWithSHA1 -> SHA1Digest()
                    PKCSObjectIdentifiers.id_hmacWithSHA224 -> SHA224Digest()
                    PKCSObjectIdentifiers.id_hmacWithSHA256 -> SHA256Digest()
                    PKCSObjectIdentifiers.id_hmacWithSHA384 -> SHA384Digest()
                    PKCSObjectIdentifiers.id_hmacWithSHA512 -> SHA512Digest()
                    else -> unsupported(k.prf.algorithm)
                }
                { pass ->
                    PKCS5S2ParametersGenerator(digest).run {
                        init(pass, k.salt, int(k.iterationCount))
                        (generateDerivedMacParameters(size * 8) as KeyParameter).key
                    }
                }
            }
            MiscObjectIdentifiers.id_scrypt -> {
                val s = Scrypt(kdf.parameters);
                { pass -> SCrypt.generate(pass, s.salt, int(s.n), int(s.r), int(s.p), size) }
            }
            else -> unsupported(kdf.algorithm)
        }
    }

    /** BigInteger.intValueExact needs Android 12. */
    private fun int(n: BigInteger): Int {
        require(n.bitLength() < 32)
        return n.toInt()
    }

    private fun utf8(pass: CharArray) = PBEParametersGenerator.PKCS5PasswordToUTF8Bytes(pass)

    private fun unsupported(id: ASN1ObjectIdentifier): Nothing =
        throw Keys.UnusableKey("The key is encrypted in a way Whelk can't open ($id)")

    private const val BEGIN = "-----BEGIN ENCRYPTED PRIVATE KEY-----"
    private const val WRONG = "Wrong passphrase, or the file is damaged"
}
