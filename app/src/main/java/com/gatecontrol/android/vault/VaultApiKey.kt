package com.gatecontrol.android.vault

import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit

/**
 * The entry type „API-Key / Secret“ (`apikey`): what it stores, the local prefix recognition, the expiry reminder,
 * the copy „als Umgebungsvariablen“ and the scan of a note for keys. Pure, unit-tested; nothing here leaves the device.
 *
 * Fields (JSON v1 `fields`, all strings): `service`, `secret` (hidden, may be several lines), `keyId`, `environment`
 * (production | staging | test | development), `scopes`, `envName`, `expires` (ISO day), `remind` (days before, "0" off,
 * missing = [DEFAULT_REMIND]), `created`, `rotated` (ISO days), `preset` (generic | github-token | github-actions | aws |
 * oauth | ssh | keystore), `fileName`, `fileSha256` (signing keys from files, [VaultSigningKeys]). No `username` / `password`: autofill never offers such an entry.
 */
object VaultApiKey {
    const val TYPE = "apikey"
    const val PRESET_GENERIC = "generic"
    const val PRESET_GITHUB = "github-token"
    const val PRESET_ACTIONS = "github-actions"
    const val PRESET_AWS = "aws"
    const val PRESET_OAUTH = "oauth"
    const val PRESET_SSH = "ssh"
    /** A keystore file (`.jks`, `.p12`, `.pem` with certificate) as Base64 — only from the file import ([VaultSigningKeys]). */
    const val PRESET_KEYSTORE = "keystore"
    val PRESETS = listOf(PRESET_GENERIC, PRESET_GITHUB, PRESET_ACTIONS, PRESET_AWS, PRESET_OAUTH, PRESET_SSH, PRESET_KEYSTORE)
    /** The templates one can pick for a new key (a keystore only comes from its file). */
    val PICKABLE = PRESETS - PRESET_KEYSTORE
    val ENVIRONMENTS = listOf("production", "staging", "test", "development")
    /** „Nicht erinnern“, 7, 14, 30 days before. */
    val REMIND_CHOICES = listOf(0, 7, 14, 30)
    const val DEFAULT_REMIND = 14
    /** The fields of the form, in order. */
    val FIELDS = listOf("service", "secret", "environment", "keyId", "scopes", "expires", "remind", "created", "envName", "rotated", "preset")

    fun preset(d: EntryData): String = d.field("preset").takeIf { it in PRESETS } ?: PRESET_GENERIC

    // ─── prefix recognition ────────────────────────────────────────

    /** A recognised key: the service it suggests, the template it picks and, for some, the environment. */
    enum class Kind(val service: String?, val preset: String, val environment: String? = null) {
        GITHUB_CLASSIC("GitHub", PRESET_GITHUB),
        GITHUB_FINE("GitHub", PRESET_GITHUB),
        GITHUB_OAUTH("GitHub", PRESET_GITHUB),
        AWS_KEY_ID("AWS", PRESET_AWS),
        AWS_TEMP_KEY_ID("AWS", PRESET_AWS),
        STRIPE_TEST("Stripe", PRESET_GENERIC, "test"),
        STRIPE_LIVE("Stripe", PRESET_GENERIC, "production"),
        GITLAB("GitLab", PRESET_GENERIC),
        SLACK_BOT("Slack", PRESET_GENERIC),
        SLACK_USER("Slack", PRESET_GENERIC),
        PRIVATE_KEY(null, PRESET_SSH),
    }

    private val PEM = Regex("-----BEGIN ([A-Z0-9]+ )*PRIVATE KEY-----")
    private val PATTERNS: List<Pair<Kind, Regex>> = listOf(
        Kind.GITHUB_FINE to Regex("github_pat_[A-Za-z0-9_]{20,}"),
        Kind.GITHUB_CLASSIC to Regex("ghp_[A-Za-z0-9]{20,}"),
        Kind.GITHUB_OAUTH to Regex("gho_[A-Za-z0-9]{20,}"),
        Kind.AWS_KEY_ID to Regex("AKIA[0-9A-Z]{16}"),
        Kind.AWS_TEMP_KEY_ID to Regex("ASIA[0-9A-Z]{16}"),
        Kind.STRIPE_TEST to Regex("sk_test_[A-Za-z0-9]{10,}"),
        Kind.STRIPE_LIVE to Regex("sk_live_[A-Za-z0-9]{10,}"),
        Kind.GITLAB to Regex("glpat-[A-Za-z0-9_-]{20,}"),
        Kind.SLACK_BOT to Regex("xoxb-[A-Za-z0-9-]{10,}"),
        Kind.SLACK_USER to Regex("xoxp-[A-Za-z0-9-]{10,}"),
    )

    /** What [value] looks like by its prefix (the whole value), or null. Checked on the device only. */
    fun detect(value: String): Kind? {
        val v = value.trim()
        if (v.isEmpty()) return null
        if (v.startsWith("-----BEGIN") && PEM.containsMatchIn(v.lineSequence().first())) return Kind.PRIVATE_KEY
        return PATTERNS.firstOrNull { (_, r) -> r.matches(v) }?.first
    }

    /** An AWS access key ID is the key's name, not its secret: it belongs in `keyId`. */
    fun isKeyIdKind(k: Kind?) = k == Kind.AWS_KEY_ID || k == Kind.AWS_TEMP_KEY_ID

    // ─── expiry ────────────────────────────────────────────────────

    /** Where the expiry stands: [days] until the day (negative: so many days ago). */
    data class Expiry(val date: LocalDate, val days: Long, val remind: Int) {
        val expired get() = days < 0
        /** Expired, or within the reminder's days. */
        val soon get() = days in 0..remind.toLong()
        /** Shown in the list and counted for „Läuft bald ab“: the reminder is on and the day is near or past. */
        val reminds get() = remind > 0 && (expired || soon)
    }

    fun expiresOn(d: EntryData): LocalDate? = day(d.field("expires"))

    fun remindDays(d: EntryData): Int = d.field("remind").trim().toIntOrNull()?.coerceIn(0, 366) ?: DEFAULT_REMIND

    fun expiry(d: EntryData, today: LocalDate): Expiry? {
        if (d.type != TYPE) return null
        val date = expiresOn(d) ?: return null
        return Expiry(date, ChronoUnit.DAYS.between(today, date), remindDays(d))
    }

    /** The entries whose reminder is due, soonest (most overdue) first. */
    fun dueEntries(entries: List<Entry>, today: LocalDate): List<Entry> =
        entries.filter { !it.trashed && expiry(it.data, today)?.reminds == true }.sortedBy { expiresOn(it.data) }

    fun day(s: String): LocalDate? = runCatching { LocalDate.parse(s.trim()) }.getOrNull()

    /** The quick choices „30 Tage“, „90 Tage“, „1 Jahr“ from [today]; null: „Läuft nicht ab“. */
    fun plus(today: LocalDate, choice: String): String? = when (choice) {
        "30d" -> today.plusDays(30).toString()
        "90d" -> today.plusDays(90).toString()
        "1y" -> today.plusYears(1).toString()
        else -> null
    }

    /**
     * „Schlüssel erneuert“: the new secret, the new expiry (null: none) and „Zuletzt rotiert“ = [today]. The old
     * value stays in the history (the server keeps the earlier versions).
     */
    fun rotate(d: EntryData, secret: String, expires: String?, today: LocalDate): EntryData {
        var f = d.fields + ("secret" to secret) + ("rotated" to today.toString())
        f = if (expires.isNullOrBlank()) f - "expires" else f + ("expires" to expires)
        return d.copy(fields = f)
    }

    // ─── copy ──────────────────────────────────────────────────────

    private val VAR = Regex("^[A-Za-z_][A-Za-z0-9_]{0,127}$")
    private val PLAIN = Regex("^[A-Za-z0-9_./+=:@%,-]+$")

    fun validVarName(s: String) = VAR.matches(s.trim())

    /**
     * „Als Umgebungsvariablen kopieren“ (as client-core `envText` and the portal): `envName=secret` (shell and .env
     * alike; a value with other characters in single quotes). Only the template AWS has standard names: its key ID
     * as `AWS_ACCESS_KEY_ID` and the secret as `AWS_SECRET_ACCESS_KEY` when no `envName` is set. Null when there is
     * nothing to name.
     */
    fun envVars(d: EntryData): String? {
        val secret = d.field("secret")
        val name = d.field("envName").trim()
        val lines = mutableListOf<String>()
        if (d.field("preset") == PRESET_AWS) {
            val keyId = d.field("keyId").trim()
            if (keyId.isNotEmpty()) lines += "AWS_ACCESS_KEY_ID=${quote(keyId)}"
            if (secret.isNotEmpty()) lines += "${if (validVarName(name)) name else "AWS_SECRET_ACCESS_KEY"}=${quote(secret)}"
        } else if (secret.isNotEmpty() && validVarName(name)) {
            lines += "$name=${quote(secret)}"
        }
        return lines.joinToString("\n").ifEmpty { null }
    }

    /** A value for a shell / .env line: as it is when plain, else in single quotes (a ' as '\''). */
    fun quote(v: String): String = if (PLAIN.matches(v)) v else "'" + v.replace("'", "'\\''") + "'"

    /** „AKIA…WXYZ“: a long key ID shortened for the list (its first word: an SSH public key shows its type). */
    fun shortId(id: String): String = id.trim().split(Regex("\\s+")).first().let { if (it.length > 12) it.take(4) + "…" + it.takeLast(4) else it }

    // ─── a note with keys in it ────────────────────────────────────

    /** A key found in a note: what becomes of it and the note's [lines] it came from. */
    data class Found(
        val title: String,
        val service: String,
        val secret: String,
        val envName: String,
        val expires: String,
        val kind: Kind?,
        val lines: Set<Int>,
    ) {
        fun toEntry(): EntryData = EntryData(
            type = TYPE,
            title = title,
            fields = fields(),
        )

        fun fields(): Map<String, String> = mapOf(
            "service" to service,
            "secret" to secret,
            "envName" to envName,
            "expires" to expires,
            "preset" to (kind?.preset ?: PRESET_GENERIC),
            "environment" to kind?.environment.orEmpty(),
        ).filterValues { it.isNotEmpty() }
    }

    private val ENV_LINE = Regex("^(?:export\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*[\"']?([^\\s\"']+)[\"']?$")
    private val LABEL_LINE = Regex("^([^:=]{1,60}?)\\s*[:=]\\s*[\"']?([^\\s\"']+)[\"']?$")
    private val KEY_WORDS = Regex("(?i)(key|token|secret|api|schlüssel|schluessel)")
    private val NOT_KEYS = Regex("(?i)(passwor|kennwort|pin\\b|telefon|phone|user|benutzer|e-?mail)")
    private val EXPIRY_LINE = Regex("(?i)(läuft\\s+ab|laeuft\\s+ab|gültig\\s+bis|gueltig\\s+bis|ablauf|expires?|expiry|valid\\s+until)\\D{0,12}(\\d{1,2}\\.\\d{1,2}\\.\\d{4}|\\d{4}-\\d{2}-\\d{2})")
    private val LABEL_TAIL = Regex("(?i)[\\s_-]*(key|token|secret|schlüssel)$")
    private val DE_DAY = DateTimeFormatter.ofPattern("d.M.uuuu")

    /** A value that might be a key: long enough, one word, letters and digits. */
    private fun keyish(v: String) = v.length >= 16 && v.none { it.isWhitespace() } && v.any { it.isLetter() } && v.any { it.isDigit() }

    /**
     * The values in [notes] that look like API keys: a known prefix anywhere in a line, `NAME=value`, or
     * `Label: value` with key / token / secret / API in the label; a private key block (PEM); a following line
     * „läuft ab 31.03.2027“ gives the expiry. Lines with nothing recognised stay in the note.
     */
    fun scanNote(notes: String): List<Found> {
        val lines = notes.lines()
        val out = mutableListOf<Found>()
        var i = 0
        while (i < lines.size) {
            val raw = lines[i]
            val t = raw.trim()
            // a private key block, up to its END line
            if (t.startsWith("-----BEGIN") && PEM.containsMatchIn(t)) {
                val end = (i until lines.size).firstOrNull { lines[it].trim().startsWith("-----END") } ?: (lines.size - 1)
                val block = lines.subList(i, end + 1).joinToString("\n") { it.trim() }
                val prev = lines.getOrNull(i - 1)?.trim().orEmpty()
                val label = if (prev.endsWith(":")) prev.dropLast(1).trim() else ""
                val used = (i..end).toMutableSet().also { if (label.isNotEmpty()) it += i - 1 }
                out += Found(label, "", block, "", "", Kind.PRIVATE_KEY, used)
                i = end + 1
                continue
            }
            // „läuft ab …“ for the key just found
            val exp = EXPIRY_LINE.find(t)
            if (exp != null && out.isNotEmpty() && out.last().expires.isEmpty() && (out.last().lines.maxOrNull() ?: -2) >= i - 2) {
                val d = exp.groupValues[2].let { s -> day(s) ?: runCatching { LocalDate.parse(s, DE_DAY) }.getOrNull() }
                if (d != null) {
                    val last = out.removeAt(out.size - 1)
                    out += last.copy(expires = d.toString(), lines = last.lines + i)
                    i++
                    continue
                }
            }
            found(t, i)?.let { out += it }
            i++
        }
        return out
    }

    private fun found(t: String, i: Int): Found? {
        if (t.isEmpty()) return null
        ENV_LINE.matchEntire(t)?.let { m ->
            val name = m.groupValues[1]
            val v = m.groupValues[2]
            val kind = detect(v)
            if (kind != null || (keyish(v) && KEY_WORDS.containsMatchIn(name) && !NOT_KEYS.containsMatchIn(name))) {
                return Found(name, kind?.service.orEmpty(), v, name, "", kind, setOf(i))
            }
        }
        LABEL_LINE.matchEntire(t)?.let { m ->
            val label = m.groupValues[1].trim()
            val v = m.groupValues[2]
            val kind = detect(v)
            if (kind != null || (keyish(v) && KEY_WORDS.containsMatchIn(label) && !NOT_KEYS.containsMatchIn(label))) {
                val service = kind?.service ?: label.replace(LABEL_TAIL, "").trim()
                return Found(label, service, v, "", "", kind, setOf(i))
            }
        }
        // a known prefix somewhere in the line
        for ((kind, r) in PATTERNS) {
            val m = r.find(t) ?: continue
            val before = t.substring(0, m.range.first).trim().trimEnd(':', '=', '-').trim()
            return Found(before.ifEmpty { kind.service.orEmpty() }, kind.service.orEmpty(), m.value, "", "", kind, setOf(i))
        }
        return null
    }

    /** The note without the lines the [found] keys came from. */
    fun noteWithout(notes: String, found: List<Found>): String {
        val drop = found.flatMap { it.lines }.toSet()
        return notes.lines().filterIndexed { i, _ -> i !in drop }.joinToString("\n").trim()
    }

    /** Whether a note is worth the offer „In API-Key umwandeln“. */
    fun noteHasKeys(d: EntryData): Boolean = d.type == "note" && d.notes.isNotBlank() && scanNote(d.notes).isNotEmpty()
}
