package com.gatecontrol.android.tv.ui.settings

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import com.gatecontrol.android.tv.R
import com.gatecontrol.android.tv.ui.components.TvButton
import com.gatecontrol.android.tv.ui.components.TvButtonStyle
import com.gatecontrol.android.tv.ui.drive.requestSoon
import com.gatecontrol.android.tv.ui.theme.GateControlTvTheme
import com.gatecontrol.android.ui.theme.MonoFontFamily

/** Which one-time ADB setting the guide is for: the command and how to check it. */
enum class TvAdbTask(@param:StringRes val title: Int, val command: String, val check: String, @param:StringRes val checkResult: Int) {
    /** Einblendungen › „Über anderen Apps einblenden“ (the doorbell window over a film in another app). */
    OVERLAY(R.string.tv_adb_title_overlay, OVERLAY_ADB, OVERLAY_ADB_CHECK, R.string.tv_adb_check_overlay),

    /** Verbindung › „Immer-an-VPN“. */
    ALWAYS_ON(R.string.tv_adb_title_always_on, ALWAYS_ON_ADB, ALWAYS_ON_ADB_CHECK, R.string.tv_adb_check_always_on),
}

internal const val OVERLAY_ADB_CHECK = "adb shell appops get com.gatecontrol.client.tv SYSTEM_ALERT_WINDOW"
internal const val ALWAYS_ON_ADB_CHECK = "adb shell settings get secure always_on_vpn_app"

/** One step of the guide: its title, the text and the lines to type on the computer (monospace). */
internal data class TvAdbStep(@param:StringRes val title: Int, @param:StringRes val text: Int, val code: List<String> = emptyList())

/** The steps, in order. Pure (resource ids and commands), unit-tested. */
internal object TvAdbSteps {
    const val EXAMPLE_IP = "192.168.178.45"

    fun of(task: TvAdbTask): List<TvAdbStep> = listOf(
        TvAdbStep(R.string.tv_adb_s1_title, R.string.tv_adb_s1_text),
        TvAdbStep(R.string.tv_adb_s2_title, R.string.tv_adb_s2_text),
        TvAdbStep(R.string.tv_adb_s3_title, R.string.tv_adb_s3_text),
        TvAdbStep(
            R.string.tv_adb_s4_title,
            R.string.tv_adb_s4_text,
            listOf("Windows:  winget install Google.PlatformTools", "macOS:    brew install android-platform-tools", "Linux:    sudo apt install adb"),
        ),
        TvAdbStep(R.string.tv_adb_s5_title, R.string.tv_adb_s5_text, listOf("adb connect $EXAMPLE_IP:5555")),
        TvAdbStep(R.string.tv_adb_s6_title, R.string.tv_adb_s6_text, listOf("adb devices")),
        TvAdbStep(R.string.tv_adb_s7_title, R.string.tv_adb_s7_text, listOf(task.command)),
        TvAdbStep(R.string.tv_adb_s8_title, task.checkResult, listOf(task.check)),
        TvAdbStep(R.string.tv_adb_s9_title, R.string.tv_adb_s9_text, listOf("adb disconnect")),
    )
}

/**
 * The step-by-step page behind „Einmal per ADB“: developer options on the Fire TV, its IP address, the platform tools
 * on the computer, connect, allow on the TV, the command, check it, ADB debugging off again. Zurück (or the button)
 * goes back to the settings.
 */
@Composable
fun TvAdbGuide(task: TvAdbTask, onBack: () -> Unit) {
    val colors = GateControlTvTheme.colors
    BackHandler(onBack = onBack)
    val back = remember { FocusRequester() }
    LaunchedEffect(task) { back.requestSoon() }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        TvButton(stringResource(R.string.tv_adb_back), onClick = onBack, modifier = Modifier.focusRequester(back))
        Text(stringResource(task.title), style = MaterialTheme.typography.titleMedium, color = colors.text)
    }
    Text(stringResource(R.string.tv_adb_intro), style = MaterialTheme.typography.bodyMedium, color = colors.muted, modifier = Modifier.padding(vertical = 4.dp))
    TvAdbSteps.of(task).forEachIndexed { i, step -> StepCard(i + 1, step) }
    TvButton(stringResource(R.string.tv_adb_done), onClick = onBack, style = TvButtonStyle.Primary, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp))
}

/** A step: focusable (▲ ▼ scroll through the guide), its number, title, text and the lines to type. */
@Composable
private fun StepCard(number: Int, step: TvAdbStep) {
    val colors = GateControlTvTheme.colors
    val shape = RoundedCornerShape(9.dp)
    Surface(
        onClick = {},
        modifier = Modifier.fillMaxWidth(),
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = colors.panel,
            contentColor = colors.text,
            focusedContainerColor = colors.panel2,
            focusedContentColor = colors.text,
        ),
        border = ClickableSurfaceDefaults.border(
            border = Border(BorderStroke(1.dp, colors.line), shape = shape),
            focusedBorder = Border(BorderStroke(2.dp, colors.focus), shape = shape),
        ),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 9.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Box(Modifier.size(22.dp).background(colors.accentBg, CircleShape), contentAlignment = Alignment.Center) {
                Text(number.toString(), style = MaterialTheme.typography.labelLarge, color = colors.accentText)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(stringResource(step.title), style = MaterialTheme.typography.titleSmall, color = colors.text)
                Text(stringResource(step.text), style = MaterialTheme.typography.bodySmall, color = colors.muted)
                if (step.code.isNotEmpty()) {
                    Column(
                        Modifier.fillMaxWidth().background(colors.bg, RoundedCornerShape(6.dp)).padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        for (line in step.code) {
                            Text(line, style = MaterialTheme.typography.bodySmall.copy(fontFamily = MonoFontFamily), color = colors.accentText)
                        }
                    }
                }
            }
        }
    }
}
