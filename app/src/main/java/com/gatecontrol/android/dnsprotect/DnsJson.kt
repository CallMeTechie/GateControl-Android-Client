package com.gatecontrol.android.dnsprotect

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject

/** Reads the plugin's answers; lenient: a missing or odd field is its default, never an exception. */
object DnsJson {

    private fun JsonObject.el(key: String): JsonElement? = get(key)?.takeUnless { it.isJsonNull }
    private fun JsonObject.obj(key: String): JsonObject? = el(key)?.takeIf { it.isJsonObject }?.asJsonObject
    private fun JsonObject.arr(key: String): JsonArray? = el(key)?.takeIf { it.isJsonArray }?.asJsonArray
    private fun JsonObject.str(key: String): String? =
        el(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    private fun JsonObject.bool(key: String): Boolean =
        el(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean ?: false
    private fun JsonObject.num(key: String): Number? =
        el(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asNumber
    private fun JsonArray.objects(): List<JsonObject> = filter { it.isJsonObject }.map { it.asJsonObject }

    /** `GET status`, also the `status` of a `pause` / `resume` answer. Null without a `state`. */
    fun status(o: JsonObject): DnsStatus? {
        val state = o.str("state") ?: return null
        val home = o.obj("home")?.let { h -> h.str("state")?.takeIf { it in DnsHome.KNOWN }?.let { DnsHome(it, child = h.str("mode") == DnsPages.ASK) } }
        val c = o.obj("counters")
        return DnsStatus(
            state = state,
            device = o.obj("device")?.let { d ->
                val id = d.num("peerId")?.toInt() ?: return@let null
                DnsDevice(id, d.str("name").orEmpty(), d.str("state").orEmpty(), d.str("ownDns"))
            },
            profileName = o.obj("profile")?.str("name")?.takeIf { it.isNotBlank() },
            profileHome = o.obj("profile")?.bool("home") ?: false,
            pause = o.obj("pause")?.let(::pause),
            internet = internet(o.obj("internet")),
            outageSince = o.obj("outage")?.str("since"),
            counters = DnsCounters(
                scope = c?.str("scope").orEmpty(),
                queries = c?.num("queries")?.toLong() ?: 0,
                blocked = c?.num("blocked")?.toLong() ?: 0,
                percent = c?.num("percent")?.toDouble() ?: 0.0,
            ),
            top = o.arr("top")?.objects()?.mapNotNull { t ->
                val domain = t.str("domain")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
                DnsTopDomain(domain, t.num("count")?.toLong() ?: 0)
            },
            may = may(o.obj("may")),
            today = o.arr("today")?.objects()?.mapNotNull { t ->
                val from = t.str("from") ?: return@mapNotNull null
                val to = t.str("to") ?: return@mapNotNull null
                DnsScheduleEntry(from, to, t.str("block").orEmpty(), strings(t.arr("categories")))
            }.orEmpty(),
            manage = o.bool("manage"),
            serverTime = o.str("serverTime"),
            pages = ownPart(o.obj("pages")?.let { pages(it) }, o.obj("home"), home),
            home = home,
        )
    }

    /**
     * At home without the VPN what somebody may do on this phone is what holds there; the questions and devices of the
     * children stay as they are. Until the phone is known there ([DnsHome.READY]) nothing may be done.
     */
    private fun ownPart(pages: DnsPages?, raw: JsonObject?, home: DnsHome?): DnsPages? {
        if (home == null || raw == null) return pages
        val own = if (home.state == DnsHome.READY) pages(raw) else DnsPages(reason = raw.str("reason").takeIf { raw.str("mode") == null })
        return (pages ?: DnsPages()).copy(
            mode = own.mode, reason = own.reason, recent = own.recent, running = own.running.map { it.copy(home = true) }, asks = own.asks,
            choices = own.choices.ifEmpty { pages?.choices.orEmpty() },
        )
    }

    fun pages(o: JsonObject): DnsPages = DnsPages(
        mode = o.str("mode")?.takeIf { it == DnsPages.ALLOW || it == DnsPages.ASK },
        reason = o.str("reason"),
        recent = o.bool("recent"),
        choices = o.arr("choices")?.objects()?.mapNotNull { c ->
            val wants = c.num("for")?.toInt()?.toString() ?: c.str("for")
            wants?.takeIf { it in DnsPageChoice.KNOWN }?.let { DnsPageChoice(it, c.str("until")) }
        }.orEmpty(),
        running = grants(o.arr("running")),
        asks = o.arr("asks")?.objects()?.mapNotNull(::ask).orEmpty(),
        inbox = o.arr("inbox")?.objects()?.mapNotNull(::ask).orEmpty(),
        children = o.arr("children")?.objects()?.mapNotNull { k ->
            DnsPageChild(k.num("userId")?.toInt() ?: return@mapNotNull null, k.str("name").orEmpty(), k.arr("devices")?.objects()?.mapNotNull(::pageDevice).orEmpty(), grants(k.arr("running")))
        }.orEmpty(),
    )

    private val DOMAIN = Regex("^[a-z0-9_]([a-z0-9_-]{0,62}[a-z0-9_])?(\\.[a-z0-9_]([a-z0-9_-]{0,62}[a-z0-9_])?)*$")
    private fun JsonObject.domain(): String? = str("domain")?.lowercase(java.util.Locale.ROOT)?.takeIf { it.length <= 253 && DOMAIN.matches(it) }
    private fun JsonObject.id(): Long? = num("id")?.toLong()?.takeIf { it > 0 }
    private fun pageDevice(d: JsonObject): DnsPageDevice? = d.num("peerId")?.toInt()?.takeIf { it > 0 }?.let { DnsPageDevice(it, d.str("name").orEmpty()) }

    private fun grants(a: JsonArray?): List<DnsPageGrant> = a?.objects()?.mapNotNull { g ->
        DnsPageGrant(
            id = g.id() ?: return@mapNotNull null, domain = g.domain() ?: return@mapNotNull null, device = g.str("device").orEmpty(), until = g.str("until"),
            danger = g.bool("danger"), byName = g.obj("by")?.str("name")?.takeIf { it.isNotBlank() }, byMe = g.bool("byMe"),
        )
    }.orEmpty()

    private fun ask(a: JsonObject): DnsPageAsk? = DnsPageAsk(
        id = a.id() ?: return null, domain = a.domain() ?: return null, state = a.str("state") ?: return null, list = a.str("list"), at = a.str("at"),
        expiresAt = a.str("expiresAt"), device = a.obj("device")?.str("name")?.takeIf { it.isNotBlank() }, name = a.str("name").orEmpty(),
        can = a.str("can")?.takeIf { it in DnsPage.KNOWN } ?: DnsPage.NO, danger = a.bool("danger"),
    )

    private fun page(e: JsonObject): DnsPage? = DnsPage(
        domain = e.domain() ?: return null, agoSeconds = e.num("agoSeconds")?.toLong()?.coerceAtLeast(0) ?: 0, list = e.str("list"), danger = e.bool("danger"),
        can = e.str("can")?.takeIf { it in DnsPage.KNOWN } ?: DnsPage.NO, asked = e.str("asked"), blocked = !e.has("blocked") || e.bool("blocked"),
        alwaysBlocked = e.bool("alwaysBlocked"), device = e.obj("device")?.let(::pageDevice),
    )

    /** `GET pages/recent`. */
    fun recent(o: JsonObject): List<DnsPage> = o.arr("entries")?.objects()?.mapNotNull(::page).orEmpty()

    /** `POST pages/check`. */
    fun checked(o: JsonObject): DnsPage? = o.obj("page")?.let(::page)

    /** The new status of a page's change, and whether something else still blocks it. */
    fun pageChanged(o: JsonObject): Pair<DnsStatus, Boolean>? = changed(o)?.let { it to ((o.str("stronger") ?: o.obj("grant")?.str("stronger")).orEmpty().isNotEmpty()) }

    /** Body of a page's call; nothing but these fields goes out. */
    fun pageBody(domain: String, peerId: Int? = null, wants: String? = null, danger: Boolean = false): JsonObject = JsonObject().apply {
        addProperty("domain", domain)
        peerId?.let { addProperty("peerId", it) }
        if (danger) addProperty("danger", true) else wants?.let { wants(it) }
    }

    fun answerBody(id: Long, allow: Boolean, wants: String?): JsonObject = JsonObject().apply {
        addProperty("id", id)
        addProperty("allow", allow)
        if (allow) wants?.let { wants(it) }
    }

    private fun JsonObject.wants(w: String) = w.toIntOrNull()?.let { addProperty("for", it) } ?: addProperty("for", w)

    /** The `status` inside a `pause` / `resume` answer. */
    fun changed(o: JsonObject): DnsStatus? = o.obj("status")?.let(::status)

    fun pause(o: JsonObject): DnsPause = DnsPause(
        scope = o.str("scope").orEmpty(),
        until = o.str("until"),
        openEnd = o.bool("openEnd"),
        since = o.str("since"),
        byName = o.obj("by")?.str("name")?.takeIf { it.isNotBlank() },
        byMe = o.bool("byMe"),
        remainingSeconds = o.num("remainingSeconds")?.toLong(),
        minutes = o.num("minutes")?.toInt()?.takeIf { it > 0 },
    )

    /** `{ paused: true, until, remainingSeconds }`; null for anything else. */
    fun internet(o: JsonObject?): DnsInternet? {
        if (o == null || !o.bool("paused")) return null
        return DnsInternet(until = o.str("until"), remainingSeconds = o.num("remainingSeconds")?.toLong()?.coerceAtLeast(0))
    }

    fun may(o: JsonObject?): DnsMay = if (o == null) DnsMay() else DnsMay(
        pause = o.bool("pause"),
        resume = o.bool("resume"),
        extend = o.bool("extend"),
        reason = o.str("reason"),
        durations = o.arr("durations")
            ?.mapNotNull { e -> e.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asInt?.takeIf { it > 0 } }
            .orEmpty(),
        maxMinutes = o.num("maxMinutes")?.toInt() ?: 0,
        forever = o.bool("forever"),
    )

    /** `GET people`. */
    fun people(o: JsonObject): DnsPeople = DnsPeople(
        all = o.obj("all")?.let { a -> DnsAll(may(a.obj("may")), a.obj("pause")?.let(::pause)) },
        people = o.arr("people")?.objects()?.mapNotNull { p ->
            val id = p.num("userId")?.toInt() ?: return@mapNotNull null
            val devices = p.arr("devices")?.objects()?.mapNotNull { d ->
                val peer = d.num("peerId")?.toInt() ?: return@mapNotNull null
                DnsPersonDevice(
                    peerId = peer,
                    name = d.str("name").orEmpty(),
                    state = d.str("state").orEmpty(),
                    suspended = d.bool("suspended"),
                    pause = d.obj("pause")?.let(::pause),
                    may = may(d.obj("may")),
                    internetPaused = d.str("internetPaused")?.takeIf { it.isNotBlank() },
                )
            }.orEmpty()
            DnsPerson(
                userId = id,
                name = p.str("name").orEmpty(),
                self = p.bool("self"),
                may = may(p.obj("may")),
                devices = devices,
                // Plugin 1.1 says it (null included); an older one did not: the common one of the devices.
                pause = if (p.has("pause")) p.obj("pause")?.let(::pause) else devices.commonPause(),
                internet = internet(p.obj("internet")),
            )
        }.orEmpty(),
    )

    /** All devices suspended: the first one's suspension (as plugin 1.1 answers `people[].pause`). */
    private fun List<DnsPersonDevice>.commonPause(): DnsPause? =
        if (isNotEmpty() && all { it.suspended }) firstNotNullOfOrNull { it.pause } else null

    /** Body of `POST pause`: exactly one of `minutes` / `forever` / `extend`, and the target. */
    fun pauseBody(duration: DnsDuration, target: DnsTarget): JsonObject = targetBody(target).apply {
        when (duration) {
            is DnsDuration.Minutes -> addProperty("minutes", duration.minutes)
            DnsDuration.Forever -> addProperty("forever", true)
            is DnsDuration.Extend -> addProperty("extend", duration.minutes)
        }
    }

    /** Body of `POST resume`: `{}` for the asking device, else the target. */
    fun targetBody(target: DnsTarget): JsonObject = JsonObject().apply {
        when (target) {
            DnsTarget.Own -> Unit
            is DnsTarget.Peer -> addProperty("peerId", target.peerId)
            is DnsTarget.User -> addProperty("userId", target.userId)
            DnsTarget.All -> addProperty("all", true)
        }
    }

    /** `{ ok: false, code, error, reason }` of a refusal. */
    fun failed(body: JsonObject?, http: Int): DnsResult.Failed = DnsResult.Failed(
        code = body?.str("code")?.takeIf { it.isNotBlank() } ?: "http_$http",
        http = http,
        message = body?.str("error")?.takeIf { it.isNotBlank() }?.take(300),
        reason = body?.str("reason"),
    )

    private fun strings(a: JsonArray?): List<String> =
        a?.mapNotNull { e -> e.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString }.orEmpty()
}
