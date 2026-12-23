package com.gatecontrol.android.vault

import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.IOException
import java.security.MessageDigest

/**
 * A small reader of the Java keystore format JKS (magic `FEEDFEED`), as `keytool` writes it: Android has no
 * `KeyStore.getInstance("JKS")`. It reads the aliases and the certificates (they are not encrypted in a JKS), checks
 * the store password with the file's integrity hash (SHA-1 over the password as UTF-16BE, „Mighty Aphrodite“ and the
 * content) and a key password by decrypting the private key entry with Sun's key protector — only to check it; the
 * decrypted key is overwritten at once and never leaves this object. JCEKS (`CECECECE`) is not read. Nothing is logged.
 */
class VaultJks private constructor(
    val version: Int,
    val entries: List<Entry>,
    private val data: ByteArray,
) {
    /** An alias: a private key entry (with its encrypted key and the chain) or a trusted certificate. */
    class Entry(val alias: String, val isKey: Boolean, internal val protectedKey: ByteArray?, val certificates: List<ByteArray>)

    /** Whether [password] is the store password (the integrity hash at the end of the file). */
    fun checkStorePassword(password: CharArray): Boolean {
        if (data.size < DIGEST) return false
        val md = MessageDigest.getInstance("SHA-1")
        md.update(passwordBytes(password))
        md.update(WHITENER)
        md.update(data, 0, data.size - DIGEST)
        val expected = data.copyOfRange(data.size - DIGEST, data.size)
        return MessageDigest.isEqual(md.digest(), expected)
    }

    /**
     * Whether [password] decrypts the private key of [alias] (Sun's KeyProtector: SHA-1 key stream from the salt,
     * XOR, then SHA-1 over password and plaintext must be the stored check value). False for an unknown alias or a
     * certificate entry.
     */
    fun checkKeyPassword(alias: String, password: CharArray): Boolean {
        val e = entries.firstOrNull { it.alias == alias && it.isKey } ?: return false
        val encrypted = runCatching { org.bouncycastle.asn1.pkcs.EncryptedPrivateKeyInfo.getInstance(e.protectedKey).encryptedData }.getOrNull() ?: return false
        if (encrypted.size <= 2 * DIGEST) return false
        val salt = encrypted.copyOfRange(0, DIGEST)
        val body = encrypted.copyOfRange(DIGEST, encrypted.size - DIGEST)
        val check = encrypted.copyOfRange(encrypted.size - DIGEST, encrypted.size)
        val pw = passwordBytes(password)
        val md = MessageDigest.getInstance("SHA-1")
        val plain = ByteArray(body.size)
        var digest = salt
        var i = 0
        while (i < body.size) {
            md.update(pw)
            md.update(digest)
            digest = md.digest()
            var j = 0
            while (j < digest.size && i < body.size) {
                plain[i] = (body[i].toInt() xor digest[j].toInt()).toByte()
                i++; j++
            }
        }
        md.update(pw)
        md.update(plain)
        val ok = MessageDigest.isEqual(md.digest(), check)
        plain.fill(0)
        pw.fill(0)
        return ok
    }

    companion object {
        private const val MAGIC = 0xFEEDFEED.toInt()
        const val JCEKS_MAGIC = 0xCECECECE.toInt()
        private const val DIGEST = 20
        private val WHITENER = "Mighty Aphrodite".toByteArray(Charsets.UTF_8)

        /** Whether [bytes] start like a JKS file. */
        fun isJks(bytes: ByteArray) = bytes.size >= 4 && int(bytes) == MAGIC

        /** Whether [bytes] start like a JCEKS file (not supported). */
        fun isJceks(bytes: ByteArray) = bytes.size >= 4 && int(bytes) == JCEKS_MAGIC

        private fun int(b: ByteArray) = ((b[0].toInt() and 0xFF) shl 24) or ((b[1].toInt() and 0xFF) shl 16) or ((b[2].toInt() and 0xFF) shl 8) or (b[3].toInt() and 0xFF)

        /** The structure of a JKS file without any password; null when it is not one or it is damaged. */
        fun parse(bytes: ByteArray): VaultJks? = runCatching { read(bytes) }.getOrNull()

        private fun read(bytes: ByteArray): VaultJks {
            if (!isJks(bytes) || bytes.size < 12 + DIGEST) throw IOException("no jks")
            val input = DataInputStream(ByteArrayInputStream(bytes, 0, bytes.size - DIGEST))
            input.readInt()
            val version = input.readInt()
            if (version != 1 && version != 2) throw IOException("version")
            val count = input.readInt()
            if (count < 0 || count > 1000) throw IOException("count")
            val out = ArrayList<Entry>(count)
            repeat(count) {
                when (input.readInt()) {
                    1 -> {
                        val alias = input.readUTF()
                        input.readLong()
                        val key = block(input)
                        val n = input.readInt()
                        if (n < 0 || n > 100) throw IOException("chain")
                        val certs = (0 until n).map {
                            if (version == 2) input.readUTF()
                            block(input)
                        }
                        out += Entry(alias, true, key, certs)
                    }
                    2 -> {
                        val alias = input.readUTF()
                        input.readLong()
                        if (version == 2) input.readUTF()
                        out += Entry(alias, false, null, listOf(block(input)))
                    }
                    else -> throw IOException("tag")
                }
            }
            if (input.available() != 0) throw IOException("trailing")
            return VaultJks(version, out, bytes)
        }

        private fun block(input: DataInputStream): ByteArray {
            val n = input.readInt()
            if (n < 0 || n > input.available()) throw IOException("length")
            return ByteArray(n).also { input.readFully(it) }
        }

        /** A password as the JKS format hashes it: each char as two bytes, big-endian. */
        private fun passwordBytes(p: CharArray): ByteArray {
            val b = ByteArray(p.size * 2)
            p.forEachIndexed { i, c -> b[2 * i] = (c.code shr 8).toByte(); b[2 * i + 1] = c.code.toByte() }
            return b
        }
    }
}
