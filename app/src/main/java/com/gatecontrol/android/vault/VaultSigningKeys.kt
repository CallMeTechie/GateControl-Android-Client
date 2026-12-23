package com.gatecontrol.android.vault

import org.bouncycastle.asn1.ASN1Primitive
import org.bouncycastle.asn1.pkcs.Pfx
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.asn1.x500.style.IETFUtils
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.Base64
import javax.security.auth.x500.X500Principal

/**
 * Signing keys from files (mockups A1–A6): `.jks` / `.keystore`, `.p12` / `.pfx`, `.key`, `.pub`, `.pem` and PuTTY
 * `.ppk`, recognised by their content, read and checked on the device only. No new entry type: an API key ([VaultApiKey])
 * with the template `ssh` (private key as in the file in `secret`, the public key in `keyId`, „Fingerprint“ and
 * „Passphrase“) or `keystore` (the whole file as Base64 in `secret`, the alias in `keyId`, the certificate's validity as
 * `created` / `expires` with reminder 30, „Keystore-Passwort“, „Key-Passwort“, „Fingerprint“). Both carry `fileName` and
 * `fileSha256`. The extra fields' names are the same on every platform and in every language. Pure, unit-tested.
 */
object VaultSigningKeys {
    /** At most 20 KB per file: an entry holds at most 32 KiB encrypted (Base64 +33 %, room for the passwords). */
    const val MAX_BYTES = 20 * 1024
    const val STORE_PASSWORD = "Keystore-Passwort"
    const val KEY_PASSWORD = "Key-Passwort"
    const val FINGERPRINT = VaultImport.FINGERPRINT
    const val PASSPHRASE = "Passphrase"
    const val ENV_NAME = "KEYSTORE_BASE64"
    const val REMIND = "30"
    const val FILE_NAME = "fileName"
    const val FILE_SHA256 = "fileSha256"
    private val KEYSTORE_EXT = setOf("jks", "keystore", "p12", "pfx", "bks")
    private val PRIVATE_EXT = setOf("key", "pem", "ppk")

    /** A chosen file: its display name, content and size ([bytes] may be cut off after [MAX_BYTES] + 1). */
    class KeyFile(val name: String, val bytes: ByteArray, val size: Long = bytes.size.toLong()) {
        val sha256: String by lazy { hex(MessageDigest.getInstance("SHA-256").digest(bytes)) }
        val ext get() = name.substringAfterLast('.', "").lowercase()
    }

    enum class Skip { TOO_BIG, CORRUPT, NO_KEY, UNSUPPORTED }

    /** A certificate as the review and the entry show it. */
    data class Cert(val sha256: String, val subject: String, val cn: String?, val notBefore: LocalDate, val notAfter: LocalDate)

    /** What a file is. */
    sealed class Item(val file: KeyFile) {
        /** A JKS ([jks]) or PKCS#12 keystore: the password opens it. */
        class Keystore(file: KeyFile, val jks: VaultJks?) : Item(file) {
            val pkcs12 get() = jks == null
        }

        /** A PEM file with a certificate (and maybe its key): the template `keystore` with the text as it is. */
        class PemCertificate(file: KeyFile, val text: String, val certs: List<Cert>, val key: Private?) : Item(file)

        /** A private key (OpenSSH, PEM, PKCS#8, PuTTY). */
        class PrivateKey(file: KeyFile, val text: String, val key: Private) : Item(file)

        /** A public key (OpenSSH line or PEM `PUBLIC KEY`). */
        class PublicKey(file: KeyFile, val blob: ByteArray, val comment: String) : Item(file)

        class Skipped(file: KeyFile, val reason: Skip) : Item(file)
    }

    /** A private key in a file: the PEM block or the PuTTY file, and what can be read without the passphrase. */
    class Private(val block: org.bouncycastle.util.io.pem.PemObject?, val ppk: VaultPpk?, val info: VaultPrivateKeys.Info) {
        fun unlock(passphrase: String): VaultPrivateKeys.Unlock =
            if (ppk != null) VaultPrivateKeys.unlock(ppk, passphrase) else VaultPrivateKeys.unlock(block!!, passphrase)
    }

    // ─── reading ────────────────────────────────────────────────────

    /** Recognises [file] by its content (the name only decides between „beschädigt“ and „kein Schlüssel“). */
    fun read(file: KeyFile): Item {
        val b = file.bytes
        if (b.size > MAX_BYTES || file.size > MAX_BYTES) return Item.Skipped(file, Skip.TOO_BIG)
        if (b.isEmpty()) return Item.Skipped(file, Skip.NO_KEY)
        val keystoreName = file.ext in KEYSTORE_EXT
        if (VaultJks.isJks(b)) return VaultJks.parse(b)?.let { Item.Keystore(file, it) } ?: Item.Skipped(file, Skip.CORRUPT)
        if (VaultJks.isJceks(b)) return Item.Skipped(file, Skip.UNSUPPORTED)
        if (b[0] == 0x30.toByte()) {
            val pfx = runCatching { Pfx.getInstance(ASN1Primitive.fromByteArray(b)) }.getOrNull()
            if (pfx != null) return Item.Keystore(file, null)
            return Item.Skipped(file, if (keystoreName) Skip.CORRUPT else Skip.NO_KEY)
        }
        val text = utf8(b) ?: return Item.Skipped(file, if (keystoreName) Skip.CORRUPT else Skip.NO_KEY)
        if (VaultPpk.looksLike(text)) {
            val ppk = VaultPpk.parse(text) ?: return Item.Skipped(file, Skip.CORRUPT)
            val info = VaultPrivateKeys.inspect(ppk)
            if (!info.supported) return Item.Skipped(file, Skip.UNSUPPORTED)
            return Item.PrivateKey(file, text, Private(null, ppk, info))
        }
        VaultPrivateKeys.parsePublicLine(text)?.let { (blob, comment) -> return Item.PublicKey(file, blob, comment) }
        if (text.contains("-----BEGIN ")) {
            val blocks = VaultPrivateKeys.pemBlocks(text)
            if (blocks.isNullOrEmpty()) return Item.Skipped(file, Skip.CORRUPT)
            val certBlocks = blocks.filter { it.type == "CERTIFICATE" }
            val keyBlock = blocks.firstOrNull { it.type in VaultPrivateKeys.PRIVATE_TYPES }
            val key = keyBlock?.let { k -> VaultPrivateKeys.inspect(k)?.let { Private(k, null, it) } ?: return Item.Skipped(file, Skip.CORRUPT) }
            if (key != null && !key.info.supported) return Item.Skipped(file, Skip.UNSUPPORTED)
            if (certBlocks.isNotEmpty()) {
                val certs = certBlocks.map { cert(it.content) ?: return Item.Skipped(file, Skip.CORRUPT) }
                return Item.PemCertificate(file, text, certs, key)
            }
            if (key != null) return Item.PrivateKey(file, text, key)
            blocks.firstOrNull { it.type == "PUBLIC KEY" }?.let { p ->
                val blob = VaultPrivateKeys.spkiToSsh(p.content) ?: return Item.Skipped(file, Skip.UNSUPPORTED)
                return Item.PublicKey(file, blob, "")
            }
            return Item.Skipped(file, Skip.NO_KEY)
        }
        return Item.Skipped(file, if (keystoreName) Skip.CORRUPT else Skip.NO_KEY)
    }

    private fun utf8(b: ByteArray): String? = runCatching {
        val s = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(b)).toString()
        if (s.any { it == '\u0000' }) null else s
    }.getOrNull()

    /** An X.509 certificate (DER): SHA-256 (colon hex), owner, validity; null when it is none. */
    fun cert(der: ByteArray): Cert? = runCatching {
        val c = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(der)) as X509Certificate
        val name = X500Name.getInstance(c.subjectX500Principal.encoded)
        val cn = name.getRDNs(BCStyle.CN).firstOrNull()?.first?.value?.let { IETFUtils.valueToString(it) }
        Cert(
            sha256 = colonHex(MessageDigest.getInstance("SHA-256").digest(c.encoded)),
            subject = c.subjectX500Principal.getName(X500Principal.RFC1779),
            cn = cn,
            notBefore = c.notBefore.toInstant().atZone(ZoneOffset.UTC).toLocalDate(),
            notAfter = c.notAfter.toInstant().atZone(ZoneOffset.UTC).toLocalDate(),
        )
    }.getOrNull()

    // ─── keystores ──────────────────────────────────────────────────

    class Alias(val name: String, val isKey: Boolean, val cert: Cert?)

    sealed class StoreOpen {
        data object Wrong : StoreOpen()
        class Ok(val aliases: List<Alias>) : StoreOpen()
    }

    /** Opens [item] with [password]: its aliases (keys first) with their certificates. */
    fun openKeystore(item: Item.Keystore, password: String): StoreOpen {
        val jks = item.jks
        if (jks != null) {
            if (!jks.checkStorePassword(password.toCharArray())) return StoreOpen.Wrong
            return StoreOpen.Ok(jks.entries.map { Alias(it.alias, it.isKey, it.certificates.firstOrNull()?.let(::cert)) }.sortedBy { !it.isKey })
        }
        val ks = pkcs12(item.file.bytes, password) ?: return StoreOpen.Wrong
        return StoreOpen.Ok(
            ks.aliases().toList().map { a ->
                Alias(a, ks.isKeyEntry(a), (ks.getCertificate(a) as? X509Certificate)?.encoded?.let(::cert))
            }.sortedBy { !it.isKey },
        )
    }

    /** Whether [password] opens the private key of [alias] (a certificate entry needs none). */
    fun keyPasswordOk(item: Item.Keystore, storePassword: String, alias: String, password: String): Boolean {
        val jks = item.jks
        if (jks != null) {
            val e = jks.entries.firstOrNull { it.alias == alias } ?: return false
            return !e.isKey || jks.checkKeyPassword(alias, password.toCharArray())
        }
        val ks = pkcs12(item.file.bytes, storePassword) ?: return false
        if (!ks.isKeyEntry(alias)) return true
        return runCatching { ks.getKey(alias, password.toCharArray()) != null }.getOrDefault(false)
    }

    private fun pkcs12(bytes: ByteArray, password: String): KeyStore? = runCatching {
        KeyStore.getInstance("PKCS12").apply { load(ByteArrayInputStream(bytes), password.toCharArray()) }
    }.getOrNull()

    // ─── pairs ──────────────────────────────────────────────────────

    /** One later entry (or a skipped file). */
    sealed class Candidate {
        abstract val files: List<KeyFile>

        class Keystore(val item: Item.Keystore) : Candidate() {
            override val files get() = listOf(item.file)
        }

        class PemKeystore(val item: Item.PemCertificate) : Candidate() {
            override val files get() = listOf(item.file)
        }

        /** A private key with its public key ([public] may be missing), or a public key alone. */
        class Ssh(val private: Item.PrivateKey?, val public: Item.PublicKey?) : Candidate() {
            override val files get() = listOfNotNull(private?.file, public?.file)
            val publicOnly get() = private == null
        }

        class Skipped(val item: Item.Skipped) : Candidate() {
            override val files get() = listOf(item.file)
        }
    }

    /** `id_ed25519` for `id_ed25519`, `id_ed25519.pub`, `deploy.key`, `deploy.pem`, `deploy.ppk`. */
    fun baseName(name: String): String {
        val ext = name.substringAfterLast('.', "").lowercase()
        return if (ext == "pub" || ext in PRIVATE_EXT || ext in KEYSTORE_EXT) name.substringBeforeLast('.') else name
    }

    /**
     * The later entries of [items] in the order of the files: a private key with the public key of the same key (or,
     * when its public key cannot be read before the passphrase, of the same file name) becomes one entry.
     */
    fun group(items: List<Item>): List<Candidate> {
        val publics = items.filterIsInstance<Item.PublicKey>()
        val used = HashSet<Item.PublicKey>()
        val pairOf = HashMap<Item.PrivateKey, Item.PublicKey>()
        val privates = items.filterIsInstance<Item.PrivateKey>()
        // first by the key itself, then by name for keys whose public part is still locked
        for (p in privates) {
            val blob = p.key.info.publicBlob ?: continue
            publics.firstOrNull { it !in used && it.blob.contentEquals(blob) }?.let { used += it; pairOf[p] = it }
        }
        for (p in privates) {
            if (p.key.info.publicBlob != null || pairOf.containsKey(p)) continue
            publics.firstOrNull { it !in used && baseName(it.file.name) == baseName(p.file.name) }?.let { used += it; pairOf[p] = it }
        }
        return items.mapNotNull { i ->
            when (i) {
                is Item.Keystore -> Candidate.Keystore(i)
                is Item.PemCertificate -> Candidate.PemKeystore(i)
                is Item.PrivateKey -> Candidate.Ssh(i, pairOf[i])
                is Item.PublicKey -> if (i in used) null else Candidate.Ssh(null, i)
                is Item.Skipped -> Candidate.Skipped(i)
            }
        }
    }

    // ─── the review ─────────────────────────────────────────────────

    enum class Status { READY, LOCKED, WRONG, KEY_WRONG, SKIPPED, DUPLICATE, PUBLIC_ONLY }

    /**
     * The review state of one [candidate]. [password]: the keystore password or the key's passphrase; [opened]: the
     * keystore's aliases once open; [unlocked]: the passphrase fits (or none is needed); [keySame]: the key password is
     * the keystore password; [keyOk]: the key password of [alias] fits.
     */
    data class Card(
        val candidate: Candidate,
        val include: Boolean = true,
        val password: String = "",
        val wrong: Boolean = false,
        val opened: List<Alias>? = null,
        val alias: String? = null,
        val keySame: Boolean = true,
        val keyPassword: String = "",
        val keyOk: Boolean = false,
        val keyWrong: Boolean = false,
        val unlocked: Boolean = false,
        val publicBlob: ByteArray? = null,
    ) {
        val needsPassphrase get() = when (val c = candidate) {
            is Candidate.Ssh -> c.private?.key?.info?.encrypted == true
            is Candidate.PemKeystore -> c.item.key?.info?.encrypted == true
            else -> false
        }
        val chosen: Alias? get() = opened?.firstOrNull { it.name == alias }

        /** The fingerprint the entry will carry (keystore: of the chosen alias' certificate); null while unknown. */
        val fingerprint: String?
            get() = when (val c = candidate) {
                is Candidate.Keystore -> chosen?.cert?.sha256
                is Candidate.PemKeystore -> c.item.certs.firstOrNull()?.sha256
                is Candidate.Ssh -> publicBlob?.let(VaultPrivateKeys::fingerprint)
                is Candidate.Skipped -> null
            }

        override fun equals(other: Any?) = other is Card && other.candidate === candidate && other.include == include && other.password == password &&
            other.wrong == wrong && other.opened === opened && other.alias == alias && other.keySame == keySame && other.keyPassword == keyPassword &&
            other.keyOk == keyOk && other.keyWrong == keyWrong && other.unlocked == unlocked && other.publicBlob.contentEqualsNullable(publicBlob)

        override fun hashCode() = System.identityHashCode(candidate) * 31 + password.hashCode()
    }

    private fun ByteArray?.contentEqualsNullable(o: ByteArray?) = if (this == null) o == null else o != null && contentEquals(o)

    /** The cards of the review; what needs no password is opened right away. */
    fun cards(candidates: List<Candidate>): List<Card> = candidates.map { c ->
        val card = Card(c)
        when (c) {
            is Candidate.Ssh -> {
                val priv = c.private
                when {
                    priv == null -> card.copy(unlocked = true, publicBlob = c.public?.blob)
                    !priv.key.info.encrypted -> when (val u = priv.key.unlock("")) {
                        is VaultPrivateKeys.Unlock.Ok -> card.copy(unlocked = true, publicBlob = u.publicBlob ?: c.public?.blob)
                        // an unencrypted key that does not read: damaged
                        else -> Card(Candidate.Skipped(Item.Skipped(priv.file, Skip.CORRUPT)), include = false)
                    }
                    else -> card.copy(publicBlob = priv.key.info.publicBlob ?: c.public?.blob)
                }
            }
            is Candidate.PemKeystore -> if (c.item.key?.info?.encrypted == true) card else card.copy(unlocked = true)
            is Candidate.Skipped -> card.copy(include = false)
            is Candidate.Keystore -> card
        }
    }

    /** „Entsperren“ / „Prüfen“: checks the card's password (keystore password or passphrase). Slow (KDF): off the main thread. */
    fun unlock(card: Card): Card = when (val c = card.candidate) {
        is Candidate.Keystore -> when (val o = openKeystore(c.item, card.password)) {
            StoreOpen.Wrong -> card.copy(wrong = true, opened = null)
            is StoreOpen.Ok -> {
                val alias = o.aliases.firstOrNull()?.name
                val opened = card.copy(wrong = false, opened = o.aliases, alias = alias, keySame = true, keyPassword = "", keyWrong = false)
                checkKey(opened)
            }
        }
        is Candidate.PemKeystore -> when (c.item.key?.unlock(card.password)) {
            is VaultPrivateKeys.Unlock.Ok -> card.copy(wrong = false, unlocked = true)
            else -> card.copy(wrong = true, unlocked = false)
        }
        is Candidate.Ssh -> when (val u = c.private?.key?.unlock(card.password)) {
            is VaultPrivateKeys.Unlock.Ok -> card.copy(wrong = false, unlocked = true, publicBlob = u.publicBlob ?: card.publicBlob)
            null -> card
            else -> card.copy(wrong = true, unlocked = false)
        }
        is Candidate.Skipped -> card
    }

    /** Another alias of an open keystore; its key password is checked again (as the keystore password first). */
    fun chooseAlias(card: Card, alias: String): Card = checkKey(card.copy(alias = alias, keySame = true, keyPassword = "", keyWrong = false))

    /** Checks the key password of the chosen alias: the keystore password while [Card.keySame], else [Card.keyPassword]. */
    fun checkKey(card: Card): Card {
        val c = card.candidate as? Candidate.Keystore ?: return card
        val alias = card.alias ?: return card.copy(keyOk = false)
        if (card.keySame) {
            val ok = keyPasswordOk(c.item, card.password, alias, card.password)
            // the keystore password does not open the key: its own field, with the error
            return if (ok) card.copy(keyOk = true, keyWrong = false) else card.copy(keySame = false, keyOk = false, keyWrong = true)
        }
        val ok = keyPasswordOk(c.item, card.password, alias, card.keyPassword)
        return card.copy(keyOk = ok, keyWrong = !ok)
    }

    /** Where a card stands; [duplicate]: its fingerprint is in the vault already (or earlier in the list). */
    fun status(card: Card, duplicate: Boolean): Status = when (val c = card.candidate) {
        is Candidate.Skipped -> Status.SKIPPED
        is Candidate.Keystore -> when {
            card.opened == null -> if (card.wrong) Status.WRONG else Status.LOCKED
            duplicate -> Status.DUPLICATE
            !card.keyOk -> Status.KEY_WRONG
            else -> Status.READY
        }
        is Candidate.PemKeystore -> when {
            !card.unlocked -> if (card.wrong) Status.WRONG else Status.LOCKED
            duplicate -> Status.DUPLICATE
            else -> Status.READY
        }
        is Candidate.Ssh -> when {
            !card.unlocked -> if (card.wrong) Status.WRONG else Status.LOCKED
            duplicate -> Status.DUPLICATE
            c.publicOnly -> Status.PUBLIC_ONLY
            else -> Status.READY
        }
    }

    /** The fingerprints in the vault already: the „Fingerprint“ extra fields of the API keys. */
    fun knownFingerprints(entries: List<EntryData>): Set<String> = entries.filter { it.type == VaultApiKey.TYPE }
        .flatMap { e -> e.custom.filter { it.name == FINGERPRINT || it.name == "Fingerabdruck" }.map { it.value.trim() } }
        .filter { it.isNotEmpty() }.toSet()

    /** Per card: a duplicate of the vault or of an earlier card. */
    fun duplicates(cards: List<Card>, known: Set<String>): List<Boolean> {
        val seen = HashSet(known)
        return cards.map { c ->
            val fp = c.fingerprint
            if (fp == null || c.candidate is Candidate.Skipped) false else !seen.add(fp)
        }
    }

    /** The statuses that go into the vault. */
    fun importable(s: Status) = s == Status.READY || s == Status.PUBLIC_ONLY

    /** „N Einträge importieren“ may be pressed: every chosen card is ready and there is at least one. */
    fun canImport(cards: List<Card>, known: Set<String>): Boolean {
        val dup = duplicates(cards, known)
        val chosen = cards.indices.filter { cards[it].include }.map { status(cards[it], dup[it]) }.filter { it != Status.SKIPPED && it != Status.DUPLICATE }
        return chosen.isNotEmpty() && chosen.all(::importable)
    }

    /** The entries of the chosen, ready cards (duplicates left out). */
    fun entries(cards: List<Card>, known: Set<String>): List<EntryData> {
        val dup = duplicates(cards, known)
        return cards.indices.filter { cards[it].include && importable(status(cards[it], dup[it])) }.mapNotNull { entry(cards[it]) }
    }

    // ─── the entries ────────────────────────────────────────────────

    /** The entry of a ready card. */
    fun entry(card: Card): EntryData? = when (val c = card.candidate) {
        is Candidate.Keystore -> card.chosen?.let { a ->
            keystoreEntry(c.item, a, card.password, if (card.keySame) null else card.keyPassword)
        }
        is Candidate.PemKeystore -> pemKeystoreEntry(c.item, if (card.needsPassphrase) card.password else null)
        is Candidate.Ssh -> sshEntry(c, card.publicBlob, if (card.needsPassphrase) card.password else null)
        is Candidate.Skipped -> null
    }

    fun keystoreEntry(item: Item.Keystore, alias: Alias, storePassword: String, keyPassword: String?): EntryData {
        val cert = alias.cert
        val fields = linkedMapOf(
            "preset" to VaultApiKey.PRESET_KEYSTORE,
            "secret" to Base64.getEncoder().encodeToString(item.file.bytes),
            "keyId" to alias.name,
            "envName" to ENV_NAME,
            FILE_NAME to item.file.name,
            FILE_SHA256 to item.file.sha256,
        )
        if (cert != null) {
            fields["created"] = cert.notBefore.toString()
            fields["expires"] = cert.notAfter.toString()
            fields["remind"] = REMIND
        }
        val custom = buildList {
            add(EntryData.CustomField(STORE_PASSWORD, storePassword, true))
            if (keyPassword != null && keyPassword != storePassword) add(EntryData.CustomField(KEY_PASSWORD, keyPassword, true))
            if (cert != null) add(EntryData.CustomField(FINGERPRINT, cert.sha256, false))
        }
        return EntryData(type = VaultApiKey.TYPE, title = baseName(item.file.name), fields = fields.filterValues { it.isNotEmpty() }, custom = custom)
    }

    fun pemKeystoreEntry(item: Item.PemCertificate, passphrase: String?): EntryData {
        val cert = item.certs.first()
        val fields = linkedMapOf(
            "preset" to VaultApiKey.PRESET_KEYSTORE,
            "secret" to item.text,
            "keyId" to cert.cn.orEmpty(),
            "created" to cert.notBefore.toString(),
            "expires" to cert.notAfter.toString(),
            "remind" to REMIND,
            FILE_NAME to item.file.name,
            FILE_SHA256 to item.file.sha256,
        )
        val custom = buildList {
            if (!passphrase.isNullOrEmpty()) add(EntryData.CustomField(KEY_PASSWORD, passphrase, true))
            add(EntryData.CustomField(FINGERPRINT, cert.sha256, false))
        }
        return EntryData(type = VaultApiKey.TYPE, title = baseName(item.file.name), fields = fields.filterValues { it.isNotEmpty() }, custom = custom)
    }

    fun sshEntry(c: Candidate.Ssh, publicBlob: ByteArray?, passphrase: String?): EntryData {
        val main = c.private?.file ?: c.public!!.file
        val pubLine = when {
            c.public != null && (publicBlob == null || c.public.blob.contentEquals(publicBlob)) -> VaultPrivateKeys.openSshLine(c.public.blob, c.public.comment)
            publicBlob != null -> VaultPrivateKeys.openSshLine(publicBlob, c.private?.key?.info?.comment.orEmpty())
            else -> ""
        }
        val blob = publicBlob ?: c.public?.blob
        val fields = linkedMapOf(
            "preset" to VaultApiKey.PRESET_SSH,
            "secret" to c.private?.text.orEmpty(),
            "keyId" to pubLine,
            FILE_NAME to main.name,
            FILE_SHA256 to main.sha256,
        )
        val custom = buildList {
            if (blob != null) add(EntryData.CustomField(FINGERPRINT, VaultPrivateKeys.fingerprint(blob), false))
            if (!passphrase.isNullOrEmpty()) add(EntryData.CustomField(PASSPHRASE, passphrase, true))
        }
        return EntryData(type = VaultApiKey.TYPE, title = baseName(main.name), fields = fields.filterValues { it.isNotEmpty() }, custom = custom)
    }

    // ─── the stored entry ───────────────────────────────────────────

    /** The file of a `keystore` entry: name, content, kind (`JKS`, `PKCS#12`, `PEM`) and whether `fileSha256` fits. */
    class Stored(val name: String, val bytes: ByteArray, val kind: String, val intact: Boolean?) {
        val ext get() = name.substringAfterLast('.', "").lowercase().ifEmpty { if (kind == "PEM") "pem" else if (kind == "JKS") "jks" else "p12" }
    }

    fun isKeystore(d: EntryData) = d.type == VaultApiKey.TYPE && d.field("preset") == VaultApiKey.PRESET_KEYSTORE

    fun custom(d: EntryData, name: String): String? = d.custom.firstOrNull { it.name == name }?.value

    /** The stored keystore file; null when the entry has none or its secret is no Base64 any more. */
    fun stored(d: EntryData): Stored? {
        if (!isKeystore(d)) return null
        val secret = d.field("secret")
        if (secret.isEmpty()) return null
        val pem = secret.trimStart().startsWith("-----BEGIN")
        val bytes = if (pem) secret.toByteArray(Charsets.UTF_8) else runCatching { Base64.getMimeDecoder().decode(secret.trim()) }.getOrNull() ?: return null
        val kind = when {
            pem -> "PEM"
            VaultJks.isJks(bytes) -> "JKS"
            else -> "PKCS#12"
        }
        val name = d.field(FILE_NAME).ifBlank { d.title.ifBlank { "keystore" } + "." + if (kind == "PEM") "pem" else if (kind == "JKS") "jks" else "p12" }
        return Stored(name, bytes, kind, intact(d, bytes))
    }

    /** Whether the secret still is the imported file (`fileSha256`); null without a checksum. */
    fun intact(d: EntryData, bytes: ByteArray = d.field("secret").toByteArray(Charsets.UTF_8)): Boolean? {
        val sha = d.field(FILE_SHA256).trim().lowercase()
        if (sha.isEmpty()) return null
        return hex(MessageDigest.getInstance("SHA-256").digest(bytes)) == sha
    }

    /**
     * Whether a signing key's secret is no longer the imported file: a keystore whose Base64 / text does not match
     * `fileSha256` (or no longer decodes), an SSH key whose private key text does not. False without a checksum.
     */
    fun integrityBroken(d: EntryData): Boolean {
        if (d.type != VaultApiKey.TYPE || d.field(FILE_SHA256).isBlank()) return false
        val secret = d.field("secret")
        return when (d.field("preset")) {
            VaultApiKey.PRESET_KEYSTORE -> secret.isNotEmpty() && stored(d)?.intact != true
            VaultApiKey.PRESET_SSH -> secret.isNotEmpty() && intact(d) == false
            else -> false
        }
    }

    /** The certificate of a stored keystore (alias in `keyId`; PKCS#12 with „Keystore-Passwort“); null when unreadable. */
    fun storedCert(d: EntryData): Cert? {
        val s = stored(d) ?: return null
        val alias = d.field("keyId")
        return when (s.kind) {
            "PEM" -> VaultPrivateKeys.pemBlocks(String(s.bytes, Charsets.UTF_8))?.firstOrNull { it.type == "CERTIFICATE" }?.let { cert(it.content) }
            "JKS" -> VaultJks.parse(s.bytes)?.entries?.let { es -> (es.firstOrNull { it.alias == alias } ?: es.firstOrNull())?.certificates?.firstOrNull() }?.let(::cert)
            else -> {
                val ks = pkcs12(s.bytes, custom(d, STORE_PASSWORD).orEmpty()) ?: return null
                val a = if (alias.isNotEmpty() && ks.containsAlias(alias)) alias else ks.aliases().toList().firstOrNull() ?: return null
                (ks.getCertificate(a) as? X509Certificate)?.encoded?.let(::cert)
            }
        }
    }

    /** „Privaten Schlüssel speichern“: original name, content with LF line ends (a PuTTY key as it is). */
    fun sshPrivateFile(d: EntryData): Pair<String, ByteArray>? {
        if (d.type != VaultApiKey.TYPE || d.field("preset") != VaultApiKey.PRESET_SSH) return null
        val secret = d.field("secret").takeIf { it.isNotBlank() } ?: return null
        val name = d.field(FILE_NAME).takeIf { it.isNotBlank() && !it.endsWith(".pub", true) } ?: d.title.ifBlank { "id_key" }
        val text = if (VaultPpk.looksLike(secret)) secret else lf(secret)
        return name to text.toByteArray(Charsets.UTF_8)
    }

    /** „.pub speichern“: the public key line with LF. */
    fun sshPublicFile(d: EntryData): Pair<String, ByteArray>? {
        if (d.type != VaultApiKey.TYPE || d.field("preset") != VaultApiKey.PRESET_SSH) return null
        val line = d.field("keyId").trim().takeIf { it.isNotEmpty() } ?: return null
        val base = baseName(d.field(FILE_NAME).ifBlank { d.title.ifBlank { "id_key" } })
        return "$base.pub" to (lf(line) + "\n").toByteArray(Charsets.UTF_8)
    }

    private fun lf(s: String) = s.replace("\r\n", "\n").replace('\r', '\n').trimEnd('\n').let { if (it.contains('\n') && !it.endsWith("\n")) it + "\n" else it }

    // ─── small helpers ──────────────────────────────────────────────

    fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }

    fun colonHex(b: ByteArray): String = b.joinToString(":") { "%02X".format(it) }

    /** „4F:1C:…:9B:22“: a long fingerprint shortened for the review. */
    fun shortFingerprint(fp: String): String = if (fp.length > 24 && fp.contains(':')) fp.take(5) + "…" + fp.takeLast(5) else if (fp.length > 24) fp.take(14) + "…" + fp.takeLast(4) else fp
}
