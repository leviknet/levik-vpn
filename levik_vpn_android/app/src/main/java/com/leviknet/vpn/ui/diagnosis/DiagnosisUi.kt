package com.leviknet.vpn.ui.diagnosis

import android.content.ActivityNotFoundException
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.leviknet.vpn.R
import com.leviknet.vpn.core.platform.DiagnosisPolicy
import com.leviknet.vpn.core.platform.DiagnosisVerdict
import com.leviknet.vpn.core.platform.Verdict
import com.leviknet.vpn.core.platform.VerdictAction
import com.leviknet.vpn.ui.theme.LevikDimensions
import com.leviknet.vpn.vpn.localizedCountryName

@Composable
internal fun DiagnosisSummary(
    detail: String,
    title: Int = R.string.check_problem_title,
) {
    val colors = MaterialTheme.colorScheme
    val (icon, tint) = when (title) {
        R.string.check_connection_ok -> R.drawable.lv_shield_check to colors.tertiary
        R.string.check_result_title -> R.drawable.lv_activity to colors.primary
        R.string.check_no_vpn -> R.drawable.lv_shield_minus to colors.onSurfaceVariant
        else -> R.drawable.lv_triangle_alert to colors.error
    }
    Column(
        Modifier.fillMaxWidth().padding(vertical = 14.dp).semantics { liveRegion = LiveRegionMode.Polite },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Box(
            Modifier.padding(bottom = 8.dp).size(78.dp)
                .background(
                    Brush.radialGradient(listOf(tint.copy(alpha = 0.25f), tint.copy(alpha = 0.07f))),
                    CircleShape,
                ).border(1.dp, tint.copy(alpha = 0.4f), CircleShape),
            contentAlignment = Alignment.Center,
        ) { Icon(painterResource(icon), null, Modifier.size(39.dp), tint = tint) }
        Text(stringResource(title), style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
        Text(detail, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
    }
}

@Composable
internal fun DiagnosisVerdictCard(verdict: DiagnosisVerdict, onAction: (VerdictAction) -> Unit) {
    val context = LocalContext.current
    val title = when (verdict.verdict) {
        Verdict.ALL_OK -> R.string.check_connection_ok
        Verdict.ALL_OK_VPN_OFF -> R.string.check_no_vpn
        else -> R.string.check_problem_title
    }
    val summary = if (verdict.verdict == Verdict.ALL_OK) stringResource(R.string.check_summary) else verdictText(verdict)
    DiagnosisSummary(summary, title)
    val label = actionLabel(verdict.action) ?: return
    Button(
        onClick = {
            val settings = when (verdict.action) {
                VerdictAction.NETWORK_SETTINGS -> Settings.ACTION_WIRELESS_SETTINGS
                VerdictAction.WIFI_SETTINGS -> Settings.ACTION_WIFI_SETTINGS
                else -> null
            }
            if (settings != null) {
                try {
                    context.startActivity(Intent(settings).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                } catch (_: ActivityNotFoundException) {
                    // A device without this settings screen: the sentence still says what to do.
                }
            }
            onAction(verdict.action)
        },
        shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth().heightIn(min = LevikDimensions.ButtonHeight),
    ) {
        Text(stringResource(label), fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun verdictText(verdict: DiagnosisVerdict): String {
    val service = verdict.service.orEmpty()
    val provider = verdict.provider
    val country = localizedCountryName(verdict.country)
    return when (verdict.verdict) {
        Verdict.NO_NETWORK -> stringResource(R.string.diagnosis_no_network)
        Verdict.CAPTIVE_PORTAL -> stringResource(R.string.diagnosis_captive_portal)
        Verdict.INTERNET_DOWN -> stringResource(R.string.diagnosis_internet_down)
        Verdict.WHITELISTS -> if (provider != null) {
            stringResource(R.string.diagnosis_whitelists_provider, provider)
        } else {
            stringResource(R.string.diagnosis_whitelists)
        }
        Verdict.SERVER_DOWN -> if (country != null) {
            stringResource(R.string.diagnosis_server_down_country, country)
        } else {
            stringResource(R.string.diagnosis_server_down)
        }
        Verdict.PROTOCOL -> {
            val protocol = DiagnosisPolicy.protocolName(verdict.protocol.orEmpty())
            if (provider != null) {
                stringResource(R.string.diagnosis_protocol_provider, provider, protocol)
            } else {
                stringResource(R.string.diagnosis_protocol, protocol)
            }
        }
        Verdict.VPN_UNREACHABLE -> stringResource(R.string.diagnosis_vpn_unreachable)
        Verdict.VPN_PATH_BROKEN -> stringResource(R.string.diagnosis_vpn_path_broken)
        Verdict.SERVICE_DOWN_EVERYWHERE -> stringResource(R.string.diagnosis_service_down, service)
        Verdict.SERVICE_RESTRICTED -> stringResource(R.string.diagnosis_service_restricted, service)
        Verdict.SERVICE_OPERATOR -> stringResource(R.string.diagnosis_service_operator, service, provider.orEmpty())
        Verdict.SERVICE_FAILS_DIRECT -> stringResource(R.string.diagnosis_service_direct, service)
        Verdict.SERVICE_VIA_VPN -> stringResource(R.string.diagnosis_service_via_vpn, service)
        Verdict.ALL_OK_VPN_OFF -> stringResource(R.string.diagnosis_all_ok_vpn_off)
        Verdict.ALL_OK -> stringResource(R.string.diagnosis_all_ok)
    }
}

/** Support has its own buttons below; "nothing to do" needs no button. */
private fun actionLabel(action: VerdictAction): Int? = when (action) {
    VerdictAction.RETRY -> R.string.diagnosis_action_retry
    VerdictAction.NETWORK_SETTINGS -> R.string.diagnosis_action_network
    VerdictAction.WIFI_SETTINGS -> R.string.diagnosis_action_wifi
    VerdictAction.CONNECT -> R.string.diagnosis_action_connect
    VerdictAction.BEST_SERVER -> R.string.diagnosis_action_best_server
    VerdictAction.MOBILE_SERVERS -> R.string.diagnosis_action_mobile_servers
    VerdictAction.SUPPORT, VerdictAction.NONE -> null
}
