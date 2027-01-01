package com.gatecontrol.android.drive

import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.network.ApiClient
import com.gatecontrol.android.network.ApiClientProvider
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import retrofit2.Response
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * A large upload that is ended in the middle (Android stops the job after some ten minutes) goes on where the server has
 * it, against the rules of GateControl's resumable media: whole chunks count, a part starts where the upload stands.
 */
class DriveResumeTest {
    @TempDir lateinit var dir: File

    private val chunk = 64 * 1024
    private val mb = 1024 * 1024

    private inner class Server {
        val uploads = HashMap<String, ByteArrayOutputStream>()
        var received = 0L
        var mismatches = 0
        /** It is still at the last part of it. */
        var stuck = false
        val digests = mutableListOf<String?>()
        /** After so many bytes of this run the app is ended, in the middle of a part. */
        var endAfter = Long.MAX_VALUE
        val client = mockk<ApiClient>()

        private fun json(s: String): JsonObject = JsonParser.parseString(s).asJsonObject

        init {
            coEvery { client.pluginMediaUploadHead(any(), any()) } answers {
                val up = uploads[secondArg<String>()]
                if (up == null) Response.error(404, "".toResponseBody("application/json".toMediaType()))
                else Response.success(null, Headers.headersOf("Upload-Offset", up.size().toString()))
            }
            coEvery { client.pluginMediaUploadPart(any(), any(), any(), any(), any()) } answers {
                val id = secondArg<Map<String, String>>()["uploadId"]!!
                val (start, _, total) = Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(thirdArg<String>())!!.destructured
                digests += arg<String?>(4)
                if (stuck) return@answers Response.error(409, """{"ok":false,"code":"busy"}""".toResponseBody("application/json".toMediaType()))
                val at = uploads[id]?.size() ?: 0
                if (start.toInt() != at) {
                    mismatches++
                    return@answers Response.error(409, """{"ok":false,"code":"offset_mismatch","offset":$at}""".toResponseBody("application/json".toMediaType()))
                }
                val bytes = Buffer().also { arg<RequestBody>(3).writeTo(it) }.readByteArray()
                val up = uploads.getOrPut(id) { ByteArrayOutputStream() }
                if (received + bytes.size > endAfter) {
                    val part = (endAfter - received).toInt()
                    up.write(bytes, 0, part / chunk * chunk)
                    received = endAfter
                    throw CancellationException("the app ended")
                }
                up.write(bytes)
                received += bytes.size
                Response.success(json(if (up.size() < total.toInt()) """{"ok":true,"complete":false,"offset":${up.size()}}""" else """{"ok":true,"complete":true,"mediaId":"${"a".repeat(32)}"}"""))
            }
        }

        fun api() = DriveApi(
            mockk<SetupRepository>(relaxed = true) { every { getServerUrl() } returns "https://one.example"; every { isConfigured() } returns true },
            mockk<ApiClientProvider> { every { getClient(any()) } returns client; every { mediaClient(any()) } returns client }, mockk(relaxed = true), mockk(relaxed = true),
        )
    }

    private fun sha(f: File) = java.security.MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    private fun file(size: Int) = File(dir, "f").apply { writeBytes(ByteArray(size) { (it * 31 / 7).toByte() }) }

    @Test
    fun `ended again and again - each run goes on, hardly a byte goes twice`() = runBlocking {
        val server = Server()
        val f = file(30 * mb)
        var runs = 0
        var done: DResult<String>? = null
        while (done == null && runs < 10) {
            runs++
            // each run gets 10 MB through, then Android stops it; a new process knows nothing but the id of the file
            server.endAfter = server.received + 10 * mb
            val seen = mutableListOf<Long>()
            done = try {
                server.api().uploadKept(f, "application/pdf", "3f2c9a10-1111-2222-3333-444455556666", sha(f)) { seen += it }
            } catch (_: CancellationException) {
                null
            }
            if (runs == 2) assertTrue(seen.first() >= 9L * mb, "the list goes on from there too: ${seen.first()}")
        }
        assertTrue(done is DResult.Ok, "$done")
        assertTrue(runs in 3..4, "$runs runs")
        assertTrue(server.received < 30L * mb + runs * chunk, "${server.received} bytes for ${30 * mb}")
        assertEquals(0, server.mismatches)
        assertArrayEquals(f.readBytes(), server.uploads.values.single().toByteArray())
    }

    @Test
    fun `the server forgot it - from the beginning, under the same id`() = runBlocking {
        val server = Server()
        val f = file(12 * mb)
        server.endAfter = 9L * mb
        runCatching { server.api().uploadKept(f, null, "abcdefgh", sha(f)) }
        server.uploads.clear()
        server.endAfter = Long.MAX_VALUE
        assertTrue(server.api().uploadKept(f, null, "abcdefgh", sha(f)) is DResult.Ok)
        assertArrayEquals(f.readBytes(), server.uploads.values.single().toByteArray())
    }

    @Test
    fun `all of it is there without an id - trouble of the server, no refusal of the file`() = runBlocking {
        val server = Server()
        val f = file(9 * mb)
        server.uploads["abcdefgh"] = ByteArrayOutputStream().apply { write(f.readBytes()) }
        assertEquals(DResult.Failed("incomplete", 503), server.api().uploadKept(f, null, "abcdefgh", sha(f)))
        // busy for good
        server.uploads.clear()
        server.stuck = true
        val r = server.api().uploadKept(f, null, "abcdefgh", sha(f)) as DResult.Failed
        assertEquals("busy" to 503, r.code to r.http)
    }

    @Test
    fun `every part says what the whole file is`() = runBlocking {
        val server = Server()
        val f = file(17 * mb)
        assertTrue(server.api().uploadKept(f, null, "abcdefgh", sha(f)) is DResult.Ok)
        val want = "sha-256=:" + java.util.Base64.getEncoder().encodeToString(java.security.MessageDigest.getInstance("SHA-256").digest(f.readBytes())) + ":"
        assertEquals(listOf(want, want, want), server.digests)
    }
}
