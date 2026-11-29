package com.leviknet.vpn.core.update

import java.io.File
import kotlinx.coroutines.flow.StateFlow

data class AppUpdateDto(
    val packageName: String,
    val latestVersionCode: Int,
    val latestVersionName: String,
    val downloadUrl: String,
    val apkSize: Long,
    val sha256: String,
    val signingCertificateSha256: String,
    val titleRu: String? = null,
    val titleEn: String? = null,
    val changelogRu: String? = null,
    val changelogEn: String? = null,
    val forceUpdate: Boolean = false,
    val minSupportedVersionCode: Int? = null,
) {
    fun isRequired(currentVersionCode: Int): Boolean =
        forceUpdate || (minSupportedVersionCode?.let { currentVersionCode < it } == true)

    internal fun withSupportFloor(versionCode: Int?): AppUpdateDto =
        copy(minSupportedVersionCode = versionCode?.takeIf { it in 1..latestVersionCode })

    fun changelog(language: String): String? {
        val notes = if (language == "ru") listOf(changelogRu, changelogEn) else listOf(changelogEn, changelogRu)
        return notes.firstOrNull { !it.isNullOrBlank() }
    }
}

sealed interface UpdateState {
    data object Idle : UpdateState
    data object Checking : UpdateState
    data class Available(val info: AppUpdateDto) : UpdateState
    data class Downloading(
        val progressPercent: Int,
        val bytesDownloaded: Long,
        val totalBytes: Long,
    ) : UpdateState
    data class ReadyToInstall(val apkFile: File, val info: AppUpdateDto) : UpdateState
    data object UpToDate : UpdateState
    data class Error(val message: String, val retryUpdate: AppUpdateDto? = null) : UpdateState
}

interface AppUpdateManager {
    val state: StateFlow<UpdateState>

    suspend fun checkForUpdates(silent: Boolean = false): AppUpdateDto?

    /** Verifies update metadata without changing the foreground dialog or download state. */
    suspend fun checkForUpdatesInBackground(): AppUpdateDto? = null

    /** Stages only a release verified by the background checker and never opens the installer. */
    suspend fun predownloadInBackground(update: AppUpdateDto, allowed: () -> Boolean) = Unit

    suspend fun downloadAndInstall(update: AppUpdateDto)

    fun dismiss()
}
