package com.leviknet.vpn.corehost

import com.leviknet.vpn.core.network.ServiceEndpoints
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/**
 * Transport abstraction for downloading signed core-module pointers, manifests, and binaries.
 * Easily replaceable with fakes in JVM unit tests and Experiment A offline harnesses.
 */
interface CoreChannelTransport {
    fun fetchBytes(relativePath: String, maxBytes: Int): ByteArray
    fun <T> streamBinary(relativePath: String, expectedSize: Long, consumer: (InputStream) -> T): T
}

/**
 * Strict HTTPS mirror allowlist downloader for the Direct core-module channel (Plan Section 4.1).
 *
 * Security invariants:
 * - Never accepts arbitrary URLs from subscription profiles or admin panels.
 * - Allows ONLY HTTPS origins from built-in Levik mirrors + signed ServiceEndpoints `updateOrigins`.
 * - Validates initial URL, EVERY redirect hop, and the final URL (rejecting HTTP downgrade,
 *   foreign hosts, userinfo, query/fragment on static mirror paths, path traversal, > MAX_REDIRECTS).
 */
class CoreMirrorDownloader(
    private val basePathPrefix: String = DEFAULT_CORE_PATH_PREFIX,
    private val allowedOriginsProvider: () -> List<String> = ::defaultAllowedOrigins,
) : CoreChannelTransport {

    override fun fetchBytes(relativePath: String, maxBytes: Int): ByteArray {
        val allowedHosts = validatedAllowedHosts()
        var lastError: Exception? = null
        for (origin in allowedOriginsProvider().distinct()) {
            val initialUri = buildAndValidateMirrorUri(origin, basePathPrefix, relativePath, allowedHosts)
            try {
                return executeWithValidatedRedirects(initialUri, allowedHosts, maxBytes.toLong()) { conn ->
                    val contentLength = conn.contentLengthLong
                    if (contentLength > maxBytes) {
                        throw IOException("Response exceeds maxBytes ($maxBytes)")
                    }
                    conn.inputStream.use { input -> readBounded(input, maxBytes) }
                }
            } catch (error: CoreVerificationException) {
                throw error
            } catch (error: Exception) {
                if (lastError == null) lastError = error
            }
        }
        throw lastError ?: IOException("No trusted core mirror succeeded")
    }

    override fun <T> streamBinary(
        relativePath: String,
        expectedSize: Long,
        consumer: (InputStream) -> T,
    ): T {
        val allowedHosts = validatedAllowedHosts()
        var lastError: Exception? = null
        for (origin in allowedOriginsProvider().distinct()) {
            val initialUri = buildAndValidateMirrorUri(origin, basePathPrefix, relativePath, allowedHosts)
            try {
                return executeWithValidatedRedirects(initialUri, allowedHosts, expectedSize) { conn ->
                    val contentLength = conn.contentLengthLong
                    if (contentLength >= 0L && contentLength != expectedSize) {
                        throw IOException("Artifact Content-Length mismatch ($contentLength != $expectedSize)")
                    }
                    conn.inputStream.use(consumer)
                }
            } catch (error: CoreVerificationException) {
                throw error
            } catch (error: CoreStoreException) {
                throw error
            } catch (error: Exception) {
                if (lastError == null) lastError = error
            }
        }
        throw lastError ?: IOException("No trusted core mirror succeeded for binary download")
    }

    private fun validatedAllowedHosts(): Set<String> {
        val origins = allowedOriginsProvider()
        val hosts = linkedSetOf<String>()
        for (raw in origins) {
            val uri = runCatching { URI(raw) }.getOrNull() ?: continue
            val host = uri.host?.lowercase(Locale.ROOT) ?: continue
            if (uri.scheme == "https" &&
                uri.port in setOf(-1, 443) &&
                uri.rawUserInfo == null &&
                uri.rawQuery == null &&
                uri.rawFragment == null &&
                HOST_REGEX.matches(host)
            ) {
                hosts += host
            }
        }
        if (hosts.isEmpty()) {
            throw CoreVerificationException(
                CoreVerificationFailure.UNTRUSTED_URL,
                "No valid HTTPS core mirror origins configured",
            )
        }
        return hosts
    }

    private fun <T> executeWithValidatedRedirects(
        initialUri: URI,
        allowedHosts: Set<String>,
        maxBytes: Long,
        readBody: (HttpsURLConnection) -> T,
    ): T {
        var current = initialUri
        repeat(MAX_REDIRECTS + 1) { hop ->
            validateMirrorUri(current, allowedHosts, basePathPrefix)
            val rawConn = URL(current.toASCIIString()).openConnection()
            val conn = rawConn as? HttpsURLConnection
                ?: throw CoreVerificationException(
                    CoreVerificationFailure.UNTRUSTED_URL,
                    "Non-HTTPS connection rejected",
                )
            conn.requestMethod = "GET"
            conn.connectTimeout = CONNECT_TIMEOUT_MS
            conn.readTimeout = if (maxBytes > 256 * 1024) BINARY_READ_TIMEOUT_MS else METADATA_READ_TIMEOUT_MS
            conn.instanceFollowRedirects = false
            conn.useCaches = false
            conn.setRequestProperty("User-Agent", USER_AGENT)
            conn.setRequestProperty("Cache-Control", "no-store")
            try {
                val status = conn.responseCode
                if (status in REDIRECT_STATUS_CODES) {
                    if (hop == MAX_REDIRECTS) {
                        throw CoreVerificationException(
                            CoreVerificationFailure.UNTRUSTED_URL,
                            "Too many core mirror redirects",
                        )
                    }
                    val location = conn.getHeaderField("Location")
                        ?: throw CoreVerificationException(
                            CoreVerificationFailure.UNTRUSTED_URL,
                            "Redirect missing Location header",
                        )
                    val next = try {
                        current.resolve(location)
                    } catch (error: Exception) {
                        throw CoreVerificationException(
                            CoreVerificationFailure.UNTRUSTED_URL,
                            "Malformed redirect Location",
                            error,
                        )
                    }
                    validateMirrorUri(next, allowedHosts, basePathPrefix)
                    current = next
                    return@repeat
                }
                if (status != HttpURLConnection.HTTP_OK) {
                    throw IOException("Core mirror HTTP $status")
                }
                return readBody(conn)
            } finally {
                conn.disconnect()
            }
        }
        throw CoreVerificationException(
            CoreVerificationFailure.UNTRUSTED_URL,
            "Exceeded maximum redirect hops",
        )
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val out = ByteArrayOutputStream(minOf(maxBytes, 16 * 1024))
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) throw IOException("Core mirror response exceeded limit $maxBytes")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    companion object {
        const val DEFAULT_CORE_PATH_PREFIX = "/downloads/android/direct/cores/"
        private const val USER_AGENT = "LevikVPN-Android-Direct-CoreHost"
        private const val CONNECT_TIMEOUT_MS = 10_000
        private const val METADATA_READ_TIMEOUT_MS = 10_000
        private const val BINARY_READ_TIMEOUT_MS = 60_000
        const val MAX_REDIRECTS = 4
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)
        private val BUILT_IN_ORIGINS = listOf("https://leviknet.org", "https://leviknet.com")
        private val ALLOWED_EXTENSIONS = listOf(".json", ".sig", ".so")
        private val HOST_REGEX = Regex(
            "^(?=.{1,253}$)[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?)+$",
        )
        private val SAFE_SEGMENT = Regex("^[A-Za-z0-9._+-]+$")
        private val DOT_SEGMENTS = setOf(".", "..")

        fun defaultAllowedOrigins(): List<String> =
            (BUILT_IN_ORIGINS + ServiceEndpoints.current().updateOrigins).distinct()

        internal fun buildAndValidateMirrorUri(
            origin: String,
            basePathPrefix: String,
            relativePath: String,
            allowedHosts: Set<String>,
        ): URI {
            val suffix = ALLOWED_EXTENSIONS.firstOrNull { relativePath.endsWith(it) }
                ?: throw CoreVerificationException(
                    CoreVerificationFailure.UNTRUSTED_URL,
                    "Disallowed core channel file extension",
                )
            CoreManifestVerifier.validateSafeRelativePath(
                relativePath,
                expectedSuffix = suffix,
            )
            val normalizedOrigin = origin.trimEnd('/')
            val normalizedPrefix = if (basePathPrefix.endsWith('/')) basePathPrefix else "$basePathPrefix/"
            val uri = try {
                URI("$normalizedOrigin$normalizedPrefix$relativePath")
            } catch (error: Exception) {
                throw CoreVerificationException(
                    CoreVerificationFailure.UNTRUSTED_URL,
                    "Invalid mirror URI",
                    error,
                )
            }
            validateMirrorUri(uri, allowedHosts, normalizedPrefix)
            return uri
        }

        internal fun validateMirrorUri(
            uri: URI,
            allowedHosts: Set<String>,
            requiredPathPrefix: String = DEFAULT_CORE_PATH_PREFIX,
        ) {
            val host = uri.host?.lowercase(Locale.ROOT)
            val rawPath = uri.rawPath.orEmpty()
            val normalizedPrefix = if (requiredPathPrefix.endsWith('/')) requiredPathPrefix else "$requiredPathPrefix/"
            val relative = rawPath.removePrefix(normalizedPrefix)
            val segments = relative.split('/')
            val valid = uri.scheme == "https" &&
                host != null &&
                host in allowedHosts &&
                uri.port in setOf(-1, 443) &&
                uri.rawUserInfo == null &&
                uri.rawQuery == null &&
                uri.rawFragment == null &&
                rawPath.startsWith(normalizedPrefix) &&
                !rawPath.contains('%') &&
                !rawPath.contains('\\') &&
                segments.isNotEmpty() &&
                segments.all { seg -> seg.isNotEmpty() && seg !in DOT_SEGMENTS && SAFE_SEGMENT.matches(seg) }
            if (!valid) {
                throw CoreVerificationException(
                    CoreVerificationFailure.UNTRUSTED_URL,
                    "URL rejected by core mirror allowlist policy",
                )
            }
        }
    }
}
