package com.gatecontrol.android.vault

import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Import (mockup A10): a Bitwarden JSON export (unencrypted), or a CSV of Bitwarden, 1Password, KeePass(XC), Chrome /
 * Edge or Firefox — the columns are recognised by their names — or Vault's own CSV export (portal: columns `vault, type,
 * title, …, fields`, as client-core and the portal write it: every type comes back with its fields). Read on the
 * device only. Pure, unit-tested.
 *
 * Tags (plugin 1.7.0, the same rules): Bitwarden JSON `folders` / `folderId` and `collections` / `collectionIds`,
 * Bitwarden CSV `folder` (one tag, never split) / `collections` (comma-separated), KeePass(XC) CSV `Group` without the
 * root group (entries in its recycle bin marked, see [Result.recycled]), 1Password CSV `Tags` and the CSV columns
 * [TAG_COLUMNS] (several split by `,` or `;`), Vault's own CSV the line `tags: …` in `fields`. All through
 * [VaultTags.normalize]; the preview may drop them or add one more ([VaultTags.importWithTags]).
 */
object VaultImport {
    /**
     * [tagsFrom]: where the tags came from — `folders`, `collections`, `groups` or `tags` (empty: the file brings none).
     * [recycled]: per entry, whether it lay in KeePass's recycle bin (left out unless chosen).
     */
    data class Result(
        val entries: List<EntryData>,
        val source: String,
        val tagsFrom: List<String> = emptyList(),
        val recycled: List<Boolean> = emptyList(),
    ) {
        /** How many entries lay in KeePass's recycle bin. */
        val recycledCount get() = recycled.count { it }

        /** The entries to import: those in KeePass's recycle bin only when [withRecycled]. */
        fun chosen(withRecycled: Boolean): List<EntryData> = entries.filterIndexed { i, _ -> withRecycled || recycled.getOrNull(i) != true }

        val logins get() = entries.count { it.type == "login" }
        val withTotp get() = entries.count { it.totp.isNotEmpty() }
        val notes get() = entries.count { it.type == "note" }
        val cards get() = entries.count { it.type == "card" }
        val apiKeys get() = entries.count { it.type == VaultApiKey.TYPE }
    }

    /** The extra field of an imported SSH key — the same name on every platform (client-core, portal). */
    const val FINGERPRINT = "Fingerprint"

    sealed class Outcome {
        data class Ok(val result: Result) : Outcome()
        /** A password-protected export: export again without a password. */
        data object Encrypted : Outcome()
        data object Unknown : Outcome()
        /** Plugin 1.8.0: no export, but a file of backup codes (the backup code import takes it). */
        data object BackupCodes : Outcome()
    }

    fun parse(text: String): Outcome {
        val t = text.trimStart('\uFEFF').trim()
        val r = if (t.startsWith("{")) bitwardenJson(t) else csv(t)
        if (r == Outcome.Unknown && t.length <= VaultBackupCodes.MAX_TEXT && VaultBackupCodes.isCodeText(t)) return Outcome.BackupCodes
        return r
    }

    // ─── Bitwarden JSON ──────────────────────────────────────────────

    private fun bitwardenJson(text: String): Outcome {
        val o = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return Outcome.Unknown
        if (o.bool("encrypted") == true) return Outcome.Encrypted
        val items = o.arr("items") ?: return Outcome.Unknown
        val folders = namesById(o.arr("folders"))
        val collections = namesById(o.arr("collections"))
        val kinds = LinkedHashSet<String>()
        val out = items.mapNotNull { e ->
            val i = e as? JsonObject ?: return@mapNotNull null
            // the folder (folderId null: none) and the collections become tags; "Arbeit/Server" stays one tag
            val folder = i.str("folderId")?.let { folders[it] }
            val colls = i.arr("collectionIds")?.mapNotNull { c -> (c as? com.google.gson.JsonPrimitive)?.takeIf { it.isString }?.asString?.let { collections[it] } }.orEmpty()
            val tags = VaultTags.normalize(listOfNotNull(folder) + colls)
            bitwardenItem(i)?.copy(tags = tags)?.also {
                if (tags.isNotEmpty() && folder != null) kinds += "folders"
                if (tags.isNotEmpty() && colls.isNotEmpty()) kinds += "collections"
            }
        }
        return Outcome.Ok(Result(out, "Bitwarden", tagsFrom = listOf("folders", "collections").filter { it in kinds }))
    }

    /** Bitwarden's folders / collections by id (`[{ id, name }]`). */
    private fun namesById(list: com.google.gson.JsonArray?): Map<String, String> =
        list?.mapNotNull { f -> (f as? JsonObject)?.let { o -> o.str("id")?.let { id -> o.str("name")?.let { id to it } } } }?.toMap().orEmpty()

    private fun bitwardenItem(i: JsonObject): EntryData? {
        val name = i.str("name").orEmpty()
        val notes = i.str("notes").orEmpty()
        val fav = i.bool("favorite") == true
        val custom = i.arr("fields")?.mapNotNull { f ->
            val fo = f as? JsonObject ?: return@mapNotNull null
            EntryData.CustomField(fo.str("name").orEmpty(), fo.str("value").orEmpty(), fo.int("type") == 1)
        }.orEmpty().filter { it.name.isNotBlank() || it.value.isNotBlank() }
        return when (i.int("type")) {
            1 -> {
                val l = i.obj("login") ?: JsonObject()
                val uris = l.arr("uris")?.mapNotNull { it as? JsonObject }.orEmpty().filter { it.str("uri") != null }
                val urls = uris.map { it.str("uri")!! }
                // „Passt zu“ as the plugin imports it: Bitwarden's match 1 (host) or 3 (exact) on ALL web addresses →
                // "exact"; 0, none or mixed → the default (the whole domain)
                val web = uris.filter { !it.str("uri")!!.startsWith("androidapp://") }
                val exact = web.isNotEmpty() && web.all { it.int("match") == 1 || it.int("match") == 3 }
                EntryData(
                    type = "login", title = name.ifBlank { urls.firstNotNullOfOrNull { VaultMatch.host(it) }.orEmpty() }, fav = fav, notes = notes,
                    urls = urls, apps = urls.filter { it.startsWith("androidapp://") }.map { it.removePrefix("androidapp://") },
                    fields = mapOf("username" to l.str("username").orEmpty(), "password" to l.str("password").orEmpty(), "totp" to l.str("totp").orEmpty()),
                    custom = custom, match = if (exact) EntryData.MATCH_EXACT else null,
                )
            }
            2 -> EntryData(type = "note", title = name, fav = fav, notes = notes, custom = custom)
            3 -> {
                val c = i.obj("card") ?: JsonObject()
                val month = c.text("expMonth").padStart(2, '0').takeIf { it != "00" }
                val year = c.text("expYear").takeLast(2)
                EntryData(
                    type = "card", title = name, fav = fav, notes = notes, custom = custom,
                    fields = mapOf(
                        "holder" to c.str("cardholderName").orEmpty(), "number" to c.str("number").orEmpty(),
                        "expiry" to if (month != null && year.isNotEmpty()) "$month/$year" else "", "cvc" to c.str("code").orEmpty(),
                    ),
                )
            }
            4 -> {
                val d = i.obj("identity") ?: JsonObject()
                val full = listOf(d.str("firstName"), d.str("middleName"), d.str("lastName")).filterNotNull().filter { it.isNotBlank() }.joinToString(" ")
                val address = listOf(d.str("address1"), d.str("address2"), listOfNotNull(d.str("postalCode"), d.str("city")).joinToString(" "), d.str("country"))
                    .filterNotNull().filter { it.isNotBlank() }.joinToString(", ")
                EntryData(
                    type = "identity", title = name, fav = fav, notes = notes, custom = custom,
                    fields = mapOf("name" to full, "email" to d.str("email").orEmpty(), "phone" to d.str("phone").orEmpty(), "address" to address),
                )
            }
            // an SSH key → API key / secret with the template „SSH-Schlüssel“ (as client-core and the portal): the
            // private key is the secret, the public key the key ID, the fingerprint an extra field „Fingerprint“
            5 -> {
                val k = i.obj("sshKey") ?: JsonObject()
                val fp = k.str("keyFingerprint").orEmpty()
                EntryData(
                    type = VaultApiKey.TYPE, title = name, fav = fav, notes = notes,
                    custom = (if (fp.isNotEmpty()) listOf(EntryData.CustomField(FINGERPRINT, fp, false)) else emptyList()) + custom,
                    fields = mapOf(
                        "preset" to VaultApiKey.PRESET_SSH, "secret" to k.str("privateKey").orEmpty(), "keyId" to k.str("publicKey").orEmpty(),
                    ),
                )
            }
            else -> null
        }?.let { e -> e.copy(fields = e.fields.filterValues { it.isNotEmpty() }) }
    }

    /** A string or a number as text ("3" and 3 alike). */
    private fun JsonObject.text(k: String): String =
        (get(k) as? com.google.gson.JsonPrimitive)?.takeIf { it.isString || it.isNumber }?.asString.orEmpty()

    // ─── CSV ─────────────────────────────────────────────────────────

    /** RFC 4180: quotes, doubled quotes, line breaks inside quotes; comma or semicolon separated. */
    fun csvRows(text: String): List<List<String>> {
        val firstLine = text.substringBefore('\n')
        val sep = if (firstLine.count { it == ';' } > firstLine.count { it == ',' }) ';' else ','
        val rows = ArrayList<List<String>>()
        var row = ArrayList<String>()
        val cell = StringBuilder()
        var quoted = false
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (quoted) {
                if (c == '"') {
                    if (i + 1 < text.length && text[i + 1] == '"') {
                        cell.append('"'); i++
                    } else {
                        quoted = false
                    }
                } else {
                    cell.append(c)
                }
            } else when (c) {
                '"' -> quoted = true
                sep -> { row.add(cell.toString()); cell.clear() }
                '\r' -> Unit
                '\n' -> { row.add(cell.toString()); cell.clear(); rows.add(row); row = ArrayList() }
                else -> cell.append(c)
            }
            i++
        }
        if (cell.isNotEmpty() || row.isNotEmpty()) {
            row.add(cell.toString())
            rows.add(row)
        }
        return rows.filter { r -> r.any { it.isNotBlank() } }
    }

    private val COLUMNS = mapOf(
        "title" to listOf("title", "name", "account", "item name"),
        "url" to listOf("url", "login_uri", "uri", "website", "web site", "login url", "origin"),
        "username" to listOf("username", "login_username", "user name", "user", "login", "email", "e-mail"),
        "password" to listOf("password", "login_password"),
        "notes" to listOf("notes", "note", "extra", "comments"),
        "totp" to listOf("totp", "login_totp", "otpauth", "one-time password", "otp"),
        "type" to listOf("type"),
        "favorite" to listOf("favorite", "favourite"),
    )

    /** The column a CSV keeps its folder / group / tags in (the first one found), and what it is called in the preview. */
    private val TAG_COLUMNS = listOf("tags", "tag", "folder", "group", "grouping", "category", "kategorie", "ordner", "collections")
    private val TAG_COLUMN_KIND = mapOf(
        "tags" to "tags", "tag" to "tags", "category" to "tags", "kategorie" to "tags", "folder" to "folders", "grouping" to "folders",
        "ordner" to "folders", "group" to "groups", "collections" to "collections",
    )

    private fun csv(text: String): Outcome {
        val rows = csvRows(text)
        if (rows.size < 2) return Outcome.Unknown
        val header = rows.first().map { it.trim().lowercase() }
        if (header == EXPORT_COLUMNS) return ownCsv(rows)
        val col = COLUMNS.mapValues { (_, names) -> names.firstNotNullOfOrNull { n -> header.indexOf(n).takeIf { it >= 0 } } }
        if (col["password"] == null && col["notes"] == null) return Outcome.Unknown
        val source = when {
            "login_uri" in header -> "Bitwarden"
            "httprealm" in header -> "Firefox"
            "group" in header -> "KeePass"
            "otpauth" in header -> "1Password"
            header.take(5) == listOf("name", "url", "username", "password", "note") -> "Chrome / Edge"
            else -> "CSV"
        }
        fun get(r: List<String>, k: String) = col[k]?.let { r.getOrNull(it) }?.trim().orEmpty()
        val tagName = TAG_COLUMNS.firstOrNull { it in header }
        val tagCol = tagName?.let { header.indexOf(it) } ?: -1
        // a Bitwarden folder and a KeePass group are one tag each (a comma in it becomes a blank); the other columns
        // may hold several, split by "," or ";"
        fun tagsOf(r: List<String>): Pair<List<String>, Boolean> {
            val cell = r.getOrNull(tagCol)?.trim().orEmpty()
            if (tagCol < 0 || cell.isEmpty()) return emptyList<String>() to false
            if (tagName == "group") return VaultTags.keepassGroup(cell).let { (tag, bin) -> listOf(tag).filter { it.isNotEmpty() } to bin }
            return (if (source == "Bitwarden" && tagName == "folder") listOf(cell) else VaultTags.splitCell(cell)) to false
        }
        val recycled = ArrayList<Boolean>()
        val out = rows.drop(1).mapNotNull { r ->
            val url = get(r, "url")
            val password = get(r, "password")
            val username = get(r, "username")
            val notes = get(r, "notes")
            val title = get(r, "title").ifBlank { VaultMatch.host(url).orEmpty() }
            val isNote = get(r, "type") == "note" || (password.isEmpty() && username.isEmpty() && url.isEmpty())
            if (title.isBlank() && password.isBlank() && notes.isBlank()) return@mapNotNull null
            val (tagList, bin) = tagsOf(r)
            val tags = VaultTags.normalize(tagList)
            recycled += bin
            if (isNote) {
                EntryData(type = "note", title = title.ifBlank { notes.take(40) }, notes = notes, tags = tags)
            } else {
                EntryData(
                    type = "login", title = title, notes = notes, fav = get(r, "favorite") == "1",
                    urls = listOfNotNull(url.takeIf { it.isNotBlank() }),
                    fields = mapOf("username" to username, "password" to password, "totp" to get(r, "totp")).filterValues { it.isNotEmpty() },
                    tags = tags,
                )
            }
        }
        val kinds = if (tagName != null && out.any { it.tags.isNotEmpty() }) listOfNotNull(TAG_COLUMN_KIND[tagName]) else emptyList()
        return Outcome.Ok(Result(out, source, tagsFrom = kinds, recycled = recycled))
    }

    // ─── Vault's own CSV export ─────────────────────────────────────

    /** The portal's export columns (logic.js exportCsv). */
    private val EXPORT_COLUMNS = listOf("vault", "type", "title", "favorite", "url", "username", "password", "totp", "notes", "fields")
    /** Exported exactly as they are (a password must stay usable); the others got a ' before a formula start. */
    private val EXPORT_VERBATIM = setOf("password", "totp")

    private fun unFormula(s: String) = if (Regex("^'[=+\\-@\t\r]").containsMatchIn(s)) s.substring(1) else s

    /** The field keys of each type (as client-core's TYPE_FIELDS): which `name: value` lines are fields, which are extra fields. */
    private val TYPE_FIELDS: Map<String, List<String>> = mapOf(
        "login" to listOf("username", "password", "totp"),
        "totp" to listOf("totp"),
        "note" to emptyList(),
        "card" to listOf("holder", "number", "expiry", "cvc", "pin"),
        "wifi" to listOf("ssid", "password", "security", "hidden"),
        "identity" to listOf("name", "email", "phone", "address", "birthday"),
        VaultApiKey.TYPE to VaultApiKey.FIELDS,
    )
    private val NAME_VALUE = Regex("^([^:\n]{1,60}): ?(.*)$")

    /**
     * Vault's own export back in (client-core `ownCsv`, Vault plugin 1.6.0 — the same rules): every type with its
     * fields again. The formula escape of the other columns comes off; `fields` holds „name: value“ lines (a line
     * without „name: “ continues the value before it): the type's field keys go to fields, `url:` / `app:` to the web
     * addresses / programs, the rest to extra fields. The columns `username` / `password` / `totp` win over the same
     * name in `fields`; an API key's secret is in `password`, its key ID in `username`. A type this version does not
     * know becomes a note with everything in its text. Plugin 1.7.0: the line `tags: Bank, Finanzen` holds the tags
     * (split at the commas).
     */
    private fun ownCsv(rows: List<List<String>>): Outcome {
        val out = rows.drop(1).mapNotNull { r ->
            fun at(k: String): String {
                val v = r.getOrNull(EXPORT_COLUMNS.indexOf(k)).orEmpty()
                return if (k in EXPORT_VERBATIM) v else unFormula(v)
            }
            val type = at("type").trim()
            val title = at("title")
            val urls = mutableListOf<String>().also { at("url").trim().let { u -> if (u.isNotEmpty()) it += u } }
            val apps = mutableListOf<String>()
            val custom = mutableListOf<EntryData.CustomField>()
            val pairs = mutableListOf<Pair<String, String>>()
            val tags = mutableListOf<String>()
            val backup = mutableListOf<VaultBackupCodes.NewCode>()
            for (line in at("fields").split(Regex("\r?\n"))) {
                val m = NAME_VALUE.matchEntire(line)
                if (m != null) {
                    pairs += m.groupValues[1] to m.groupValues[2]
                } else if (pairs.isNotEmpty()) {
                    pairs[pairs.size - 1] = pairs.last().let { (k, v) -> k to v + "\n" + line }
                }
            }
            val known = TYPE_FIELDS[type]
            val fields = LinkedHashMap<String, String>()
            for ((k, v) in pairs) {
                when {
                    k == "url" -> urls += v
                    k == "app" -> apps += v
                    // "tags: Bank, Finanzen" (no column of its own: older versions read it as the custom field "tags")
                    k == "tags" -> tags += v.split(',')
                    // 1.8.0: "backup: 1047 2291 ✓, 3385 6102" (older versions: the custom field "backup")
                    k == "backup" -> backup += VaultBackupCodes.fromCsv(v)
                    known != null && k in known -> fields[k] = v
                    else -> custom += EntryData.CustomField(k, v, false)
                }
            }
            val user = at("username")
            val pass = at("password")
            if (type == VaultApiKey.TYPE) {
                if (user.isNotEmpty()) fields["keyId"] = user
                if (pass.isNotEmpty()) fields["secret"] = pass
            } else {
                if (user.isNotEmpty() && known != null && "username" in known) fields["username"] = user
                if (pass.isNotEmpty() && known != null && "password" in known) fields["password"] = pass
            }
            val totp = at("totp")
            if (totp.isNotEmpty() && known != null && "totp" in known) fields["totp"] = totp
            val notes = at("notes")
            val e = if (known != null) {
                EntryData(
                    type = type, title = title, fav = at("favorite").trim() == "1", notes = notes, urls = urls, apps = apps,
                    fields = fields.filterValues { it.isNotEmpty() }, custom = custom.filter { it.name.isNotBlank() || it.value.isNotEmpty() },
                    tags = VaultTags.normalize(tags),
                )
            } else {
                val rest = listOf(at("fields"), if (user.isNotEmpty()) "username: $user" else "", if (pass.isNotEmpty()) "password: $pass" else "")
                    .filter { it.isNotEmpty() }.joinToString("\n")
                EntryData(
                    type = "note", title = title, fav = at("favorite").trim() == "1", urls = urls, apps = apps,
                    notes = listOf(notes, rest).filter { it.isNotBlank() }.joinToString("\n\n"),
                    custom = custom.filter { it.name.isNotBlank() || it.value.isNotEmpty() },
                    tags = VaultTags.normalize(tags),
                )
            }
            val withCodes = if (backup.isNotEmpty() && known != null) VaultBackupCodes.apply(e, backup, "import") else e
            withCodes.takeIf { it.title.isNotBlank() || it.fields.isNotEmpty() || it.notes.isNotEmpty() }
        }
        return Outcome.Ok(Result(out, "Vault"))
    }

    /** Entries the vault already has (same title, user name and site) are left out. */
    fun withoutDuplicates(found: List<EntryData>, existing: List<EntryData>): Pair<List<EntryData>, Int> {
        fun key(e: EntryData) = Triple(e.title.trim().lowercase(), e.username.trim().lowercase(), e.urls.firstOrNull()?.let { VaultMatch.host(it)?.let(VaultMatch::site) }.orEmpty())
        val have = existing.map(::key).toHashSet()
        val seen = HashSet<Triple<String, String, String>>()
        val keep = found.filter { e -> val k = key(e); k !in have && seen.add(k) }
        return keep to (found.size - keep.size)
    }
}
