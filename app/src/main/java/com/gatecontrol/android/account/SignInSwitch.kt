package com.gatecontrol.android.account

import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import com.gatecontrol.android.data.readSignIn
import com.gatecontrol.android.R
import com.gatecontrol.android.chat.ChatRepository
import com.gatecontrol.android.common.ServerAddress
import com.gatecontrol.android.data.HoldsUnsent
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.replace
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.data.signInUnreadable
import com.gatecontrol.android.drive.DriveTransfers
import com.gatecontrol.android.familie.shopping.ShoppingRepository
import com.gatecontrol.android.gatedrop.GateDropStore
import com.gatecontrol.android.media.offline.MediaOffline
import com.gatecontrol.android.network.ApiClientProvider
import com.gatecontrol.android.notizen.NotizenRepository
import com.gatecontrol.android.notizen.NotizenShopping
import com.gatecontrol.android.profile.ProfileJson
import com.gatecontrol.android.vault.VaultRepository
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

enum class UnsentKind { MESSAGES, SHOPPING, NOTES, VAULT, TRANSFERS, INPUTS, DOWNLOADS }

/**
 * Why ([PersonMark.Verdict]): [newName] the name the number has now; null when the name fits and the installation is another,
 * or ([newNumber]) the number, or ([unnamed]) the server does not say its installation now.
 */
data class Unclear(val newName: String?, val newNumber: Boolean = false, val unnamed: Boolean = false)

/** What the person says to what waits ([Unsent]). */
enum class UnsentAnswer {
    /** Switch; what waits is lost. */
    SWITCH,

    /** It is theirs: switch, and it goes on ([Unsent.unclear] only). */
    KEEP,

    /** No switch: everything stays as it is. */
    LATER,
}

/** What a change of the sign-in would lose: how many of each kind have not reached the server yet. */
data class Unsent(
    val counts: Map<UnsentKind, Int> = emptyMap(),
    /** The server did not say right now whose the token is: later it may well be the same person, and nothing is lost. */
    val personUnknown: Boolean = false,
    /** Not certain whether it is the same person: they are asked. */
    val unclear: Unclear? = null,
) {
    val isEmpty: Boolean get() = counts.values.none { it > 0 }

    /** The kinds with something waiting, in their fixed order. */
    val waiting: List<Pair<UnsentKind, Int>> get() = UnsentKind.entries.mapNotNull { k -> counts[k]?.takeIf { it > 0 }?.let { k to it } }
}

/** Before another server or token is saved: is it still the same person, and what would be lost if not? */
interface SignInSwitch {
    /** [samePerson]: everything on the phone stays theirs. Otherwise [unsent] is asked about first. */
    data class Check(val samePerson: Boolean, val unsent: Unsent, /** The sign-in this is about; null: nobody asked (tests). */ val former: SignIn? = null)

    /**
     * [token] null: not known yet (a setup code) — only says something about another server. Null: Android does not give
     * the stored sign-in away at the moment, so nobody knows what would be lost — stop and try again.
     */
    suspend fun check(serverUrl: String, token: String?): Check?

    /** Does more wait by now than [check] named? Then its answer does not cover it. */
    suspend fun grown(check: Check): Boolean = false

    /**
     * The person read in [check] what goes and switched all the same; the new sign-in is stored. Downloads named there go
     * too, though it may not be certain that somebody else is signed in now; so do sends without an owner.
     */
    suspend fun letGo(check: Check) = Unit

    /** The person said that what [check] named is theirs, and the new sign-in is stored: what had no owner gets this one. */
    suspend fun kept(check: Check) = Unit

    companion object {
        /** Nothing to ask (tests). */
        val NONE: SignInSwitch = object : SignInSwitch {
            override suspend fun check(serverUrl: String, token: String?) = Check(false, Unsent())
        }
    }
}

/** What was decided about the former sign-in: [check] and the person's [answer]. */
class Decided(val check: SignInSwitch.Check, val answer: UnsentAnswer) {
    val samePerson: Boolean get() = check.samePerson || answer == UnsentAnswer.KEEP
}

/** Asks the person ([ask]) about [check]; null: later. */
suspend fun SignInSwitch.Check.decide(ask: suspend (Unsent) -> UnsentAnswer): Decided? =
    ask(unsent).takeIf { it != UnsentAnswer.LATER }?.let { Decided(this, it) }

/**
 * Stores the new sign-in by [save] as [decided]. Time went by since the person was asked: when another sign-in came
 * meanwhile, or more waits now than was named, the answer does not count for it — it is looked at ([again]) and asked about
 * anew. Null: the person said later to that, and nothing is stored.
 */
suspend fun SignInSwitch.store(
    setup: SetupRepository,
    decided: Decided,
    again: suspend () -> SignInSwitch.Check,
    ask: suspend (Unsent) -> UnsentAnswer,
    save: (samePerson: Boolean) -> Unit,
): Decided? {
    var now = decided
    // each round asks the person again; without an end it would only be a mistake of ours that turns in circles
    repeat(MAX_ROUNDS) {
        val former = now.check.former
        if (now.answer == UnsentAnswer.KEEP || !grown(now.check)) {
            if (former == null) save(now.samePerson) else if (!setup.replace(former) { save(now.samePerson) }) {
                now = again().decide(ask) ?: return null
                return@repeat
            }
            // stored: what belongs to it is done as well, also when the page is left now
            withContext(NonCancellable) {
                if (now.answer == UnsentAnswer.SWITCH && !now.samePerson) letGo(now.check)
                if (now.answer == UnsentAnswer.KEEP) kept(now.check)
            }
            return now
        }
        now = again().decide(ask) ?: return null
    }
    throw SignInStopped(R.string.account_keeps_changing)
}

/** The change of the sign-in stopped, nothing was stored; [text] says why. */
class SignInStopped(val text: Int) : Exception("sign-in not changed")

private const val MAX_ROUNDS = 10

@Singleton
class SignInSwitcher(
    private val setup: SetupRepository,
    private val apiClientProvider: ApiClientProvider,
    private val settings: SettingsRepository,
    private val holders: List<Pair<UnsentKind, HoldsUnsent>>,
    private val letDownloadsGo: suspend (former: String) -> Unit = {},
    /** The sends ([UnsentKind.TRANSFERS]) without an owner: [GateDropStore]. */
    private val sends: GateDropStore? = null,
) : SignInSwitch {

    @Inject
    @Suppress("LongParameterList")
    constructor(
        setup: SetupRepository,
        apiClientProvider: ApiClientProvider,
        settings: SettingsRepository,
        chats: ChatRepository,
        shopping: ShoppingRepository,
        hubShopping: NotizenShopping,
        notizen: NotizenRepository,
        vault: VaultRepository,
        gateDrop: GateDropStore,
        drive: DriveTransfers,
        downloads: MediaOffline,
    ) : this(
        setup, apiClientProvider, settings,
        listOf(
            UnsentKind.MESSAGES to chats,
            UnsentKind.SHOPPING to shopping,
            UnsentKind.SHOPPING to hubShopping,
            UnsentKind.NOTES to notizen,
            UnsentKind.VAULT to vault,
            UnsentKind.TRANSFERS to gateDrop,
            UnsentKind.TRANSFERS to drive,
            UnsentKind.INPUTS to OpenInputs,
            UnsentKind.DOWNLOADS to downloads,
        ),
        downloads::letGo,
        gateDrop,
    )

    override suspend fun check(serverUrl: String, token: String?): SignInSwitch.Check? {
        if (setup.signInUnreadable()) return null
        val old = setup.signIn()
        // nothing there before; only half of it (an address that got lost): nobody can say whose the rest is
        if (!old.complete) return SignInSwitch.Check(false, if (nobody(old)) Unsent() else unsent(), old)
        if (token != null && ServerAddress.same(old.serverUrl, serverUrl)) {
            if (token == old.header()) return SignInSwitch.Check(true, Unsent(), old)
            val now = personOf(old.serverUrl, token)
            val before = formerPerson(old)
            val verdict = if (now is Person.Known && before is Person.Known) now.compare(before) else null
            if (verdict == PersonMark.Verdict.SAME) return SignInSwitch.Check(true, Unsent(), old)
            val unclear = when (verdict) {
                PersonMark.Verdict.NEW_INSTALLATION -> Unclear(null)
                PersonMark.Verdict.UNNAMED -> Unclear(null, unnamed = true)
                PersonMark.Verdict.NEW_NUMBER -> Unclear(null, newNumber = true)
                PersonMark.Verdict.NEW_NAME, PersonMark.Verdict.UNKNOWN -> Unclear((now as Person.Known).name)
                else -> null
            }
            return SignInSwitch.Check(false, unsent().copy(unclear = unclear, personUnknown = now == Person.NoAnswer || before == Person.NoAnswer), old)
        }
        return SignInSwitch.Check(false, unsent(), old)
    }

    /** Nobody was signed in: [check] names nothing then, and what lies here without an owner goes to no one by itself. */
    private fun nobody(former: SignIn?): Boolean = former == null || (former.serverUrl.isEmpty() && former.header().isEmpty())

    override suspend fun grown(check: SignInSwitch.Check): Boolean =
        !check.samePerson && !nobody(check.former) && unsent().counts.any { (kind, n) -> n > (check.unsent.counts[kind] ?: 0) }

    override suspend fun letGo(check: SignInSwitch.Check) {
        if (named(check, UnsentKind.TRANSFERS)) afterwards { withContext(Dispatchers.IO) { sends?.letOwnerlessGo() } }
        val former = check.former?.owner?.takeIf { it.isNotEmpty() } ?: return
        if (named(check, UnsentKind.DOWNLOADS)) afterwards { letDownloadsGo(former) }
    }

    override suspend fun kept(check: SignInSwitch.Check) {
        val owner = setup.readSignIn()?.owner?.takeIf { it.isNotEmpty() } ?: return
        if (named(check, UnsentKind.TRANSFERS)) afterwards { withContext(Dispatchers.IO) { sends?.adopt(owner) } }
    }

    private fun named(check: SignInSwitch.Check, kind: UnsentKind) = (check.unsent.counts[kind] ?: 0) > 0

    /** The new sign-in is stored and counts, whatever becomes of [block]. */
    private suspend fun afterwards(block: suspend () -> Unit) = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.w("Sign-in: what waited not settled (%s)", e.javaClass.simpleName)
    }

    private sealed interface Person {
        /** [mark]: [PersonMark.of]; empty when an older version kept only the number. */
        data class Known(val id: Int, val mark: String, val name: String = "") : Person {
            fun compare(former: Known): PersonMark.Verdict = when {
                former.mark.isNotEmpty() -> PersonMark.compare(former.mark, mark)
                id == former.id -> PersonMark.Verdict.SAME
                else -> PersonMark.Verdict.OTHER
            }
        }

        /** The server has no answer to that (an older one, a token without a user). */
        data object Nobody : Person

        /** No answer right now (network, server trouble). */
        data object NoAnswer : Person
    }

    /** The user number the server gives for [token]. */
    private suspend fun personOf(serverUrl: String, token: String): Person = try {
        val client = apiClientProvider.getClient(serverUrl)
        val r = withTimeoutOrNull(TIMEOUT_MS) { client.getMyProfileWithToken(token) }
        when {
            r == null || r.code() >= 500 || r.code() == 429 -> Person.NoAnswer
            else -> r.takeIf { it.isSuccessful }?.body()?.let(ProfileJson::parse)?.let { p ->
                val installation = p.installation ?: try {
                    withTimeoutOrNull(TIMEOUT_MS) { client.pingWithToken(token) }?.installation
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    null
                }
                Person.Known(p.id, PersonMark.of(serverUrl, p.copy(installation = installation)), p.name)
            } ?: Person.Nobody
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.i("Sign-in: person not confirmed (%s)", e.javaClass.simpleName)
        Person.NoAnswer
    }

    /** The user number of the sign-in so far: as last kept here, else asked while its token still counts. */
    private suspend fun formerPerson(old: SignIn): Person {
        val kept = setup.formerPerson()?.let { Person.Known(it, setup.formerPersonMark()) }
            ?: ProfileJson.decode(runCatching { settings.getProfileCache().first() }.getOrNull(), old.owner)?.let { Person.Known(it.id, PersonMark.of(old.serverUrl, it)) }
        return when {
            kept != null -> kept
            setup.isConfigured() -> personOf(old.serverUrl, old.header())
            else -> Person.Nobody
        }
    }

    private suspend fun unsent(): Unsent {
        val counts = HashMap<UnsentKind, Int>()
        for ((kind, holder) in holders) {
            val n = try {
                holder.unsent()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w("Sign-in: %s not counted (%s)", holder.javaClass.simpleName, e.javaClass.simpleName)
                0
            }
            counts[kind] = (counts[kind] ?: 0) + n
        }
        return Unsent(counts)
    }

    private companion object {
        const val TIMEOUT_MS = 10_000L
    }
}

@Module
@InstallIn(SingletonComponent::class)
interface SignInSwitchModule {
    @Binds
    fun signInSwitch(impl: SignInSwitcher): SignInSwitch
}
