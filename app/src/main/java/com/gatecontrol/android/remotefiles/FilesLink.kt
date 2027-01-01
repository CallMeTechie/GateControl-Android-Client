package com.gatecontrol.android.remotefiles

import com.gatecontrol.android.remote.RemoteAccess
import com.gatecontrol.android.remotefiles.FilesJson.bool
import com.gatecontrol.android.remotefiles.FilesJson.int
import com.gatecontrol.android.remotefiles.FilesJson.long
import com.gatecontrol.android.remotefiles.FilesJson.str
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** A refusal of the file area as its code; never carries a name, a path or a ref. */
class FilesFault(val code: String, val at: Long? = null, val left: Int? = null, val wait: Int? = null) : Exception(code)

/** Where downloaded bytes go; a fault of the phone is told apart from one of the line ([FilesFault] `phone_…`). */
fun interface FilesSink {
    fun write(bytes: ByteArray, count: Int)
}

/**
 * The three addresses of GateControl for the files of one ticket (contract „Dateien für die GateControl-Apps“ §4). The
 * [ref] is a secret: only in the header [HEADER], never in an address, a log or [toString].
 */
class FilesLink(
    baseUrl: String,
    client: OkHttpClient,
    private val ref: String,
    /** It belongs to a terminal beside which the files were opened. */
    val ofTerminal: Boolean = false,
    /** Is the app still signed in as when the ticket was made? If not, the ref goes nowhere any more. */
    private val still: () -> Boolean = { true },
    /** That sign-in itself, for the one thing that is said after it: [bye]. */
    private val access: RemoteAccess? = null,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val base: HttpUrl = requireNotNull(baseUrl.toHttpUrlOrNull()) { "server address" }

    // no redirect: the ref would go along to wherever it leads
    private val http = client.newBuilder().followRedirects(false).followSslRedirects(false)
        .readTimeout(150, TimeUnit.SECONDS).writeTimeout(90, TimeUnit.SECONDS).callTimeout(0, TimeUnit.SECONDS).build()

    // a password or a change is never sent twice by OkHttp itself
    private val once = http.newBuilder().retryOnConnectionFailure(false).build()

    override fun toString(): String = "FilesLink"

    private fun address(vararg path: String): HttpUrl.Builder =
        base.newBuilder().query(null).fragment(null).encodedPath("/api/v1/client/remote/files").apply { path.forEach { addPathSegment(it) } }

    private fun request(url: HttpUrl): Request.Builder = Request.Builder().url(url).header(HEADER, ref).header("Accept", "application/json")

    /** `POST …/do`. [root]: as administrator. */
    suspend fun act(op: String, root: Boolean, body: JsonObject): JsonObject {
        body.addProperty("op", op)
        if (root) body.addProperty("as", "root")
        return post(if (op in READS) http else once, body.toString().toByteArray())
    }

    /**
     * The area closes. Said also after the app signed out or to another server: to the address this ticket is from and with
     * the sign-in it was made for. Nothing else is.
     */
    suspend fun bye() {
        val bytes = "{\"op\":\"bye\"}".toByteArray()
        val r = request(address("do").build()).post(OnceBody(bytes, 0, bytes.size, JSON) {}).apply { access?.sign(this) }.build()
        answer(once.newBuilder().callTimeout(15, TimeUnit.SECONDS).build().newCall(r), always = true) { }
    }

    private suspend fun post(client: OkHttpClient, bytes: ByteArray): JsonObject =
        ask(client, request(address("do").build()).post(OnceBody(bytes, 0, bytes.size, JSON) {}).build())

    /**
     * „Als Administrator“. The password goes from its characters straight into the bytes that are sent, never into a text
     * (which would stay in memory until Android tidies up); both are wiped, whatever becomes of the request.
     */
    suspend fun rootOn(password: CharArray?): JsonObject {
        val head = if (password == null) "{\"op\":\"root_on\"}" else "{\"op\":\"root_on\",\"password\":\""
        val bytes = ByteArray(head.length + if (password == null) 0 else password.size * 6 + 2)
        head.forEachIndexed { i, c -> bytes[i] = c.code.toByte() }
        try {
            if (password != null) {
                var at = head.length
                // every character as \uXXXX: nothing in it can end the text
                for (c in password) {
                    bytes[at++] = '\\'.code.toByte()
                    bytes[at++] = 'u'.code.toByte()
                    for (shift in intArrayOf(12, 8, 4, 0)) bytes[at++] = HEX[(c.code shr shift) and 15].code.toByte()
                }
                bytes[at++] = '"'.code.toByte()
                bytes[at] = '}'.code.toByte()
                password.fill('\u0000')
            }
            return post(once, bytes)
        } finally {
            password?.fill('\u0000')
            bytes.fill(0)
        }
    }

    /** One part of an upload: [count] bytes of [bytes] from [from] on belong at [at] → the next position. */
    suspend fun put(upload: String, at: Long, root: Boolean, bytes: ByteArray, from: Int, count: Int, onSent: (Long) -> Unit): Long {
        val url = address("upload", upload).addQueryParameter("at", at.toString()).apply { if (root) addQueryParameter("as", "root") }.build()
        val b = ask(once, request(url).put(OnceBody(bytes, from, count, BYTES, onSent)).build())
        return b.long("at") ?: throw FilesFault("other")
    }

    /**
     * What the server has ready under [key] (good once) into [sink], as fast as the sink takes it. Only through when the
     * answer ended cleanly and, with a length announced, every byte came. → the number of bytes
     */
    suspend fun download(key: String, root: Boolean, limit: Long, sink: FilesSink, onSize: (Long?) -> Unit = {}, onGot: (Long) -> Unit = {}): Long {
        val url = address("download", key).apply { if (root) addQueryParameter("as", "root") }.build()
        // without it OkHttp asks for gzip, and the length would be lost
        val call = once.newCall(request(url).header("Accept", "*/*").header("Accept-Encoding", "identity").build())
        return answer(call) { r ->
            if (r.code != 200) throw fault(r.code, read(r))
            val length = r.header("Content-Length")?.toLongOrNull()?.takeIf { it >= 0 }
            if (length != null && length > limit) throw FilesFault("too_large")
            onSize(length)
            val body = r.body
            var n = 0L
            val buf = ByteArray(64 * 1024)
            body.byteStream().use { input ->
                while (true) {
                    val got = try {
                        input.read(buf)
                    } catch (e: IOException) {
                        // a stream that was cut off ends here, never as „finished“
                        throw FilesFault(if (call.isCanceled()) "stopped" else "closed")
                    }
                    if (got < 0) break
                    n += got
                    if (n > limit) throw FilesFault("too_large")
                    sink.write(buf, got)
                    onGot(n)
                }
            }
            if (length != null && n != length) throw FilesFault("closed")
            n
        }
    }

    private suspend fun ask(client: OkHttpClient, r: Request): JsonObject = answer(client.newCall(r)) { res ->
        val body = read(res)
        if (res.code == 200 && body?.bool("ok") == true) body else throw fault(res.code, body)
    }

    private fun read(r: Response): JsonObject? = try {
        r.body.byteStream().use { input ->
            if (r.body.contentLength() > MAX_JSON) throw FilesFault("payload_too_large")
            val out = java.io.ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                if (out.size() + n > MAX_JSON) throw FilesFault("payload_too_large")
                out.write(buf, 0, n)
            }
            JsonParser.parseString(out.toString("UTF-8")).takeIf { it.isJsonObject }?.asJsonObject
        }
    } catch (e: IOException) {
        throw FilesFault("offline")
    } catch (e: OutOfMemoryError) {
        throw FilesFault("payload_too_large") // what was read is let go; the app lives on
    } catch (e: RuntimeException) {
        null // no JSON: a proxy, or not our server
    } catch (e: StackOverflowError) {
        null
    }

    /** Runs [call] and reads its answer away from the main thread; cancelled, the connection goes at once. */
    private suspend fun <T> answer(call: Call, always: Boolean = false, use: (Response) -> T): T {
        if (!always && !still()) throw FilesFault("ended")
        val r = suspendCancellableCoroutine { c ->
            c.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (c.isActive) c.resumeWithException(FilesFault("offline"))
                }

                override fun onResponse(call: Call, response: Response) {
                    if (c.isActive) c.resume(response) { _, value, _ -> value.close() } else response.close()
                }
            })
        }
        return r.use {
            coroutineScope {
                val reader = async(io) {
                    try {
                        use(r)
                    } catch (e: IOException) {
                        throw FilesFault("offline")
                    }
                }
                try {
                    reader.await()
                } catch (e: CancellationException) {
                    call.cancel() // the read that waits ends with it
                    throw e
                }
            }
        }
    }

    /** One body, sent once: OkHttp cannot repeat it by itself, whatever the server or the line does. */
    private class OnceBody(private val bytes: ByteArray, private val from: Int, private val count: Int, private val type: MediaType, private val onSent: (Long) -> Unit) : RequestBody() {
        private val used = AtomicBoolean()
        override fun contentType() = type
        override fun contentLength() = count.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) {
            if (!used.compareAndSet(false, true)) throw IOException("sent once")
            var at = 0
            while (at < count) {
                val n = minOf(32 * 1024, count - at)
                sink.write(bytes, from + at, n)
                sink.flush()
                at += n
                onSent(at.toLong())
            }
        }
    }

    companion object {
        const val HEADER = "X-GC-Remote-Ref"
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val BYTES = "application/octet-stream".toMediaType()
        private const val HEX = "0123456789abcdef"
        /** The largest answers: a text of 1 MB (up to 6 bytes a character in JSON) and a very full folder. */
        internal const val MAX_JSON = 12 * 1024 * 1024

        /** Asked twice they do no harm. */
        private val READS = setOf("list", "rights", "has_bin", "bin", "text", "find_go")
        private val CODE = Regex("^[a-z][a-z_]{1,39}$")
        private val NO_ACCESS = setOf("token_required", "scope_required", "no_user", "household_not_allowed")
        private val REFUSED = setOf("denied", "read_only", "sudo_off", "password_wrong", "account_locked", "no_sudo", "sudo_limited")
        private val OFF = setOf("device_disabled", "account_disabled")

        /** These end the area; what comes after them is up to the person ([FilesState.over]). */
        val ENDS = setOf("ended", "device_disabled", "account_disabled", "unauthorized", "not_allowed", "unavailable")

        /** The code of a refusal (contract §2, §10, §11). */
        fun fault(status: Int, b: JsonObject?): FilesFault {
            val named = (b?.str("error")?.takeIf { CODE.matches(it) } ?: b?.str("code")?.takeIf { CODE.matches(it) })
            val ours = b?.bool("ok") == false
            val code = when {
                status == 401 -> "unauthorized"
                status == 503 && named in OFF -> named!!
                status == 403 && (named == null || named !in REFUSED || named in NO_ACCESS) -> "not_allowed"
                status == 404 && !ours -> "unavailable"
                status == 429 && (named == null || !ours) -> "busy"
                named != null && ours -> named
                status == 413 -> "payload_too_large"
                status >= 500 -> "offline"
                else -> "other"
            }
            return FilesFault(code, at = b?.long("at"), left = b?.takeIf { it.has("left") }?.int("left"), wait = b?.takeIf { it.has("wait") }?.int("wait"))
        }
    }
}

/** `{ "k": v, … }` for a request; null leaves the key out. */
internal fun json(vararg p: Pair<String, Any?>): JsonObject = JsonObject().apply {
    p.forEach { (k, v) ->
        when (v) {
            null -> Unit
            is String -> addProperty(k, v)
            is Boolean -> addProperty(k, v)
            is Number -> addProperty(k, v)
            is JsonObject -> add(k, v)
            is List<*> -> add(k, JsonArray().apply { v.forEach { add(it as String) } })
            else -> throw IllegalArgumentException(k)
        }
    }
}
