package com.gatecontrol.android.drive

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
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

    /** [code]: why; malware: the copy is gone, anything else: it is still on the phone. */
    fun refused(context: Context, id: String, name: String, code: String) {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        runCatching {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, context.getString(R.string.drive_upload_channel), NotificationManager.IMPORTANCE_DEFAULT))
            }
            val why = driveText(context, code)
            val text = if (code == MediaScanJson.INFECTED) context.getString(R.string.drive_upload_notice_infected) else context.getString(R.string.drive_upload_notice_kept, why)
            val open = context.packageManager.getLaunchIntentForPackage(context.packageName)?.let {
                PendingIntent.getActivity(context, NOTIFICATION_ID, it, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            }
            val n = NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(context.getString(R.string.drive_upload_notice_title, name))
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
