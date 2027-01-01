package com.gatecontrol.android.data

import com.gatecontrol.android.common.LoginOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ThreadContextElement
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.CoroutineContext

/**
 * The sign-in (server and token) something was asked for with. Remembered before a request, compared after it: an
 * answer, or a change on its way, never ends up with the sign-in that came after it. Never prints the token.
 */
class SignIn internal constructor(val serverUrl: String, private val token: String, known: String?) {
    constructor(serverUrl: String, token: String) : this(serverUrl, token, null)

    /** Under this key the caches keep their data ([LoginOwner]), as it was when the sign-in was looked at. */
    val owner: String = known ?: LoginOwner.key(serverUrl, token)

    /** A server and a token. */
    val complete: Boolean get() = serverUrl.isNotEmpty() && token.isNotEmpty()

    /** The token, for the request header only. */
    fun header(): String = token

    override fun equals(other: Any?) = other is SignIn && other.serverUrl == serverUrl && other.token == token
    override fun hashCode() = 31 * serverUrl.hashCode() + token.hashCode()
    override fun toString() = "SignIn"

    companion object {
        private val bound = ThreadLocal<SignIn?>()

        /** The sign-in of the running [withSignIn], also where no coroutine is at hand (OkHttp); null outside. */
        fun bound(): SignIn? = bound.get()

        /** Held while the sign-in changes ([SetupRepository]) and while an answer is stored ([keep]). */
        internal val lock = Any()

        /** The app's sign-in and where its last known owner is kept ([SetupRepository]). */
        @Volatile internal var last: Pair<SetupRepository, LastOwner>? = null

        /** Odd while address and token are being replaced: whoever looks then would get one of each ([consistent]). */
        private val change = java.util.concurrent.atomic.AtomicLong()

        /** Replaces the sign-in; only under [lock]. */
        internal fun <T> changing(block: () -> T): T {
            change.incrementAndGet()
            try {
                return block()
            } finally {
                change.incrementAndGet()
            }
        }

        /** [read] as it was at one moment: looked at again when the sign-in was replaced meanwhile (a few ms; takes no lock). */
        internal fun <T> consistent(read: () -> T): T {
            // the change itself looks at what it replaces
            if (Thread.holdsLock(lock)) return read()
            while (true) {
                val before = change.get()
                if (before % 2 == 0L) {
                    val r = read()
                    if (change.get() == before) return r
                }
                Thread.sleep(1)
            }
        }
    }

    /** Carries the sign-in through a coroutine, whatever thread it runs on. */
    internal class Bound(val signIn: SignIn) : ThreadContextElement<SignIn?> {
        companion object Key : CoroutineContext.Key<Bound>

        override val key: CoroutineContext.Key<*> get() = Key
        override fun updateThreadContext(context: CoroutineContext): SignIn? = bound.get().also { bound.set(signIn) }
        override fun restoreThreadContext(context: CoroutineContext, oldState: SignIn?) {
            if (oldState == null) bound.remove() else bound.set(oldState)
        }
    }
}

/**
 * The key ([SignIn.owner]) of the last sign-in that could be read, kept outside the encrypted storage (it is a hash). While
 * the sign-in cannot be read, or its address got lost, the data on the phone is still that one's.
 */
interface LastOwner {
    var owner: String?
}

/** The app was signed in anew (or out) meanwhile: what was under way belongs to the former sign-in. */
class SignInChangedException : IOException("sign-in changed")

/** For a screen: what it starts belongs to the sign-in it was opened under (`launch(signIn.asContext())`). */
fun SignIn.asContext(): CoroutineContext = SignIn.Bound(this)

/**
 * The sign-in now (not [SignIn.complete] when signed out). While nobody can read it ([readSignIn]) its [SignIn.owner] is
 * the last one known: what is stored then lands with the data it belongs to.
 */
fun SetupRepository.signIn(): SignIn = SignIn.consistent {
    readSignIn() ?: SignIn(getServerUrl(), getApiToken(), lastOwner()?.owner)
}

/**
 * Whose the data on the phone is, for loading it and adding to it — not for deleting ([readSignIn]). Null: neither the
 * sign-in nor the last one is known, then nothing counts as loaded and nothing is written over it.
 */
fun SetupRepository.dataOwner(): String? = SignIn.consistent { readSignIn()?.owner ?: lastOwner()?.owner }

/**
 * Is what was kept under the key [kept] the present sign-in's? Yes as long as nobody knows who is signed in: settings are
 * not emptied because of a passing error ([KeepsSignInData.dropFormer] does it after a real change).
 */
fun SetupRepository.holds(kept: String?): Boolean = dataOwner().let { if (it == null) kept != null else kept == it }

private fun SetupRepository.lastOwner(): LastOwner? = SignIn.last?.takeIf { it.first === this }?.second

/**
 * The sign-in now, or null while nobody knows it: Android cannot read it though it is there (a passing error of its key
 * store), or only one of address and token is there (an address lost while the token stayed is put back,
 * [SetupRepository.restoreServerUrl]). Then nothing is given up. Whoever cleans up decides with this one look.
 */
fun SetupRepository.readSignIn(): SignIn? = SignIn.consistent {
    val now = SignIn(getServerUrl(), getApiToken())
    when {
        signInUnreadable(now) -> null
        now.serverUrl.isEmpty() != now.header().isEmpty() -> null
        else -> now
    }
}

/** Several looks at the sign-in ([read]: only getters) that belong together: none of them from before a change, another from after. */
fun <T> SetupRepository.atOneMoment(read: SetupRepository.() -> T): T = SignIn.consistent { read() }

/** Address, token or the key of the data is stored, but Android does not give it away at the moment. */
private fun SetupRepository.signInUnreadable(now: SignIn): Boolean =
    (now.serverUrl.isEmpty() && hasStoredServerUrl()) || (now.header().isEmpty() && hasStoredApiToken()) || LoginOwner.kept?.unreadable() == true

fun SetupRepository.signInUnreadable(): Boolean = SignIn.consistent { signInUnreadable(SignIn(getServerUrl(), getApiToken())) }

/**
 * Is [s] still the sign-in? One that cannot be read for a moment has not changed, and the same person with a new token
 * ([SetupRepository.save]) goes on with everything that is under way.
 */
fun SetupRepository.isStill(s: SignIn): Boolean {
    fun same(now: String, then: String, stored: () -> Boolean) = now == then || (now.isEmpty() && stored())
    if (same(getServerUrl(), s.serverUrl, ::hasStoredServerUrl) && same(getApiToken(), s.header(), ::hasStoredApiToken)) return true
    // complete, or nobody knows it and the last one known is that of [s]
    return atOneMoment { signIn().let { it.owner.isNotEmpty() && it.owner == s.owner && (it.complete || readSignIn() == null) } }
}

/**
 * Loads or changes something on the server under one sign-in — the common place for every repository that keeps what it
 * gets. The sign-in is remembered first; each request of [block] goes out with it or not at all, an answer that comes
 * after a change is not delivered, [keep] stores nothing any more. Then the result is [changed]. Inside another
 * [withSignIn] the outer one counts.
 */
suspend fun <T> SetupRepository.withSignIn(changed: () -> T, block: suspend (SignIn) -> T): T {
    val outer = currentCoroutineContext()[SignIn.Bound]
    val mine = outer?.signIn ?: signIn()
    if (!isStill(mine)) return changed()
    val result = try {
        if (outer != null) block(mine) else withContext(SignIn.Bound(mine)) { block(mine) }
    } catch (e: SignInChangedException) {
        return changed()
    }
    return if (isStill(mine)) result else changed()
}

/**
 * Stores something of [s] (state, file, settings): [store] runs while [s] is the sign-in and a change of it waits until
 * it is done; otherwise [SignInChangedException]. Short, without network.
 */
fun <T> SetupRepository.keep(s: SignIn, store: () -> T): T = synchronized(SignIn.lock) {
    if (!isStill(s)) throw SignInChangedException()
    store()
}

/**
 * Replaces the sign-in by [save] only while [former] is still the very one (server and token): what was decided about it
 * does not count for another. False: it is another by now, nothing was stored.
 */
fun SetupRepository.replace(former: SignIn, save: () -> Unit): Boolean = synchronized(SignIn.lock) {
    if (SignIn(getServerUrl(), getApiToken()) != former) return false
    save()
    true
}

/** As [keep] for a [store] that suspends: the caller's own mutex also covers its clean-up after a change. */
suspend fun <T> SetupRepository.keepSuspending(s: SignIn, store: suspend () -> T): T {
    if (!isStill(s)) throw SignInChangedException()
    return store()
}

/**
 * Starts [block] in this scope under [signIn] — the one of this moment, not of when it gets its turn; dropped after a
 * change of it.
 */
fun CoroutineScope.launchSignedIn(
    setup: SetupRepository,
    signIn: SignIn = SignIn.bound() ?: setup.signIn(),
    block: suspend CoroutineScope.() -> Unit,
): Job = launch(SignIn.Bound(signIn)) { setup.withSignIn(changed = {}) { block() } }

/** A repository that keeps something of the sign-in beyond one request: on the phone or in memory. */
interface KeepsSignInData {
    /**
     * After a change of the sign-in, and when the app starts: nothing of a former one stays. Only what is not the present
     * sign-in's goes: [owner] is its key ([SignIn.owner]), read once for everybody ([readSignIn]).
     */
    suspend fun dropFormer(owner: String)

    /** The sign-in really became another one: for what carries no owner's key. Not called on the first start of this version. */
    suspend fun changed() = Unit

    /** The server no longer takes the token ([SetupRepository.expire]): copies go, what is unsent stays. */
    suspend fun signedOut() = Unit
}

/** Something the person did that has not reached the server yet. */
interface HoldsUnsent {
    suspend fun unsent(): Int
}

/**
 * A job that waited (for a network) under the sign-in with the key [owner] (null: queued by an older version): [block] in
 * that sign-in, [former] when it is another one by now, [later] while it cannot be read.
 */
suspend fun <T> SetupRepository.forOwner(owner: String?, later: () -> T, former: () -> T, block: suspend () -> T): T {
    val now = readSignIn() ?: return later()
    if (owner != null && owner != now.owner) return former()
    return withSignIn(changed = former) { block() }
}
