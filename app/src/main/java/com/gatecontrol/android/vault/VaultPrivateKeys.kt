package com.gatecontrol.android.vault

import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.ASN1ObjectIdentifier
import org.bouncycastle.asn1.ASN1OctetString
import org.bouncycastle.asn1.ASN1Sequence
import org.bouncycastle.asn1.nist.NISTObjectIdentifiers
import org.bouncycastle.asn1.pkcs.EncryptedPrivateKeyInfo
import org.bouncycastle.asn1.pkcs.PBES2Parameters
import org.bouncycastle.asn1.pkcs.PBKDF2Params
import org.bouncycastle.asn1.pkcs.PKCS12PBEParams
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo
import org.bouncycastle.asn1.pkcs.RSAPrivateKey
import org.bouncycastle.asn1.sec.ECPrivateKey
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x9.X9ObjectIdentifiers
import org.bouncycastle.crypto.BlockCipher
import org.bouncycastle.crypto.Digest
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
import org.bouncycastle.crypto.generators.OpenSSLPBEParametersGenerator
import org.bouncycastle.crypto.generators.PKCS12ParametersGenerator
import org.bouncycastle.crypto.generators.PKCS5S2ParametersGenerator
import org.bouncycastle.crypto.modes.CBCBlockCipher
import org.bouncycastle.crypto.paddings.PaddedBufferedBlockCipher
import org.bouncycastle.crypto.params.AsymmetricKeyParameter
import org.bouncycastle.crypto.params.DSAParameters
import org.bouncycastle.crypto.params.DSAPrivateKeyParameters
import org.bouncycastle.crypto.params.DSAPublicKeyParameters
import org.bouncycastle.crypto.params.ECPrivateKeyParameters
import org.bouncycastle.crypto.params.ECPublicKeyParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.KeyParameter
import org.bouncycastle.crypto.params.ParametersWithIV
import org.bouncycastle.crypto.params.RSAKeyParameters
import org.bouncycastle.crypto.params.RSAPrivateCrtKeyParameters
import org.bouncycastle.crypto.util.OpenSSHPrivateKeyUtil
import org.bouncycastle.crypto.util.OpenSSHPublicKeyUtil
import org.bouncycastle.crypto.util.PrivateKeyFactory
import org.bouncycastle.crypto.util.PublicKeyFactory
import org.bouncycastle.math.ec.FixedPointCombMultiplier
import org.bouncycastle.util.io.pem.PemObject
import org.bouncycastle.util.io.pem.PemReader
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.StringReader
import java.security.MessageDigest
import java.util.Base64

/**
 * Private and public keys of the signing key import ([VaultSigningKeys]): reading OpenSSH (`openssh-key-v1`), PEM
 * (`RSA` / `EC` / `DSA PRIVATE KEY`, also encrypted with `DEK-Info`), PKCS#8 (`PRIVATE KEY`, `ENCRYPTED PRIVATE KEY`
 * with PBES2 / PBKDF2 or PKCS#12 3DES) and PuTTY ([VaultPpk]) keys, checking a passphrase and deriving the public
 * key in OpenSSH form. The cryptography is BouncyCastle's (bcrypt-pbkdf and the OpenSSH ciphers in
 * [OpenSSHPrivateKeyUtil], PBKDF2, the OpenSSL key derivation, AES / 3DES); here only the formats are put together.
 * A decrypted key is only used to check the passphrase and to derive the public key; it is never kept or logged.
 */
object VaultPrivateKeys {
    enum class Format { OPENSSH, PEM, PKCS8, PKCS8_ENCRYPTED, PPK }

    /** A private key as read without its passphrase. [publicBlob]: the public key in SSH form when readable. */
    class Info(
        val format: Format,
        val encrypted: Boolean,
        val supported: Boolean,
        val publicBlob: ByteArray?,
        val comment: String,
    )

    sealed class Unlock {
        /** The passphrase fits; [publicBlob] the public key in SSH form (null: an algorithm without SSH form). */
        class Ok(val publicBlob: ByteArray?) : Unlock()
        data object Wrong : Unlock()
        data object Unsupported : Unlock()
    }

    private val OPENSSH_MAGIC = "openssh-key-v1\u0000".toByteArray(Charsets.US_ASCII)
    private val OPENSSH_CIPHERS = setOf(
        "none", "aes128-ctr", "aes192-ctr", "aes256-ctr", "aes128-cbc", "aes192-cbc", "aes256-cbc", "3des-cbc",
        "aes128-gcm@openssh.com", "aes256-gcm@openssh.com", "chacha20-poly1305@openssh.com",
    )
    private val LEGACY_TYPES = setOf("RSA PRIVATE KEY", "EC PRIVATE KEY", "DSA PRIVATE KEY")
    val PRIVATE_TYPES = LEGACY_TYPES + setOf("OPENSSH PRIVATE KEY", "PRIVATE KEY", "ENCRYPTED PRIVATE KEY")

    /** The PEM blocks of [text] in order; null when a block is damaged (bad Base64, no END line). */
    fun pemBlocks(text: String): List<PemObject>? = runCatching {
        val out = mutableListOf<PemObject>()
        PemReader(StringReader(text)).use { r ->
            while (true) out += r.readPemObject() ?: break
        }
        out
    }.getOrNull()

    /** What [block] is, read without a passphrase; null when it is no private key or it is damaged. */
    fun inspect(block: PemObject): Info? = runCatching {
        when (block.type) {
            "OPENSSH PRIVATE KEY" -> openSshInfo(block.content)
            in LEGACY_TYPES -> {
                val dek = header(block, "DEK-Info")
                if (dek != null) {
                    Info(Format.PEM, true, legacyCipher(dek.substringBefore(',').trim()) != null, null, "")
                } else {
                    Info(Format.PEM, false, true, sshBlob(publicOf(legacyKey(block.type, block.content))), "")
                }
            }
            "PRIVATE KEY" -> Info(Format.PKCS8, false, true, sshBlob(publicOf(PrivateKeyFactory.createKey(block.content))), "")
            "ENCRYPTED PRIVATE KEY" -> {
                val epki = EncryptedPrivateKeyInfo.getInstance(block.content)
                Info(Format.PKCS8_ENCRYPTED, true, pkcs8Supported(epki.encryptionAlgorithm), null, "")
            }
            else -> null
        }
    }.getOrNull()

    /** A PuTTY key as [Info]. */
    fun inspect(ppk: VaultPpk): Info = Info(Format.PPK, ppk.encrypted, ppk.supported, ppk.publicBlob, ppk.comment)

    /** Checks [passphrase] for [block] (unencrypted: whether it reads). */
    fun unlock(block: PemObject, passphrase: String): Unlock {
        val info = inspect(block) ?: return Unlock.Wrong
        if (!info.supported) return Unlock.Unsupported
        return runCatching {
            val key: AsymmetricKeyParameter = when (block.type) {
                "OPENSSH PRIVATE KEY" ->
                    if (info.encrypted) OpenSSHPrivateKeyUtil.parsePrivateKeyBlob(block.content, passphrase.toByteArray(Charsets.UTF_8))
                    else OpenSSHPrivateKeyUtil.parsePrivateKeyBlob(block.content)
                in LEGACY_TYPES -> {
                    val dek = header(block, "DEK-Info")
                    legacyKey(block.type, if (dek != null) legacyDecrypt(block.content, dek, passphrase) else block.content)
                }
                "PRIVATE KEY" -> PrivateKeyFactory.createKey(block.content)
                "ENCRYPTED PRIVATE KEY" -> PrivateKeyFactory.createKey(PrivateKeyInfo.getInstance(pkcs8Decrypt(EncryptedPrivateKeyInfo.getInstance(block.content), passphrase)))
                else -> return Unlock.Wrong
            }
            if (!consistent(key)) return Unlock.Wrong
            Unlock.Ok(sshBlob(publicOf(key)) ?: info.publicBlob)
        }.getOrElse { Unlock.Wrong }
    }

    /** Checks [passphrase] for a PuTTY key. */
    fun unlock(ppk: VaultPpk, passphrase: String): Unlock = when {
        !ppk.supported -> Unlock.Unsupported
        ppk.check(passphrase) -> Unlock.Ok(ppk.publicBlob)
        else -> Unlock.Wrong
    }

    // ─── public keys ────────────────────────────────────────────────

    /** `SHA256:…` as `ssh-keygen -l` shows it. */
    fun fingerprint(blob: ByteArray): String =
        "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(blob))

    /** The key type in an SSH public key blob (`ssh-ed25519`, `ecdsa-sha2-nistp256` …); null when it is none. */
    fun sshType(blob: ByteArray): String? = runCatching {
        val d = DataInputStream(ByteArrayInputStream(blob))
        val n = d.readInt()
        require(n in 1..64)
        String(ByteArray(n).also { d.readFully(it) }, Charsets.US_ASCII)
    }.getOrNull()

    /** The OpenSSH one-line form: `type base64 [comment]`. */
    fun openSshLine(blob: ByteArray, comment: String = ""): String =
        listOf(sshType(blob).orEmpty(), Base64.getEncoder().encodeToString(blob), comment.trim()).filter { it.isNotEmpty() }.joinToString(" ")

    private val PUB_LINE = Regex("^(ssh-rsa|ssh-dss|ssh-ed25519|ssh-ed448|ecdsa-sha2-nistp(?:256|384|521)|sk-ssh-ed25519@openssh\\.com|sk-ecdsa-sha2-nistp256@openssh\\.com)\\s+([A-Za-z0-9+/=]+)(?:\\s+(.*))?$")

    /** A public key line (`.pub`): blob and comment; null when [text] is none (the blob's type must match). */
    fun parsePublicLine(text: String): Pair<ByteArray, String>? {
        val line = text.trimStart('\uFEFF').lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }.singleOrNull() ?: return null
        val m = PUB_LINE.matchEntire(line) ?: return null
        val blob = runCatching { Base64.getDecoder().decode(m.groupValues[2]) }.getOrNull() ?: return null
        if (sshType(blob) != m.groupValues[1]) return null
        return blob to m.groupValues[3].trim()
    }

    /** A PEM `PUBLIC KEY` (SubjectPublicKeyInfo) in SSH form; null when it has none. */
    fun spkiToSsh(der: ByteArray): ByteArray? = runCatching { sshBlob(PublicKeyFactory.createKey(SubjectPublicKeyInfo.getInstance(der))) }.getOrNull()

    /** „Ed25519“, „RSA“, „ECDSA P-256“ … for the review. */
    fun algorithmLabel(blob: ByteArray?): String? = when (val t = blob?.let(::sshType)) {
        null -> null
        "ssh-ed25519", "sk-ssh-ed25519@openssh.com" -> "Ed25519"
        "ssh-ed448" -> "Ed448"
        "ssh-rsa" -> "RSA"
        "ssh-dss" -> "DSA"
        else -> if (t.contains("nistp")) "ECDSA P-" + t.substringAfter("nistp").substringBefore('@') else t
    }

    // ─── internals ──────────────────────────────────────────────────

    private fun header(block: PemObject, name: String): String? =
        block.headers.filterIsInstance<org.bouncycastle.util.io.pem.PemHeader>().firstOrNull { it.name.equals(name, true) }?.value

    private fun openSshInfo(blob: ByteArray): Info {
        require(blob.size > OPENSSH_MAGIC.size && blob.copyOfRange(0, OPENSSH_MAGIC.size).contentEquals(OPENSSH_MAGIC))
        val d = DataInputStream(ByteArrayInputStream(blob, OPENSSH_MAGIC.size, blob.size - OPENSSH_MAGIC.size))
        fun str(): ByteArray {
            val n = d.readInt()
            require(n in 0..d.available())
            return ByteArray(n).also { d.readFully(it) }
        }
        val cipher = String(str(), Charsets.US_ASCII)
        val kdf = String(str(), Charsets.US_ASCII)
        str()
        val n = d.readInt()
        require(n >= 1)
        val pub = str()
        val encrypted = cipher != "none"
        return Info(Format.OPENSSH, encrypted, cipher in OPENSSH_CIPHERS && (!encrypted || kdf == "bcrypt"), pub, "")
    }

    private fun legacyKey(type: String, der: ByteArray): AsymmetricKeyParameter = when (type) {
        "RSA PRIVATE KEY" -> RSAPrivateKey.getInstance(der).let {
            RSAPrivateCrtKeyParameters(it.modulus, it.publicExponent, it.privateExponent, it.prime1, it.prime2, it.exponent1, it.exponent2, it.coefficient)
        }
        "EC PRIVATE KEY" -> {
            val ec = ECPrivateKey.getInstance(der)
            PrivateKeyFactory.createKey(PrivateKeyInfo(AlgorithmIdentifier(X9ObjectIdentifiers.id_ecPublicKey, ec.parametersObject), ec))
        }
        "DSA PRIVATE KEY" -> {
            val s = ASN1Sequence.getInstance(der)
            fun i(n: Int) = ASN1Integer.getInstance(s.getObjectAt(n)).value
            DSAPrivateKeyParameters(i(5), DSAParameters(i(1), i(2), i(3)))
        }
        else -> error("type")
    }

    private fun legacyCipher(name: String): Pair<() -> BlockCipher, Int>? = when (name.uppercase()) {
        "AES-128-CBC" -> Pair({ AESEngine.newInstance() }, 128)
        "AES-192-CBC" -> Pair({ AESEngine.newInstance() }, 192)
        "AES-256-CBC" -> Pair({ AESEngine.newInstance() }, 256)
        "DES-EDE3-CBC" -> Pair({ DESedeEngine() }, 192)
        "DES-CBC" -> Pair({ DESEngine() }, 64)
        else -> null
    }

    /** OpenSSL's traditional PEM encryption: key from MD5 (EVP_BytesToKey) over passphrase and the first 8 IV bytes. */
    private fun legacyDecrypt(data: ByteArray, dek: String, passphrase: String): ByteArray {
        val (engine, bits) = legacyCipher(dek.substringBefore(',').trim()) ?: error("cipher")
        val iv = hex(dek.substringAfter(',').trim())
        val gen = OpenSSLPBEParametersGenerator(MD5Digest())
        gen.init(passphrase.toByteArray(Charsets.UTF_8), iv.copyOfRange(0, 8))
        val key = gen.generateDerivedParameters(bits) as KeyParameter
        return cbc(engine(), key.key, iv, data)
    }

    private val PKCS12_3DES = setOf(PKCSObjectIdentifiers.pbeWithSHAAnd3_KeyTripleDES_CBC, PKCSObjectIdentifiers.pbeWithSHAAnd2_KeyTripleDES_CBC)

    private fun pkcs8Supported(alg: AlgorithmIdentifier): Boolean = runCatching {
        when (alg.algorithm) {
            PKCSObjectIdentifiers.id_PBES2 -> {
                val p = PBES2Parameters.getInstance(alg.parameters)
                p.keyDerivationFunc.algorithm == PKCSObjectIdentifiers.id_PBKDF2 && pbes2Cipher(p.encryptionScheme.algorithm) != null &&
                    prf(PBKDF2Params.getInstance(p.keyDerivationFunc.parameters)) != null
            }
            in PKCS12_3DES -> true
            else -> false
        }
    }.getOrDefault(false)

    private fun pbes2Cipher(oid: ASN1ObjectIdentifier): Pair<() -> BlockCipher, Int>? = when (oid) {
        NISTObjectIdentifiers.id_aes128_CBC -> Pair({ AESEngine.newInstance() }, 128)
        NISTObjectIdentifiers.id_aes192_CBC -> Pair({ AESEngine.newInstance() }, 192)
        NISTObjectIdentifiers.id_aes256_CBC -> Pair({ AESEngine.newInstance() }, 256)
        PKCSObjectIdentifiers.des_EDE3_CBC -> Pair({ DESedeEngine() }, 192)
        else -> null
    }

    private fun prf(p: PBKDF2Params): Digest? = when (p.prf.algorithm) {
        PKCSObjectIdentifiers.id_hmacWithSHA1 -> SHA1Digest()
        PKCSObjectIdentifiers.id_hmacWithSHA224 -> SHA224Digest()
        PKCSObjectIdentifiers.id_hmacWithSHA256 -> SHA256Digest()
        PKCSObjectIdentifiers.id_hmacWithSHA384 -> SHA384Digest()
        PKCSObjectIdentifiers.id_hmacWithSHA512 -> SHA512Digest()
        else -> null
    }

    private fun pkcs8Decrypt(epki: EncryptedPrivateKeyInfo, passphrase: String): ByteArray {
        val alg = epki.encryptionAlgorithm
        val chars = passphrase.toCharArray()
        return when (alg.algorithm) {
            PKCSObjectIdentifiers.id_PBES2 -> {
                val p = PBES2Parameters.getInstance(alg.parameters)
                val kdf = PBKDF2Params.getInstance(p.keyDerivationFunc.parameters)
                val (engine, bits) = pbes2Cipher(p.encryptionScheme.algorithm) ?: error("cipher")
                val iterations = kdf.iterationCount.toInt()
                require(iterations in 1..10_000_000)
                val gen = PKCS5S2ParametersGenerator(prf(kdf) ?: error("prf"))
                gen.init(PBEParametersGenerator.PKCS5PasswordToUTF8Bytes(chars), kdf.salt, iterations)
                val key = gen.generateDerivedParameters(bits) as KeyParameter
                val iv = ASN1OctetString.getInstance(p.encryptionScheme.parameters).octets
                cbc(engine(), key.key, iv, epki.encryptedData)
            }
            in PKCS12_3DES -> {
                val p = PKCS12PBEParams.getInstance(alg.parameters)
                val iterations = p.iterations.toInt()
                require(iterations in 1..10_000_000)
                val gen = PKCS12ParametersGenerator(SHA1Digest())
                gen.init(PBEParametersGenerator.PKCS12PasswordToBytes(chars), p.iv, iterations)
                val bits = if (alg.algorithm == PKCSObjectIdentifiers.pbeWithSHAAnd3_KeyTripleDES_CBC) 192 else 128
                val params = gen.generateDerivedParameters(bits, 64) as ParametersWithIV
                val key = (params.parameters as KeyParameter).key
                cbc(DESedeEngine(), if (bits == 128) key + key.copyOfRange(0, 8) else key, params.iv, epki.encryptedData)
            }
            else -> error("unsupported")
        }
    }

    private fun cbc(engine: BlockCipher, key: ByteArray, iv: ByteArray, data: ByteArray): ByteArray {
        val c = PaddedBufferedBlockCipher(CBCBlockCipher.newInstance(engine))
        c.init(false, ParametersWithIV(KeyParameter(key), iv))
        val out = ByteArray(c.getOutputSize(data.size))
        var n = c.processBytes(data, 0, data.size, out, 0)
        n += c.doFinal(out, n)
        return out.copyOf(n)
    }

    /** A decrypted key that is really one (an RSA key's primes give its modulus). */
    private fun consistent(k: AsymmetricKeyParameter): Boolean = when (k) {
        is RSAPrivateCrtKeyParameters -> k.p.multiply(k.q) == k.modulus
        else -> true
    }

    private fun publicOf(k: AsymmetricKeyParameter): AsymmetricKeyParameter? = when (k) {
        is RSAPrivateCrtKeyParameters -> RSAKeyParameters(false, k.modulus, k.publicExponent)
        is Ed25519PrivateKeyParameters -> k.generatePublicKey()
        is ECPrivateKeyParameters -> ECPublicKeyParameters(FixedPointCombMultiplier().multiply(k.parameters.g, k.d).normalize(), k.parameters)
        is DSAPrivateKeyParameters -> DSAPublicKeyParameters(k.parameters.g.modPow(k.x, k.parameters.p), k.parameters)
        else -> null
    }

    private fun sshBlob(pub: AsymmetricKeyParameter?): ByteArray? = pub?.let { runCatching { OpenSSHPublicKeyUtil.encodePublicKey(it) }.getOrNull() }

    private fun hex(s: String): ByteArray {
        require(s.length % 2 == 0 && s.length >= 16)
        return ByteArray(s.length / 2) { s.substring(2 * it, 2 * it + 2).toInt(16).toByte() }
    }
}
