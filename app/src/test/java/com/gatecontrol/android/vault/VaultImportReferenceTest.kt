package com.gatecontrol.android.vault

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.security.SecureRandom

/**
 * Vault's own CSV export as client-core (`src/utils/vault.js` exportCsv / ownCsv) and the Vault plugin 1.6.0
 * (`ui/logic.js`) write and read it: the rows of the reference read back in, a round trip export → import of every
 * type, and the Bitwarden SSH key as the reference imports it.
 *
 * The app has no CSV export of its own; [referenceExport] is the reference's exportCsv, line by line, so the round
 * trip checks that the import reads exactly what the portal and the Windows client write.
 *
 * No real keys: every key-like value is put together at run time from random characters (secret scanners stay quiet).
 */
class VaultImportReferenceTest {

    // ─── dummies, made at run time ──────────────────────────────────

    private val random = SecureRandom()
    private val alnum = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
    private val upper = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
    private fun rnd(n: Int, set: String = alnum) = String(CharArray(n) { set[random.nextInt(set.length)] })
    private fun awsId() = "AK" + "IA" + rnd(16, upper)
    private fun plain() = rnd(40)
    private fun pem(label: String) = "-----" + "BEGIN " + label + "-----\n" + rnd(64) + "\n" + rnd(64) + "\n-----" + "END " + label + "-----"
    private fun sshPub() = "ssh-" + "ed25519 " + rnd(68)

    // ─── the reference's exportCsv (client-core / logic.js), ported line by line ──────

    private val exportColumns = listOf("vault", "type", "title", "favorite", "url", "username", "password", "totp", "notes", "fields")
    private val exportVerbatim = setOf("password", "totp")
    private val formulaStart = Regex("^[=+\\-@\t\r]")

    private fun csvCell(v: String, column: String): String {
        val s = if (column !in exportVerbatim && formulaStart.containsMatchIn(v)) "'$v" else v
        return "\"" + s.replace("\"", "\"\"") + "\""
    }

    /** client-core normalizeEntry keeps the fields sorted by key; the export walks them in that order. */
    private fun referenceExport(list: List<Pair<String, EntryData>>): String {
        val lines = mutableListOf(exportColumns.joinToString(","))
        for ((vaultName, d) in list) {
            val api = d.type == VaultApiKey.TYPE
            val own = if (api) listOf("keyId", "secret") else listOf("username", "password", "totp")
            val rest = mutableListOf<String>()
            d.fields.toSortedMap().forEach { (k, v) -> if (k !in own) rest += "$k: $v" }
            d.urls.drop(1).forEach { rest += "url: $it" }
            d.apps.forEach { rest += "app: $it" }
            d.custom.forEach { rest += "${it.name.ifEmpty { "field" }}: ${it.value}" }
            val row = listOf(
                vaultName, d.type, d.title, if (d.fav) "1" else "", d.urls.firstOrNull().orEmpty(),
                d.field(if (api) "keyId" else "username"), d.field(if (api) "secret" else "password"), if (api) "" else d.field("totp"),
                d.notes, rest.joinToString("\n"),
            )
            lines += row.mapIndexed { i, v -> csvCell(v, exportColumns[i]) }.joinToString(",")
        }
        return "﻿" + lines.joinToString("\r\n") + "\r\n"
    }

    private fun parse(text: String) = (VaultImport.parse(text) as VaultImport.Outcome.Ok).result

    // ─── rows as the reference writes them ──────────────────────────

    @Test
    fun `reference rows - an API key's secret and key ID come from the password and username columns`() {
        val secret = "=" + plain()
        val keyId = awsId()
        // exactly the row client-core / the portal write for the AWS key of client-core's test
        val text = "﻿vault,type,title,favorite,url,username,password,totp,notes,fields\r\n" +
            "\"Persönlich\",\"apikey\",\"AWS\",\"1\",\"https://console.example.test\",\"$keyId\",\"$secret\",\"\",\"n\"," +
            "\"environment: production\nexpires: 2027-03-05\npreset: aws\nscopes: s3:PutObject\nservice: AWS\nRegion: eu-central-1\"\r\n"
        val r = parse(text)
        assertEquals("Vault", r.source)
        assertEquals(1, r.apiKeys)
        assertEquals(
            EntryData(
                type = VaultApiKey.TYPE, title = "AWS", fav = true, notes = "n", urls = listOf("https://console.example.test"),
                fields = mapOf(
                    "environment" to "production", "expires" to "2027-03-05", "keyId" to keyId, "preset" to "aws",
                    "scopes" to "s3:PutObject", "secret" to secret, "service" to "AWS",
                ),
                custom = listOf(EntryData.CustomField("Region", "eu-central-1", false)),
            ),
            r.entries.single(),
        )
    }

    @Test
    fun `reference rows - a multi-line secret in the password column, the columns win over fields, formula escape off`() {
        val key = pem("OPENSSH PRIVATE KEY")
        val pub = sshPub()
        val old = plain()
        val text = "﻿vault,type,title,favorite,url,username,password,totp,notes,fields\r\n" +
            "\"Team\",\"apikey\",\"'=Server\",\"\",\"\",\"$pub\",\"$key\",\"\",\"\",\"preset: ssh\nsecret: $old\nkeyId: alt\nFingerprint: SHA256:dummy\"\r\n" +
            // an older row with the secret only in `fields` still comes in (no column value to win)
            "\"Team\",\"apikey\",\"Alt\",\"\",\"\",\"\",\"\",\"\",\"\",\"secret: $old\nkeyId: id-1\"\r\n"
        val r = parse(text)
        assertEquals(2, r.entries.size)
        val k = r.entries[0]
        assertEquals("=Server", k.title)
        assertEquals(key, k.field("secret"))
        assertEquals(pub, k.field("keyId"))
        assertEquals("ssh", k.field("preset"))
        assertEquals(listOf(EntryData.CustomField("Fingerprint", "SHA256:dummy", false)), k.custom)
        assertEquals(old, r.entries[1].field("secret"))
        assertEquals("id-1", r.entries[1].field("keyId"))
    }

    @Test
    fun `reference rows - a type this version does not know becomes a note with everything in its text`() {
        // client-core's test row, as it is
        val text = "﻿vault,type,title,favorite,url,username,password,totp,notes,fields\r\n" +
            "\"P\",\"spaceship\",\"Zukunft\",\"\",\"\",\"pilot\",\"warp-9\",\"\",\"Text\",\"antrieb: warp\"\r\n"
        val r = parse(text)
        val e = r.entries.single()
        assertEquals("note", e.type)
        assertEquals("Zukunft", e.title)
        assertEquals("Text\n\nantrieb: warp\nusername: pilot\npassword: warp-9", e.notes)
    }

    // ─── round trip ─────────────────────────────────────────────────

    @Test
    fun `round trip - every type comes back with its fields, the secret verbatim, other columns escaped`() {
        val secret = "=" + plain()
        val keyId = awsId()
        val list = listOf(
            "Persönlich" to EntryData(
                type = VaultApiKey.TYPE, title = "AWS", fav = true, notes = "n", urls = listOf("https://console.example.test"),
                fields = mapOf(
                    "service" to "AWS", "secret" to secret, "keyId" to keyId, "environment" to "production",
                    "expires" to "2027-03-05", "preset" to "aws", "scopes" to "s3:PutObject",
                ),
                custom = listOf(EntryData.CustomField("Region", "eu-central-1", false)),
            ),
            "Persönlich" to EntryData(
                type = VaultApiKey.TYPE, title = "Server", fields = mapOf("preset" to "ssh", "secret" to pem("OPENSSH PRIVATE KEY"), "keyId" to sshPub()),
                custom = listOf(EntryData.CustomField("Fingerprint", "SHA256:dummy", false)),
            ),
            "Persönlich" to EntryData(type = "card", title = "Karte", fields = mapOf("holder" to "A B", "number" to "0000 0000 0000 0000", "expiry" to "03/29", "cvc" to "000")),
            "Persönlich" to EntryData(type = "wifi", title = "WLAN", fields = mapOf("ssid" to "Gaeste", "password" to "wlan-pw", "security" to "WPA")),
            "Persönlich" to EntryData(type = "identity", title = "Ich", fields = mapOf("name" to "Test Person", "phone" to "+49 151 00000000", "address" to "Weg 1\n12345 Ort")),
            "Persönlich" to EntryData(
                type = "login", title = "+Login", urls = listOf("https://a.example.test", "https://b.example.test"), apps = listOf("com.example"),
                fields = mapOf("username" to "u", "password" to "=pw", "totp" to "JBSWY3DPEHPK3PXP"),
            ),
            "Team" to EntryData(type = "note", title = "Zettel", notes = "Zeile 1\nZeile 2"),
        )
        val text = referenceExport(list)
        assertTrue(text.startsWith("﻿vault,type,title,favorite,url,username,password,totp,notes,fields\r\n"))
        assertTrue(text.contains("\"$secret\""), "the secret is verbatim (no formula escape)")
        assertTrue(text.contains("\"'+Login\""), "other columns are escaped")
        assertTrue(text.contains("\"$keyId\",\"$secret\""), "key ID in username, secret in password")
        val r = parse(text)
        assertEquals("Vault", r.source)
        assertEquals(list.map { it.second }, r.entries)
        assertEquals(listOf(1, 1, 1, 2), listOf(r.logins, r.withTotp, r.cards, r.apiKeys))
        // and once more: the import's result exported again is the same text
        assertEquals(text, referenceExport(list.map { it.first }.zip(r.entries)))
    }

    // ─── Bitwarden SSH key ──────────────────────────────────────────

    @Test
    fun `Bitwarden - an SSH key as the reference imports it - public key as key ID, fingerprint as extra field`() {
        val key = pem("OPENSSH PRIVATE KEY")
        val pub = sshPub()
        val json = """{"encrypted":false,"items":[{"type":5,"name":"Server","sshKey":{"privateKey":${com.google.gson.JsonPrimitive(key)},""" +
            """"publicKey":"$pub","keyFingerprint":"SHA256:dummy"},"fields":[{"name":"Host","value":"srv.example.test","type":0}]}]}"""
        val k = parse(json).entries.single()
        assertEquals(
            EntryData(
                type = VaultApiKey.TYPE, title = "Server",
                fields = mapOf("preset" to "ssh", "secret" to key, "keyId" to pub),
                custom = listOf(EntryData.CustomField("Fingerprint", "SHA256:dummy", false), EntryData.CustomField("Host", "srv.example.test", false)),
            ),
            k,
        )
        assertEquals("ssh-ed25519", VaultApiKey.shortId(k.field("keyId")))
    }
}
