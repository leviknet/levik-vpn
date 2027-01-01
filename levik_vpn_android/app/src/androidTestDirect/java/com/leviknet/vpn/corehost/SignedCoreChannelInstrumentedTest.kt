package com.leviknet.vpn.corehost

import android.os.Build
import androidx.test.platform.app.InstrumentationRegistry
import com.leviknet.vpn.BuildConfig
import com.leviknet.vpn.vpn.AndroidSocksNativeSession
import com.leviknet.vpn.vpn.TrustTunnelServerConfig
import com.leviknet.vpn.vpn.TuicServerConfig
import com.leviknet.vpn.vpn.TunnelEngineEnvironment
import com.leviknet.vpn.vpn.configureTrustTunnelOutbound
import com.leviknet.vpn.vpn.configureTuicOutbound
import com.leviknet.vpn.vpn.socksModule
import java.security.KeyStore
import java.util.Base64
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only the test APK reads this locally staged, disposable debug channel. */
class SignedCoreChannelInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val fixtures = File(context.filesDir, "local-channel")

    private class OfflineChannel(val root: File) : CoreChannelTransport {
        var revision = 1
        var corrupt = false
        private fun resolve(path: String) = File(File(root, revision.toString()), path)

        override fun fetchBytes(relativePath: String, maxBytes: Int): ByteArray =
            resolve(relativePath).readBytes().also { check(it.size <= maxBytes) }

        override fun <T> streamBinary(relativePath: String, expectedSize: Long, consumer: (InputStream) -> T): T {
            val file = resolve(relativePath)
            check(file.length() == expectedSize)
            return file.inputStream().use { input ->
                if (corrupt) input.read() // Interrupted transfer of B must leave A selectable.
                consumer(input)
            }
        }
    }

    private suspend fun checkChannel(id: CoreModuleId, revisions: IntRange) {
        assumeTrue(context.packageName == "com.leviknet.vpn.debug" && File(fixtures, "root.txt").isFile)
        assumeTrue(File(fixtures, revisions.first.toString()).isDirectory)
        val root = File(context.noBackupFilesDir, "corehost")
        val journal = CoreLaunchJournal(File(context.cacheDir, "trial-${System.nanoTime()}.json"), id)
        val source = OfflineChannel(fixtures)
        val keyRing = CoreTrustedKeyRing(CoreRootKey(
            keyId = "levik-core-root-v1", publicKeyBase64 = File(fixtures, "root.txt").readText(),
        ))
        val abi = checkNotNull(CoreProcessAbiDetector.currentProcessAbi())
        val code = BuildConfig.VERSION_CODE
        val api = Build.VERSION.SDK_INT
        val selector = CoreVersionSelector(id, journal, { null }, code, api, abi)
        val engine = CoreUpdateEngine(
            id, "stable", CoreManifestVerifier(keyRing, context.packageName, id, "stable", code, api, abi, 1),
            keyRing, source, CoreStore(root), journal, selector,
            CoreProcessSlotPool(AndroidCoreHostSlotConnector(context), CoreMemoryPolicy { false }),
            AndroidCoreUpdatePreferences(context),
        )
        val hashes = mutableListOf<String>()
        for (index in revisions) {
            source.revision = index
            if (index == 2) {
                source.corrupt = true
                val failure = engine.syncOnce(true, true, false)
                assertTrue("$failure", failure is CoreSyncOutcome.Failed && failure.reason == "binary_store_failed")
                assertEquals(hashes.single(), journal.snapshot().activeEntry?.sha256)
                source.corrupt = false
            }
            val result = engine.syncOnce(true, true, false)
            assertTrue("$index $result", result is CoreSyncOutcome.StagedAndProbed)
            val hash = (result as CoreSyncOutcome.StagedAndProbed).entry.sha256
            assertTrue(selector.promoteCandidate(hash))
            assertEquals(hash, journal.snapshot().activeEntry?.sha256)
            hashes.add(hash)
        }
        if (id != CoreModuleId.TSUBASA) {
            val host = CoreHostController(
                CoreHostFeatureConfig(), CoreStore(root),
                CoreProcessSlotPool(AndroidCoreHostSlotConnector(context), CoreMemoryPolicy { false }),
                AndroidCoreUpdatePreferences(context), mapOf(id to journal), mapOf(id to selector),
                apkVersionCode = code, apiLevel = api, abi = abi,
            )
            assertFalse(host.isModuleSupported(id))
            host.setOptionalCoreModules(true, true)
            for (generation in CoreHostFeatureConfig().adapterFor(id).defaultBuiltInGenerations) {
                val tuic = id == CoreModuleId.TUIC
                val environment = TunnelEngineEnvironment(null, { true }, null, { true })
                val helper = AndroidSocksNativeSession(
                    File(context.applicationInfo.nativeLibraryDir, "liblevik${id.wireId}.so").absolutePath,
                    id.wireId, environment, tuic, checkNotNull(host.socksModule(id, generation)),
                ) {
                    if (tuic) {
                        val roots = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
                        val der = roots.getCertificate(roots.aliases().nextElement()).encoded
                        val pem = "-----BEGIN CERTIFICATE-----\n" +
                            Base64.getMimeEncoder().encodeToString(der) + "\n-----END CERTIFICATE-----"
                        configureTuicOutbound(TuicServerConfig(
                            "127.0.0.1", 443, java.util.UUID.randomUUID().toString(), "test",
                            "test.invalid", listOf("h3"), "bbr", "native", pem,
                        ))
                    } else {
                        configureTrustTunnelOutbound(TrustTunnelServerConfig(
                            "127.0.0.1", 443, "test", "test", "test.invalid", generation == "tt-h3",
                        ))
                    }
                }
                try {
                    assertTrue(helper.prepare().port > 0)
                    assertTrue("Unexpected fallback for $generation", helper.usingModule)
                    helper.onDeviceWake()
                } finally {
                    helper.stop()
                }
            }
            host.setOptionalCoreModules(false, false)
            assertFalse(host.isModuleSupported(id))
        }
        if (hashes.size == 3) {
            assertNotEquals(hashes[0], hashes[1])
            assertEquals(hashes[0], hashes[2])
            source.revision = 2
            assertTrue(engine.syncOnce(true, true, false) is CoreSyncOutcome.Failed)
        }
    }

    @Test fun signedSwapAndRollback() = runBlocking { checkChannel(CoreModuleId.TSUBASA, 1..3) }
    @Test fun signedTuic() = runBlocking { checkChannel(CoreModuleId.TUIC, 4..4) }
    @Test fun signedTrustTunnel() = runBlocking { checkChannel(CoreModuleId.TRUSTTUNNEL, 5..5) }
}
