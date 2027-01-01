package com.gatecontrol.android.ui.remotefiles

import android.content.ClipData
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gatecontrol.android.R
import com.gatecontrol.android.chat.ChatShareRules
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.familie.PluginDirectory
import com.gatecontrol.android.remote.RemoteAccess
import com.gatecontrol.android.remote.RemoteApi
import com.gatecontrol.android.remote.RemoteResult
import com.gatecontrol.android.remotefiles.FilesTarget
import com.gatecontrol.android.remotefiles.PhoneFiles
import com.gatecontrol.android.remotefiles.RemoteFiles
import com.gatecontrol.android.terminal.SshDevice
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcMoreRow
import com.gatecontrol.android.ui.theme.GateControlTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/**
 * Share target „Zu Server hochladen“: files of another app. Exported for the share sheet of Android, switched on only
 * while a device takes files ([setEnabled]). Names, types and sizes are foreign; only `content://` of other apps counts,
 * never a file of this app. Nothing is sent from here: the person chooses the device, then the folder, and says so there.
 */
@AndroidEntryPoint
class FilesShareActivity : ComponentActivity() {
    @Inject lateinit var setup: SetupRepository
    @Inject lateinit var plugins: PluginDirectory
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var api: RemoteApi
    @Inject lateinit var files: RemoteFiles

    @OptIn(ExperimentalMaterial3Api::class)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val uris = shared(intent)
        if (!setup.isConfigured() || !plugins.state.value.remote) {
            setEnabled(this, false)
            return done(R.string.files_share_none)
        }
        if (uris.isEmpty()) return done(R.string.files_share_nothing)
        setContent {
            val theme by settingsRepository.getTheme().collectAsStateWithLifecycle(initialValue = "system")
            val dark = when (theme) {
                "dark" -> true
                "light" -> false
                else -> isSystemInDarkTheme()
            }
            var devices by remember { mutableStateOf<List<SshDevice>?>(null) }
            var names by remember { mutableStateOf(emptyList<String>()) }
            LaunchedEffect(Unit) {
                // what is about to go up, by the names the other app gives (foreign text)
                names = withContext(Dispatchers.IO) { PhoneFiles(this@FilesShareActivity).files(uris.take(SHOWN), getString(R.string.files_share_unnamed)).mapNotNull { it.file?.name } }
            }
            LaunchedEffect(Unit) {
                val access = api.access()
                val r = api.sshDevices()
                // signed in otherwise meanwhile: these are the devices of the one before
                if (access == null || !api.still(access)) return@LaunchedEffect done(R.string.files_share_error)
                from = access
                when (r) {
                    is RemoteResult.Ok -> {
                        val all = r.value.devices.filter { it.files?.control == true }
                        if (all.isEmpty()) setEnabled(this@FilesShareActivity, false)
                        devices = all.filter { it.online && !it.maintenance }
                        if (devices!!.isEmpty()) done(R.string.files_share_none)
                    }
                    else -> done(R.string.files_share_error)
                }
            }
            GateControlTheme(darkTheme = dark) {
                ModalBottomSheet(onDismissRequest = { finish() }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                    ShareDevices(uris.size, names, devices) { choose(it, uris) }
                }
            }
        }
    }

    private fun shared(i: Intent): List<Uri> = when (i.action) {
        Intent.ACTION_SEND -> listOfNotNull(IntentCompat.getParcelableExtra(i, Intent.EXTRA_STREAM, Uri::class.java))
        Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(i, Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        else -> emptyList()
    }.filterNotNull().distinct().filter { ChatShareRules.acceptable(it.scheme, it.authority, packageName) }.take(MAX_FILES)

    /** Whose devices the sheet shows. */
    private var from: RemoteAccess? = null

    private fun choose(d: SshDevice, uris: List<Uri>) {
        if (from?.let(api::still) != true) return done(R.string.files_share_error)
        files.open(FilesTarget(d.id, d.name, d.confirm), share = uris)
        // the right to read them goes along to the page, which outlives this sheet
        val i = FilesActivity.intent(this).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        i.clipData = ClipData.newRawUri(null, uris[0]).apply { uris.drop(1).forEach { addItem(ClipData.Item(it)) } }
        try {
            startActivity(i)
        } catch (e: RuntimeException) {
            // an address this app may not read itself
            Timber.w("Files: shared files not passed on (%s)", e.javaClass.simpleName)
            files.end()
            return done(R.string.files_share_nothing)
        }
        finish()
    }

    private fun done(text: Int) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
        finish()
    }

    companion object {
        private const val MAX_FILES = 100
        private const val SHOWN = 3

        /** On while a device takes files: only then „Zu Server hochladen“ is in the share sheet. */
        fun setEnabled(context: Context, enabled: Boolean) {
            runCatching {
                val c = ComponentName(context, FilesShareActivity::class.java)
                val want = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                if (context.packageManager.getComponentEnabledSetting(c) != want) context.packageManager.setComponentEnabledSetting(c, want, PackageManager.DONT_KILL_APP)
            }.onFailure { Timber.w("Files: share target not switched (%s)", it.javaClass.simpleName) }
        }
    }
}

@Composable
internal fun ShareDevices(count: Int, names: List<String>, devices: List<SshDevice>?, onChoose: (SshDevice) -> Unit) {
    Column(Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).padding(bottom = 16.dp)) {
        Column(Modifier.padding(horizontal = 12.dp).padding(bottom = 10.dp)) {
            Text(stringResource(R.string.files_share_title), style = MaterialTheme.typography.titleLarge)
            Text(
                pluralStringResource(R.plurals.files_files_n, count, count.toString()) + " · " + stringResource(if (devices == null) R.string.files_share_loading else R.string.files_share_device),
                style = MaterialTheme.typography.bodyMedium, color = GateControlTheme.extraColors.muted,
            )
            names.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = GateControlTheme.extraColors.muted, maxLines = 1, softWrap = false, overflow = TextOverflow.MiddleEllipsis) }
            val more = count - names.size
            if (names.isNotEmpty() && more > 0) Text(pluralStringResource(R.plurals.files_and_more, more, more.toString()), style = MaterialTheme.typography.bodySmall, color = GateControlTheme.extraColors.muted)
        }
        devices?.forEach { d -> GcMoreRow(GcIcons.Terminal, d.name, d.description) { onChoose(d) } }
    }
}
