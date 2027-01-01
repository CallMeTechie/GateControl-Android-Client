package com.gatecontrol.android.drive

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.text.format.DateUtils
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.gatecontrol.android.R
import com.gatecontrol.android.scan.MediaScanJson
import com.gatecontrol.android.ui.drive.driveText
import timber.log.Timber

/**
 * "This did not get into Drive": whoever saves through the Files app or leaves the app after a scan does not see the list of
 * uploads. One notification per file, once; it goes when the file is up or cleared.
 */
internal object DriveUploadNotice {
    private const val CHANNEL = "drive_upload"
    private const val NOTIFICATION_ID = 0x6E000031

    /** [code]: why; malware, or not [kept]: the copy is gone, otherwise it is still on the phone. */
    fun refused(context: Context, id: String, name: String, code: String, kept: Boolean = true) {
        val text = if (code == MediaScanJson.INFECTED) context.getString(R.string.drive_upload_notice_infected) else context.getString(if (kept) R.string.drive_upload_notice_kept else R.string.drive_upload_notice_gone, driveText(context, code))
        show(context, id, context.getString(R.string.drive_upload_notice_title, name), text)
    }

    /** Nobody knows whose file it is: its name is not told, for somebody else may read it. */
    fun whose(context: Context, id: String, writtenMs: Long, bytes: Long) =
        show(context, id, context.getString(R.string.drive_upload_unknown), context.getString(R.string.drive_upload_notice_whose, unknown(context, writtenMs, bytes)))

    /** „1. Jan., 10:15 · 2,1 MB“ */
    fun unknown(context: Context, writtenMs: Long, bytes: Long): String =
        DateUtils.formatDateTime(context, writtenMs, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH) + " · " + DriveLogic.size(bytes)

    private fun show(context: Context, id: String, title: String, text: String) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.drive_upload_channel), NotificationManager.IMPORTANCE_DEFAULT))
            }
            val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                PendingIntent.getActivity(context, NOTIFICATION_ID, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            val n = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setAutoCancel(true)
                .apply { open?.let { setContentIntent(it) } }
                .build()
            nm.notify(id, NOTIFICATION_ID, n)
        }.onFailure { Timber.w("Drive: refused upload not told (%s)", it.javaClass.simpleName) }
    }

    fun cancel(context: Context, id: String) {
        runCatching { context.getSystemService(NotificationManager::class.java).cancel(id, NOTIFICATION_ID) }
    }
}
