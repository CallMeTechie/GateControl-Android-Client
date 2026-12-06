package com.gatecontrol.android.vault

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.LocalDate

/**
 * The entry type „API-Key / Secret“: prefix recognition, expiry reminder, copy as environment variables, the scan of
 * a note, the import, the read-only fallback for unknown types and that autofill never offers an API key.
 *
 * No real keys: every key-like value is put together at run time from harmless parts (secret scanners stay quiet).
 */
class VaultApiKeyTest {

    // ─── dummies, assembled at run time ─────────────────────────────

    private fun rep(s: String, n: Int) = s.repeat(n)
    private val ghClassic = "gh" + "p_" + rep("Ab1Cd2Ef3G", 4)
    private val ghFine = "github" + "_pat_" + rep("11Ab2Cd3Ef_", 3)
    private val ghOauth = "gh" + "o_" + rep("Zz9Yy8Xx7W", 3)
    private val awsId = "AK" + "IA" + rep("TESTONLY", 2)
    private val awsTemp = "AS" + "IA" + rep("TESTONLY", 2)
    private val stripeTest = "sk_" + "test_" + rep("Dummy1234", 3)
    private val stripeLive = "sk_" + "live_" + rep("Dummy1234", 3)
    private val gitlab = "gl" + "pat-" + rep("dummy-12345_", 2)
    private val slackBot = "xo" + "xb-" + rep("1234-dummy-", 2)
    private val slackUser = "xo" + "xp-" + rep("1234-dummy-", 2)
    private val pem = "-----BEGIN " + "OPENSSH PRIVATE" + " KEY-----\n" + rep("QUJD", 10) + "\n" + rep("REVG", 10) + "\n-----END " + "OPENSSH PRIVATE" + " KEY-----"

    private val today: LocalDate = LocalDate.of(2026, 12, 5)

    private fun key(vararg f: Pair<String, String>, title: String = "K") = EntryData(type = VaultApiKey.TYPE, title = title, fields = f.toMap())

    private fun entry(id: String, d: EntryData, trashed: Boolean = false) = Entry(id, "v1", 1, trashed, null, null, null, null, d)

    // ─── recognition ────────────────────────────────────────────────

    @Test
    fun `prefixes - known keys are recognised, ordinary text not`() {
        assertEquals(VaultApiKey.Kind.GITHUB_CLASSIC, VaultApiKey.detect(ghClassic))
        assertEquals(VaultApiKey.Kind.GITHUB_FINE, VaultApiKey.detect(ghFine))
        assertEquals(VaultApiKey.Kind.GITHUB_OAUTH, VaultApiKey.detect(ghOauth))
        assertEquals(VaultApiKey.Kind.AWS_KEY_ID, VaultApiKey.detect(awsId))
        assertEquals(VaultApiKey.Kind.AWS_TEMP_KEY_ID, VaultApiKey.detect(awsTemp))
        assertEquals(VaultApiKey.Kind.STRIPE_TEST, VaultApiKey.detect(stripeTest))
        assertEquals(VaultApiKey.Kind.STRIPE_LIVE, VaultApiKey.detect(stripeLive))
        assertEquals(VaultApiKey.Kind.GITLAB, VaultApiKey.detect(gitlab))
        assertEquals(VaultApiKey.Kind.SLACK_BOT, VaultApiKey.detect(slackBot))
        assertEquals(VaultApiKey.Kind.SLACK_USER, VaultApiKey.detect(slackUser))
        assertEquals(VaultApiKey.Kind.PRIVATE_KEY, VaultApiKey.detect(pem))
        // pasted with spaces around: still recognised
        assertEquals(VaultApiKey.Kind.GITHUB_CLASSIC, VaultApiKey.detect("  $ghClassic\n"))
        // the prefix alone, too short, other text
        assertNull(VaultApiKey.detect("gh" + "p_"))
        assertNull(VaultApiKey.detect("gh" + "p_abc"))
        assertNull(VaultApiKey.detect("AK" + "IA123"))
        assertNull(VaultApiKey.detect("Mein Passwort"))
        assertNull(VaultApiKey.detect(""))
        // what each suggests
        assertEquals("GitHub", VaultApiKey.Kind.GITHUB_CLASSIC.service)
        assertEquals(VaultApiKey.PRESET_AWS, VaultApiKey.Kind.AWS_KEY_ID.preset)
        assertEquals("test", VaultApiKey.Kind.STRIPE_TEST.environment)
        assertEquals("production", VaultApiKey.Kind.STRIPE_LIVE.environment)
        assertEquals(VaultApiKey.PRESET_SSH, VaultApiKey.Kind.PRIVATE_KEY.preset)
        // as client-core / the portal: gho_ is a GitHub token too
        assertEquals(VaultApiKey.PRESET_GITHUB, VaultApiKey.Kind.GITHUB_OAUTH.preset)
        // minimum lengths as the reference: Stripe and Slack from 10 characters after the prefix
        assertEquals(VaultApiKey.Kind.STRIPE_LIVE, VaultApiKey.detect("sk_" + "live_" + rep("Ab1", 3) + "C"))
        assertNull(VaultApiKey.detect("sk_" + "live_" + rep("Ab1", 3)))
        assertEquals(VaultApiKey.Kind.STRIPE_TEST, VaultApiKey.detect("sk_" + "test_" + rep("Ab1", 3) + "C"))
        assertEquals(VaultApiKey.Kind.SLACK_BOT, VaultApiKey.detect("xo" + "xb-" + rep("12-ab", 2)))
        assertNull(VaultApiKey.detect("xo" + "xb-" + rep("12-ab", 2).drop(1)))
        assertEquals(VaultApiKey.Kind.SLACK_USER, VaultApiKey.detect("xo" + "xp-" + rep("12-ab", 2)))
        assertTrue(VaultApiKey.isKeyIdKind(VaultApiKey.detect(awsId)))
        assertFalse(VaultApiKey.isKeyIdKind(VaultApiKey.detect(ghClassic)))
    }

    // ─── expiry ─────────────────────────────────────────────────────

    @Test
    fun `expiry - soon within the reminder, expired, reminder off, default 14 days`() {
        val soon = VaultApiKey.expiry(key("expires" to "2026-12-14"), today)!!
        assertEquals(9, soon.days)
        assertTrue(soon.soon && soon.reminds && !soon.expired)
        val later = VaultApiKey.expiry(key("expires" to "2026-12-20"), today)!!
        assertFalse(later.reminds)
        assertTrue(VaultApiKey.expiry(key("expires" to "2026-12-20", "remind" to "30"), today)!!.reminds)
        val past = VaultApiKey.expiry(key("expires" to "2026-12-01"), today)!!
        assertEquals(-4, past.days)
        assertTrue(past.expired && past.reminds)
        // „Erinnerung ausschalten“: still expired, no longer reminded
        val off = VaultApiKey.expiry(key("expires" to "2026-12-01", "remind" to "0"), today)!!
        assertTrue(off.expired)
        assertFalse(off.reminds)
        assertEquals(0, VaultApiKey.expiry(key("expires" to "2026-12-05"), today)!!.days)
        assertNull(VaultApiKey.expiry(key(), today))
        assertNull(VaultApiKey.expiry(key("expires" to "bald"), today))
        // only API keys have an expiry
        assertNull(VaultApiKey.expiry(EntryData(type = "login", title = "x", fields = mapOf("expires" to "2026-12-06")), today))
        assertEquals(VaultApiKey.DEFAULT_REMIND, VaultApiKey.remindDays(key()))
    }

    @Test
    fun `expiry - the list's due entries, most overdue first, not trashed, not switched off`() {
        val list = listOf(
            entry("a", key("expires" to "2026-12-14", title = "AWS")),
            entry("b", key("expires" to "2026-12-01", title = "GitHub")),
            entry("c", key("expires" to "2026-12-18", title = "Wetter")),
            entry("d", key("expires" to "2027-06-01", title = "Fern")),
            entry("e", key("expires" to "2026-12-02", title = "Weg"), trashed = true),
            entry("f", key("expires" to "2026-12-02", "remind" to "0", title = "Aus")),
            entry("g", EntryData(type = "note", title = "Notiz")),
        )
        assertEquals(listOf("b", "a", "c"), VaultApiKey.dueEntries(list, today).map { it.id })
    }

    @Test
    fun `quick choices and rotation`() {
        assertEquals("2027-01-04", VaultApiKey.plus(today, "30d"))
        assertEquals("2027-03-05", VaultApiKey.plus(today, "90d"))
        assertEquals("2027-12-05", VaultApiKey.plus(today, "1y"))
        assertNull(VaultApiKey.plus(today, "never"))
        val d = key("secret" to "old", "expires" to "2026-12-01", "service" to "GitHub")
        val r = VaultApiKey.rotate(d, "new", "2027-03-05", today)
        assertEquals("new", r.field("secret"))
        assertEquals("2026-12-05", r.field("rotated"))
        assertEquals("2027-03-05", r.field("expires"))
        assertEquals("GitHub", r.field("service"))
        assertEquals("", VaultApiKey.rotate(d, "new", null, today).field("expires"))
    }

    // ─── copy as environment variables ─────────────────────────────

    @Test
    fun `environment variables - AWS pair, own name, quoting, none without a name`() {
        val aws = key("preset" to "aws", "keyId" to awsId, "secret" to "abc/DEF+123")
        assertEquals("AWS_ACCESS_KEY_ID=$awsId\nAWS_SECRET_ACCESS_KEY=abc/DEF+123", VaultApiKey.envVars(aws))
        val own = key("envName" to "DEPLOY_TOKEN", "secret" to "a b'c")
        assertEquals("DEPLOY_TOKEN='a b'\\''c'", VaultApiKey.envVars(own))
        // as client-core / the portal: standard names only for AWS; otherwise the entry's own name or nothing
        assertNull(VaultApiKey.envVars(key("preset" to "github-token", "secret" to ghClassic)))
        assertEquals("GH_TOKEN=$ghClassic", VaultApiKey.envVars(key("preset" to "github-token", "envName" to "GH_TOKEN", "secret" to ghClassic)))
        assertNull(VaultApiKey.envVars(key("preset" to "oauth", "keyId" to "id-1", "secret" to "s3")))
        assertEquals("API_KEY=s3", VaultApiKey.envVars(key("envName" to "API_KEY", "keyId" to "k1", "secret" to "s3")))
        assertEquals("AWS_ACCESS_KEY_ID=$awsId\nAWS_KEY=s3", VaultApiKey.envVars(key("preset" to "aws", "envName" to "AWS_KEY", "keyId" to awsId, "secret" to "s3")))
        assertEquals("AWS_ACCESS_KEY_ID=$awsId", VaultApiKey.envVars(key("preset" to "aws", "keyId" to awsId)))
        assertNull(VaultApiKey.envVars(key("envName" to "A" + rep("B", 128), "secret" to "s3")))
        assertNull(VaultApiKey.envVars(key("secret" to "s3")))
        assertNull(VaultApiKey.envVars(key("envName" to "X")))
        // an invalid name is not used
        assertNull(VaultApiKey.envVars(key("envName" to "1-BAD", "secret" to "s3")))
        assertTrue(VaultApiKey.envVars(key("preset" to "ssh", "envName" to "SSH_KEY", "secret" to pem))!!.startsWith("SSH_KEY='-----BEGIN"))
        assertEquals("AK" + "IA…ONLY", VaultApiKey.shortId(awsId))
        assertEquals("short", VaultApiKey.shortId("short"))
        assertEquals("ssh-ed25519", VaultApiKey.shortId("ssh-ed25519 AAAAdummy user@host"))
    }

    // ─── a note with keys ───────────────────────────────────────────

    @Test
    fun `note - keys by prefix and by label, the expiry line, the rest stays`() {
        val wx = "wx_" + rep("Qw3Er4Ty5", 2)
        val notes = "Build-Rechner\nGITHUB_TOKEN=$ghClassic\nWetter-API Key: $wx\nläuft ab 31.03.2027\nTelefon Support: +49 151 00000000\nPasswort: geheim12345678901"
        val found = VaultApiKey.scanNote(notes)
        assertEquals(2, found.size)
        with(found[0]) {
            assertEquals("GITHUB_TOKEN", title)
            assertEquals("GitHub", service)
            assertEquals("GITHUB_TOKEN", envName)
            assertEquals(ghClassic, secret)
            assertEquals(VaultApiKey.Kind.GITHUB_CLASSIC, kind)
        }
        with(found[1]) {
            assertEquals("Wetter-API Key", title)
            assertEquals("Wetter-API", service)
            assertEquals(wx, secret)
            assertEquals("2027-03-31", expires)
            assertNull(kind)
        }
        assertEquals("Build-Rechner\nTelefon Support: +49 151 00000000\nPasswort: geheim12345678901", VaultApiKey.noteWithout(notes, found))
        val e = found[0].toEntry()
        assertEquals(VaultApiKey.TYPE, e.type)
        assertEquals(VaultApiKey.PRESET_GITHUB, e.field("preset"))
        assertTrue(VaultApiKey.noteHasKeys(EntryData(type = "note", title = "n", notes = notes)))
        assertFalse(VaultApiKey.noteHasKeys(EntryData(type = "note", title = "n", notes = "Einkauf: Milch, Brot")))
        assertFalse(VaultApiKey.noteHasKeys(EntryData(type = "login", title = "n", notes = notes)))
    }

    @Test
    fun `note - a private key block and a key in the middle of a line`() {
        val notes = "Server A:\n$pem\nsonst nichts\nDer Bot nutzt $slackBot seit gestern"
        val found = VaultApiKey.scanNote(notes)
        assertEquals(2, found.size)
        assertEquals(VaultApiKey.Kind.PRIVATE_KEY, found[0].kind)
        assertEquals("Server A", found[0].title)
        assertEquals(pem, found[0].secret)
        assertEquals(VaultApiKey.PRESET_SSH, found[0].toEntry().field("preset"))
        assertEquals(slackBot, found[1].secret)
        assertEquals("Der Bot nutzt", found[1].title)
        assertEquals("sonst nichts", VaultApiKey.noteWithout(notes, found))
    }

    // ─── the JSON and the fallback ──────────────────────────────────

    @Test
    fun `api key JSON round trip keeps its fields and no password`() {
        val d = key("service" to "AWS", "secret" to "line1\nline2", "environment" to "production", "remind" to "0", title = "AWS Deploy")
        val back = EntryData.fromJson(d.toJson())!!
        assertEquals(d.fields, back.fields)
        assertTrue(back.known)
        assertEquals("", back.password)
        assertEquals("", back.username)
        assertTrue(VaultApiKey.TYPE in EntryData.TYPES)
        assertTrue(VaultApiKey.TYPE in VaultCrypto.ITEM_TYPES)
    }

    @Test
    fun `fallback - an unknown type is read with every field, not dropped`() {
        val d = EntryData.fromJson("""{"v":1,"type":"xyz","title":"Zukünftig","notes":"n","fields":{"feldA":"a","feldB":2,"feldC":true,"deep":{"x":1}},"custom":[{"name":"c","value":"v","secret":false}]}""")!!
        assertFalse(d.known)
        assertEquals("xyz", d.type)
        assertEquals(mapOf("feldA" to "a", "feldB" to "2", "feldC" to "true"), d.fields)
        assertEquals("n", d.notes)
        assertEquals(1, d.custom.size)
        // a known type keeps reading strings only, as before
        val login = EntryData.fromJson("""{"v":1,"type":"login","title":"x","fields":{"username":"u","n":2}}""")!!
        assertEquals(mapOf("username" to "u"), login.fields)
    }

    // ─── autofill ───────────────────────────────────────────────────

    @Test
    fun `autofill - never an API key, never an unknown type, even with a matching site and a password`() {
        val login = entry("l", EntryData(type = "login", title = "Shop", urls = listOf("https://shop.example.com"), fields = mapOf("username" to "u", "password" to "p")))
        val api = entry("a", EntryData(type = VaultApiKey.TYPE, title = "Shop API", urls = listOf("https://shop.example.com"), fields = mapOf("secret" to "s", "username" to "u", "password" to "p")))
        val unknown = entry("u", EntryData(type = "future", title = "Shop?", urls = listOf("https://shop.example.com"), fields = mapOf("username" to "u", "password" to "p")))
        val apiApp = entry("b", EntryData(type = VaultApiKey.TYPE, title = "App API", apps = listOf("com.example.app"), fields = mapOf("password" to "p")))
        val all = listOf(login, api, unknown, apiApp)
        assertEquals(listOf("l"), VaultMatch.matches(all, "com.android.chrome", "shop.example.com", web = true).map { it.id })
        assertEquals(emptyList<String>(), VaultMatch.matches(all, "com.example.app", null).map { it.id })
        assertTrue(VaultMatch.offered(login.data))
        assertFalse(VaultMatch.offered(api.data))
        assertFalse(VaultMatch.offered(unknown.data))
    }

    // ─── import ─────────────────────────────────────────────────────

    @Test
    fun `import - a Bitwarden SSH key becomes an API key with the SSH template`() {
        val json = """{"encrypted":false,"items":[
            {"type":5,"name":"Server","favorite":true,"notes":"n","sshKey":{"privateKey":${com.google.gson.JsonPrimitive(pem)},"publicKey":"ssh-ed25519 AAAAdummy","keyFingerprint":"SHA256:dummy"}},
            {"type":1,"name":"Login","login":{"username":"u","password":"p"}}]}"""
        val r = (VaultImport.parse(json) as VaultImport.Outcome.Ok).result
        assertEquals(2, r.entries.size)
        assertEquals(1, r.apiKeys)
        val k = r.entries[0]
        assertEquals(VaultApiKey.TYPE, k.type)
        assertEquals(VaultApiKey.PRESET_SSH, k.field("preset"))
        assertEquals(pem, k.field("secret"))
        // as client-core / the portal: the public key is the key ID, the fingerprint an extra field
        assertEquals("ssh-ed25519 AAAAdummy", k.field("keyId"))
        assertTrue(k.fav)
        assertEquals(listOf(EntryData.CustomField("Fingerprint", "SHA256:dummy", false)), k.custom)
    }

    @Test
    fun `import - Vault's own CSV export brings an API key back with its fields`() {
        fun cell(s: String) = "\"" + s.replace("\"", "\"\"") + "\""
        val fields = "service: AWS\nsecret: $pem\nkeyId: $awsId\nenvironment: production\nexpires: 2027-03-05\npreset: ssh\nurl: https://console.example.com\nRegion: eu-central-1"
        val csv = "\uFEFFvault,type,title,favorite,url,username,password,totp,notes,fields\r\n" +
            listOf("Team", "apikey", "'=Deploy", "1", "https://example.com", "", "", "", "Notiz", fields).joinToString(",") { cell(it) } + "\r\n" +
            listOf("Team", "login", "Shop", "", "https://shop.example.com", "u", "=p", "", "", "").joinToString(",") { cell(it) } + "\r\n" +
            listOf("Team", "note", "Zettel", "", "", "", "", "", "Text", "").joinToString(",") { cell(it) } + "\r\n"
        val r = (VaultImport.parse(csv) as VaultImport.Outcome.Ok).result
        assertEquals("Vault", r.source)
        assertEquals(3, r.entries.size)
        val k = r.entries[0]
        assertEquals(VaultApiKey.TYPE, k.type)
        // the formula escape comes off again
        assertEquals("=Deploy", k.title)
        assertTrue(k.fav)
        assertEquals("AWS", k.field("service"))
        assertEquals(pem, k.field("secret"))
        assertEquals(awsId, k.field("keyId"))
        assertEquals("production", k.field("environment"))
        assertEquals("2027-03-05", k.field("expires"))
        assertEquals(listOf("https://example.com", "https://console.example.com"), k.urls)
        assertEquals(listOf(EntryData.CustomField("Region", "eu-central-1", false)), k.custom)
        assertEquals("Notiz", k.notes)
        // a password stays exactly as it is (no escape there)
        assertEquals("=p", r.entries[1].password)
        assertEquals("note", r.entries[2].type)
    }

    @Test
    fun `generator - secrets as hex, base64url, characters`() {
        val hex = VaultGenerator.secret(VaultGenerator.SecretFormat.HEX, 32)
        assertEquals(64, hex.length)
        assertTrue(hex.all { it in "0123456789abcdef" })
        val b64 = VaultGenerator.secret(VaultGenerator.SecretFormat.BASE64URL, 32)
        assertEquals(43, b64.length)
        assertTrue(b64.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        assertEquals(20, VaultGenerator.secret(VaultGenerator.SecretFormat.CHARS, 20).length)
        assertEquals(16 * 2, VaultGenerator.secret(VaultGenerator.SecretFormat.HEX, 1).length)
        assertEquals(256, VaultGenerator.secretBits(VaultGenerator.SecretFormat.HEX, 32))
    }
}
