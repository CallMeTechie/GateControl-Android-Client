package com.gatecontrol.android.vault

import org.bouncycastle.crypto.digests.SHA1Digest
import org.bouncycastle.crypto.digests.SHA256Digest
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.macs.HMac
import org.bouncycastle.crypto.modes.CBCBlockCipher
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import java.io.ByteArrayOutputStream
import java.security.MessageDigest
import java.util.Base64

/**
 * A PuTTY private key file (`.ppk`, versions 2 and 3): the public key is readable without the passphrase; the
 * passphrase is checked with the file's MAC — version 3 derives key, IV and MAC key with Argon2 (BouncyCastle),
 * version 2 with SHA-1; the private part is AES-256-CBC. Only checked, the key is kept as the file is. Nothing logged.
 */
class VaultPpk private constructor(
    val version: Int,
    val algorithm: String,
    val encryption: String,
    val comment: String,
    val publicBlob: ByteArray,
    private val privateBlob: ByteArray,
    private val mac: ByteArray,
    private val kdf: Map<String, String>,
) {
    val encrypted get() = encryption != "none"

    /** Whether the encryption is one this reader can check. */
    val supported get() = encryption == "none" || encryption == "aes256-cbc"

    /** Whether [passphrase] opens the key (an unencrypted key: whether the file is intact). */
    fun check(passphrase: String): Boolean = runCatching {
        if (!supported) return false
        val pass = if (encrypted) passphrase.toByteArray(Charsets.UTF_8) else ByteArray(0)
        val (cipherKey, iv, macKey) = keys(pass)
        val plain = if (encrypted) {
            if (privateBlob.size % 16 != 0) return false
            val c = CBCBlockCipher.newInstance(AESEngine.newInstance())
            c.init(false, ParametersWithIV(KeyParameter(cipherKey), iv))
            val out = ByteArray(privateBlob.size)
            var i = 0
            while (i < privateBlob.size) { c.processBlock(privateBlob, i, out, i); i += 16 }
            out
        } else {
            privateBlob
        }
        val data = ByteArrayOutputStream().apply {
            str(algorithm.toByteArray(Charsets.UTF_8)); str(encryption.toByteArray(Charsets.UTF_8)); str(comment.toByteArray(Charsets.UTF_8))
            str(publicBlob); str(plain)
        }.toByteArray()
        val hmac = HMac(if (version == 3) SHA256Digest() else SHA1Digest())
        hmac.init(KeyParameter(macKey))
        hmac.update(data, 0, data.size)
        val got = ByteArray(hmac.macSize).also { hmac.doFinal(it, 0) }
        if (encrypted) plain.fill(0)
        MessageDigest.isEqual(got, mac)
    }.getOrDefault(false)

    private fun keys(pass: ByteArray): Triple<ByteArray, ByteArray, ByteArray> {
        if (version == 3) {
            if (!encrypted) return Triple(ByteArray(32), ByteArray(16), ByteArray(0))
            val type = when (kdf["Key-Derivation"]) {
                "Argon2d" -> Argon2Parameters.ARGON2_d
                "Argon2i" -> Argon2Parameters.ARGON2_i
                else -> Argon2Parameters.ARGON2_id
            }
            val mem = kdf["Argon2-Memory"]!!.toInt()
            val passes = kdf["Argon2-Passes"]!!.toInt()
            val par = kdf["Argon2-Parallelism"]!!.toInt()
            // sane bounds: a damaged or hostile file must not take the phone's memory
            require(mem in 8..(256 * 1024) && passes in 1..1000 && par in 1..64)
            val params = Argon2Parameters.Builder(type).withVersion(Argon2Parameters.ARGON2_VERSION_13)
                .withMemoryAsKB(mem).withIterations(passes).withParallelism(par).withSalt(hex(kdf["Argon2-Salt"]!!)).build()
            val gen = Argon2BytesGenerator().apply { init(params) }
            val out = ByteArray(80)
            gen.generateBytes(pass, out)
            return Triple(out.copyOfRange(0, 32), out.copyOfRange(32, 48), out.copyOfRange(48, 80))
        }
        // version 2: key = SHA1(0,0,0,0 ‖ pass) ‖ SHA1(0,0,0,1 ‖ pass), IV zero; MAC key = SHA1("putty-private-key-file-mac-key" ‖ pass)
        val sha = MessageDigest.getInstance("SHA-1")
        val k = ByteArray(40)
        for (n in 0..1) {
            sha.update(byteArrayOf(0, 0, 0, n.toByte()))
            sha.update(pass)
            sha.digest().copyInto(k, n * 20)
        }
        sha.update("putty-private-key-file-mac-key".toByteArray(Charsets.US_ASCII))
        sha.update(pass)
        return Triple(k.copyOfRange(0, 32), ByteArray(16), sha.digest())
    }

    companion object {
        private val HEAD = Regex("^PuTTY-User-Key-File-([23]):\\s*(\\S+)\\s*$")

        fun looksLike(text: String) = text.trimStart('\uFEFF').startsWith("PuTTY-User-Key-File-")

        /** The file's structure; null when it is not a PPK of version 2 or 3 or it is damaged. */
        fun parse(text: String): VaultPpk? = runCatching {
            val lines = text.trimStart('\uFEFF').lines().map { it.trimEnd('\r') }
            var i = 0
            val head = HEAD.matchEntire(lines[i++]) ?: return null
            val version = head.groupValues[1].toInt()
            val algorithm = head.groupValues[2]
            val headers = LinkedHashMap<String, String>()
            var publicBlob: ByteArray? = null
            var privateBlob: ByteArray? = null
            var mac: ByteArray? = null
            while (i < lines.size) {
                val l = lines[i++]
                if (l.isBlank()) continue
                val c = l.indexOf(':')
                if (c <= 0) return null
                val key = l.substring(0, c)
                val value = l.substring(c + 1).trim()
                when (key) {
                    "Public-Lines", "Private-Lines" -> {
                        val n = value.toInt()
                        require(n in 1..400 && i + n <= lines.size)
                        val blob = Base64.getDecoder().decode(lines.subList(i, i + n).joinToString("") { it.trim() })
                        i += n
                        if (key == "Public-Lines") publicBlob = blob else privateBlob = blob
                    }
                    "Private-MAC" -> mac = hex(value)
                    else -> headers[key] = value
                }
            }
            val encryption = headers["Encryption"] ?: return null
            VaultPpk(version, algorithm, encryption, headers["Comment"].orEmpty(), publicBlob ?: return null, privateBlob ?: return null, mac ?: return null, headers)
        }.getOrNull()

        private fun hex(s: String): ByteArray {
            require(s.length % 2 == 0)
            return ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
        }

        private fun ByteArrayOutputStream.str(b: ByteArray) {
            write(byteArrayOf((b.size ushr 24).toByte(), (b.size ushr 16).toByte(), (b.size ushr 8).toByte(), b.size.toByte()))
            write(b)
        }
    }
}
