package com.gatecontrol.android.account

import com.gatecontrol.android.chat.ChatRepository
import com.gatecontrol.android.common.ServerAddress
import com.gatecontrol.android.data.HoldsUnsent
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.SignIn
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.drive.DriveTransfers
import com.gatecontrol.android.familie.shopping.ShoppingRepository
import com.gatecontrol.android.gatedrop.GateDropStore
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

enum class UnsentKind { MESSAGES, SHOPPING, NOTES, VAULT, TRANSFERS }

/** What a change of the sign-in would lose: how many of each kind have not reached the server yet. */
data class Unsent(val counts: Map<UnsentKind, Int> = emptyMap()) {
    val isEmpty: Boolean get() = counts.values.none { it > 0 }

    /** The kinds with something waiting, in their fixed order. */
    val waiting: List<Pair<UnsentKind, Int>> get() = UnsentKind.entries.mapNotNull { k -> counts[k]?.takeIf { it > 0 }?.let { k to it } }
}

/** Before another server or token is saved: is it still the same person, and what would be lost if not? */
interface SignInSwitch {
    /** [samePerson]: everything on the phone stays theirs. Otherwise [unsent] is asked about first. */
    data class Check(val samePerson: Boolean, val unsent: Unsent)

    /** [token] null: not known yet (a setup code) — only says something about another server. */
    suspend fun check(serverUrl: String, token: String?): Check

    companion object {
        /** Nothing to ask (tests). */
        val NONE: SignInSwitch = object : SignInSwitch {
            override suspend fun check(serverUrl: String, token: String?) = Check(false, Unsent())
        }
    }
}

@Singleton
class SignInSwitcher(
    private val setup: SetupRepository,
    private val apiClientProvider: ApiClientProvider,
    private val settings: SettingsRepository,
    private val holders: List<Pair<UnsentKind, HoldsUnsent>>,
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
        ),
    )

    override suspend fun check(serverUrl: String, token: String?): SignInSwitch.Check {
        val old = setup.signIn()
        if (!old.complete) return SignInSwitch.Check(false, Unsent())
        if (token != null && ServerAddress.same(old.serverUrl, serverUrl)) {
            if (token == old.header()) return SignInSwitch.Check(true, Unsent())
            val now = personOf(serverUrl, token)
            if (now != null && now == formerPerson(old)) return SignInSwitch.Check(true, Unsent())
        }
        return SignInSwitch.Check(false, unsent())
    }

    /** The user number the server gives for [token]. */
    private suspend fun personOf(serverUrl: String, token: String): Int? = try {
        withTimeoutOrNull(TIMEOUT_MS) { apiClientProvider.getClient(serverUrl).getMyProfileWithToken(token) }
            ?.takeIf { it.isSuccessful }?.body()?.let(ProfileJson::parse)?.id
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Timber.i("Sign-in: person not confirmed (%s)", e.javaClass.simpleName)
        null
    }

    /** The user number of the sign-in so far: as last kept here, else asked while its token still counts. */
    private suspend fun formerPerson(old: SignIn): Int? =
        ProfileJson.decode(runCatching { settings.getProfileCache().first() }.getOrNull(), old.owner)?.id
            ?: if (setup.isConfigured()) personOf(old.serverUrl, old.header()) else null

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
