package com.leviknet.vpn

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import com.leviknet.vpn.core.platform.AccountNotices
import com.leviknet.vpn.core.platform.AppLinks
import com.leviknet.vpn.core.platform.CabinetTarget
import kotlinx.coroutines.launch

/** A notification tap reaches this private activity through an immutable PendingIntent. */
class AccountNoticeActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = AccountNotices.openedTarget(intent.action, intent.getStringExtra(AccountNotices.EXTRA_TARGET))
        if (!BuildConfig.EXTERNAL_PURCHASES_ENABLED || target == null) {
            finish()
            return
        }
        val platform = (application as LevikVpnApplication).container.appPlatform
        lifecycleScope.launch {
            launchAccountCabinet(target, platform.cabinetUrl(target))
            finish()
        }
    }
}

internal fun Activity.launchAccountCabinet(target: CabinetTarget, uri: String) {
    if (AppLinks.isHandoffUrl(uri)) {
        val browser = defaultHttpsBrowser()
        if (browser != null && tryOpenCabinet(browserIntent(uri).setComponent(browser))) return
    }
    tryOpenCabinet(browserIntent(AppLinks.cabinetFallbackUrl(target)))
}

private fun Activity.defaultHttpsBrowser(): ComponentName? {
    // A hostless HTTPS intent matches generic browsers, not handlers for one website.
    val genericHttps = browserIntent("https:")
    val default = genericHttps.resolveActivity(packageManager) ?: return null
    // Android returns its chooser as the resolution when there is no single default.
    return default.takeIf { browser ->
        packageManager.queryIntentActivities(genericHttps, PackageManager.MATCH_DEFAULT_ONLY).any {
            it.activityInfo.packageName == browser.packageName && it.activityInfo.name == browser.className
        }
    }
}

private fun browserIntent(uri: String): Intent = Intent(Intent.ACTION_VIEW, uri.toUri())
    .addCategory(Intent.CATEGORY_BROWSABLE)

private fun Activity.tryOpenCabinet(intent: Intent): Boolean = try {
    startActivity(intent)
    true
} catch (_: ActivityNotFoundException) {
    false
} catch (_: SecurityException) {
    false
}
