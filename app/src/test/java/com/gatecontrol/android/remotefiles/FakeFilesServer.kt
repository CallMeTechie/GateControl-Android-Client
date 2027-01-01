package com.gatecontrol.android.remotefiles

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okhttp3.mockwebserver.SocketPolicy
import okio.Buffer
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * The three addresses of GateControl with a device that exists only in memory (contract „Dateien für die GateControl-Apps“).
 * [before] may answer in place of the server: lost answers, refusals, a cut line.
 */
class FakeFilesServer : AutoCloseable {
    class Up(val dir: String, val name: String, val size: Long, val stamp: String?) {
        val data = Buffer()
    }

    val web = MockWebServer()
    val files = ConcurrentHashMap<String, ByteArray>()
    val folders = ConcurrentHashMap.newKeySet<String>().apply { addAll(listOf("/", "/home", "/home/demo")) }
    val uploads = ConcurrentHashMap<String, Up>()
    val downloads = ConcurrentHashMap<String, ByteArray>()
    /** What was asked, without what is in it: „list“, „PUT 0+5“, „GET“. */
    val seen = CopyOnWriteArrayList<String>()
    val bodies = CopyOnWriteArrayList<JsonObject>()
    val requests = CopyOnWriteArrayList<RecordedRequest>()
    @Volatile var ref = REF
    @Volatile var before: (String, JsonObject?, RecordedRequest) -> MockResponse? = { _, _, _ -> null }
    @Volatile var write = true
    @Volatile var sudo = false
    @Volatile var bin = true
    @Volatile var length = true
    private var n = 0

    init {
        web.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse = answer(request)
        }
        web.start()
    }

    fun link(terminal: Boolean = false, ref: String = REF) = FilesLink(web.url("/").toString(), OkHttpClient(), ref, terminal)

    private fun key() = "%024x".format(++n)

    private fun answer(r: RecordedRequest): MockResponse {
        requests += r
        val path = r.requestUrl!!.encodedPath.removePrefix("/api/v1/client/remote/files")
        val at = r.requestUrl!!.queryParameter("at")
        val body = if (path == "/do") JsonParser.parseString(r.body.clone().readUtf8()).asJsonObject else null
        val op = body?.get("op")?.asString ?: if (r.method == "PUT") "PUT $at+${r.bodySize}" else "GET"
        seen += op
        body?.let { bodies += it }
        before(op, body, r)?.let { return it }
        if (r.getHeader("X-GC-Remote-Ref") != ref) return refuse(410, "ended")
        return when {
            body != null -> act(op, body)
            r.method == "PUT" -> part(path.removePrefix("/upload/"), at!!.toLong(), r)
            else -> {
                val d = downloads.remove(path.removePrefix("/download/")) ?: return refuse(404, "not_found")
                val m = MockResponse().setHeader("Content-Type", "application/octet-stream")
                if (length) m.setBody(Buffer().write(d)) else m.setChunkedBody(Buffer().write(d), 1000)
            }
        }
    }

    private fun part(id: String, at: Long, r: RecordedRequest): MockResponse {
        val u = uploads[id] ?: return refuse(404, "not_found")
        if (at != u.data.size) return refuse(409, "offset", "at" to u.data.size)
        r.body.readAll(u.data)
        return ok("at" to u.data.size)
    }

    private fun full(dir: String, name: String) = if (dir == "/") "/$name" else "$dir/$name"

    private fun act(op: String, b: JsonObject): MockResponse {
        fun s(k: String) = b.get(k)?.takeIf { it.isJsonPrimitive }?.asString
        fun dir() = text(s("dir")!!)
        fun names() = b.getAsJsonArray("ids").map { text(it.asString) }
        if (!write && op in listOf("mkdir", "upload", "remove", "rename", "paste", "chmod")) return refuse(403, "read_only")
        return when (op) {
            "start" -> ok("dir" to id("/home/demo"), "home" to id("/home/demo"), "write" to write, "account" to "demo", "sudo" to sudo)
            "bye", "root_off", "upload_cancel" -> {
                s("upload")?.let { uploads.remove(it) }
                ok()
            }
            "list" -> list(dir())
            "mkdir" -> {
                folders += full(dir(), s("name")!!)
                ok("id" to id(s("name")!!))
            }
            "folders" -> {
                var d = dir()
                b.getAsJsonArray("names").forEach {
                    d = full(d, it.asString)
                    folders += d
                }
                ok("dir" to id(d))
            }
            "has_bin" -> ok("bin" to bin)
            "rename" -> {
                val old = full(dir(), text(s("id")!!))
                files.remove(old)?.let { files[full(dir(), s("name")!!)] = it }
                ok("id" to id(s("name")!!))
            }
            "remove" -> {
                val gone = JsonArray()
                val failed = JsonArray()
                names().forEach { x ->
                    if (!bin && b.get("forever")?.asBoolean != true) failed.add(JsonObject().apply { addProperty("id", id(x)); addProperty("code", "no_trash") })
                    else {
                        files.remove(full(dir(), x))
                        gone.add(id(x))
                    }
                }
                ok("done" to gone, "failed" to failed)
            }
            "upload" -> {
                val name = s("name") ?: text(s("id")!!)
                val taken = files.containsKey(full(dir(), name))
                if (taken && s("taken") == "ask") return refuse(409, "exists")
                val real = if (taken && s("taken") == "both") name.substringBeforeLast('.') + " (1)." + name.substringAfterLast('.') else name
                val k = key()
                uploads[k] = Up(dir(), real, b.get("size").asLong, s("stamp"))
                ok("upload" to k, "part" to 8 * 1024 * 1024, "name" to real)
            }
            "upload_finish" -> {
                val u = uploads[s("upload")!!] ?: return refuse(404, "not_found")
                if (u.data.size < u.size) return refuse(409, "offset", "at" to u.data.size)
                val at = full(u.dir, u.name)
                if (u.stamp != null && stamp(files[at]) != u.stamp) return refuse(409, "stale")
                uploads.remove(s("upload")!!)
                files[at] = u.data.readByteArray()
                ok("id" to id(u.name), "stamp" to stamp(files[at]))
            }
            "text" -> {
                val x = files[full(dir(), text(s("id")!!))] ?: return refuse(404, "not_found")
                ok("text" to String(x), "latin1" to false, "stamp" to stamp(x), "mtime" to 1_798_748_000, "locked" to false, "rights" to "r1", "danger" to null, "dir" to s("dir"), "id" to s("id"))
            }
            "download" -> {
                val x = files[full(dir(), text(s("id")!!))] ?: return refuse(404, "not_found")
                ok("download" to key().also { downloads[it] = x })
            }
            "zip" -> ok("download" to key().also { downloads[it] = ByteArray(5000) { 7 } }, "name" to "demo.zip", "files" to 2, "size" to 10_000, "left" to 0, "links" to JsonArray())
            else -> refuse(400, "invalid")
        }
    }

    private fun list(d: String): MockResponse {
        if (d !in folders) return refuse(404, "not_found")
        val e = JsonArray()
        fun inside(p: String) = p != d && p.substringBeforeLast('/').ifEmpty { "/" } == d
        folders.filter(::inside).sorted().forEach { e.add(JsonObject().apply { addProperty("id", id(it.substringAfterLast('/'))); addProperty("name", it.substringAfterLast('/')); addProperty("type", "dir"); addProperty("mtime", 1_798_748_000) }) }
        files.filterKeys(::inside).toSortedMap().forEach { (p, x) ->
            e.add(JsonObject().apply { addProperty("id", id(p.substringAfterLast('/'))); addProperty("name", p.substringAfterLast('/')); addProperty("type", "file"); addProperty("size", x.size); addProperty("mtime", 1_798_748_000) })
        }
        val c = JsonArray().apply { add(JsonObject().apply { addProperty("dir", id("/")); addProperty("name", "/") }) }
        var p = ""
        d.split('/').filter { it.isNotEmpty() }.forEach {
            p += "/$it"
            c.add(JsonObject().apply { addProperty("dir", id(p)); addProperty("name", it) })
        }
        return ok("dir" to id(d), "crumbs" to c, "entries" to e, "more" to false)
    }

    override fun close() = web.shutdown()

    companion object {
        val REF = "Q".repeat(43)
        fun id(s: String): String = Base64.getUrlEncoder().withoutPadding().encodeToString(s.toByteArray())
        fun text(s: String) = String(Base64.getUrlDecoder().decode(s))
        fun stamp(x: ByteArray?) = if (x == null) "-" else "s" + x.contentHashCode()

        private fun body(p: Array<out Pair<String, Any?>>) = JsonObject().apply {
            p.forEach { (k, v) ->
                when (v) {
                    null -> Unit
                    is com.google.gson.JsonElement -> add(k, v)
                    is Number -> addProperty(k, v)
                    is Boolean -> addProperty(k, v)
                    else -> addProperty(k, v.toString())
                }
            }
        }

        fun ok(vararg p: Pair<String, Any?>): MockResponse = MockResponse().setHeader("Content-Type", "application/json").setBody(body(p).apply { addProperty("ok", true) }.toString())
        fun refuse(status: Int, code: String, vararg p: Pair<String, Any?>): MockResponse =
            MockResponse().setResponseCode(status).setHeader("Content-Type", "application/json").setBody(body(p).apply { addProperty("ok", false); addProperty("error", code) }.toString())
        fun cut(): MockResponse = MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST)
    }
}
