package com.leviknet.vpn.corehost

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Direct-only instrumentation checks validating CoreHostService manifest isolation,
 * WorkManager auto-initializer removal, and packaged JNI bridge ELF alignment.
 */
@RunWith(AndroidJUnit4::class)
class CoreHostManifestInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val packageManager = context.packageManager

    @Test
    fun allCoreHostServicesAreNonExportedAndUseDedicatedProcesses() {
        val expected = mapOf(
            TsubasaCoreHostService::class.java to ":core_tsubasa",
            TsubasaStandbyCoreHostService::class.java to ":core_tsubasa_standby",
            CoreProbeHostService::class.java to ":core_probe",
            TuicCoreHostService::class.java to ":core_tuic",
            TrustTunnelCoreHostService::class.java to ":core_trusttunnel",
        )
        expected.forEach { (serviceClass, suffix) ->
            val info = packageManager.getServiceInfo(
                ComponentName(context, serviceClass),
                PackageManager.GET_META_DATA,
            )
            assertFalse("${serviceClass.simpleName} must not be exported", info.exported)
            assertEquals("${context.packageName}$suffix", info.processName)
        }
    }

    @Test
    fun workManagerAutoInitializerIsRemovedFromStartupProvider() {
        val provider = packageManager.resolveContentProvider(
            "${context.packageName}.androidx-startup",
            PackageManager.GET_META_DATA,
        )
        assertNotNull(provider)
        val meta = provider!!.metaData
        assertFalse(
            "WorkManagerInitializer must be removed so isolated :core_* processes never auto-init WorkManager",
            meta != null && meta.containsKey("androidx.work.WorkManagerInitializer"),
        )
    }

    @Test
    fun immutableCoreHostJniBridgeIsPackagedAndPassesElfValidation() {
        val nativeDir = File(context.applicationInfo.nativeLibraryDir)
        val bridge = File(nativeDir, "liblevikcorehost.so")
        assertTrue("Expected liblevikcorehost.so in ${nativeDir.absolutePath}", bridge.isFile)
        val abi = requireNotNull(CoreProcessAbiDetector.currentProcessAbi())
        val info = CoreElfValidator.validate(bridge, abi)
        assertEquals(abi, info.abi)
    }
}
