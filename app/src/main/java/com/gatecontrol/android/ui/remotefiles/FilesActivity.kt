package com.gatecontrol.android.ui.remotefiles

import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.remotefiles.FEntry
import com.gatecontrol.android.remotefiles.FilesTarget
import com.gatecontrol.android.remotefiles.RemoteFiles
import com.gatecontrol.android.remotefiles.TransferUi
import com.gatecontrol.android.terminal.TermPrefs
import com.gatecontrol.android.terminal.TerminalActivity
import com.gatecontrol.android.ui.theme.GateControlTheme
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import java.util.Locale
import javax.inject.Inject

/** What the page asks of Android: its dialogs, another app, the terminal. */
class FilesHost(
    val pickFiles: () -> Unit = {},
    val pickPhotos: () -> Unit = {},
    val pickFolder: () -> Unit = {},
    val uploadShared: () -> Unit = {},
    val dropShared: () -> Unit = {},
    val insert: (List<FEntry>) -> Unit = {},
    val share: (TransferUi) -> Unit = {},
    val showDownloads: () -> Unit = {},
    val leave: () -> Unit = {},
)

/**
 * The files of an SSH device as a page of its own, beside the terminal or alone. The area itself lives in [RemoteFiles];
 * nothing of it goes into the saved state of this activity. Files of the phone come only from Android's own dialogs.
 */
@AndroidEntryPoint
class FilesActivity : ComponentActivity() {
    @Inject lateinit var files: RemoteFiles
    @Inject lateinit var prefs: TermPrefs
    @Inject lateinit var settingsRepository: SettingsRepository

    private var page = 0
    private var left = false

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { picked(it) }
    private val pickPhotos = registerForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { picked(it) }
    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val w = files.pickFor
        files.pickFor = null
        if (uri != null && w != null) files.uploadFolder(uri, w)
    }

    private fun picked(uris: List<Uri>) {
        val w = files.pickFor
        files.pickFor = null
        if (w != null) files.upload(uris, w)
    }

    private fun pick(launch: () -> Unit) {
        files.pickFor = files.session.value?.core?.here() ?: return
        // a phone without this dialog
        runCatching(launch).onFailure { files.pickFor = null }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        if (files.session.value == null) {
            finish()
            return
        }
        page = files.pageOpened()
        val host = FilesHost(
            pickFiles = { pick { pickFiles.launch(arrayOf("*/*")) } },
            pickPhotos = { pick { pickPhotos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) } },
            pickFolder = { pick { pickFolder.launch(null) } },
            uploadShared = files::uploadShared,
            dropShared = files::dropShared,
            insert = ::insert,
            share = ::share,
            showDownloads = { runCatching { startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS)) } },
            leave = ::leave,
        )
        val language = Locale.getDefault().language
        setContent {
            val theme by settingsRepository.getTheme().collectAsStateWithLifecycle(initialValue = "system")
            val locale by settingsRepository.getLocale().collectAsStateWithLifecycle(initialValue = language)
            LaunchedEffect(locale) {
                val l = Locale.forLanguageTag(locale)
                files.locale = l
                @Suppress("DEPRECATION")
                resources.updateConfiguration(Configuration(resources.configuration).apply { setLocale(l) }, resources.displayMetrics)
            }
            val settings by prefs.state.collectAsStateWithLifecycle()
            LaunchedEffect(settings.blockScreenshots) {
                if (settings.blockScreenshots) window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            val session by files.session.collectAsStateWithLifecycle()
            LaunchedEffect(session == null) { if (session == null) finish() }
            val dark = when (theme) {
                "dark" -> true
                "light" -> false
                else -> isSystemInDarkTheme()
            }
            GateControlTheme(darkTheme = dark) {
                session?.let { FilesScreen(it, host) }
            }
        }
    }

    /** Into the line of the terminal; then the person looks at it there. */
    private fun insert(list: List<FEntry>) {
        if (files.session.value?.insertPath(list) != true) return
        lifecycleScope.launch {
            if (files.leave()) {
                left = true
                // back to the terminal this page lies on, or to a new page of it
                startActivity(Intent(this@FilesActivity, TerminalActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                finish()
            }
        }
    }

    /** A finished download to another app, which the person chooses. */
    private fun share(t: TransferUi) {
        val uri = t.saved?.let(Uri::parse) ?: return
        val send = Intent(Intent.ACTION_SEND).setType(contentResolver.getType(uri) ?: "application/octet-stream").putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION).apply { clipData = android.content.ClipData.newRawUri(null, uri) }
        runCatching { startActivity(Intent.createChooser(send, null)) }
    }

    private fun leave() {
        lifecycleScope.launch {
            if (files.leave()) {
                left = true
                finish()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        visible = true
        files.front(true)
    }

    override fun onStop() {
        visible = false
        if (!isChangingConfigurations) files.front(false)
        super.onStop()
    }

    override fun onDestroy() {
        // swiped away, not left: nothing goes on that nobody asked for
        if (isFinishing && !left) files.pageClosed(page)
        super.onDestroy()
    }

    companion object {
        /** In front right now (no notification about the end of a transfer then). */
        @Volatile var visible = false
            private set

        fun intent(context: Context): Intent = Intent(context, FilesActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)

        fun open(context: Context, files: RemoteFiles, target: FilesTarget, ofTerminal: Boolean = false) {
            files.open(target, ofTerminal)
            context.startActivity(intent(context))
        }
    }
}
