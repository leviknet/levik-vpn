package com.leviknet.vpn.core.update

import android.content.Context
import androidx.core.content.edit

data class InstalledReleaseNotes(val changelogRu: String?, val changelogEn: String?) {
    fun localized(language: String): String? =
        if (language == "ru") changelogRu ?: changelogEn else changelogEn ?: changelogRu
}

/** Local UI receipt. It cannot influence verification or select an update package. */
internal class UpdateWelcomeStore(context: Context) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("levik_update_welcome", Context.MODE_PRIVATE)

    fun pendingAfterUpgrade(installedVersion: Int): InstalledReleaseNotes? {
        val seen = preferences.getInt(SEEN_VERSION, 0)
        val wasUpdated = seen == 0 && runCatching {
            val info = app.packageManager.getPackageInfo(app.packageName, 0)
            info.firstInstallTime > 0 && info.lastUpdateTime > info.firstInstallTime
        }.getOrDefault(false)
        if (!shouldShowUpgrade(installedVersion, seen, wasUpdated)) {
            if (seen == 0) markSeen(installedVersion)
            return null
        }
        if (preferences.getInt(NOTES_VERSION, 0) != installedVersion) return InstalledReleaseNotes(null, null)
        return InstalledReleaseNotes(readNote(NOTES_RU), readNote(NOTES_EN))
    }

    fun markSeen(installedVersion: Int) {
        preferences.edit {
            putInt(SEEN_VERSION, installedVersion)
            if (preferences.getInt(NOTES_VERSION, 0) <= installedVersion) {
                remove(NOTES_VERSION)
                remove(NOTES_RU)
                remove(NOTES_EN)
            }
        }
    }

    fun rememberVerifiedRelease(update: AppUpdateDto) {
        preferences.edit(commit = true) {
            putInt(NOTES_VERSION, update.latestVersionCode)
            putString(NOTES_RU, update.changelogRu?.take(MAX_NOTE_LENGTH))
            putString(NOTES_EN, update.changelogEn?.take(MAX_NOTE_LENGTH))
        }
    }

    private fun readNote(key: String): String? =
        preferences.getString(key, null)?.takeIf { it.isNotBlank() && it.length <= MAX_NOTE_LENGTH }

    private companion object {
        const val SEEN_VERSION = "seen_version"
        const val NOTES_VERSION = "notes_version"
        const val NOTES_RU = "notes_ru"
        const val NOTES_EN = "notes_en"
        const val MAX_NOTE_LENGTH = 2_000
    }
}

internal fun shouldShowUpgrade(installedVersion: Int, lastSeen: Int, packageWasUpdated: Boolean): Boolean =
    installedVersion > 0 && if (lastSeen == 0) packageWasUpdated else installedVersion > lastSeen
