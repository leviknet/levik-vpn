package com.leviknet.vpn.corehost

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import java.io.File
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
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
    fun bundledCoreUsesClassifiedSocketCallbackAndRejectsAnInvalidBinding() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val lib = File(ctx.applicationInfo.nativeLibraryDir, "liblevik_core_tsubasa.so")
        assertEquals(CoreNativeBridge.ERR_OK, CoreNativeBridge.loadModule(lib.absolutePath))
        val calls = AtomicInteger()
        val legacyCalls = AtomicInteger()
        val callbacks = object : CoreNativeCallbacks {
            override fun onProtectClassifiedFd(fd: Int, alternate: Boolean): Int {
                if (fd >= 0 && !alternate) calls.incrementAndGet()
                return 0
            }
            override fun onProtectFd(fd: Int): Boolean {
                legacyCalls.incrementAndGet()
                return false
            }
            override fun onProtectAlternateFd(fd: Int): Boolean = false
            override fun onNativeEvent(handle: Long, eventJson: String) = Unit
        }
        val config = TsubasaCoreConfig(
            sessionId = "classified-socket-test",
            host = "127.0.0.1",
            ports = listOf(17443),
            psk = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes)),
        )
        val prepared = CoreNativeBridge.prepare(config.toValidatedJson(), callbacks)
        assertEquals(CoreNativeBridge.ERR_OK, prepared.code)
        try {
            val result = CoreNativeBridge.start(prepared.handle, 3500)
            assertEquals(CoreNativeBridge.ERR_PROTECT_FAILED, result.code)
            assertTrue(calls.get() > 0)
            assertEquals(0, legacyCalls.get())
        } finally {
            CoreNativeBridge.stop(prepared.handle, 2000)
        }
    }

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
