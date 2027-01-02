package com.leviknet.vpn.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.leviknet.vpn.BuildConfig
import com.leviknet.vpn.R
import com.leviknet.vpn.corehost.CoreFallbackReason
import com.leviknet.vpn.corehost.CoreHostRuntime
import com.leviknet.vpn.corehost.CoreModuleId
import com.leviknet.vpn.corehost.CoreModuleLifecycleState
import com.leviknet.vpn.corehost.CoreModuleStatus
import com.leviknet.vpn.core.update.AppUpdateDto
import com.leviknet.vpn.core.update.AppUpdateWorker
import com.leviknet.vpn.core.update.DirectUpdatePreferences
import com.leviknet.vpn.core.update.UpdateState
import com.leviknet.vpn.ui.theme.LevikDimensions
import com.leviknet.vpn.ui.theme.LevikSwitchDefaults

@Composable
internal fun DistributionUpdateSettingsItem(onCheckForUpdates: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val choices = remember(context) { DirectUpdatePreferences(context) }
    var predownload by remember(choices) { mutableStateOf(choices.predownload) }
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onCheckForUpdates),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        shadowElevation = 1.dp,
    ) {
        Row(
            modifier = Modifier.padding(18.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    text = stringResource(R.string.update_title),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = stringResource(R.string.update_check_btn),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
            Spacer(Modifier.width(14.dp))
            Icon(
                painter = painterResource(R.drawable.ic_chevron_down),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    val predownloadTitle = stringResource(R.string.update_predownload_title)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(predownloadTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text(stringResource(R.string.update_predownload_desc), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = predownload,
                onCheckedChange = { enabled ->
                    predownload = enabled
                    choices.predownload = enabled
                    AppUpdateWorker.schedulePredownload(context, enabled)
                },
                modifier = Modifier.semantics { contentDescription = predownloadTitle },
                colors = LevikSwitchDefaults.colors(),
            )
        }
    }
    CoreModuleAboutSection()
}

@Composable
private fun CoreModuleAboutSection() {
    val context = LocalContext.current.applicationContext
    val coreHost = remember(context) {
        runCatching { CoreHostRuntime.get(context) }.getOrNull()
    } ?: return
    val status by coreHost.observeStatus(CoreModuleId.TSUBASA).collectAsStateWithLifecycle()
    var bgEnabled by remember(status.backgroundDownloadsEnabled) {
        mutableStateOf(status.backgroundDownloadsEnabled)
    }

    val versionText = when {
        status.state == CoreModuleLifecycleState.DISABLED -> stringResource(R.string.core_module_disabled)
        status.state == CoreModuleLifecycleState.UNAVAILABLE_DENIED || status.activeVersion == null ->
            stringResource(R.string.core_module_unavailable)
        status.activeIsBuiltIn -> stringResource(R.string.core_module_active_builtin, status.activeVersion.orEmpty())
        else -> stringResource(R.string.core_module_active_version, status.activeVersion.orEmpty())
    }
    val stagedLabel = status.stagedVersion?.takeIf { status.readyForNextConnection }
        ?: status.stagedBuild?.takeIf { status.readyForNextConnection }
    val fallbackText = coreFallbackReasonMessage(status.lastFallbackReason)

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Column(
            modifier = Modifier.padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.core_module_section_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = versionText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (stagedLabel != null) {
                Text(
                    text = stringResource(R.string.core_module_ready_next_connect, stagedLabel),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    fontWeight = FontWeight.SemiBold,
                )
            }
            if (fallbackText != null) {
                Text(
                    text = fallbackText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }

    val coreDownloadTitle = stringResource(R.string.core_module_bg_download_title)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surface,
        border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
    ) {
        Row(Modifier.padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(coreDownloadTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text(
                    stringResource(R.string.core_module_bg_download_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            Switch(
                checked = bgEnabled,
                onCheckedChange = { enabled ->
                    bgEnabled = enabled
                    coreHost.setBackgroundDownloadsEnabled(enabled)
                },
                modifier = Modifier.semantics { contentDescription = coreDownloadTitle },
                colors = LevikSwitchDefaults.colors(),
            )
        }
    }
}

@Composable
internal fun coreFallbackReasonMessage(reason: CoreFallbackReason): String? = when (reason) {
    CoreFallbackReason.NONE -> null
    CoreFallbackReason.LOAD_FAILED -> stringResource(R.string.core_module_fallback_load)
    CoreFallbackReason.SELF_TEST_FAILED -> stringResource(R.string.core_module_fallback_self_test)
    CoreFallbackReason.CRASHED -> stringResource(R.string.core_module_fallback_crashed)
    CoreFallbackReason.DENIED_BY_POLICY -> stringResource(R.string.core_module_fallback_denied)
    CoreFallbackReason.INCOMPATIBLE_WITH_APK -> stringResource(R.string.core_module_fallback_incompatible)
    CoreFallbackReason.UNSUPPORTED_ABI -> stringResource(R.string.core_module_fallback_abi)
}

internal fun formatCoreModuleSummaryState(status: CoreModuleStatus): String =
    when {
        status.state == CoreModuleLifecycleState.DISABLED -> "disabled"
        status.readyForNextConnection -> "ready_next_connect"
        status.lastFallbackReason != CoreFallbackReason.NONE -> "fallback:${status.lastFallbackReason.code}"
        status.activeVersion != null -> "active:${status.activeVersion}"
        else -> "unavailable"
    }

@Composable
internal fun DistributionUpdateDialog(
    updateState: UpdateState,
    onDownload: (AppUpdateDto) -> Unit,
    onDismiss: () -> Unit,
) {
    if (updateState is UpdateState.Idle) return
    val activeUpdate = when (updateState) {
        is UpdateState.Available -> updateState.info
        is UpdateState.ReadyToInstall -> updateState.info
        is UpdateState.Error -> updateState.retryUpdate
        else -> null
    }
    val canDismiss = updateState !is UpdateState.Downloading &&
        activeUpdate?.isRequired(BuildConfig.VERSION_CODE) != true

    AlertDialog(
        onDismissRequest = { if (canDismiss) onDismiss() },
        properties = DialogProperties(dismissOnBackPress = canDismiss, dismissOnClickOutside = canDismiss),
        shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
        title = {
            Text(
                when (updateState) {
                    is UpdateState.Available -> stringResource(R.string.update_available_title)
                    is UpdateState.Downloading -> stringResource(R.string.update_downloading_title)
                    is UpdateState.ReadyToInstall -> stringResource(R.string.update_ready_title)
                    is UpdateState.UpToDate -> stringResource(R.string.update_uptodate_title)
                    is UpdateState.Error -> stringResource(R.string.update_error_title)
                    else -> stringResource(R.string.update_title)
                },
                fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (updateState) {
                    is UpdateState.Available -> {
                        val changelog = updateState.info.changelog(LocalConfiguration.current.locales[0].language)
                        Text(
                            text = stringResource(
                                R.string.update_version_label,
                                updateState.info.latestVersionName,
                            ),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        if (!changelog.isNullOrBlank()) {
                            Text(
                                text = changelog,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                    is UpdateState.Downloading -> {
                        Text(
                            text = stringResource(
                                R.string.update_progress_label,
                                updateState.progressPercent,
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        LinearProgressIndicator(
                            progress = { updateState.progressPercent / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    is UpdateState.ReadyToInstall -> {
                        Text(stringResource(R.string.update_ready_desc), style = MaterialTheme.typography.bodyMedium)
                        val changelog = updateState.info.changelog(LocalConfiguration.current.locales[0].language)
                        if (!changelog.isNullOrBlank()) Text(changelog, style = MaterialTheme.typography.bodyMedium)
                    }
                    is UpdateState.UpToDate -> Text(
                        text = stringResource(R.string.update_uptodate_desc),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    is UpdateState.Error -> Text(
                        text = updateState.message,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    else -> Unit
                }
            }
        },
        confirmButton = {
            when (updateState) {
                is UpdateState.Available -> UpdateActionButton(
                    text = stringResource(R.string.update_download_btn),
                    onClick = { onDownload(updateState.info) },
                )
                is UpdateState.ReadyToInstall -> UpdateActionButton(
                    text = stringResource(R.string.update_install_btn),
                    onClick = { onDownload(updateState.info) },
                )
                is UpdateState.Error -> {
                    val retry = updateState.retryUpdate
                    if (retry != null) {
                        UpdateActionButton(stringResource(R.string.login_retry)) { onDownload(retry) }
                    } else {
                        UpdateActionButton(stringResource(R.string.close), onDismiss)
                    }
                }
                else -> if (canDismiss) UpdateActionButton(stringResource(R.string.close), onDismiss)
            }
        },
        dismissButton = {
            if (canDismiss && (updateState is UpdateState.Available || updateState is UpdateState.ReadyToInstall)) {
                TextButton(
                    onClick = onDismiss,
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
                    modifier = Modifier.height(LevikDimensions.ButtonHeight),
                ) {
                    Text(stringResource(R.string.cancel), fontWeight = FontWeight.SemiBold)
                }
            }
        },
    )
}

@Composable
private fun UpdateActionButton(text: String, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        shape = androidx.compose.foundation.shape.RoundedCornerShape(12.dp),
        modifier = Modifier.height(LevikDimensions.ButtonHeight),
    ) {
        Text(text, fontWeight = FontWeight.SemiBold)
    }
}
