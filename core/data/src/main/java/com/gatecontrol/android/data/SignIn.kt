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
class SignIn(val serverUrl: String, private val token: String) {
    /** Under this key the caches keep their data ([LoginOwner]). */
    val owner: String by lazy { LoginOwner.key(serverUrl, token) }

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

/** The app was signed in anew (or out) meanwhile: what was under way belongs to the former sign-in. */
class SignInChangedException : IOException("sign-in changed")

/** For a screen: what it starts belongs to the sign-in it was opened under (`launch(signIn.asContext())`). */
fun SignIn.asContext(): CoroutineContext = SignIn.Bound(this)

/** The sign-in now (not [SignIn.complete] when signed out). */
fun SetupRepository.signIn(): SignIn = SignIn(getServerUrl(), getApiToken())

/** Server and token can be read: false while Android's key store fails for a moment though they are there. */
fun SetupRepository.signInReadable(): Boolean =
    !(getServerUrl().isEmpty() && hasStoredServerUrl()) && !(getApiToken().isEmpty() && hasStoredApiToken())

/** Is [s] still the sign-in? One that cannot be read for a moment has not changed. */
fun SetupRepository.isStill(s: SignIn): Boolean {
    fun same(now: String, then: String, stored: () -> Boolean) = now == then || (now.isEmpty() && stored())
    return same(getServerUrl(), s.serverUrl, ::hasStoredServerUrl) && same(getApiToken(), s.header(), ::hasStoredApiToken)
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
     * sign-in's goes. Not called while the sign-in cannot be read ([signInReadable]).
     */
    suspend fun dropFormer()
}
