package com.kunk.singbox.utils

import android.util.Log
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

object PreciseLatencyTester {
    private const val TAG = "PreciseLatencyTester"
    private val handshakeConnectionPool = ConnectionPool(0, 1, TimeUnit.MILLISECONDS)

    enum class Standard {
        RTT,
        HANDSHAKE,
        FIRST_BYTE,
        TOTAL
    }

    data class LatencyResult(
        val latencyMs: Long,
        val dnsTimeMs: Long = 0,
        val connectTimeMs: Long = 0,
        val tlsHandshakeMs: Long = 0,
        val firstByteMs: Long = 0,
        val totalMs: Long = 0
    ) {
        val isSuccess: Boolean get() = latencyMs >= 0
    }

    suspend fun test(
        proxyPort: Int,
        url: String,
        timeoutMs: Int,
        standard: Standard = Standard.RTT,
        warmup: Boolean = true,
        headersOnly: Boolean = false
    ): LatencyResult = coroutineScope {
        val timingListener = TimingEventListener()
        val client = buildClient(proxyPort, timeoutMs, standard, timingListener)
        // execute() 是阻塞调用，取消测速时要主动断开，否则会等到超时
        val canceller = launch(Dispatchers.Default, CoroutineStart.UNDISPATCHED) {
            try {
                awaitCancellation()
            } finally {
                timingListener.activeCall?.cancel()
            }
        }
        try {
            withContext(Dispatchers.IO) {
                runProbe(client, url, standard, warmup, headersOnly, timingListener)
            }
        } finally {
            canceller.cancel()
        }
    }

    @Suppress("LongParameterList")
    private fun runProbe(
        client: OkHttpClient,
        url: String,
        standard: Standard,
        warmup: Boolean,
        headersOnly: Boolean,
        timingListener: TimingEventListener
    ): LatencyResult {
        return try {
            val request = buildRequest(url, headersOnly)

            if (warmup) {
                runWarmup(client, request, timingListener)
            }

            timingListener.reset()
            if (!executeProbeRequest(client, request, url, headersOnly, timingListener)) {
                return LatencyResult(-1L)
            }

            buildLatencyResult(resolveLatency(timingListener, standard), timingListener)
        } catch (e: Exception) {
            Log.w(TAG, "Latency test failed: ${e.message}")
            LatencyResult(-1L)
        }
    }

    internal fun buildClient(
        proxyPort: Int,
        timeoutMs: Int,
        standard: Standard,
        timingListener: EventListener = EventListener.NONE
    ): OkHttpClient {
        return NetworkClient.newBuilder()
            .proxy(Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", proxyPort)))
            .connectTimeout(1000L, TimeUnit.MILLISECONDS)
            .readTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .writeTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .callTimeout(timeoutMs.toLong(), TimeUnit.MILLISECONDS)
            .eventListener(timingListener)
            .apply {
                if (standard == Standard.HANDSHAKE) {
                    connectionPool(handshakeConnectionPool)
                }
            }
            .followRedirects(false)
            .build()
    }

    private fun runWarmup(
        client: OkHttpClient,
        request: Request,
        timingListener: TimingEventListener
    ) {
        try {
            timingListener.reset()
            client.newCall(request).execute().use { resp ->
                resp.body.close()
            }
        } catch (e: Exception) {
            Log.d(TAG, "Warmup request failed: ${e.message}")
        }
    }

    private fun executeProbeRequest(
        client: OkHttpClient,
        request: Request,
        url: String,
        headersOnly: Boolean,
        timingListener: TimingEventListener
    ): Boolean {
        client.newCall(request).execute().use { response ->
            return when {
                headersOnly && response.code == 405 -> executeHeadersOnlyFallback(client, url, timingListener)
                else -> isExpectedResponse(url, response.code)
            }
        }
    }

    private fun executeHeadersOnlyFallback(
        client: OkHttpClient,
        url: String,
        timingListener: TimingEventListener
    ): Boolean {
        timingListener.reset()
        client.newCall(buildHeadersOnlyFallbackRequest(url)).execute().use { fallback ->
            return isExpectedResponse(url, fallback.code)
        }
    }

    /** generate_204 只会返回 204；其他状态码说明被劫持或跳转，不能算节点可用。 */
    internal fun isExpectedResponse(url: String, code: Int): Boolean {
        return if (url.substringBefore('?').endsWith("/generate_204")) code == 204 else code in 200..399
    }

    private fun resolveLatency(timingListener: TimingEventListener, standard: Standard): Long {
        return when (standard) {
            Standard.RTT -> resolveRttLatency(timingListener)
            Standard.HANDSHAKE -> resolveHandshakeLatency(timingListener)
            Standard.FIRST_BYTE -> timingListener.responseHeadersStart.get() - timingListener.callStart.get()
            Standard.TOTAL -> timingListener.callEnd.get() - timingListener.callStart.get()
        }
    }

    private fun resolveRttLatency(timingListener: TimingEventListener): Long {
        val handshakeEnd = timingListener.secureConnectEnd.get()
            .takeIf { it > 0 } ?: timingListener.connectEnd.get()
        val firstByte = timingListener.responseHeadersStart.get()
        return if (handshakeEnd > 0 && firstByte > handshakeEnd) {
            firstByte - handshakeEnd
        } else {
            timingListener.callEnd.get() - timingListener.callStart.get()
        }
    }

    private fun resolveHandshakeLatency(timingListener: TimingEventListener): Long {
        val start = timingListener.secureConnectStart.get()
        val end = timingListener.secureConnectEnd.get()
        return if (start > 0 && end > start) {
            end - start
        } else {
            timingListener.connectEnd.get() - timingListener.connectStart.get()
        }
    }

    private fun buildLatencyResult(latency: Long, timingListener: TimingEventListener): LatencyResult {
        return LatencyResult(
            latencyMs = latency.coerceAtLeast(0),
            dnsTimeMs = (timingListener.dnsEnd.get() - timingListener.dnsStart.get()).coerceAtLeast(0),
            connectTimeMs = (timingListener.connectEnd.get() - timingListener.connectStart.get()).coerceAtLeast(0),
            tlsHandshakeMs = (
                timingListener.secureConnectEnd.get() - timingListener.secureConnectStart.get()
                ).coerceAtLeast(0),
            firstByteMs = (
                timingListener.responseHeadersStart.get() - timingListener.callStart.get()
                ).coerceAtLeast(0),
            totalMs = (timingListener.callEnd.get() - timingListener.callStart.get()).coerceAtLeast(0)
        )
    }

    internal fun buildRequest(url: String, headersOnly: Boolean): Request {
        val builder = Request.Builder().url(url)
        if (headersOnly) {
            builder.head()
                .header("Cache-Control", "no-cache")
        } else {
            builder.get()
        }
        return builder.build()
    }

    internal fun buildHeadersOnlyFallbackRequest(url: String): Request {
        return Request.Builder()
            .url(url)
            .get()
            .header("Cache-Control", "no-cache")
            .header("Range", "bytes=0-0")
            .build()
    }

    suspend fun testSimple(
        proxyPort: Int,
        url: String,
        timeoutMs: Int
    ): Long {
        val result = test(proxyPort, url, timeoutMs, Standard.RTT, warmup = false)
        return if (result.isSuccess) result.latencyMs else -1L
    }

    private class TimingEventListener : EventListener() {
        @Volatile
        var activeCall: Call? = null
            private set
        val callStart = AtomicLong(0)
        val callEnd = AtomicLong(0)
        val dnsStart = AtomicLong(0)
        val dnsEnd = AtomicLong(0)
        val connectStart = AtomicLong(0)
        val connectEnd = AtomicLong(0)
        val secureConnectStart = AtomicLong(0)
        val secureConnectEnd = AtomicLong(0)
        val requestHeadersStart = AtomicLong(0)
        val requestHeadersEnd = AtomicLong(0)
        val responseHeadersStart = AtomicLong(0)
        val responseHeadersEnd = AtomicLong(0)

        fun reset() {
            callStart.set(0)
            callEnd.set(0)
            dnsStart.set(0)
            dnsEnd.set(0)
            connectStart.set(0)
            connectEnd.set(0)
            secureConnectStart.set(0)
            secureConnectEnd.set(0)
            requestHeadersStart.set(0)
            requestHeadersEnd.set(0)
            responseHeadersStart.set(0)
            responseHeadersEnd.set(0)
        }

        private fun now(): Long = System.currentTimeMillis()

        override fun callStart(call: Call) {
            activeCall = call
            callStart.set(now())
        }

        override fun callEnd(call: Call) {
            callEnd.set(now())
        }

        override fun callFailed(call: Call, ioe: IOException) {
            callEnd.set(now())
        }

        override fun dnsStart(call: Call, domainName: String) {
            dnsStart.set(now())
        }

        override fun dnsEnd(call: Call, domainName: String, inetAddressList: List<InetAddress>) {
            dnsEnd.set(now())
        }

        override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
            connectStart.set(now())
        }

        override fun connectEnd(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?) {
            connectEnd.set(now())
        }

        override fun connectFailed(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy, protocol: Protocol?, ioe: IOException) {
            connectEnd.set(now())
        }

        override fun secureConnectStart(call: Call) {
            secureConnectStart.set(now())
        }

        override fun secureConnectEnd(call: Call, handshake: okhttp3.Handshake?) {
            secureConnectEnd.set(now())
        }

        override fun requestHeadersStart(call: Call) {
            requestHeadersStart.set(now())
        }

        override fun requestHeadersEnd(call: Call, request: Request) {
            requestHeadersEnd.set(now())
        }

        override fun responseHeadersStart(call: Call) {
            responseHeadersStart.set(now())
        }

        override fun responseHeadersEnd(call: Call, response: okhttp3.Response) {
            responseHeadersEnd.set(now())
        }
    }
}
