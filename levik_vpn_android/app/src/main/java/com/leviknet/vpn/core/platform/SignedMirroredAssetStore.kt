package com.leviknet.vpn.core.platform

import com.leviknet.vpn.core.network.EndpointsFetcher
import com.leviknet.vpn.core.network.ServiceEndpoints
import com.leviknet.vpn.core.network.httpsFetcher
import java.io.File
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.Base64
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Keeps the newest verified bytes on disk and uses the bundled signed copy if that list expires. */
internal class SignedMirroredAssetStore<T : Any>(
    private val file: File,
    private val name: String,
    private val maxBytes: Int,
    private val verify: (SignedCatalog) -> T?,
    private val sequenceOf: (T) -> Long,
    private val usableAt: (T, Instant) -> Boolean,
    private val builtIn: () -> SignedCatalog? = { null },
    private val fetcher: EndpointsFetcher = httpsFetcher,
    private val configUrls: () -> List<String> = { ServiceEndpoints.current().configUrls },
    private val now: () -> Instant = Instant::now,
) {
    private data class Copies<T>(val builtIn: T?, val cached: T?)

    private val mutableCatalog = MutableStateFlow<T?>(null)
    val catalog = mutableCatalog.asStateFlow()
    @Volatile
    private var copies = Copies<T>(null, null)
    @Volatile
    private var loaded = false
    private var checkedAt: Instant? = null

    fun load() {
        if (loaded) return
        synchronized(this) {
            if (!loaded) {
                copies = Copies(builtIn()?.let(verify), readStored()?.let(verify))
                mutableCatalog.value = current()
                loaded = true
            }
        }
    }

    fun current(): T? {
        val (bundled, cached) = copies
        val instant = now()
        return listOfNotNull(bundled, cached).filter { usableAt(it, instant) }.maxByOrNull(sequenceOf)
    }

    @Synchronized
    fun refreshIfDue(checkInterval: Duration) {
        load()
        val time = now()
        mutableCatalog.value = current()
        if (checkedAt?.let { it <= time && Duration.between(it, time) < checkInterval } == true) return
        checkedAt = time
        val sequence = maxOf(copies.builtIn?.let(sequenceOf) ?: 0, copies.cached?.let(sequenceOf) ?: 0)
        for (url in configUrls().map { it.substringBeforeLast('/') + '/' + name }.distinct()) {
            val signed = try {
                val body = fetcher.get(url, maxBytes) ?: continue
                val signature = fetcher.get("$url.sig", ServiceEndpoints.MAX_SIGNATURE_BYTES)?.decodeToString() ?: continue
                SignedCatalog(body, signature)
            } catch (_: IOException) {
                continue
            }
            val candidate = verify(signed)?.takeIf { usableAt(it, time) } ?: continue
            val revision = sequenceOf(candidate)
            if (revision < sequence) continue
            if (revision == sequence) return
            if (persist(signed)) {
                copies = copies.copy(cached = candidate)
                mutableCatalog.value = current()
                return
            }
        }
    }

    private fun readStored(): SignedCatalog? = runCatching {
        if (file.length() !in 1..(maxBytes * 2L)) return null
        val stored = Json.parseToJsonElement(file.readText()) as? JsonObject ?: return null
        val encoded = (stored["body"] as? JsonPrimitive)?.content ?: return null
        val signature = (stored["signature"] as? JsonPrimitive)?.content ?: return null
        SignedCatalog(Base64.getDecoder().decode(encoded), signature)
    }.getOrNull()

    private fun persist(signed: SignedCatalog): Boolean {
        val temporary = File(file.parentFile, "${file.name}.tmp")
        return try {
            val content = buildJsonObject {
                put("body", Base64.getEncoder().encodeToString(signed.body))
                put("signature", signed.signature.trim())
            }
            temporary.outputStream().use { output ->
                output.write(content.toString().encodeToByteArray())
                output.fd.sync()
            }
            temporary.renameTo(file)
        } catch (_: IOException) {
            false
        } finally {
            if (temporary.exists()) temporary.delete()
        }
    }
}
