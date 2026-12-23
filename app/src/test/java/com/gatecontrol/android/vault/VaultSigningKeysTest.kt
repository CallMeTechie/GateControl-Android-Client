package com.gatecontrol.android.vault

import com.gatecontrol.android.vault.VaultSigningKeys.Candidate
import com.gatecontrol.android.vault.VaultSigningKeys.Item
import com.gatecontrol.android.vault.VaultSigningKeys.KeyFile
import com.gatecontrol.android.vault.VaultSigningKeys.Skip
import com.gatecontrol.android.vault.VaultSigningKeys.Status
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate
import java.util.Base64

/**
 * The signing key import: the JKS reader, PKCS#12, PEM / PKCS#8, OpenSSH, PuTTY (v2 and v3 with Argon2), the
 * passphrase checks, the pairs, the review and the mapping into [EntryData].
 *
 * The fixtures (resources `signing-keys/fixtures.txt`, Base64 per file) were made with ssh-keygen, openssl, puttygen and
 * keytool, are test keys only and all use the password „test123“ (`other_keypass.jks`: key password „test456“). The
 * expected fingerprints are those the tools printed.
 */
class VaultSigningKeysTest {

    private val pw = "test" + 123
    private val otherKeyPw = "test" + 456

    private val fixtures: Map<String, ByteArray> by lazy {
        val text = javaClass.classLoader!!.getResourceAsStream("signing-keys/fixtures.txt")!!.bufferedReader().readText()
        text.lines().filter { it.isNotBlank() && !it.startsWith("#") }.associate { l -> l.substringBefore(' ') to Base64.getDecoder().decode(l.substringAfter(' ')) }
    }

    private fun file(name: String, as_: String = name) = KeyFile(as_, fixtures.getValue(name))
    private fun read(name: String, as_: String = name) = VaultSigningKeys.read(file(name, as_))
    private fun pubBlob(name: String) = VaultPrivateKeys.parsePublicLine(String(fixtures.getValue(name)))!!.first

    // ─── JKS ────────────────────────────────────────────────────────

    @Test
    fun `jks - structure, store password by the integrity hash, key password by the key protector`() {
        val jks = VaultJks.parse(fixtures.getValue("upload.jks"))!!
        assertEquals(2, jks.version)
        assertEquals(listOf("upload"), jks.entries.map { it.alias })
        assertTrue(jks.entries.single().isKey)
        assertTrue(jks.checkStorePassword(pw.toCharArray()))
        assertFalse(jks.checkStorePassword("test124".toCharArray()))
        assertFalse(jks.checkStorePassword(CharArray(0)))
        assertTrue(jks.checkKeyPassword("upload", pw.toCharArray()))
        assertFalse(jks.checkKeyPassword("upload", "wrong".toCharArray()))
        assertFalse(jks.checkKeyPassword("nope", pw.toCharArray()))
    }

    @Test
    fun `jks - a key password other than the store password`() {
        val jks = VaultJks.parse(fixtures.getValue("other_keypass.jks"))!!
        assertTrue(jks.checkStorePassword(pw.toCharArray()))
        assertFalse(jks.checkKeyPassword("release", pw.toCharArray()))
        assertTrue(jks.checkKeyPassword("release", otherKeyPw.toCharArray()))
    }

    @Test
    fun `jks - the certificate as keytool lists it`() {
        val jks = VaultJks.parse(fixtures.getValue("upload.jks"))!!
        val cert = VaultSigningKeys.cert(jks.entries.single().certificates.first())!!
        assertEquals("BD:0A:1F:62:7A:AA:EC:E1:96:A5:28:52:95:8D:1D:D8:BE:CF:7C:ED:81:08:4F:AE:50:84:D5:B2:0E:80:3F:7C", cert.sha256)
        assertEquals(LocalDate.of(2026, 12, 1), cert.notBefore)
        assertEquals(LocalDate.of(2051, 12, 1), cert.notAfter)
        assertEquals("CN=Beispiel, O=Beispiel", cert.subject)
        assertEquals("Beispiel", cert.cn)
    }

    @Test
    fun `jks - damaged, JCEKS and two aliases`() {
        val bytes = fixtures.getValue("upload.jks")
        assertNull(VaultJks.parse(bytes.copyOf(bytes.size - 40)))
        assertEquals(Skip.CORRUPT, (VaultSigningKeys.read(KeyFile("release.jks", bytes.copyOf(bytes.size - 40))) as Item.Skipped).reason)
        assertEquals(Skip.UNSUPPORTED, (read("jceks_store.jks") as Item.Skipped).reason)
        val two = VaultJks.parse(fixtures.getValue("two_aliases.jks"))!!
        assertEquals(setOf("first", "second"), two.entries.map { it.alias }.toSet())
    }

    // ─── PKCS#12 ────────────────────────────────────────────────────

    @Test
    fun `pkcs12 - recognised by its content, also with the ending jks`() {
        val p12 = read("upload.p12") as Item.Keystore
        assertTrue(p12.pkcs12)
        val modern = read("modern.jks") as Item.Keystore
        assertTrue(modern.pkcs12)
        assertEquals(VaultSigningKeys.StoreOpen.Wrong, VaultSigningKeys.openKeystore(p12, "wrong"))
        val ok = VaultSigningKeys.openKeystore(p12, pw) as VaultSigningKeys.StoreOpen.Ok
        val alias = ok.aliases.single()
        assertEquals("upload", alias.name)
        assertTrue(alias.isKey)
        assertEquals("14:91:31:65:6D:09:64:25:53:B8:A9:A3:01:D5:3B:3C:B5:BC:7F:AD:FB:80:0C:2E:4B:1A:A2:DF:E2:69:4B:47", alias.cert!!.sha256)
        assertTrue(VaultSigningKeys.keyPasswordOk(p12, pw, "upload", pw))
        assertFalse(VaultSigningKeys.keyPasswordOk(p12, pw, "upload", "wrong"))
    }

    // ─── PEM, PKCS#8, OpenSSH ───────────────────────────────────────

    @Test
    fun `pem - traditional encrypted RSA key, passphrase checked, public key derived`() {
        val item = read("rsa_legacy_enc.key") as Item.PrivateKey
        assertEquals(VaultPrivateKeys.Format.PEM, item.key.info.format)
        assertTrue(item.key.info.encrypted)
        assertNull(item.key.info.publicBlob)
        assertEquals(VaultPrivateKeys.Unlock.Wrong, item.key.unlock("wrong"))
        assertEquals(VaultPrivateKeys.Unlock.Wrong, item.key.unlock(""))
        val ok = item.key.unlock(pw) as VaultPrivateKeys.Unlock.Ok
        assertEquals("ssh-rsa", VaultPrivateKeys.sshType(ok.publicBlob!!))
        assertEquals("SHA256:GuqzZo/R29pBHWr2IzEQehWcCVvU4wG3Lj1AvjOSjlc", VaultPrivateKeys.fingerprint(ok.publicBlob!!))
    }

    @Test
    fun `pkcs8 - encrypted Ed25519 (PBES2) and an unencrypted EC key`() {
        val enc = read("ed25519_pkcs8_enc.pem") as Item.PrivateKey
        assertEquals(VaultPrivateKeys.Format.PKCS8_ENCRYPTED, enc.key.info.format)
        assertTrue(enc.key.info.supported)
        assertEquals(VaultPrivateKeys.Unlock.Wrong, enc.key.unlock("test12"))
        val ok = enc.key.unlock(pw) as VaultPrivateKeys.Unlock.Ok
        assertEquals("ssh-ed25519", VaultPrivateKeys.sshType(ok.publicBlob!!))
        // the raw public key at the end of the blob = the one `openssl pkey -pubout` prints
        val spki = Base64.getDecoder().decode("MCowBQYDK2VwAyEACbfZSMF7+ROILVRIw8LgCGtZpbBwx/6kL6TnBBxOt9g=")
        assertArrayEquals(spki.copyOfRange(spki.size - 32, spki.size), ok.publicBlob!!.copyOfRange(ok.publicBlob!!.size - 32, ok.publicBlob!!.size))

        val plain = read("ec_pkcs8.key") as Item.PrivateKey
        assertFalse(plain.key.info.encrypted)
        assertEquals("SHA256:O3cIOI4CkoqKOZJtFLtPgBdvXM7CRh9rlt0igX6xTXE", VaultPrivateKeys.fingerprint(plain.key.info.publicBlob!!))
    }

    @Test
    fun `openssh - the public key readable before, the passphrase checked with bcrypt-pbkdf`() {
        val item = read("id_ed25519") as Item.PrivateKey
        assertEquals(VaultPrivateKeys.Format.OPENSSH, item.key.info.format)
        assertTrue(item.key.info.encrypted)
        assertArrayEquals(pubBlob("id_ed25519.pub"), item.key.info.publicBlob)
        assertEquals(VaultPrivateKeys.Unlock.Wrong, item.key.unlock("wrong"))
        assertTrue(item.key.unlock(pw) is VaultPrivateKeys.Unlock.Ok)
        assertEquals("SHA256:tW06Q4n1Pra+elTuWyWJsPZICLybAzwjZeYCq0Gve68", VaultPrivateKeys.fingerprint(item.key.info.publicBlob!!))

        val plain = read("id_ecdsa") as Item.PrivateKey
        assertFalse(plain.key.info.encrypted)
        assertTrue(plain.key.unlock("") is VaultPrivateKeys.Unlock.Ok)
    }

    @Test
    fun `pem - certificate with key, certificate alone, a public key line`() {
        val both = read("cert_and_key.pem") as Item.PemCertificate
        assertNotNull(both.key)
        assertEquals("Test", both.certs.single().cn)
        assertEquals("24:A9:F5:DC:14:F3:20:78:EB:F1:9F:64:9C:88:54:ED:F0:4D:7E:17:D4:DB:43:B4:8B:27:68:A0:78:D2:D4:45", both.certs.single().sha256)
        val only = read("cert_only.pem") as Item.PemCertificate
        assertNull(only.key)
        val pub = read("deploy.pub") as Item.PublicKey
        assertEquals("deploy", pub.comment)
        assertEquals("SHA256:hJzan+UEL/GzrBn355EVxmX/Wx2yiUNYXg646JfggR8", VaultPrivateKeys.fingerprint(pub.blob))
    }

    // ─── PuTTY ──────────────────────────────────────────────────────

    @Test
    fun `ppk - version 3 with Argon2id, version 2, unencrypted`() {
        val v3 = read("putty_v3_enc.ppk") as Item.PrivateKey
        assertEquals(VaultPrivateKeys.Format.PPK, v3.key.info.format)
        assertTrue(v3.key.info.encrypted)
        assertArrayEquals(pubBlob("id_ecdsa.pub"), v3.key.info.publicBlob)
        assertEquals("test-ecdsa", v3.key.info.comment)
        assertEquals(VaultPrivateKeys.Unlock.Wrong, v3.key.unlock("wrong"))
        assertTrue(v3.key.unlock(pw) is VaultPrivateKeys.Unlock.Ok)

        val v2 = read("putty_v2_enc.ppk") as Item.PrivateKey
        assertEquals(VaultPrivateKeys.Unlock.Wrong, v2.key.unlock("wrong"))
        assertTrue(v2.key.unlock(pw) is VaultPrivateKeys.Unlock.Ok)

        val plain = read("putty_v3_plain.ppk") as Item.PrivateKey
        assertFalse(plain.key.info.encrypted)
        assertTrue(plain.key.unlock("") is VaultPrivateKeys.Unlock.Ok)

        val ed = read("putty_ed25519_v3_enc.ppk") as Item.PrivateKey
        assertTrue(ed.key.unlock(pw) is VaultPrivateKeys.Unlock.Ok)
        assertEquals("SHA256:fQ+gnNc9AXS8dUfLZrFRr0WatuDOtMpWD563ft79Hjs", VaultPrivateKeys.fingerprint(ed.key.info.publicBlob!!))
    }

    @Test
    fun `ppk - a changed MAC is damaged, not a wrong passphrase that could pass`() {
        val text = String(fixtures.getValue("putty_v3_plain.ppk"))
        val mac = text.lines().first { it.startsWith("Private-MAC:") }
        val bad = text.replace(mac, "Private-MAC: " + "0".repeat(64))
        val card = VaultSigningKeys.cards(VaultSigningKeys.group(listOf(VaultSigningKeys.read(KeyFile("bad.ppk", bad.toByteArray()))))).single()
        assertEquals(Status.SKIPPED, VaultSigningKeys.status(card, false))
    }

    // ─── recognition ────────────────────────────────────────────────

    @Test
    fun `recognition - too big, no key, empty, a damaged pem`() {
        assertEquals(Skip.TOO_BIG, (VaultSigningKeys.read(KeyFile("big-store.jks", ByteArray(VaultSigningKeys.MAX_BYTES + 1))) as Item.Skipped).reason)
        assertEquals(Skip.TOO_BIG, (VaultSigningKeys.read(KeyFile("big.jks", ByteArray(10), size = 48_000)) as Item.Skipped).reason)
        assertEquals(Skip.NO_KEY, (VaultSigningKeys.read(KeyFile("notizen.txt", "Einkaufsliste\nMilch".toByteArray())) as Item.Skipped).reason)
        assertEquals(Skip.NO_KEY, (VaultSigningKeys.read(KeyFile("leer.key", ByteArray(0))) as Item.Skipped).reason)
        assertEquals(Skip.CORRUPT, (VaultSigningKeys.read(KeyFile("x.pem", "-----BEGIN PRIVATE KEY-----\n@@@\n-----END PRIVATE KEY-----\n".toByteArray())) as Item.Skipped).reason)
        assertEquals(Skip.CORRUPT, (VaultSigningKeys.read(KeyFile("rechnung.keystore", byteArrayOf(1, 2, 3, 4, 0, 9))) as Item.Skipped).reason)
        assertEquals(Skip.NO_KEY, (VaultSigningKeys.read(KeyFile("bild.png", byteArrayOf(1, 2, 3, 4, 0, 9))) as Item.Skipped).reason)
    }

    // ─── pairs ──────────────────────────────────────────────────────

    @Test
    fun `pairs - by the public key, a pub alone, a PuTTY key with its pub, by name when the key is locked`() {
        val items = listOf(
            read("id_ed25519"), read("deploy.pub"), read("putty_v3_enc.ppk", "server.ppk"), read("id_ed25519.pub", "other-name.pub"),
            read("id_ecdsa.pub"), read("rsa_legacy_enc.key", "signer.key"), read("deploy.pub", "signer.pub"),
        )
        val c = VaultSigningKeys.group(items)
        assertEquals(4, c.size)
        val first = c[0] as Candidate.Ssh
        assertEquals("id_ed25519", first.private!!.file.name)
        assertEquals("other-name.pub", first.public!!.file.name)
        val second = c[1] as Candidate.Ssh
        assertTrue(second.publicOnly)
        assertEquals("deploy.pub", second.public!!.file.name)
        val third = c[2] as Candidate.Ssh
        assertEquals("server.ppk", third.private!!.file.name)
        assertEquals("id_ecdsa.pub", third.public!!.file.name)
        // an encrypted PEM key shows its public key only after the passphrase: paired by the file name
        val fourth = c[3] as Candidate.Ssh
        assertEquals("signer.pub", fourth.public!!.file.name)
        assertEquals("id_ed25519", VaultSigningKeys.baseName("id_ed25519.pub"))
        assertEquals("deploy", VaultSigningKeys.baseName("deploy.key"))
        assertEquals("upload-keystore", VaultSigningKeys.baseName("upload-keystore.jks"))
    }

    // ─── the review ─────────────────────────────────────────────────

    @Test
    fun `review - keystore locked, wrong password, then ready with the key password as the store password`() {
        val cards = VaultSigningKeys.cards(VaultSigningKeys.group(listOf(read("upload.jks", "upload-keystore.jks"))))
        var card = cards.single()
        assertEquals(Status.LOCKED, VaultSigningKeys.status(card, false))
        assertFalse(VaultSigningKeys.canImport(listOf(card), emptySet()))
        card = VaultSigningKeys.unlock(card.copy(password = "wrong"))
        assertEquals(Status.WRONG, VaultSigningKeys.status(card, false))
        card = VaultSigningKeys.unlock(card.copy(password = pw))
        assertEquals("upload", card.alias)
        assertTrue(card.keySame)
        assertEquals(Status.READY, VaultSigningKeys.status(card, false))
        assertTrue(VaultSigningKeys.canImport(listOf(card), emptySet()))
        val e = VaultSigningKeys.entries(listOf(card), emptySet()).single()
        assertEquals(VaultApiKey.PRESET_KEYSTORE, e.field("preset"))
        assertEquals("upload-keystore", e.title)
        assertEquals("upload", e.field("keyId"))
        assertArrayEquals(fixtures.getValue("upload.jks"), Base64.getDecoder().decode(e.field("secret")))
        assertFalse(e.field("secret").contains('\n'))
        assertEquals("2026-12-01", e.field("created"))
        assertEquals("2051-12-01", e.field("expires"))
        assertEquals("30", e.field("remind"))
        assertEquals("KEYSTORE_BASE64", e.field("envName"))
        assertEquals("upload-keystore.jks", e.field("fileName"))
        assertEquals(64, e.field("fileSha256").length)
        assertEquals(listOf("Keystore-Passwort" to true, "Fingerprint" to false), e.custom.map { it.name to it.secret })
        assertEquals(pw, e.custom[0].value)
    }

    @Test
    fun `review - another key password gets its own field with the error until it fits`() {
        var card = VaultSigningKeys.cards(VaultSigningKeys.group(listOf(read("other_keypass.jks")))).single()
        card = VaultSigningKeys.unlock(card.copy(password = pw))
        assertFalse(card.keySame)
        assertTrue(card.keyWrong)
        assertEquals(Status.KEY_WRONG, VaultSigningKeys.status(card, false))
        card = VaultSigningKeys.checkKey(card.copy(keyPassword = "nope"))
        assertTrue(card.keyWrong)
        card = VaultSigningKeys.checkKey(card.copy(keyPassword = otherKeyPw))
        assertEquals(Status.READY, VaultSigningKeys.status(card, false))
        val e = VaultSigningKeys.entry(card)!!
        assertEquals(listOf("Keystore-Passwort", "Key-Passwort", "Fingerprint"), e.custom.map { it.name })
        assertEquals(otherKeyPw, e.custom[1].value)
        assertEquals("2027-01-15", e.field("expires"))
    }

    @Test
    fun `review - two aliases, one entry with the chosen alias`() {
        var card = VaultSigningKeys.unlock(VaultSigningKeys.cards(VaultSigningKeys.group(listOf(read("two_aliases.jks")))).single().copy(password = pw))
        assertEquals(2, card.opened?.size)
        val other = card.opened!!.first { it.name != card.alias }.name
        card = VaultSigningKeys.chooseAlias(card, other)
        assertEquals(Status.READY, VaultSigningKeys.status(card, false))
        assertEquals(other, VaultSigningKeys.entry(card)!!.field("keyId"))
    }

    @Test
    fun `review - ssh pair with passphrase, a pub alone, skipped files stay, the button counts`() {
        val items = listOf(read("id_ed25519"), read("id_ed25519.pub"), read("deploy.pub"), VaultSigningKeys.read(KeyFile("notizen.txt", "nichts".toByteArray())))
        var cards = VaultSigningKeys.cards(VaultSigningKeys.group(items))
        assertEquals(3, cards.size)
        assertEquals(listOf(Status.LOCKED, Status.PUBLIC_ONLY, Status.SKIPPED), cards.map { VaultSigningKeys.status(it, false) })
        assertFalse(VaultSigningKeys.canImport(cards, emptySet()))
        // a wrong passphrase: the error at the field
        val wrong = VaultSigningKeys.unlock(cards[0].copy(password = "falsch"))
        assertEquals(Status.WRONG, VaultSigningKeys.status(wrong, false))
        // deselected: the rest can go
        assertTrue(VaultSigningKeys.canImport(cards.toMutableList().also { it[0] = wrong.copy(include = false) }, emptySet()))
        cards = cards.toMutableList().also { it[0] = VaultSigningKeys.unlock(it[0].copy(password = pw)) }
        assertTrue(VaultSigningKeys.canImport(cards, emptySet()))
        val entries = VaultSigningKeys.entries(cards, emptySet())
        assertEquals(2, entries.size)
        val pair = entries[0]
        assertEquals(VaultApiKey.PRESET_SSH, pair.field("preset"))
        assertEquals("id_ed25519", pair.title)
        assertEquals(String(fixtures.getValue("id_ed25519")), pair.field("secret"))
        assertEquals(String(fixtures.getValue("id_ed25519.pub")).trim(), pair.field("keyId"))
        assertEquals("id_ed25519", pair.field("fileName"))
        assertEquals(listOf(EntryData.CustomField("Fingerprint", "SHA256:tW06Q4n1Pra+elTuWyWJsPZICLybAzwjZeYCq0Gve68", false), EntryData.CustomField("Passphrase", pw, true)), pair.custom)
        val pubOnly = entries[1]
        assertEquals("deploy", pubOnly.title)
        assertEquals("", pubOnly.field("secret"))
        assertEquals(String(fixtures.getValue("deploy.pub")).trim(), pubOnly.field("keyId"))
        assertEquals(listOf("Fingerprint"), pubOnly.custom.map { it.name })
    }

    @Test
    fun `review - PuTTY key and encrypted PEM keep their original text, the PEM's public key is derived`() {
        var cards = VaultSigningKeys.cards(VaultSigningKeys.group(listOf(read("putty_v3_enc.ppk"), read("rsa_legacy_enc.key"))))
        cards = cards.map { VaultSigningKeys.unlock(it.copy(password = pw)) }
        val (ppk, pem) = VaultSigningKeys.entries(cards, emptySet())
        assertEquals(String(fixtures.getValue("putty_v3_enc.ppk")), ppk.field("secret"))
        assertTrue(ppk.field("keyId").startsWith("ecdsa-sha2-nistp256 AAAA"))
        assertTrue(ppk.field("keyId").endsWith(" test-ecdsa"))
        assertEquals("SHA256:+5PfgD5MzSbFkh4hJbGQTfSVQcep61yJxFXinMHsCRg", ppk.custom.first { it.name == "Fingerprint" }.value)
        assertEquals(String(fixtures.getValue("rsa_legacy_enc.key")), pem.field("secret"))
        assertTrue(pem.field("keyId").startsWith("ssh-rsa AAAA"))
        assertEquals("SHA256:GuqzZo/R29pBHWr2IzEQehWcCVvU4wG3Lj1AvjOSjlc", pem.custom.first { it.name == "Fingerprint" }.value)
    }

    @Test
    fun `review - a PEM with certificate becomes a keystore entry with its text`() {
        val card = VaultSigningKeys.cards(VaultSigningKeys.group(listOf(read("cert_and_key.pem", "server.pem")))).single()
        assertEquals(Status.READY, VaultSigningKeys.status(card, false))
        val e = VaultSigningKeys.entry(card)!!
        assertEquals(VaultApiKey.PRESET_KEYSTORE, e.field("preset"))
        assertEquals(String(fixtures.getValue("cert_and_key.pem")), e.field("secret"))
        assertEquals("Test", e.field("keyId"))
        assertEquals("", e.field("envName"))
        assertEquals("30", e.field("remind"))
        assertEquals(listOf("Fingerprint"), e.custom.map { it.name })
    }

    @Test
    fun `review - duplicates of the vault and within the files are skipped`() {
        val existing = listOf(
            EntryData(type = VaultApiKey.TYPE, title = "alt", fields = mapOf("preset" to "ssh"), custom = listOf(EntryData.CustomField("Fingerprint", "SHA256:hJzan+UEL/GzrBn355EVxmX/Wx2yiUNYXg646JfggR8", false))),
            EntryData(type = "login", title = "x", custom = listOf(EntryData.CustomField("Fingerprint", "SHA256:+5PfgD5MzSbFkh4hJbGQTfSVQcep61yJxFXinMHsCRg", false))),
        )
        val known = VaultSigningKeys.knownFingerprints(existing)
        assertEquals(1, known.size)
        val cards = VaultSigningKeys.cards(VaultSigningKeys.group(listOf(read("deploy.pub"), read("id_ecdsa.pub"), read("id_ecdsa.pub", "copy.pub"))))
        val dup = VaultSigningKeys.duplicates(cards, known)
        assertEquals(listOf(true, false, true), dup)
        assertEquals(Status.DUPLICATE, VaultSigningKeys.status(cards[0], dup[0]))
        assertTrue(VaultSigningKeys.canImport(cards, known))
        assertEquals(1, VaultSigningKeys.entries(cards, known).size)
    }

    // ─── the stored entry ───────────────────────────────────────────

    @Test
    fun `stored - the file back from the entry, its certificate, the checksum warning, JSON round trip`() {
        val card = VaultSigningKeys.unlock(VaultSigningKeys.cards(VaultSigningKeys.group(listOf(read("upload.p12", "upload.p12")))).single().copy(password = pw))
        val e = EntryData.fromJson(VaultSigningKeys.entry(card)!!.toJson())!!
        assertEquals(VaultApiKey.PRESET_KEYSTORE, VaultApiKey.preset(e))
        val stored = VaultSigningKeys.stored(e)!!
        assertEquals("upload.p12", stored.name)
        assertEquals("PKCS#12", stored.kind)
        assertEquals("p12", stored.ext)
        assertArrayEquals(fixtures.getValue("upload.p12"), stored.bytes)
        assertEquals(true, stored.intact)
        assertFalse(VaultSigningKeys.integrityBroken(e))
        assertEquals("CN=Beispiel, O=Beispiel", VaultSigningKeys.storedCert(e)!!.subject)
        // somebody changed the Base64 in the portal
        val changed = e.copy(fields = e.fields + ("secret" to Base64.getEncoder().encodeToString(fixtures.getValue("upload.jks"))))
        assertTrue(VaultSigningKeys.integrityBroken(changed))
        assertTrue(VaultSigningKeys.integrityBroken(e.copy(fields = e.fields + ("secret" to "kein base64 !"))))

        val jksCard = VaultSigningKeys.unlock(VaultSigningKeys.cards(VaultSigningKeys.group(listOf(read("upload.jks")))).single().copy(password = pw))
        val jks = VaultSigningKeys.entry(jksCard)!!
        assertEquals("JKS", VaultSigningKeys.stored(jks)!!.kind)
        assertEquals(LocalDate.of(2051, 12, 1), VaultSigningKeys.storedCert(jks)!!.notAfter)
        // the expiry reminder of API keys takes it
        assertEquals(30, VaultApiKey.expiry(jks, LocalDate.of(2051, 11, 20))!!.remind)
        assertTrue(VaultApiKey.expiry(jks, LocalDate.of(2051, 11, 20))!!.reminds)
    }

    @Test
    fun `stored - ssh files to save with their names and LF line ends`() {
        val cards = VaultSigningKeys.cards(VaultSigningKeys.group(listOf(read("id_ecdsa"), read("id_ecdsa.pub")))).single()
        val e = VaultSigningKeys.entry(cards)!!
        val (privName, priv) = VaultSigningKeys.sshPrivateFile(e)!!
        assertEquals("id_ecdsa", privName)
        assertArrayEquals(fixtures.getValue("id_ecdsa"), priv)
        val (pubName, pub) = VaultSigningKeys.sshPublicFile(e)!!
        assertEquals("id_ecdsa.pub", pubName)
        assertEquals(String(fixtures.getValue("id_ecdsa.pub")).trim() + "\n", String(pub))
        // CRLF from another system: saved with LF
        val crlf = e.copy(fields = e.fields + ("secret" to String(fixtures.getValue("id_ecdsa")).replace("\n", "\r\n")))
        assertFalse(String(VaultSigningKeys.sshPrivateFile(crlf)!!.second).contains('\r'))
        assertTrue(VaultSigningKeys.integrityBroken(crlf))
        assertFalse(VaultSigningKeys.integrityBroken(e))
        // a PuTTY key is saved as it is
        val ppk = VaultSigningKeys.entry(VaultSigningKeys.unlock(VaultSigningKeys.cards(VaultSigningKeys.group(listOf(read("putty_v3_plain.ppk")))).single()))!!
        assertEquals("putty_v3_plain.ppk", VaultSigningKeys.sshPrivateFile(ppk)!!.first)
        assertEquals("putty_v3_plain.pub", VaultSigningKeys.sshPublicFile(ppk)!!.first)
    }

    @Test
    fun `templates - keystore is known but only comes from a file`() {
        assertTrue(VaultApiKey.PRESET_KEYSTORE in VaultApiKey.PRESETS)
        assertFalse(VaultApiKey.PRESET_KEYSTORE in VaultApiKey.PICKABLE)
        assertEquals(VaultApiKey.PRESET_KEYSTORE, VaultApiKey.preset(EntryData(type = "apikey", title = "", fields = mapOf("preset" to "keystore"))))
    }
}
