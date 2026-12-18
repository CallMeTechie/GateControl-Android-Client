package com.gatecontrol.android

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.fragment.app.FragmentActivity
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.compose.rememberNavController
import java.util.Locale
import com.gatecontrol.android.common.EnrollmentLink
import com.gatecontrol.android.common.TvPairLink
import com.gatecontrol.android.data.LicenseRepository
import com.gatecontrol.android.data.SettingsRepository
import com.gatecontrol.android.data.SetupRepository
import com.gatecontrol.android.familie.PluginDirectory
import com.gatecontrol.android.navigation.AppNavigation
import com.gatecontrol.android.push.PushController
import com.gatecontrol.android.ui.theme.GateControlTheme
import com.gatecontrol.android.ui.theme.GcSystemBars
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/**
 * Exported entry point (launcher + gatecontrol:// links). It deliberately
 * acts on no intent extras: Quick Settings tile actions run in the
 * non-exported [com.gatecontrol.android.service.TileActionActivity], and
 * setup links only open a confirmation dialog.
 *
 * A FragmentActivity (a ComponentActivity) so the door screens can ask for the
 * device unlock with androidx.biometric's BiometricPrompt.
 */
@AndroidEntryPoint
class MainActivity : FragmentActivity() {

    @Inject lateinit var setupRepository: SetupRepository
    @Inject lateinit var settingsRepository: SettingsRepository
    @Inject lateinit var licenseRepository: LicenseRepository
    @Inject lateinit var pushController: PushController
    @Inject lateinit var pluginDirectory: PluginDirectory
    @Inject lateinit var mediaServer: com.gatecontrol.android.media.server.MediaServerSources
    @Inject lateinit var profileRepository: com.gatecontrol.android.profile.ProfileRepository
    @Inject lateinit var chatRepository: com.gatecontrol.android.chat.ChatRepository
    @Inject lateinit var phoneCast: com.gatecontrol.android.media.PhoneCast

    private var volumeToast: android.widget.Toast? = null

    /**
     * „Auf TV/PC abspielen“: during a session the volume keys change the volume on the other device (while it tells
     * it); a short note says the new value, as the remote is not open here.
     */
    override fun onKeyDown(keyCode: Int, event: android.view.KeyEvent): Boolean {
        if (!com.gatecontrol.android.media.CastVolumeKeys.handle(event, phoneCast)) return super.onKeyDown(keyCode, event)
        window.decorView.postDelayed(::showCastVolume, 120L)
        return true
    }

    override fun onKeyUp(keyCode: Int, event: android.view.KeyEvent): Boolean =
        com.gatecontrol.android.media.CastVolumeKeys.handle(event, phoneCast) || super.onKeyUp(keyCode, event)

    /** A moment after the key: the change is applied in order then. */
    private fun showCastVolume() {
        val s = phoneCast.state.value ?: return
        val volume = s.volume ?: return
        val value = if (s.muted) getString(R.string.media_cast_muted) else getString(R.string.media_cast_volume_value, volume)
        volumeToast?.cancel()
        volumeToast = android.widget.Toast.makeText(this, getString(R.string.media_cast_volume_on, s.deviceName, value), android.widget.Toast.LENGTH_SHORT)
            .also { it.show() }
    }

    /** gatecontrol://enroll link from outside the app, shown on the setup screen for confirmation. */
    private var pendingSetupLink by mutableStateOf<String?>(null)

    /** gatecontrol://tv-pair link (QR code of GateControl TV), opens "TV koppeln" with it. */
    private var pendingTvPairLink by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (savedInstanceState == null) captureSetupLink(intent)

        setContent {
            val theme by settingsRepository.getTheme()
                .collectAsStateWithLifecycle(initialValue = "system")
            val sysLang = remember { java.util.Locale.getDefault().language }
            val locale by settingsRepository.getLocale()
                .collectAsStateWithLifecycle(initialValue = if (sysLang == "de") "de" else "en")

            // Apply locale change
            LaunchedEffect(locale) {
                val newLocale = Locale(locale)
                val config = Configuration(resources.configuration)
                config.setLocale(newLocale)
                @Suppress("DEPRECATION")
                resources.updateConfiguration(config, resources.displayMetrics)
            }

            val systemDark = androidx.compose.foundation.isSystemInDarkTheme()
            val isDark = when (theme) {
                "dark" -> true
                "light" -> false
                else -> systemDark // "system" or first launch
            }
            GcSystemBars(isDark)
            GateControlTheme(darkTheme = isDark) {
                val navController = rememberNavController()
                val isSetupComplete =
                    setupRepository.isConfigured() || setupRepository.hasWireGuardConfig()
                val permissions by licenseRepository.permissions
                    .collectAsStateWithLifecycle()
                // Cached on the device: the Familie tab is there from the first frame.
                val plugins by pluginDirectory.state.collectAsStateWithLifecycle()
                val pluginsSettled by pluginDirectory.settled.collectAsStateWithLifecycle()

                AppNavigation(
                    navController = navController,
                    isSetupComplete = isSetupComplete,
                    hasRdpPermission = permissions.rdp,
                    hasServicesPermission = permissions.services,
                    hasDnsProtect = permissions.vpnDns != null,
                    plugins = plugins,
                    pluginsSettled = pluginsSettled,
                    pendingSetupLink = pendingSetupLink,
                    onSetupLinkConsumed = { pendingSetupLink = null },
                    pendingTvPairLink = pendingTvPairLink,
                    onTvPairLinkConsumed = { pendingTvPairLink = null },
                )
                // Drive work photos: "Wo bist du gerade?" for a new WLAN, over whatever screen is open.
                if (isSetupComplete) com.gatecontrol.android.ui.drive.DriveWorkAskHost()
                // Google Play build: the update sheet, over whatever screen is open.
                if (isSetupComplete && com.gatecontrol.android.update.PlayUpdater.enabled) {
                    com.gatecontrol.android.ui.update.PlayUpdateSheetHost()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Battery-optimisation state may have changed in the system settings;
        // a push service refused in the background can start now.
        pushController.onForeground()
        // Plugin list (Familie tab): refreshed in the foreground, at most every few minutes.
        pluginDirectory.refreshIfStale()
        // Medien: the sources of the server (plugin „Medien“), at most every 15 minutes
        mediaServer.refreshIfStale()
        // Own profile (avatar, favourite colour): cached, refreshed in the foreground.
        profileRepository.refreshIfStale()
        // Chats (messenger plugin): list and waiting messages, at most every few seconds.
        chatRepository.refreshIfStale()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        captureSetupLink(intent)
    }

    private fun captureSetupLink(intent: Intent?) {
        val raw = intent?.dataString ?: return
        if (EnrollmentLink.parse(raw) != null) pendingSetupLink = raw
        if (TvPairLink.parse(raw) != null) pendingTvPairLink = raw
        // „Wer bist du?“ on a household TV: the same way in, the navigation opens „Am TV anmelden“
        if (com.gatecontrol.android.common.TvSigninLink.parse(raw) != null) pendingTvPairLink = raw
        // Answer of "Mit Microsoft anmelden" (via SigninRedirectActivity): for the setup screen.
        if (com.gatecontrol.android.common.SigninRedirect.isSigninLink(raw)) {
            com.gatecontrol.android.ui.setup.SigninRedirects.offer(raw)
        }
    }
}
