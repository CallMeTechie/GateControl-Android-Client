package com.gatecontrol.android.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.gatecontrol.android.R
import com.gatecontrol.android.network.TvSessionItem
import com.gatecontrol.android.ui.components.GcBanner
import com.gatecontrol.android.ui.components.GcCard
import com.gatecontrol.android.ui.components.GcIcons
import com.gatecontrol.android.ui.components.GcListRow
import com.gatecontrol.android.ui.components.GcOutlineButton
import com.gatecontrol.android.ui.components.GcPrimaryButton
import com.gatecontrol.android.ui.components.GcSubpageBar
import com.gatecontrol.android.ui.components.GcTextField
import com.gatecontrol.android.ui.components.GcTone
import com.gatecontrol.android.ui.theme.GateControlTheme
import java.text.DateFormat
import java.util.Date

/**
 * „Am TV anmelden“: confirms the QR code of a household TV („Wer bist du?“) or its code — this person is then signed in
 * on that TV — and lists the person's sign-ins on TVs with „Am TV abmelden“. [link]: a `gatecontrol://tv-signin` link
 * (scanner, camera app), handled once.
 */
@Composable
fun TvSigninScreen(
    onBack: () -> Unit,
    onScan: () -> Unit,
    link: String?,
    viewModel: TvSigninViewModel = hiltViewModel(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    LaunchedEffect(link) { viewModel.onLink(link) }
    LaunchedEffect(Unit) { viewModel.loadSessions() }
    TvSigninContent(
        state = state,
        onBack = onBack,
        onScan = onScan,
        onCodeChange = viewModel::onCodeChange,
        onApprove = viewModel::approve,
        onCancelLink = viewModel::cancelLink,
        onEnd = viewModel::endSession,
    )
}

@Composable
fun TvSigninContent(
    state: TvSigninViewModel.UiState,
    onBack: () -> Unit,
    onScan: () -> Unit,
    onCodeChange: (String) -> Unit,
    onApprove: () -> Unit,
    onCancelLink: () -> Unit,
    onEnd: (Long) -> Unit,
) {
    val extra = GateControlTheme.extraColors
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState()),
    ) {
        GcSubpageBar(
            title = stringResource(R.string.tv_signin_title),
            onBack = onBack,
            backDescription = stringResource(R.string.common_back),
        )
        Column(
            Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            GcCard(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (state.link != null) {
                    // the QR code of the TV: confirm (or not this TV)
                    Text(
                        if (state.device.isNullOrBlank()) stringResource(R.string.tv_signin_confirm_title)
                        else stringResource(R.string.tv_signin_confirm_title_named, state.device),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(stringResource(R.string.tv_signin_confirm_text, state.idleMinutes), style = MaterialTheme.typography.bodyMedium, color = extra.muted)
                    GcPrimaryButton(
                        text = stringResource(R.string.tv_signin_button),
                        onClick = onApprove,
                        enabled = state.canApprove,
                        loading = state.busy,
                        icon = GcIcons.Tv,
                    )
                    GcOutlineButton(text = stringResource(R.string.tv_signin_not_this), onClick = onCancelLink)
                } else {
                    Text(stringResource(R.string.tv_signin_hint), style = MaterialTheme.typography.bodyMedium, color = extra.muted)
                    GcTextField(
                        value = state.code,
                        onValueChange = onCodeChange,
                        label = stringResource(R.string.tv_signin_code_label),
                        placeholder = "ABCD-EFGH",
                        hint = stringResource(R.string.tv_pair_code_hint),
                        mono = true,
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Characters,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Ascii,
                            imeAction = ImeAction.Done,
                        ),
                        keyboardActions = KeyboardActions(onDone = { if (state.canApprove) onApprove() }),
                    )
                    GcPrimaryButton(
                        text = stringResource(R.string.tv_signin_button),
                        onClick = onApprove,
                        enabled = state.canApprove,
                        loading = state.busy,
                        icon = GcIcons.Tv,
                    )
                    GcOutlineButton(text = stringResource(R.string.tv_signin_scan), onClick = onScan, icon = GcIcons.Qr)
                }
            }
            when (val r = state.result) {
                is TvSigninResult.SignedIn -> GcBanner(tone = GcTone.Ok, icon = GcIcons.Check) {
                    Text(
                        if (r.device.isNullOrBlank()) stringResource(R.string.tv_signin_done)
                        else stringResource(R.string.tv_signin_done_named, r.device),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                is TvSigninResult.Failed -> GcBanner(tone = GcTone.Error, icon = GcIcons.Alert) {
                    Text(errorText(r), style = MaterialTheme.typography.bodyMedium)
                }
                null -> Unit
            }
            Text(stringResource(R.string.tv_signin_sessions), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onBackground)
            GcCard {
                if (state.sessions.isEmpty()) {
                    Text(stringResource(R.string.tv_signin_sessions_none), style = MaterialTheme.typography.bodyMedium, color = extra.muted, modifier = Modifier.padding(vertical = 8.dp))
                } else {
                    for (s in state.sessions) SessionRow(s, ending = state.ending == s.id, onEnd = { onEnd(s.id) })
                }
            }
            Text(stringResource(R.string.tv_signin_footer), style = MaterialTheme.typography.bodySmall, color = extra.faint)
        }
    }
}

@Composable
private fun SessionRow(s: TvSessionItem, ending: Boolean, onEnd: () -> Unit) {
    val extra = GateControlTheme.extraColors
    val since = s.createdAt?.let { DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(it)) } ?: "–"
    val via = stringResource(if (s.via == "pin") R.string.tv_signin_via_pin else R.string.tv_signin_via_phone)
    GcListRow(
        title = s.device ?: stringResource(R.string.tv_signin_tv),
        description = stringResource(R.string.tv_signin_session_desc, since, via),
        leading = { Icon(GcIcons.Tv, contentDescription = null, tint = extra.muted, modifier = Modifier.size(22.dp)) },
    )
    GcOutlineButton(
        text = stringResource(R.string.tv_signin_end),
        onClick = onEnd,
        loading = ending,
        minHeight = 40.dp,
        modifier = Modifier.padding(bottom = 8.dp),
    )
}

@Composable
private fun errorText(r: TvSigninResult.Failed): String = when (r.error) {
    TvSigninError.INVALID_CODE -> stringResource(R.string.tv_signin_err_code)
    TvSigninError.LOCKED -> stringResource(R.string.tv_pair_err_locked, ((r.retryAfterS ?: 900L) + 59) / 60)
    TvSigninError.CHILD_NOT_ALLOWED -> stringResource(R.string.tv_signin_err_child)
    TvSigninError.NOT_ALLOWED -> stringResource(R.string.tv_signin_err_not_allowed)
    TvSigninError.RATE_LIMITED -> stringResource(R.string.tv_pair_err_rate)
    TvSigninError.NOT_SUPPORTED -> stringResource(R.string.tv_signin_err_server_old)
    TvSigninError.OTHER_SERVER -> stringResource(R.string.tv_pair_err_other_server)
    TvSigninError.NOT_A_TV_CODE -> stringResource(R.string.tv_signin_err_not_tv)
    TvSigninError.NOT_SET_UP -> stringResource(R.string.tv_pair_err_not_set_up)
    TvSigninError.NETWORK -> stringResource(R.string.tv_pair_err_network)
}
