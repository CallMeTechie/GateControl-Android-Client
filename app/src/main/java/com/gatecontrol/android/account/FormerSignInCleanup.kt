package com.gatecontrol.android.account

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.content.edit
import androidx.work.WorkManager
import com.gatecontrol.android.chat.ChatExtrasRepository
import com.gatecontrol.android.chat.ChatPlaceFireWorker
import com.gatecontrol.android.chat.ChatRepository
import com.gatecontrol.android.data.KeepsSignInData
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.data.readSignIn
import com.gatecontrol.android.dnsprotect.DnsRepository
import com.gatecontrol.android.door.DoorRepository
import com.gatecontrol.android.drive.DriveCache
import com.gatecontrol.android.drive.DriveFiling
import com.gatecontrol.android.drive.DriveLive
import com.gatecontrol.android.drive.DriveLocal
import com.gatecontrol.android.drive.DriveNodeResolver
import com.gatecontrol.android.drive.DriveOffline
import com.gatecontrol.android.drive.DriveOps
import com.gatecontrol.android.drive.DrivePlacesPrefs
import com.gatecontrol.android.drive.DriveTransfers
import com.gatecontrol.android.drive.backup.DriveBackup
import com.gatecontrol.android.drive.backup.DriveFolderBackup
import com.gatecontrol.android.drive.backup.DrivePhotoLabels
import com.gatecontrol.android.drive.vault.DriveVaultLocalJobs
import com.gatecontrol.android.drive.work.DriveWorkStore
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
import com.gatecontrol.android.gatedrop.GateDropReceiveWorker
import com.gatecontrol.android.gatedrop.GateDropSendWorker
import com.gatecontrol.android.gatedrop.GateDropStore
import com.gatecontrol.android.location.LocationShareRepository
import com.gatecontrol.android.logbook.LogbookRepository
import com.gatecontrol.android.media.offline.MediaOffline
import com.gatecontrol.android.notify.PushRepository
import com.gatecontrol.android.notizen.NotizenRepository
import com.gatecontrol.android.notizen.NotizenShopping
import com.gatecontrol.android.profile.ProfileRepository
import com.gatecontrol.android.quickactions.QuickActionRepository
import com.gatecontrol.android.remote.ScreenShareRepository
import com.gatecontrol.android.support.CrashReports
import com.gatecontrol.android.vault.VaultRepository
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
 * too (the app may have been ended in between). Places, plugin list, Ortsnachrichten, Mail and the
 * offline files of Drive listen to `revision` themselves.
 */
@Singleton
class FormerSignInCleanup(
    private val context: Context,
    private val setup: SetupRepository,
    private val keepers: List<KeepsSignInData>,
    private val clearDriveCache: suspend () -> Unit = {},
) {
    @Inject
    @Suppress("LongParameterList")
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
        notizen: NotizenRepository,
        hubShopping: NotizenShopping,
        gateDrop: GateDropStore,
        driveTransfers: DriveTransfers,
        driveBackup: DriveBackup,
        driveFolders: DriveFolderBackup,
        drivePlaces: DrivePlacesPrefs,
        driveLabels: DrivePhotoLabels,
        driveWork: DriveWorkStore,
        screenShare: ScreenShareRepository,
        driveLive: DriveLive,
        driveLocal: DriveLocal,
        driveNodes: DriveNodeResolver,
        driveOffline: DriveOffline,
        driveFiling: DriveFiling,
        driveCache: DriveCache,
        chats: ChatRepository,
        profile: ProfileRepository,
        vault: VaultRepository,
        mediaDownloads: MediaOffline,
        notices: PushRepository,
        driveOps: DriveOps,
        driveVaultJobs: DriveVaultLocalJobs,
    ) : this(context, setup, listOf(emergency, familie, presence, geofences, shopping, school, internet, rules, logbook, chatExtras, door, dns, location, quickActions, hubShopping, gateDrop, driveTransfers, driveBackup, driveFolders, drivePlaces, driveLabels, driveWork, screenShare, driveLive, driveLocal, driveNodes, driveOffline, driveFiling, chats, notizen, profile, vault, mediaDownloads, notices, driveOps, driveVaultJobs),
        driveCache::clear,
    )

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
        val owner = (setup.readSignIn() ?: return).owner
        // The server refused the token: the copies go, what is unsent waits for the next sign-in.
        if (setup.isExpired()) {
            if (prefs.getString(KEY_EXPIRED, null) == owner) return
            each { it.signedOut() }
            cancelNotifications()
            runCatching { clearDriveCache() }
            prefs.edit { putString(KEY_EXPIRED, owner) }
            return
        }
        if (prefs.contains(KEY_EXPIRED)) prefs.edit { remove(KEY_EXPIRED) }
        val before = prefs.getString(KEY_OWNER, null)
        // the same sign-in saved again, or a start with the one cleaned for already
        if (before == owner) return
        // Null: the first start of this version. Only what names another sign-in goes then.
        if (before != null) {
            val wm = runCatching { WorkManager.getInstance(context) }.getOrNull()
            // WorkManager tags every job with its worker's class
            WAITING.forEach { w -> runCatching { wm?.cancelAllWorkByTag(w.name) } }
            cancelNotifications()
            runCatching { clearDriveCache() }
        }
        each { k ->
            k.dropFormer(owner)
            if (before != null) k.changed()
        }
        prefs.edit { putString(KEY_OWNER, owner) }
    }

    private suspend fun each(block: suspend (KeepsSignInData) -> Unit) {
        for (k in keepers) {
            try {
                block(k)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.w("Former sign-in: %s not cleaned (%s)", k.javaClass.simpleName, e.javaClass.simpleName)
            }
        }
    }

    /** What the former sign-in was told goes; running services keep theirs (the tunnel, a playback). */
    private fun cancelNotifications() {
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.activeNotifications.filter { it.notification.flags and (Notification.FLAG_FOREGROUND_SERVICE or Notification.FLAG_ONGOING_EVENT) == 0 }
                .forEach { nm.cancel(it.tag, it.id) }
        }
    }

    private companion object {
        const val KEY_OWNER = "owner"
        /** The sign-in the server refused, once cleaned for. */
        const val KEY_EXPIRED = "expired"

        /** Reports about the person that wait for a network. */
        val WAITING = listOf(
            PresenceReportWorker::class.java, RulePlaceEventWorker::class.java, PlaceTriggerWorker::class.java, ChatPlaceFireWorker::class.java,
            GateDropSendWorker::class.java, GateDropReceiveWorker::class.java,
        )
    }
}

@EntryPoint
@InstallIn(SingletonComponent::class)
interface FormerSignInCleanupEntryPoint {
    fun formerSignInCleanup(): FormerSignInCleanup
}
