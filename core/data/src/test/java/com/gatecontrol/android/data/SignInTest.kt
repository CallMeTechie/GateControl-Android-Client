package com.gatecontrol.android.data

import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SignInTest {
    private val stored = java.util.concurrent.ConcurrentHashMap<String, Any>()
    @Volatile private var readable = true
    private val storage = mockk<EncryptedStorage> {
        every { getString(any(), any()) } answers { if (readable) stored[firstArg<String>()] as? String ?: secondArg() else secondArg() }
        every { contains(any()) } answers { stored.containsKey(firstArg<String>()) }
        every { commitBatch(*anyVararg()) } answers { firstArg<Array<Pair<String, Any>>>().forEach { stored[it.first] = it.second } }
        every { clear(any()) } answers { stored.keys.retainAll(firstArg<Set<String>>()); Unit }
        every { putString(any(), any()) } answers { stored[firstArg()] = secondArg<String>() }
        every { remove(any()) } answers { stored.remove(firstArg<String>()); Unit }
    }
    private val setup = SetupRepository(storage).apply { save("https://one.example", "t1", 1) }

    @Test
    fun `another token, another server or signed out is a change, the same again is none`() {
        val s = setup.signIn()
        setup.save("https://one.example", "t1", 1)
        assertTrue(setup.isStill(s))
        setup.save("https://one.example", "t2", 1)
        assertFalse(setup.isStill(s))
        setup.save("https://two.example", "t1", 1)
        assertFalse(setup.isStill(s))
        setup.clear()
        assertFalse(setup.isStill(s))
    }

    @Test
    fun `a sign-in that cannot be read for a moment has not changed`() {
        val s = setup.signIn()
        readable = false
        assertTrue(setup.isStill(s))
        assertNull(setup.readSignIn())
    }

    @Test
    fun `the same server in another spelling keeps its data, another server does not`() {
        val owner = setup.signIn().owner
        setup.save("HTTPS://One.example:443/", "t1", 1)
        assertEquals("https://one.example", setup.getServerUrl())
        assertEquals(owner, setup.signIn().owner)
        setup.save("https://Two.example/", "t1", 1)
        assertEquals("https://two.example", setup.getServerUrl())
        assertFalse(owner == setup.signIn().owner)
    }

    @Test
    fun `a new token of the same person keeps the data, also twice and after a restart, an unconfirmed one does not`() {
        val owner = setup.signIn().owner
        val before = setup.signIn()
        setup.save("https://one.example", "t2", 1, samePerson = true)
        assertEquals(owner, setup.signIn().owner)
        assertTrue(setup.isStill(before), "what is under way goes on")
        setup.save("https://one.example/", "t3", 1, samePerson = true)
        assertEquals(owner, SetupRepository(storage).signIn().owner)
        assertTrue(setup.isStill(before), "also after the second new token")
        setup.save("https://one.example", "t4", 1)
        assertFalse(owner == setup.signIn().owner)
        assertFalse(setup.isStill(before))
    }

    @Test
    fun `a refused token signs out, its sign-in stays known until the next`() {
        val owner = setup.signIn().owner
        setup.expire()
        assertFalse(setup.isConfigured())
        assertTrue(setup.isExpired())
        assertEquals(owner, setup.readSignIn()?.owner)
        setup.save("https://one.example", "t2", 1, samePerson = true)
        assertTrue(setup.isConfigured())
        assertEquals(owner, setup.signIn().owner)
    }

    @Test
    fun `a job that waited is only done in its own sign-in`() = runBlocking {
        val owner = setup.signIn().owner
        suspend fun run(of: String?) = setup.forOwner(of, later = { "later" }, former = { "former" }) { "done" }
        assertEquals("done", run(owner))
        assertEquals("done", run(null))
        readable = false
        assertEquals("later", run(owner))
        readable = true
        setup.save("https://two.example", "t2", 1)
        assertEquals("former", run(owner))
    }

    @Test
    fun `half a sign-in is none - nobody cleans up because of it`() {
        stored.remove("api_token")
        assertNull(setup.readSignIn())
        stored["api_token"] = "t1"
        stored.remove("server_url")
        assertNull(setup.readSignIn())
        stored.remove("api_token")
        assertEquals("", setup.readSignIn()?.owner)
    }

    @Test
    fun `whoever looks while it is saved sees the one before or the one after, never one of each`() {
        // the storage replaces one value after the other, as the real one does
        every { storage.commitBatch(*anyVararg()) } answers {
            firstArg<Array<Pair<String, Any>>>().forEach {
                stored[it.first] = it.second
                Thread.sleep(1)
            }
        }
        val whole = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        fun key(url: String, token: String) = SignIn(url, token).owner
        val first = setup.signIn().owner
        whole += first
        whole += key("https://two.example", "u")
        var run = true
        val readers = List(3) { thread { while (run) setup.readSignIn()?.let { seen += it.owner } } }
        repeat(40) {
            setup.save("https://two.example", "u", 1)
            setup.save("https://one.example", "t1", 1)
        }
        // the same person, new token each time: always the same data
        repeat(40) { setup.save("https://one.example", "n$it", 1, samePerson = true) }
        run = false
        readers.forEach { it.join(5_000) }
        assertEquals(emptySet<String>(), seen - whole)
    }

    @Test
    fun `while nobody can read the sign-in the data stays the last one's`() {
        val owner = setup.signIn().owner
        readable = false
        assertNull(setup.readSignIn())
        assertEquals(owner, setup.signIn().owner)
        assertEquals(owner, setup.dataOwner())
        val during = setup.signIn()
        readable = true
        assertTrue(setup.isStill(during), "what began meanwhile goes on")
        stored.remove("server_url")
        assertEquals(owner, setup.signIn().owner)
        assertTrue(setup.isStill(during), "a lost address is no other sign-in")
        setup.restoreServerUrl("https://one.example")
        setup.save("https://two.example", "t2", 1)
        assertFalse(setup.isStill(during), "but not under another sign-in")
        stored.remove("server_url")
        assertNotEquals(owner, setup.dataOwner())
        // nothing known at all: nobody's
        setup.clear()
        stored["api_token"] = "t2"
        assertNull(setup.dataOwner())
    }

    @Test
    fun `the sign-in and its number change together`() {
        var early = 0
        // called where the number changes: whoever looks at both then has to wait until the change is through
        val job = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined).launch {
            setup.revision.drop(1).collect {
                val reader = thread { setup.atOneMoment { revision.value to readSignIn() } }
                reader.join(150)
                if (!reader.isAlive) early++
            }
        }
        setup.save("https://two.example", "t2", 1)
        setup.expire()
        setup.save("https://two.example", "t3", 1)
        stored.remove("server_url")
        setup.restoreServerUrl("https://two.example")
        setup.clear()
        job.cancel()
        assertEquals(0, early)
    }

    @Test
    fun `it never prints the token`() = assertEquals("SignIn", setup.signIn().toString())

    @Test
    fun `after a change the result is not handed out and nothing more is stored`() = runBlocking {
        var kept = false
        val r = setup.withSignIn(changed = { "changed" }) { s ->
            setup.save("https://one.example", "t2", 1)
            setup.keep(s) { kept = true }
            "answer"
        }
        assertEquals("changed", r)
        assertFalse(kept)
        assertThrows(SignInChangedException::class.java) { setup.keep(SignIn("https://one.example", "t1")) { kept = true } }
        assertFalse(kept)
    }

    @Test
    fun `the sign-in goes along on every thread and into nested work, and ends with it`() = runBlocking {
        setup.withSignIn(changed = {}) { outer ->
            withContext(Dispatchers.IO) { assertEquals(outer, SignIn.bound()) }
            setup.save("https://one.example", "t2", 1)
            // nested: still the outer one, so it does not start at all
            assertEquals("no", setup.withSignIn(changed = { "no" }) { "yes" })
        }
        assertNull(SignIn.bound())
        withContext(Dispatchers.IO) { assertNull(SignIn.bound()) }
    }

    @Test
    fun `work started before a change does not begin after it`() = runBlocking {
        var ran = false
        val s = setup.signIn()
        setup.save("https://one.example", "t2", 1)
        CoroutineScope(Dispatchers.Default).launchSignedIn(setup, s) { ran = true }.join()
        assertFalse(ran)
    }

    @Test
    fun `a change waits until what is being stored is stored`() {
        val inside = CountDownLatch(1)
        val go = CountDownLatch(1)
        val s = setup.signIn()
        var tokenWhileStoring = ""
        val storing = thread {
            setup.keep(s) {
                inside.countDown()
                go.await(5, TimeUnit.SECONDS)
                tokenWhileStoring = setup.getApiToken()
            }
        }
        inside.await(5, TimeUnit.SECONDS)
        val changing = thread { setup.save("https://one.example", "t2", 1) }
        changing.join(200)
        assertTrue(changing.isAlive)
        go.countDown()
        storing.join(5_000)
        changing.join(5_000)
        assertEquals("t1", tokenWhileStoring)
        assertEquals("t2", setup.getApiToken())
    }
}
