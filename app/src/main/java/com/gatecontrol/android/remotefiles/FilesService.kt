package com.gatecontrol.android.remotefiles

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.gatecontrol.android.MainActivity
import com.gatecontrol.android.R
import com.gatecontrol.android.ui.remotefiles.FilesActivity
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/**
 * Keeps the app alive while files are transferred to or from an SSH device (data sync) and shows how far it is. It holds
 * no data of its own: started again by Android after the end of the process it would have nothing to do, so it is not.
 * The start carries the addresses the person chose, so the right to read them lasts as long as the service.
 */
@AndroidEntryPoint
class FilesService : Service() {
    @Inject lateinit var files: RemoteFiles

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var lock: PowerManager.WakeLock? = null
    private var lastStart = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, texts().getString(R.string.files_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
        lock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "gatecontrol:files").apply { setReferenceCounted(false) }
        scope.launch {
            while (true) {
                val s = files.session.value
                if (!files.work.value || s == null) {
                    done()
                    // a start that is still on its way must reach startForeground()
                    if (stopSelfResult(lastStart)) break
                    delay(200)
                    continue
                }
                lock?.acquire(LOCK_MS)
                notify(ID, progress(s.state.value))
                delay(1000)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStart = startId
        if (intent?.action == ACTION_STOP) {
            files.session.value?.transfers?.stopAll()
            return START_NOT_STICKY
        }
        try {
            ServiceCompat.startForeground(this, ID, progress(files.session.value?.state?.value), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } catch (e: IllegalStateException) {
            // Android does not allow it now: the transfers go on as long as the app may run
            Timber.w("Files: no foreground service (%s)", e.javaClass.simpleName)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    /** Android's limit for data sync (6 h a day). */
    override fun onTimeout(startId: Int, fgsType: Int) {
        files.session.value?.transfers?.stopAll()
        stopSelf()
    }

    /** The app was swiped away; another window of its own (the player, a share sheet) does not count. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        val root = rootIntent?.component?.className
        if (root != null && root != MainActivity::class.java.name && root != FilesActivity::class.java.name) return
        files.end()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        runCatching { lock?.release() }
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun texts(): Context = createConfigurationContext(Configuration(resources.configuration).apply { setLocale(files.locale) })

    private fun open(): PendingIntent = PendingIntent.getActivity(this, 0, FilesActivity.intent(this), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun base(): NotificationCompat.Builder = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_notification)
        .setSilent(true)
        .setOnlyAlertOnce(true)
        .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)

    private fun progress(s: FilesState?): Notification {
        val r = texts().resources
        val b = base().setOngoing(true).setShowWhen(false).setCategory(NotificationCompat.CATEGORY_PROGRESS)
            .setContentTitle(r.getString(R.string.files_transfers)).setContentIntent(open())
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
        if (s == null) return b.build()
        val run = s.transfers.filter { it.active }
        val (done, all) = share(run)
        return b
            .setContentTitle(r.getString(R.string.files_notif_title, s.deviceName))
            .setContentText(
                when {
                    s.asks.isNotEmpty() -> r.getString(R.string.files_notif_ask)
                    else -> summary(run).joinToString(" · ") { r.text(it) }.ifEmpty { r.getString(R.string.files_down_prepare) }
                },
            )
            .setProgress(1000, if (all > 0) (done * 1000 / all).toInt() else 0, all <= 0)
            .addAction(stopAction(this, r.getString(R.string.cancel)))
            .build()
    }

    /** How it ended, only when nobody looks at the page. */
    private fun done() {
        val rows = files.session.value?.state?.value?.transfers ?: files.lastRows
        if (files.page && FilesActivity.visible) return
        fun n(k: TransferUi.Kind, s: TransferUi.State) = rows.count { it.kind == k && it.state == s }
        val says = listOf(
            n(TransferUi.Kind.UP, TransferUi.State.DONE) to R.plurals.files_up_ready, n(TransferUi.Kind.DOWN, TransferUi.State.DONE) to R.plurals.files_down_ready,
            n(TransferUi.Kind.UP, TransferUi.State.FAILED) to R.plurals.files_up_bad, n(TransferUi.Kind.DOWN, TransferUi.State.FAILED) to R.plurals.files_down_bad,
        ).filter { it.first > 0 }.map { n(it.second, it.first) }
        if (says.isEmpty()) return
        val r = texts().resources
        val b = base().setAutoCancel(true).setContentTitle(r.getString(R.string.files_transfers)).setContentText(says.joinToString(" ") { r.text(it) })
        if (files.session.value != null) b.setContentIntent(open())
        notify(ID_DONE, b.build())
    }

    private fun notify(id: Int, n: Notification) {
        if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED && android.os.Build.VERSION.SDK_INT >= 33) return
        runCatching { NotificationManagerCompat.from(this).notify(id, n) }
    }

    companion object {
        private const val CHANNEL = "remote_files"
        private const val ID = 0x5F11E5
        private const val ID_DONE = 0x5F11E6
        private const val ACTION_STOP = "com.gatecontrol.android.remotefiles.STOP"
        private const val LOCK_MS = 60_000L
        private const val URIS_PER_START = 200

        /** „Abbrechen“: on the lock screen only after unlocking, whoever holds the phone. */
        internal fun stopAction(context: Context, label: String): NotificationCompat.Action = NotificationCompat.Action.Builder(
            0, label,
            PendingIntent.getService(context, 1, Intent(context, FilesService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE),
        ).setAuthenticationRequired(true).build()

        /** What runs, in words. */
        fun summary(run: List<TransferUi>): List<Words> {
            val up = run.count { it.kind == TransferUi.Kind.UP }
            val down = run.count { it.kind == TransferUi.Kind.DOWN }
            return listOfNotNull(if (up > 0) n(R.plurals.files_up_running, up) else null, if (down > 0) n(R.plurals.files_down_running, down) else null)
        }

        /** Bytes that are through and bytes in all; 0 to 0: nobody knows (a ZIP has no size). */
        fun share(run: List<TransferUi>): Pair<Long, Long> {
            val known = run.filter { (it.size ?: 0) > 0 && (it.kind == TransferUi.Kind.UP || it.kind == TransferUi.Kind.DOWN) }
            if (known.isEmpty() || run.any { it.state == TransferUi.State.RUN && it.size == null }) return 0L to 0L
            return known.sumOf { minOf(it.done, it.size!!) } to known.sumOf { it.size!! }
        }

        /** [uris]: read by this service too, until it ends. Only while the app is in front. */
        fun start(context: Context, uris: List<Uri>) {
            val content = uris.filter { it.scheme == "content" }
            (if (content.isEmpty()) listOf(emptyList()) else content.chunked(URIS_PER_START)).forEach { some ->
                val i = Intent(context, FilesService::class.java)
                if (some.isNotEmpty()) {
                    i.clipData = ClipData.newRawUri(null, some[0]).apply { some.drop(1).forEach { addItem(ClipData.Item(it)) } }
                    i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    if (some.size == 1 && android.provider.DocumentsContract.isTreeUri(some[0])) i.addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
                }
                try {
                    ContextCompat.startForegroundService(context, i)
                } catch (e: RuntimeException) {
                    // not allowed from the background, or no right to pass one of them on: it goes on without
                    Timber.w("Files: service not started (%s)", e.javaClass.simpleName)
                }
            }
        }
    }
}
