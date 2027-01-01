package com.gatecontrol.android.remotefiles

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/**
 * Android's clock for the end of „Als Administrator“ while the app is behind another one or the phone is locked: an app
 * that sleeps has no clock of its own. Not exact and without a permission. Not exported; carries nothing. In a process
 * that was started anew there is no area and nothing happens.
 */
@AndroidEntryPoint
class FilesRoleReceiver : BroadcastReceiver() {
    @Inject lateinit var files: RemoteFiles

    override fun onReceive(context: Context, intent: Intent) {
        val job = files.roleClock() ?: return
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                withTimeoutOrNull(8_000) { job.join() }
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private fun intent(context: Context, flags: Int): PendingIntent? =
            PendingIntent.getBroadcast(context, 0, Intent(context, FilesRoleReceiver::class.java), flags or PendingIntent.FLAG_IMMUTABLE)

        /** [at]: in the time since the phone was switched on. */
        fun set(context: Context, at: Long) {
            val i = intent(context, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
            context.getSystemService(AlarmManager::class.java)?.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, at, i)
        }

        fun cancel(context: Context) {
            intent(context, PendingIntent.FLAG_NO_CREATE)?.let { context.getSystemService(AlarmManager::class.java)?.cancel(it) }
        }
    }
}
