package com.gatecontrol.android.ui.vault

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.IntentCompat
import androidx.fragment.app.FragmentActivity
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.gatecontrol.android.R
import com.gatecontrol.android.chat.ChatShareRules
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.familie.PluginDirectory
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.vault.VaultBackupCodes
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject

/** What a share brought, read once (kept over a rotation), in memory only. */
class VaultBackupShareModel : ViewModel() {
    val input = MutableStateFlow<VaultBackupInput?>(null)
    var started = false
}

/**
 * Share target „Vault · Backup-Codes“ (plugin gatecontrol-vault 1.8.0): a text, a .txt or a PDF from another app (the
 * Files app, a mail attachment, a browser download) → the backup code import. A locked Vault asks for the fingerprint
 * or the master password first. Exported for the share sheet, switched on only while the server offers Vault
 * ([setEnabled]). Reads only content:// URIs of other apps ([ChatShareRules]), into memory — no copy in the cache.
 */
@AndroidEntryPoint
class VaultBackupShareActivity : FragmentActivity() {

    @Inject lateinit var setupRepository: SetupRepository
    @Inject lateinit var pluginDirectory: PluginDirectory
    @Inject lateinit var settingsRepository: SettingsRepository

    private val share: VaultBackupShareModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!setupRepository.isConfigured() || !pluginDirectory.state.value.vault) {
            Toast.makeText(this, R.string.vault_bk_share_unavailable, Toast.LENGTH_LONG).show()
            finish()
            return
        }
        if (intent.action != Intent.ACTION_SEND) {
            finish()
            return
        }
        if (!share.started) {
            share.started = true
            val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.takeIf { ChatShareRules.acceptable(it, packageName) }
            val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
            when {
                uri != null -> lifecycleScope.launch {
                    share.input.value = withContext(Dispatchers.IO) { VaultBackupFiles.read(applicationContext, uri) }
                }
                text != null -> share.input.value =
                    if (text.length > VaultBackupCodes.MAX_TEXT) VaultBackupInput(null, "paste", error = "too_large") else VaultBackupInput(text, "paste")
                else -> {
                    Toast.makeText(this, R.string.vault_bk_share_nothing, Toast.LENGTH_LONG).show()
                    finish()
                    return
                }
            }
        }
        setContent {
            val theme by settingsRepository.getTheme().collectAsStateWithLifecycle(initialValue = "system")
            val dark = when (theme) {
                "dark" -> true
                "light" -> false
                else -> isSystemInDarkTheme()
            }
            GateControlTheme(darkTheme = dark) {
                val viewModel: VaultViewModel = hiltViewModel()
                val status by viewModel.status.collectAsStateWithLifecycle()
                val input by share.input.collectAsStateWithLifecycle()
                LaunchedEffect(Unit) { viewModel.check() }
                when (status) {
                    VaultStatus.LOADING -> Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Box(contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp) }
                    }
                    VaultStatus.UNAVAILABLE, VaultStatus.NOT_SET_UP -> LaunchedEffect(status) {
                        Toast.makeText(
                            this@VaultBackupShareActivity,
                            if (status == VaultStatus.NOT_SET_UP) R.string.vault_bk_share_not_set_up else R.string.vault_unavailable,
                            Toast.LENGTH_LONG,
                        ).show()
                        finish()
                    }
                    // locked: the fingerprint or the master password first, then the import
                    VaultStatus.LOCKED -> Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        VaultUnlock(viewModel, onForgot = { finish() })
                    }
                    VaultStatus.UNLOCKED -> {
                        val i = input
                        if (i == null) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.dp) }
                        } else {
                            VaultBackupImportSheet(viewModel, start = i, fixedEntry = null, onClose = { finish() })
                        }
                    }
                }
            }
        }
    }

    companion object {
        /** On while the server offers Vault: only then „Vault · Backup-Codes“ shows up in the share sheet. */
        fun setEnabled(context: Context, enabled: Boolean) {
            runCatching {
                val component = ComponentName(context, VaultBackupShareActivity::class.java)
                val want = if (enabled) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                if (context.packageManager.getComponentEnabledSetting(component) != want) {
                    context.packageManager.setComponentEnabledSetting(component, want, PackageManager.DONT_KILL_APP)
                }
            }.onFailure { Timber.w("Vault: share target not switched (%s)", it.javaClass.simpleName) }
        }
    }
}
