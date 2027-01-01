package com.gatecontrol.android.account

import android.content.Context
import androidx.core.content.edit
import androidx.work.WorkManager
import com.gatecontrol.android.chat.ChatExtrasRepository
import com.gatecontrol.android.chat.ChatPlaceFireWorker
import com.gatecontrol.android.chat.ChatRepository
import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.signIn
import com.gatecontrol.android.data.signInReadable
import com.gatecontrol.android.dnsprotect.DnsRepository
import com.gatecontrol.android.door.DoorRepository
import com.gatecontrol.android.familie.FamilieRepository
import com.gatecontrol.android.familie.emergency.EmergencyRepository
import com.gatecontrol.android.familie.internet.InternetRepository
import com.gatecontrol.android.familie.places.GeofenceRegistrar
import com.gatecontrol.android.familie.places.PlaceTriggerWorker
import com.gatecontrol.android.familie.places.RulePlaceEventWorker
import com.gatecontrol.android.familie.presence.PresenceReportWorker
import com.gatecontrol.android.familie.presence.PresenceStore
import com.gatecontrol.android.familie.rules.RuleOpenStore
import com.gatecontrol.android.familie.school.SchoolRepository
import com.gatecontrol.android.familie.shopping.ShoppingRepository
import com.gatecontrol.android.location.LocationShareRepository
import com.gatecontrol.android.logbook.LogbookRepository
import com.gatecontrol.android.profile.ProfileRepository
import com.gatecontrol.android.quickactions.QuickActionRepository
import com.gatecontrol.android.support.CrashReports
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * After a change of the sign-in nothing of the former one stays on the phone: every [KeepsSignInData] drops what is not
 * the present sign-in's, and reports still waiting for a network are not sent under the new one. Checked on every start
 * too (the app may have been ended in between). The repositories that listen to `revision` themselves (chats, profile,
 * places, plugin list, Mail, Notizen, Vault, Drive) clean up on their own; the first two are made here, so they are there.
 */
@Singleton
class FormerSignInCleanup(
    private val context: Context,
    private val setup: SetupRepository,
    private val keepers: List<KeepsSignInData>,
) {
    @Inject
    @Suppress("UNUSED_PARAMETER", "LongParameterList")
    constructor(
        @ApplicationContext context: Context,
        setup: SetupRepository,
        emergency: EmergencyRepository,
        familie: FamilieRepository,
        presence: PresenceStore,
        geofences: GeofenceRegistrar,
        shopping: ShoppingRepository,
        school: SchoolRepository,
        internet: InternetRepository,
        rules: RuleOpenStore,
        logbook: LogbookRepository,
        chatExtras: ChatExtrasRepository,
        door: DoorRepository,
        dns: DnsRepository,
        location: LocationShareRepository,
        quickActions: QuickActionRepository,
        chats: ChatRepository,
        profile: ProfileRepository,
    ) : this(context, setup, listOf(emergency, familie, presence, geofences, shopping, school, internet, rules, logbook, chatExtras, door, dns, location, quickActions))

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CrashReports.coroutineHandler)
    private val prefs = context.getSharedPreferences("former_sign_in", Context.MODE_PRIVATE)
    private var started = false

    @Synchronized
    fun start() {
        if (started) return
        started = true
        scope.launch { setup.revision.collect { clean() } }
    }

    internal suspend fun clean() {
        if (!setup.signInReadable()) return
        val owner = setup.signIn().owner
        val before = prefs.getString(KEY_OWNER, null)
        // the same sign-in saved again, or a start with the one cleaned for already
        if (before == owner) return
        if (before != null) {
            val wm = runCatching { WorkManager.getInstance(context) }.getOrNull()
            // WorkManager tags every job with its worker's class
            WAITING.forEach { w -> runCatching { wm?.cancelAllWorkByTag(w.name) } }
        }
        for (k in keepers) {
            try {
                k.dropFormer()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w("Former sign-in: %s not cleaned (%s)", k.javaClass.simpleName, e.javaClass.simpleName)
            }
        }
        prefs.edit { putString(KEY_OWNER, owner) }
    }

    private companion object {
        const val KEY_OWNER = "owner"

        /** Reports about the person that wait for a network. */
        val WAITING = listOf(PresenceReportWorker::class.java, RulePlaceEventWorker::class.java, PlaceTriggerWorker::class.java, ChatPlaceFireWorker::class.java)
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface FormerSignInCleanupEntryPoint {
    fun formerSignInCleanup(): FormerSignInCleanup
}
