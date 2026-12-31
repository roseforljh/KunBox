package com.kunk.singbox.utils.dns

import android.util.Log
import com.kunk.singbox.utils.NetworkClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

data class DnsResolveResult(
    val ip: String?,
    val source: String,
    val error: String? = null
) {
    val isSuccess: Boolean get() = ip != null && error == null
}

class DnsResolver(
    private val client: OkHttpClient = createDefaultClient(),
    private val clockMs: () -> Long = System::currentTimeMillis
) {
    private data class CachedDnsEntry(
        val result: DnsResolveResult,
        val expiresAtMs: Long
    )

    internal data class ParsedDnsAnswer(
        val ip: String,
        val ttlSeconds: Long
    )

    private val resolveCache = ConcurrentHashMap<String, CachedDnsEntry>()

    companion object {
        private const val TAG = "DnsResolver"

        const val DOH_CLOUDFLARE = "https://1.1.1.1/dns-query"
        const val DOH_GOOGLE = "https://8.8.8.8/dns-query"
        const val DOH_ALIDNS = "https://223.5.5.5/dns-query"

        internal const val DNS_TYPE_A = 1
        internal const val DNS_TYPE_AAAA = 28
        private const val MIN_CACHE_TTL_MS = 30_000L
        private const val MAX_CACHE_TTL_MS = 300_000L
        private const val SYSTEM_CACHE_TTL_MS = 60_000L
        private const val MAX_CACHE_ENTRIES = 256

        private val IPV4_REGEX = Regex("^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}$")
        private val IPV6_REGEX = Regex("^[0-9a-fA-F:]+$")

        private fun createDefaultClient(): OkHttpClient {
            // 复用全局连接池与 Dispatcher，支持 HTTP/2 多路复用并避免重复创建线程池。
            return NetworkClient.newBuilder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(3, TimeUnit.SECONDS)
                .writeTimeout(3, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.SECONDS)
                .build()
        }

        /**
         */
        fun isIpAddress(host: String): Boolean {
            return IPV4_REGEX.matches(host) || (host.contains(":") && IPV6_REGEX.matches(host))
        }
    }

    internal val httpClientForTest: OkHttpClient
        get() = client

    fun clearCache() {
        resolveCache.clear()
    }

    private fun cacheKey(domain: String, dohServer: String?): String {
        return "${dohServer ?: "system"}|${domain.trim().lowercase(Locale.ROOT)}"
    }

    private fun getCachedResult(key: String): DnsResolveResult? {
        val entry = resolveCache[key] ?: return null
        if (clockMs() >= entry.expiresAtMs) {
            resolveCache.remove(key, entry)
            return null
        }
        return entry.result
    }

    private fun putCachedResult(key: String, result: DnsResolveResult, ttlMs: Long) {
        if (!result.isSuccess) return
        val now = clockMs()
        if (resolveCache.size >= MAX_CACHE_ENTRIES) {
            resolveCache.entries.removeIf { now >= it.value.expiresAtMs }
            if (resolveCache.size >= MAX_CACHE_ENTRIES) {
                resolveCache.clear()
            }
        }
        val clampedTtlMs = ttlMs.coerceIn(MIN_CACHE_TTL_MS, MAX_CACHE_TTL_MS)
        resolveCache[key] = CachedDnsEntry(result = result, expiresAtMs = now + clampedTtlMs)
    }

    /**
     *
     */
    /**
     */
    internal suspend fun resolveViaSystem(domain: String): DnsResolveResult = withContext(Dispatchers.IO) {
        if (isIpAddress(domain)) {
            return@withContext DnsResolveResult(domain, "direct")
        }

        try {
            val addresses = InetAddress.getAllByName(domain)
            val ip = addresses.firstOrNull()?.hostAddress
            if (ip != null) {
                Log.d(TAG, "System resolved $domain -> $ip")
                DnsResolveResult(ip, "system")
            } else {
                DnsResolveResult(null, "system", "No address found")
            }
        } catch (e: Exception) {
            Log.w(TAG, "System resolve failed for $domain: ${e.message}")
            DnsResolveResult(null, "system", e.message)
        }
    }

    /**
     */
    @Suppress("CognitiveComplexMethod")
    private suspend fun resolveViaDoHAsync(
        domain: String,
        dohServer: String,
        queryType: Int = DNS_TYPE_A
    ): Pair<DnsResolveResult, Long> = suspendCancellableCoroutine { cont ->
        val query = buildDnsQuery(domain, queryType)

        val request = Request.Builder()
            .url(dohServer)
            .header("Accept", "application/dns-message")
            .header("Content-Type", "application/dns-message")
            .post(query.toRequestBody("application/dns-message".toMediaType()))
            .build()

        val call = client.newCall(request)

        cont.invokeOnCancellation {
            call.cancel()
        }

        call.enqueue(object : okhttp3.Callback {
            override fun onFailure(call: okhttp3.Call, e: java.io.IOException) {
                if (cont.isActive) {
                    Log.w(TAG, "DoH resolve failed for $domain: ${e.message}")
                    cont.resume(DnsResolveResult(null, "doh", e.message) to 0L)
                }
            }

            override fun onResponse(call: okhttp3.Call, response: okhttp3.Response) {
                if (!cont.isActive) {
                    response.close()
                    return
                }

                response.use { resp ->
                    if (!resp.isSuccessful) {
                        cont.resume(DnsResolveResult(null, "doh", "HTTP ${resp.code}") to 0L)
                        return
                    }

                    val body = resp.body.bytes()
                    if (body.isEmpty()) {
                        cont.resume(DnsResolveResult(null, "doh", "Empty response") to 0L)
                        return
                    }

                    val parsed = try {
                        parseDnsAnswer(body)
                    } catch (e: Exception) {
                        Log.w(TAG, "Failed to parse DoH response for $domain: ${e.message}")
                        cont.resume(DnsResolveResult(null, "doh", e.message) to 0L)
                        return
                    }
                    if (parsed != null) {
                        Log.d(TAG, "DoH resolved $domain -> ${parsed.ip} (ttl=${parsed.ttlSeconds}s)")
                        cont.resume(DnsResolveResult(parsed.ip, "doh") to parsed.ttlSeconds * 1_000L)
                    } else {
                        cont.resume(DnsResolveResult(null, "doh", "No A/AAAA record found") to 0L)
                    }
                }
            }
        })
    }

    /**
     */
    @Suppress("CognitiveComplexMethod")
    suspend fun resolve(
        domain: String,
        dohServer: String? = DOH_CLOUDFLARE
    ): DnsResolveResult = withContext(Dispatchers.IO) {
        if (isIpAddress(domain)) {
            return@withContext DnsResolveResult(domain, "direct")
        }

        val key = cacheKey(domain, dohServer)
        getCachedResult(key)?.let { return@withContext it }

        if (dohServer != null) {
            val (dohResultA, ttlMsA) = resolveViaDoHAsync(domain, dohServer, DNS_TYPE_A)
            if (dohResultA.isSuccess) {
                putCachedResult(key, dohResultA, ttlMsA)
                return@withContext dohResultA
            }
            val (dohResultAAAA, ttlMsAAAA) = resolveViaDoHAsync(domain, dohServer, DNS_TYPE_AAAA)
            if (dohResultAAAA.isSuccess) {
                putCachedResult(key, dohResultAAAA, ttlMsAAAA)
                return@withContext dohResultAAAA
            }
            Log.w(TAG, "DoH failed for $domain")
            return@withContext dohResultA
        }

        resolveViaSystem(domain).also { result ->
            if (result.isSuccess) putCachedResult(key, result, SYSTEM_CACHE_TTL_MS)
        }
    }

    /**
     */
    suspend fun resolveBatch(
        domains: List<String>,
        dohServer: String? = DOH_CLOUDFLARE,
        concurrency: Int = 8
    ): Map<String, DnsResolveResult> = withContext(Dispatchers.IO) {
        val uniqueDomains = domains.filter { !isIpAddress(it) }.distinct()
        if (uniqueDomains.isEmpty()) {
            return@withContext emptyMap()
        }

        Log.d(TAG, "Batch resolving ${uniqueDomains.size} domains...")

        val semaphore = Semaphore(concurrency)
        val results = uniqueDomains.map { domain ->
            async {
                semaphore.withPermit {
                    domain to resolve(domain, dohServer)
                }
            }
        }.awaitAll()

        val resultMap = results.toMap()
        val successCount = resultMap.values.count { result -> result.isSuccess }
        Log.d(TAG, "Batch resolved: $successCount/${uniqueDomains.size} succeeded")

        resultMap
    }

    internal fun parseDnsResponseForTest(data: ByteArray): String? {
        return parseDnsAnswer(data)?.ip
    }

    internal fun parseDnsAnswerForTest(data: ByteArray): ParsedDnsAnswer? {
        return parseDnsAnswer(data)
    }

    /**
     */
    private fun buildDnsQuery(domain: String, queryType: Int = DNS_TYPE_A): ByteArray {
        val buffer = ByteBuffer.allocate(512)

        // Transaction ID (random)
        buffer.putShort((System.currentTimeMillis() and 0xFFFF).toShort())

        // Flags: standard query, recursion desired
        buffer.putShort(0x0100.toShort())

        // Questions: 1, Answers: 0, Authority: 0, Additional: 0
        buffer.putShort(1)
        buffer.putShort(0)
        buffer.putShort(0)
        buffer.putShort(0)

        // Question section
        val labels = domain.split(".")
        for (label in labels) {
            buffer.put(label.length.toByte())
            buffer.put(label.toByteArray(Charsets.US_ASCII))
        }
        buffer.put(0) // End of name

        // Type: A (1) or AAAA (28)
        buffer.putShort(queryType.toShort())
        // Class: IN (1)
        buffer.putShort(1)

        val result = ByteArray(buffer.position())
        buffer.flip()
        buffer.get(result)
        return result
    }

    /**
     */
    private fun parseDnsAnswer(data: ByteArray): ParsedDnsAnswer? {
        if (data.size < 12) return null

        val buffer = ByteBuffer.wrap(data)

        // Skip header (12 bytes)
        buffer.position(12)

        // Skip question section
        skipName(buffer)
        buffer.position(buffer.position() + 4) // Type + Class

        // Read answer count from header
        val answerCount = ((data[6].toInt() and 0xFF) shl 8) or (data[7].toInt() and 0xFF)

        // Parse answers
        repeat(answerCount) {
            if (buffer.remaining() >= 12) {
                skipName(buffer)

                val type = buffer.short.toInt() and 0xFFFF
                buffer.short // Class
                val ttlSeconds = buffer.int.toLong() and 0xFFFFFFFFL
                val rdLength = buffer.short.toInt() and 0xFFFF
                val ip = parseAnswerAddress(buffer, type, rdLength)
                if (ip != null) return ParsedDnsAnswer(ip = ip, ttlSeconds = ttlSeconds)
            }
        }

        return null
    }

    private fun parseAnswerAddress(buffer: ByteBuffer, type: Int, rdLength: Int): String? {
        return if (type == 1 && rdLength == 4) {
            val ip = ByteArray(4)
            buffer.get(ip)
            "${ip[0].toInt() and 0xFF}.${ip[1].toInt() and 0xFF}." +
                "${ip[2].toInt() and 0xFF}.${ip[3].toInt() and 0xFF}"
        } else if (type == 28 && rdLength == 16) {
            val ip = ByteArray(16)
            buffer.get(ip)
            Inet6Address.getByAddress(ip).hostAddress
        } else {
            buffer.position(buffer.position() + rdLength)
            null
        }
    }

    /**
     */
    @Suppress("LoopWithTooManyJumpStatements")
    private fun skipName(buffer: ByteBuffer) {
        while (buffer.hasRemaining()) {
            val len = buffer.get().toInt() and 0xFF
            if (len == 0) break
            if ((len and 0xC0) == 0xC0) {
                buffer.get() // Compression pointer
                break
            }
            buffer.position(buffer.position() + len)
        }
    }
}
