package com.rm.whelk.core

import com.hierynomus.sshj.common.KeyDecryptionFailedException
import net.schmizz.sshj.common.Buffer
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.DEROctetString
import org.bouncycastle.asn1.DERSequence
import java.io.IOException
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class KeysTest {
    @Test
    fun generatedKeysReadBack() {
        for (kind in KeyKind.values().filter { it != KeyKind.RSA_4096 && it != KeyKind.RSA_3072 }) {
            val k = Keys.generate(kind, "test@whelk")
            assertFalse(Keys.isEncrypted(k.privateKey), kind.name)
            // The public line worked out from the private key matches the one made with it.
            assertEquals(k.publicKey, Keys.publicLineFor(k.privateKey, null, "test@whelk"), kind.name)
            assertTrue(Keys.fingerprintOfLine(k.publicKey)!!.startsWith("SHA256:"))
        }
    }

    @Test
    fun keyTypes() {
        assertTrue(Keys.generate(KeyKind.ED25519, "").publicKey.startsWith("ssh-ed25519 "))
        assertTrue(Keys.generate(KeyKind.ECDSA_256, "").publicKey.startsWith("ecdsa-sha2-nistp256 "))
        assertTrue(Keys.generate(KeyKind.RSA_2048, "").publicKey.startsWith("ssh-rsa "))
    }

    private fun pem(name: String, body: ByteArray) =
        "-----BEGIN $name-----\n" + Base64.getMimeEncoder().encodeToString(body) + "\n-----END $name-----\n"

    private fun fails(key: String, passphrase: String? = "x"): String =
        assertFailsWith<IOException> { Keys.publicLineFor(key, passphrase, "") }.message.orEmpty()

    private fun bcryptKey(rounds: Long): String {
        val options = Buffer.PlainBuffer().putBytes(ByteArray(16)).putUInt32(rounds).compactData
        val b = Buffer.PlainBuffer().putRawBytes("openssh-key-v1\u0000".toByteArray())
            .putString("aes256-ctr").putString("bcrypt").putBytes(options).putUInt32(1)
            .putBytes(Base64.getDecoder().decode(Keys.generate(KeyKind.ED25519, "").publicKey.split(" ")[1]))
            .putBytes(ByteArray(64))
        return pem("OPENSSH PRIVATE KEY", b.compactData)
    }

    @Test
    fun heavyPassphraseSettingsAreTurnedDown() {
        assertTrue(Keys.isEncrypted(bcryptKey(16)))
        assertTrue("too heavy" !in fails(bcryptKey(1)))
        assertTrue("too heavy" in fails(bcryptKey(100_000)))
        fails(bcryptKey(0xffffffffL))

        fun putty(memory: Long, passes: Long) = "PuTTY-User-Key-File-3: ssh-ed25519\nEncryption: aes256-cbc\nComment: a\n" +
            "Public-Lines: 1\nAAAA\nKey-Derivation: Argon2id\nArgon2-Memory: $memory\nArgon2-Passes: $passes\n" +
            "Argon2-Parallelism: 1\nArgon2-Salt: 00112233445566778899aabbccddeeff\nPrivate-Lines: 1\nAAAA\nPrivate-MAC: 00\n"
        assertTrue("too heavy" in fails(putty(4_000_000, 1)))
        assertTrue("too heavy" in fails(putty(8192, 100_000_000)))
        assertTrue("too heavy" !in fails(putty(64, 1)))

        fun pkcs8(rounds: Long): ByteArray {
            val kdf = DERSequence(arrayOf(ASN1ObjectIdentifier("1.2.840.113549.1.5.12"),
                DERSequence(arrayOf(DEROctetString(ByteArray(8)), ASN1Integer(rounds)))))
            val cipher = DERSequence(arrayOf(ASN1ObjectIdentifier("2.16.840.1.101.3.4.1.42"), DEROctetString(ByteArray(16))))
            val algorithm = DERSequence(arrayOf(ASN1ObjectIdentifier("1.2.840.113549.1.5.13"), DERSequence(arrayOf(kdf, cipher))))
            return DERSequence(arrayOf(algorithm, DEROctetString(ByteArray(64)))).encoded
        }
        assertTrue("too heavy" in fails(pem("ENCRYPTED PRIVATE KEY", pkcs8(2_000_000_000))))
        assertTrue("too heavy" !in fails(pem("ENCRYPTED PRIVATE KEY", pkcs8(1))))
    }

    @Test
    fun encryptedPkcs8Opens() {
        val pair = java.security.KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val out = org.bouncycastle.openssl.jcajce.JceOpenSSLPKCS8EncryptorBuilder(org.bouncycastle.openssl.PKCS8Generator.AES_256_CBC)
            .setIterationCount(600_000).setPassword("pw".toCharArray()).build()
        val pem = org.bouncycastle.openssl.jcajce.JcaPKCS8Generator(pair.private, out).generate()
        val key = pem("ENCRYPTED PRIVATE KEY", pem.content)
        assertTrue(Keys.isEncrypted(key))
        assertTrue(Keys.publicLineFor(key, "pw", "").startsWith("ssh-rsa "))
        fails(key, "wrong")
    }

    @Test
    fun opensslEncryptedKeysOpen() {
        for ((name, text) in OPENSSL_KEYS - "ec_camellia") {
            val key = text.trim() + "\n"
            val public = OPENSSL_PUBLIC.getValue(name.substringBefore('_'))
            assertTrue(Keys.isEncrypted(key), name)
            assertEquals(public, Keys.publicLineFor(key, OPENSSL_PASS, ""), name)
            assertEquals(public, Keys.publicLineFor("Bag Attributes\n    friendlyName: me\nKey Attributes: <No Attributes>\n$key", OPENSSL_PASS, ""), name)
            assertEquals(public, Keys.publicLineFor(key.replace("\n", "\r\n"), OPENSSL_PASS, ""), name)

            // The private key goes with the public one.
            val agent = Keys.agentKey(key, OPENSSL_PASS, null, "")!!
            val algorithm = when (agent.privateKey.algorithm) { "RSA" -> "SHA256withRSA"; "EC", "ECDSA" -> "SHA256withECDSA"; else -> "Ed25519" }
            val bc = org.bouncycastle.jce.provider.BouncyCastleProvider()
            val signature = java.security.Signature.getInstance(algorithm, bc).run { initSign(agent.privateKey); update(1); sign() }
            assertTrue(java.security.Signature.getInstance(algorithm, bc).run { initVerify(agent.publicKey); update(1); verify(signature) }, name)

            // Nothing is opened until the key is needed.
            val wrong = Keys.provider(key, "wrong")
            assertFailsWith<KeyDecryptionFailedException>(name) { wrong.private }
            assertFailsWith<KeyDecryptionFailedException>(name) { wrong.public }
            val missing = Keys.provider(key, null)
            assertEquals("The key needs its passphrase", assertFailsWith<IllegalArgumentException>(name) { missing.private }.message)
            assertEquals(null, Keys.agentKey(key, "wrong", null, ""))
            assertEquals(null, Keys.agentKey(key, null, null, ""))
        }
    }

    @Test
    fun wrongPassphrasesThatHappenToPadRight() {
        // About one wrong passphrase in 256 leaves padding that looks right.
        val key = OPENSSL_KEYS.getValue("ec_v1_md5_des").trim()
        repeat(2_000) {
            assertFailsWith<KeyDecryptionFailedException>("$it") { Keys.provider(key, "wrong$it").public }
        }
    }

    @Test
    fun otherTroubleIsNotThePassphrase() {
        fun trouble(key: String, pass: String? = OPENSSL_PASS) =
            assertFailsWith<Keys.UnusableKey> { Keys.publicLineFor(key, pass, "") }.message.orEmpty()
        val camellia = OPENSSL_KEYS.getValue("ec_camellia").trim()
        assertTrue("can't open" in trouble(camellia))
        assertTrue("can't open" in trouble(camellia, "wrong"))

        val lines = OPENSSL_KEYS.getValue("ec_aes256_sha1").trim().lines()
        trouble((lines.take(3) + lines.last()).joinToString("\n"))
        trouble((lines.take(1) + "!!!!" + lines.last()).joinToString("\n"))
        trouble(lines.first() + "\n" + lines.last())
    }

    @Test
    fun heavyScryptIsTurnedDown() {
        fun scrypt(n: Long, r: Long, p: Long): String {
            val kdf = DERSequence(arrayOf(ASN1ObjectIdentifier("1.3.6.1.4.1.11591.4.11"),
                DERSequence(arrayOf(DEROctetString(ByteArray(8)), ASN1Integer(n), ASN1Integer(r), ASN1Integer(p)))))
            val cipher = DERSequence(arrayOf(ASN1ObjectIdentifier("2.16.840.1.101.3.4.1.42"), DEROctetString(ByteArray(16))))
            val algorithm = DERSequence(arrayOf(ASN1ObjectIdentifier("1.2.840.113549.1.5.13"), DERSequence(arrayOf(kdf, cipher))))
            return pem("ENCRYPTED PRIVATE KEY", DERSequence(arrayOf(algorithm, DEROctetString(ByteArray(64)))).encoded)
        }
        assertTrue("too heavy" !in fails(scrypt(16384, 8, 1)))
        assertTrue("too heavy" in fails(scrypt(1 shl 20, 8, 1)))
        assertTrue("too heavy" in fails(scrypt(2, 1 shl 20, 16)))
        assertTrue("too heavy" in fails(scrypt(16384, 8, 1000)))
        assertTrue("too heavy" in fails(scrypt(2, Long.MAX_VALUE, Long.MAX_VALUE)))
        // Not a power of two, and nothing at all.
        for (bad in listOf(scrypt(1000, 8, 1), scrypt(0, 0, 0), scrypt(16384, 8, 0))) assertFailsWith<Keys.UnusableKey> { Keys.publicLineFor(bad, "x", "") }
    }

    @Test
    fun certificatesWorkWithEncryptedPkcs8() {
        val dir = kotlin.io.path.createTempDirectory("whelk-cert").toFile()
        try {
            OpenSshTest.keygen(dir, "-q", "-t", "ed25519", "-N", "", "-f", "ca")
            for (name in listOf("rsa_aes256_sha256", "ed_aes128_sha1", "ec_scrypt_aes128")) {
                java.io.File(dir, "user.pub").writeText(OPENSSL_PUBLIC.getValue(name.substringBefore('_')) + "\n")
                OpenSshTest.keygen(dir, "-q", "-s", "ca", "-I", "test", "-n", "dan", "user.pub")
                val cert = java.io.File(dir, "user-cert.pub").readText()
                val blob = Keys.blob(Keys.provider(OPENSSL_KEYS.getValue(name).trim(), OPENSSL_PASS, cert).public)
                assertEquals(cert.trim().split(" ")[1], Base64.getEncoder().encodeToString(blob), name)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun hostileNestingIsAnError() {
        // Definite length sequences, each inside the last.
        var n = 0
        val heads = ArrayList<ByteArray>()
        repeat(9_000) {
            val h = if (n < 128) byteArrayOf(0x30, n.toByte()) else byteArrayOf(0x30, 0x82.toByte(), (n shr 8).toByte(), n.toByte())
            heads += h
            n += h.size
        }
        val der = heads.reversed().fold(java.io.ByteArrayOutputStream()) { o, h -> o.apply { write(h) } }.toByteArray()
        for (name in listOf("PRIVATE KEY", "RSA PRIVATE KEY", "EC PRIVATE KEY", "ENCRYPTED PRIVATE KEY")) {
            var error: Throwable? = null
            // A small stack, like Android's.
            Thread(null, { error = runCatching { Keys.publicLineFor(pem(name, der), "x", "") }.exceptionOrNull() }, "small", 256 * 1024)
                .apply { start(); join() }
            assertTrue(error is IOException, "$name: $error")
        }
    }

    @Test
    fun errorsDontQuoteTheKey() {
        for (name in listOf("PRIVATE KEY", "RSA PRIVATE KEY", "OPENSSH PRIVATE KEY", "ENCRYPTED PRIVATE KEY")) {
            val oneLine = "-----BEGIN $name----- c2VjcmV0c2VjcmV0 -----END $name-----\n"
            assertTrue("c2Vjc" !in fails(oneLine, null), name)
            assertTrue("c2Vjc" !in Keys.provider(oneLine, null).toString())
        }
    }

    @Test
    fun damagedIsNotEncrypted() {
        val k = Keys.generate(KeyKind.ED25519, "").privateKey
        val lines = k.trim().lines()
        assertFalse(Keys.isEncrypted((lines.dropLast(3) + lines.last()).joinToString("\n")))
    }

    @Test
    fun longFilesAreTurnedDown() {
        assertEquals("abc", Keys.readText("abc".byteInputStream()))
        assertEquals(null, Keys.readText(ByteArray(100_000).inputStream()))
    }

    // Throwaway keys, made for these tests with `openssl genpkey` and encrypted with
    // `openssl pkcs8 -topk8`, all with the passphrase in OPENSSL_PASS.
    private companion object {
        const val OPENSSL_PASS = "pässword"
        val OPENSSL_PUBLIC = mapOf(
            "rsa" to "ssh-rsa AAAAB3NzaC1yc2EAAAADAQABAAABAQDokI+1tG6YnCaDcDJP1PxbGGfqOSzC69+fP/shG87r9dbdrKbYa7gsXeRv8UhNaEShT+82CRSoXVOrJfZr5+hgQQgDjMmrimGECFre50LMASKn12C2g1TAyDGubVbRgtg2h3RUwQZ3YV/8rwI6cs01DlS3tN6VL/JoVTn3RUZYJk8xYcUD2GUOZkT2/mMstjjWJe/r0vUNjkNjABsPtaK6jcrYYQCZDHV87vaR4QwlJv2qHaIHDD4DcSEnH/kS5NZtBwbftSr9idcFrMB5NzpNqMTGCdhraLs1QvajBnnQL5u5s/pzeeriFFQ1OQCa8FRE+/UuZzXzQyjs7EGTIUpN",
            "ed" to "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIBdTqpzGPCBXdVEwpYza69XZhTi+MtMHFGw9ULNjDXP8",
            "ec" to "ecdsa-sha2-nistp256 AAAAE2VjZHNhLXNoYTItbmlzdHAyNTYAAAAIbmlzdHAyNTYAAABBBDfElwN26+CUDinlrLLRTPHVhDfFiyf6X+yUwG8IHUwkw3Wp1hLSNqqFTbvTriTK4BzjKCMMyNsOxNus6YUTZlU=",
        )
        val OPENSSL_KEYS = mapOf(
            "rsa_aes256_sha256" to """
-----BEGIN ENCRYPTED PRIVATE KEY-----
MIIFNTBfBgkqhkiG9w0BBQ0wUjAxBgkqhkiG9w0BBQwwJAQQCM8IOI07Is9f2n72
rBMT4gICCAAwDAYIKoZIhvcNAgkFADAdBglghkgBZQMEASoEEEaNoXc62Zq7mPTb
gcpGUdsEggTQFqNqzTSKOwTAsO/ZX2ROTn5bWft2xmh23xpgqpbSrocRQlr7GZyc
zRSmf97FqUM49BaAivR9ZD8XbGYBy2KEGCZJ1f1H6SU+/cucDFh4q7D5DU59/yvN
LyNPyRpcHmQxNmiHLjXgw+U/B5ivDZxj99SCvEMPR5fezvs5Uam0L3g29JGS9WI3
3PhCaOVTbDfKw9OBCdvmZ8YxHyo+NVbeQQ9AiNDvzZNTnaEpa14if2raanouKiWY
kjdK1TauvGmZ5KcRFOT89MXhvC5fB7P3bv81sM594nbI90IvHZxEg4Ku0i7Idb/y
CnHECoC78piguTUl7QXpX8OyDGQALTeeJlNwHpUOYzdrFEqqsaHnLA7b5CsGWzRK
V+WfmXRzz7ue15+iR+oMSPqL0zhK9l+bGgyGHuKPqggJiwJIpJ6yJJRp8YKfcsa+
MOlDaMITr7BU8zjo2gpDxT8kwCHYmF4VXapGRbmzbFZscacyHUxi/WQIqFY+rqZc
HfLz4sM9BevHKKN0su2BvCCdhRshmMHsFGqf+EFIE6AS50pA4SS5LB1CXiVj5jNu
V23RgxdPM9Hrk7REM0Ram1il/ga/rNz+DzGc1p/1kEm/0kWtr3kzqm40Zx4lnM4+
XoLmVZKLTHek+2gJgXanzvEVuzW4PKeti+5lrRuUAAFQClXiN2MCGQa7+3u4zie5
yOCGxjAC0wHsrvmUjAKYq0UggSj6hEVBvYIoQlhfgvJWvW6Oz9RfUvBR9LdX9lxN
auO+9EXeTkPaIKYcuNXGUFF9WTmlvyYE6iCUZxm1zy0kZHk6DrKPMdKHzDrJEwfv
iq59tR7iZs2hpbpsbalnMLbNs8smcn2pE3ZguqWRG4RbNAtdRu9YqhLibwAOBJRI
oMdvrvdJmeZPGzb/dXJw6bu8MVu/LaZxayBNw52RCkp1Wi7suAvGDwaLeQki9Aay
0LNUgI6x36mpOd1tNG9rB2j9ZkAaBy8tzwQWem1lGC8RGtGRMmFfpXUJtiQwdvDB
WOGaS6i/qo3qMcsha2eITb8+vAD7Sn6gnm8/XGitpDdPu97pwMpaE1uWi4bOXu/B
6VGxUpPCcbQO1sLae/J126kOzuKXd6MncOw3JUsHwagbmKwR35LZcwRyanheBwPM
ppjWVO0gfpsw5zgm6z+QVt9bUai7OkuZXcA0vvtY9sf5XtVRrXlU6XwPsQtCNyS0
5yRe09QO/DYGj+dkzMRqLBp3eliJbXDDUIvHHQbpnhM2EmuyaE/gMZoTP703S94L
m89WDrwwU9uPGbxZmAMBACUWjvOZqopNdK1JQWd5UUSKBG610BhPrbXDAMNa116g
DQGSpmqpOlIgan7nwmHiqPwftNAH7QMcOTEyanQSpqA+78O38T+B5fLTDUGRZoR9
VqLwv6+tU+W16t40CwVzdPIE5TXhl3LWzgxPYjLbGc0S2lip4K1XUr7Y3ZB/1Z1A
YZON5TQSMO9GDFNQs5hAPp2BlexjGp5ywWCwZoJiHrmn1hkcm3HTECmVl9g85bzS
E4QS5ho1pB9j7MRtgcMU0H+HpWpJco4mLnZE7Pw2FTAkyOmCixpVm9UHTpJ+rCFz
HW56G6sjEkF215t6Hf90rZAqy23pMrSN30E86Fj4BM7d/oZqVntmOqI=
-----END ENCRYPTED PRIVATE KEY-----
""",
            "rsa_3des_sha1" to """
-----BEGIN ENCRYPTED PRIVATE KEY-----
MIIFFjBIBgkqhkiG9w0BBQ0wOzAjBgkqhkiG9w0BBQwwFgQQONxLBitmYfcCIpUQ
ik6kaAICCAAwFAYIKoZIhvcNAwcECJ7rxNsXCeN6BIIEyKXAjnDLJYCE+ErSip4w
qr+0kHUH8wll3ycsljZ8XpGYsOg7DYTCoxxvQzQYuhlt6Jb/pLKAm01wxihyNw32
x5TgJvA1si2zNzHCrrwik7ZN+CWGn8yFt9Ifx9QX7eubt2tzvNTZPo5dLHrcVALS
gxW0ApzNLN+yCCR+bG9PgS8VkcXlshZsngoqtxlJ34Yhrgqxr/OndWEm7qPfKF8M
B/P0c7fCmAcortw4UCPlQmWw+MM/emaoFJAMdXiidd8r4ZKwVMvp6+CUKSEAYVeZ
w495ANX9T1iHMTG2vtcHYQrT9XeMW2TJk+UYrV1HwTI1nZ1YRb6XciYGHmsVsuQG
35M6Gvkt4kDJxzslwj+sVTCtSIATpE9eSW6BDKLrYkq388lISo3tfCY0lh1RLUzR
5KsqzyywHAIEVQlRbCOtH/h+bX6nIIirpYqb3jt8AJhEPkPS3lcWOT+C1OY1CjIS
47JZxkR6Sz6GmY+qEkmjFATNNu/fLr+FLKSAWf++voSWNyqnTRXolnPlNXEF+yEu
V9Qfxf1UmXkYaXHRBmdqxUGYI+xdFmslTGy9EZdsigTuhbVmX6QGhAS4aWyNU3bF
WzMHyYyyfKWOIfcvdCJu6ojOJ1VXyFmMJXrhF+zecWdvJe6cigOiAvnDJL4rzljN
1MGo8woC/ap22s9hlcBlEtFGRc0b4O41ZNRaKs5Pqy9sA6XujS7XbluBq6TeSrZ+
igRVBeq0YtoWqeFXGmsWzsPmBg80Tmsw/rT+xWVYXXWXokaht59hwbYvvJl5/dj5
uaE6eJb0nNUg6OaE3KwQpCaChgV1PNzR8R/DClluKUQXy2l5ZcFZPIs27XLd38zY
Qes0P29N56iEnoWpGh8M2e7tn456cDHnHBOv/a9ca/at6PjIObVi8gxUsW3GBtLV
F1ErLZunf1r4txICC0KbTrc36NVrShM+hgtGlSAn3Irg687L1Y4tuUDf5SpBMNeF
BNumnngOI+u7p2mMi5pIg4NIFLFh0QAD/CImVR7zPsv0LcO17aXxhdH7nyHXQdh8
M1mWvznllcotu4b/d5+onZsOQwBxyYfUf0OHt2fdTobDZ2HILRgHk8G9dXESFdaF
zaiXWx0jAHfuIkb1yrXx8ufPDF+GH5FOFqviWuBMJ+ZT8qCi4lvony64kIVmamLg
KByo5xCtUK5v1+FQCiZ+3QoS8lSqS/lGWlYvFVyPyD4PB7yUVK6YJmUc1MdaCC8Z
SCcuayiwISknymRNPpDY7lp0w3+AeJGL1g76oOW2t5Wj5VYKnNKtVHYGijPXEiMM
RI4fpzTDPTSLAVOQOUt7Q4bpoXuJ77sUScBOIIumyJiVX2ABw317LACujo3AHgI7
sRBE2b9FyfyWkFAFbRDuqRVyWKXXl/m5eiDqRxnZafYgXywgfFS3qMw6Ae1BVcPZ
ebmNpJcPx5duGnN9R4dUzhyO/6v9utFfRlMpy7ATe7mWOxYo2zMwhi/lbNLpAiwW
x8wEi+SfCVv7yfuS16Fwwd9IjNfRpsZEUT1cPIBBMfEPhxcJgXDiw9olZgWqbstH
uw9ONOLU/peVIrVTDlyg44taHUKk/zOwJjYevXdy/cH3gaQIxDjbWKsN3ezEe/5j
9IuciBQo0M8wog==
-----END ENCRYPTED PRIVATE KEY-----
""",
            "ed_aes128_sha1" to """
-----BEGIN ENCRYPTED PRIVATE KEY-----
MIGVMFEGCSqGSIb3DQEFDTBEMCMGCSqGSIb3DQEFDDAWBBDLUvhxcQGiUBkBdCBV
P/iyAgIIADAdBglghkgBZQMEAQIEELxylhUd9qNAYnDcmvzOqGcEQH8+0hAghxfB
PKRmRGSI+/XDE5ixKAmAmZwAkLJygP/XHWNgcttyIvfE+3zvzExHb90IxpMlReca
SHiXaVErJe8=
-----END ENCRYPTED PRIVATE KEY-----
""",
            "ed_3des_sha256" to """
-----BEGIN ENCRYPTED PRIVATE KEY-----
MIGSMFYGCSqGSIb3DQEFDTBJMDEGCSqGSIb3DQEFDDAkBBDpLwFFj9C9+PuG1Q5+
UFrDAgIIADAMBggqhkiG9w0CCQUAMBQGCCqGSIb3DQMHBAiyHCHQ4Ai97AQ4SNbC
aBihwFu37x9LKtSfEol/y/RItmSaifl6IwbljcKnHah0L/TvaXJq7XZPirnJyfOL
1ox5dVc=
-----END ENCRYPTED PRIVATE KEY-----
""",
            "ed_scrypt_aes256" to """
-----BEGIN ENCRYPTED PRIVATE KEY-----
MIGbMFcGCSqGSIb3DQEFDTBKMCkGCSsGAQQB2kcECzAcBBADOASblTKle5F8cqg6
E3CUAgJAAAIBCAIBATAdBglghkgBZQMEASoEEAzYoghNT5q8JP4bT9RsAB0EQGhe
bL+TQpAZ5KCKQVmctxMLSMYSwcYIgJ/keHJtodY4eV/SJotbYaqBIBaaDxW38GK1
zk+0IEiY8par0BRI6Dk=
-----END ENCRYPTED PRIVATE KEY-----
""",
            "ec_aes256_sha1" to """
-----BEGIN ENCRYPTED PRIVATE KEY-----
MIHmMFEGCSqGSIb3DQEFDTBEMCMGCSqGSIb3DQEFDDAWBBBZc3neYeNRgLkZxGLd
rtA3AgIIADAdBglghkgBZQMEASoEED9M+wvYk+a+yOss9mh7vHUEgZBx/FNeawlp
m9xvxElgbzmdDezysvLhd3TxHHAXsOvHSKYFamNoXc85nJYPHg0FpheqtP9yLaIU
gO8BLo98kk8BvmaeDbwss7n1s9OHfAUhJGYaP5tFp5eOOTTh0xgOFfR7LsXn2D4W
H68PlAYC/2Tt6/GokkjYhx3RqBBsXmOud4EBrPaJAN/h6zRa9xPwFog=
-----END ENCRYPTED PRIVATE KEY-----
""",
            "ec_aes128_sha256" to """
-----BEGIN ENCRYPTED PRIVATE KEY-----
MIH0MF8GCSqGSIb3DQEFDTBSMDEGCSqGSIb3DQEFDDAkBBBeCoSTsZfnjYmP43kc
kIWBAgIIADAMBggqhkiG9w0CCQUAMB0GCWCGSAFlAwQBAgQQRhG6AaXMp3vGOHqw
x421AgSBkB4VZ8QHCueM99iCc2OG1SjKOWVPzgQBAjxYFsoMe0NkVEocHtWNxOqf
VNmgGf7qqmh+o5lGSj1lTKcynSPyZOwfD+5FN4WFLTrwmlSx7Jr8AtKnFOVo5RLI
gZg5VohYOm+Pmd48yh4xPZ8Mxjnv8PBhb0E6QmfOMk/yVSu6826xUl5dOrcmXzVK
+k7WdxV85A==
-----END ENCRYPTED PRIVATE KEY-----
""",
            "ec_scrypt_aes128" to """
-----BEGIN ENCRYPTED PRIVATE KEY-----
MIHsMFcGCSqGSIb3DQEFDTBKMCkGCSsGAQQB2kcECzAcBBDDprpeQvbzhNs2YbRS
LIKXAgJAAAIBCAIBATAdBglghkgBZQMEAQIEEMYmv4dSkscfF3QDNRANGQkEgZBM
IrlIqCKzuQRYx32idKYCF584W8npp8Y/DcDPMH0VuywenB1y17FLEfDyaIsFH0C3
t/vBkxlVp6yqmpj3iZKtWeHvA139oDM9R8ldiu0WnNgDaZJCKsRj3N/qexdfIElT
FHmGsNQBmV60kVTH222P13pXI9sd9am80WP1TfDJfbqfLdZCaK46/g1ZFQhGpUI=
-----END ENCRYPTED PRIVATE KEY-----
""",
            "ec_v1_sha1_3des" to """
-----BEGIN ENCRYPTED PRIVATE KEY-----
MIGxMBwGCiqGSIb3DQEMAQMwDgQIoxSVXRPNmtgCAggABIGQt3Gncoy5OiV73c8P
XxE4c5UZD0mvtzX8XEAIjBXKxYnXu7J33v9Zd4asm4a6VlU+572g6Mhhx795yNgt
ijm//usM69dFnz0IFhiaf5BJ5lmP7I+B1h4cGJHe75VnkUCCAKUU0Sq6jPtWVkOk
k6QLDnSHk5gIWf6lW/gT6UTMYt4pZHkBFRw8NEUIJJA20Sk1
-----END ENCRYPTED PRIVATE KEY-----
""",
            "ec_v1_md5_des" to """
-----BEGIN ENCRYPTED PRIVATE KEY-----
MIGwMBsGCSqGSIb3DQEFAzAOBAgjuNMSPUjWKAICCAAEgZCre7pXCPX69U+8/uN8
Y1R6qsBlPYLNzMMP0Isd495h/OMK24Z1A6NTBfG35w2n3osFp3b3+xCoCXtEEE1q
pesrBrj/xtnK21hFr4RvxTCkIUs9WC5Zrzp2odtymgd7zGn24kdRHxjv46cfOB/+
s3HUI/tFBVXLJAPctPkaSmQNzdf7VKXOo0yPOPsbN8RFvtY=
-----END ENCRYPTED PRIVATE KEY-----
""",
            "ec_camellia" to """
-----BEGIN ENCRYPTED PRIVATE KEY-----
MIH2MGEGCSqGSIb3DQEFDTBUMDEGCSqGSIb3DQEFDDAkBBBWbogxCY+WxsMNuYpK
ywtWAgIIADAMBggqhkiG9w0CCQUAMB8GCyqDCIyaSz0BAQEEBBBy0ZBFbz5ilo9U
SbDEgavIBIGQgJpPzhF6/m8GGXKa4CI9fZdcUlR7anPuTrF4zcTFW0ogjNSk4VP9
s9CIlFN9h6rBMiVsj8on/sMXglibawcIXRAdmRzB8xDExv6uOwcnDccXFTAANzph
Q6v6wGcM1d/4qa4PcYAR9BonkkBjToDEei0gh8uUniVb3X/n/akpDUOZeV0d0GtS
ncewPm18KWP/
-----END ENCRYPTED PRIVATE KEY-----
""",
        )
    }
}
