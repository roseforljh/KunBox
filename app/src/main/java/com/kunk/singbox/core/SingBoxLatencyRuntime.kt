@file:Suppress("TooManyFunctions", "Indentation", "InvalidPackageDeclaration", "MaxLineLength", "LoopWithTooManyJumpStatements", "LongMethod", "CognitiveComplexMethod", "ComplexCondition", "CyclomaticComplexMethod", "EmptyCatchBlock", "NestedBlockDepth", "ReturnCount", "SwallowedException", "TooGenericExceptionThrown", "UnusedParameter", "UnusedPrivateProperty", "VariableNaming", "NoUnusedImports", "MayBeConst")

package com.kunk.singbox.core

import android.util.Log
import com.kunk.singbox.model.AppSettings
import com.kunk.singbox.model.DnsConfig
import com.kunk.singbox.model.DomainResolveConfig
import com.kunk.singbox.model.Outbound
import com.kunk.singbox.model.SingBoxConfig
import com.kunk.singbox.repository.*
import com.kunk.singbox.repository.config.OutboundFixer
import io.raybox.raybox.*
import io.raybox.raybox.Raybox as Libbox
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.net.ServerSocket
import java.net.InetSocketAddress
import java.net.Socket
import com.kunk.singbox.utils.PreciseLatencyTester
import java.util.UUID

private const val LATENCY_BATCH_SIZE = 200

/** 非 WireGuard 走 OutboundFixer；WireGuard 保留逻辑 outbound 供路由 tag / endpoint 转换。 */
internal fun SingBoxCore.prepareLatencyProbeTarget(outbound: Outbound): Outbound? {
    if (SingBoxCore.isWireGuardOutbound(outbound)) {
        return SingBoxCore.prepareWireGuardLatencyTarget(outbound)
    }
    return OutboundFixer.buildForRuntime(context, outbound)?.let {
        SingBoxCore.applyLatencyBootstrapDomainResolver(it)
    }
}

internal fun SingBoxCore.stripLatencyRuntimeMetadata(config: SingBoxConfig): SingBoxConfig {
    val runtimeOutbounds = ConfigRepository.applyDefaultOutboundDomainResolver(
        config.outbounds.orEmpty().map { stripLatencyRuntimeMetadata(it) },
        ConfigRepository.DEFAULT_ROUTE_DOMAIN_RESOLVER_TAG
    )
    val runtimeDnsServers = config.dns?.servers.orEmpty().mapNotNull { server ->
        runCatching { ConfigRepository.normalizeInjectedDnsServer(server) }.getOrNull()
    }
    val runtimeDns = config.dns?.copy(
        servers = runtimeDnsServers,
        rules = ConfigRepository.sanitizeDnsRulesForRuntime(
            config.dns.rules.orEmpty(),
            runtimeDnsServers.mapNotNullTo(mutableSetOf()) { it.tag },
            availableRuleSetTags = config.route?.ruleSet.orEmpty().mapNotNullTo(mutableSetOf()) { it.tag }
        ),
        independentCache = null,
        fakeip = null
    )
    return config.copy(
        dns = runtimeDns,
        outbounds = runtimeOutbounds,
        endpoints = config.endpoints?.map(ConfigRepository::normalizeEndpointDomainResolverForRuntime),
        proxies = config.proxies?.let { proxies ->
            ConfigRepository.applyDefaultOutboundDomainResolver(
                proxies.map { stripLatencyRuntimeMetadata(it) },
                ConfigRepository.DEFAULT_ROUTE_DOMAIN_RESOLVER_TAG
            )
        }
    )
}

internal fun SingBoxCore.stripLatencyRuntimeMetadata(outbound: Outbound): Outbound {
    val tls = outbound.tls ?: return outbound
    val ech = tls.ech ?: return outbound
    if (ech.dnsServer == null) return outbound
    return outbound.copy(tls = tls.copy(ech = ech.copy(dnsServer = null)))
}

/** 单次测速任务里所有批次共用的参数。 */
internal class LatencyBatchRequest(
    val targetUrl: String,
    val settings: AppSettings,
    val dnsConfig: DnsConfig?,
    val portReadyTimeoutMs: Long,
    val trafficKind: LatencyProbeTrafficKind,
    val onResult: (tag: String, latency: Long) -> Unit
)

/**
 * 整批执行；[run] 返回 false 表示整批没能启动，此时二分重试，
 * 只把真正有问题的元素交给 [onFailed]，避免一个坏节点拖垮整批。
 */
internal suspend fun <T> runBatchIsolatingFailures(
    items: List<T>,
    run: suspend (List<T>) -> Boolean,
    onFailed: (T) -> Unit
) {
    if (items.isEmpty() || run(items)) return
    if (items.size == 1) {
        onFailed(items.single())
        return
    }
    val half = items.size / 2
    runBatchIsolatingFailures(items.take(half), run, onFailed)
    runBatchIsolatingFailures(items.drop(half), run, onFailed)
}

/** 每批只启动一次临时内核，批内按并发上限同时探测。 */
internal suspend fun SingBoxCore.runLatencyBatches(
    outbounds: List<Outbound>,
    dependencySourceOutbounds: List<Outbound>,
    request: LatencyBatchRequest
) = withContext(Dispatchers.IO) {
    outbounds.chunked(LATENCY_BATCH_SIZE).forEach { batch ->
        val targets = batch.mapNotNull { outbound ->
            prepareLatencyProbeTarget(outbound).also { prepared ->
                if (prepared == null) request.onResult(outbound.tag, -1L)
            }
        }
        // 只有存在前置代理的节点才需要依赖出站
        val dependencies = if (targets.any { !it.detour.isNullOrBlank() }) {
            dependencySourceOutbounds.mapNotNull { prepareLatencyProbeTarget(it) }
        } else {
            emptyList()
        }
        runBatchIsolatingFailures(
            items = targets,
            run = { part -> libboxMutex.withLock { runLatencyBatchService(part, dependencies, request) } },
            onFailed = { request.onResult(it.tag, -1L) }
        )
    }
}

/** @return 临时内核没能启动时返回 false，此时不会产生任何测速结果。 */
private suspend fun SingBoxCore.runLatencyBatchService(
    targets: List<Outbound>,
    dependencies: List<Outbound>,
    request: LatencyBatchRequest
): Boolean {
    var commandServer: CommandServer? = null
    var trafficRecorder: TemporaryProbeTrafficRecorder? = null
    var cachePath: String? = null
    var started = false
    try {
        val ports = allocateMultipleLocalPorts(targets.size)
        val config = buildBatchTestConfig(targets, ports, request.settings, request.dnsConfig, dependencies)
            ?: return false
        cachePath = config.experimental?.cacheFile?.path
        SingBoxCore.ensureLibboxSetup(context)
        commandServer = Libbox.newCommandServer(TestCommandServerHandler(), TestPlatformInterface(context))
        commandServer.start()
        commandServer.startOrReloadService(
            gson.toJson(stripLatencyRuntimeMetadata(config)),
            OverrideOptions().apply { autoRedirect = false }
        )
        started = true
        trafficRecorder = TemporaryProbeTrafficRecorder(context, request.trafficKind).also { it.start() }
        if (waitForPortsReady(ports, request.portReadyTimeoutMs)) {
            runPreciseLatencyTests(ports.zip(targets.map { it.tag }), request)
        } else {
            targets.forEach { request.onResult(it.tag, -1L) }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Log.w(SingBoxCore.TAG, "Latency batch failed: size=${targets.size}, started=$started", e)
        if (started) targets.forEach { request.onResult(it.tag, -1L) }
    } finally {
        // 取消测速时也必须关掉临时内核，否则端口和命令通道会泄漏
        withContext(NonCancellable) {
            runCatching { trafficRecorder?.stopAndRecord() }
            runCatching { commandServer?.closeService() }
            runCatching { commandServer?.close() }
            cachePath?.let { path ->
                listOf(path, "$path-shm", "$path-wal").forEach { runCatching { File(it).delete() } }
            }
        }
    }
    return started
}
private fun SingBoxCore.buildBatchTestConfig(
    batchOutbounds: List<Outbound>,
    ports: List<Int>,
    settings: AppSettings,
    dnsConfig: DnsConfig? = null,
    dependencySourceOutbounds: List<Outbound> = batchOutbounds
): SingBoxConfig? {
    val probeParts = assembleLatencyProbeParts(batchOutbounds, dependencySourceOutbounds)
        ?: return null

    val inbounds = ArrayList<com.kunk.singbox.model.Inbound>()
    val rules = ArrayList<com.kunk.singbox.model.RouteRule>()
    batchOutbounds.forEachIndexed { index, outbound ->
        val port = ports[index]
        val inboundTag = "test-in-$index"
        inbounds.add(
            com.kunk.singbox.model.Inbound(
                type = "mixed",
                tag = inboundTag,
                listen = "127.0.0.1",
                listenPort = port
            )
        )
        rules.add(
            com.kunk.singbox.model.RouteRule(
                inbound = listOf(inboundTag),
                outbound = outbound.tag
            )
        )
    }

    val dnsSourceOutbounds = probeParts.outbounds + batchOutbounds
    val latencyDnsConfig = dnsConfig ?: SingBoxCore.buildLatencyTestDnsConfig(settings, dnsSourceOutbounds)
    val batchTestDbPath = File(tempDir, "batch_test_${UUID.randomUUID()}.db").absolutePath

    return SingBoxConfig(
        log = com.kunk.singbox.model.LogConfig(level = "warn", timestamp = true),
        dns = latencyDnsConfig,
        inbounds = inbounds,
        outbounds = probeParts.outbounds,
        endpoints = probeParts.endpoints.takeIf { it.isNotEmpty() },
        route = com.kunk.singbox.model.RouteConfig(
            rules = listOf(
                com.kunk.singbox.model.RouteRule(protocolRaw = listOf("dns"), outbound = "direct")
            ) + rules,
            finalOutbound = "direct",
            autoDetectInterface = true,
            defaultDomainResolver = com.kunk.singbox.model.DomainResolveConfig(
                server = SingBoxCore.LATENCY_LOCAL_DNS_TAG,
                strategy = "prefer_ipv4"
            )
        ),
        experimental = com.kunk.singbox.model.ExperimentalConfig(
            cacheFile = com.kunk.singbox.model.CacheFileConfig(
                enabled = false,
                path = batchTestDbPath,
                storeFakeip = false
            )
        )
    )
}

/**
 * 将延迟探测目标拆成 outbounds + endpoints。
 * WireGuard 不得出现在 outbounds（sing-box 1.13 仅 endpoint）。
 */
internal fun SingBoxCore.assembleLatencyProbeParts(
    targets: List<Outbound>,
    dependencySourceOutbounds: List<Outbound>
): LatencyProbeParts? {
    return SingBoxCore.buildLatencyProbeParts(
        targets = targets,
        resolveDependencies = { target ->
            resolveDependencyOutbounds(target, dependencySourceOutbounds)
        }
    )
}

private suspend fun SingBoxCore.waitForPortsReady(
    ports: List<Int>,
    portReadyTimeoutMs: Long = SingBoxCore.DEFAULT_PORT_READY_TIMEOUT_MS
): Boolean {
    val boundedTimeoutMs = portReadyTimeoutMs.coerceAtLeast(50L)
    val deadline = System.currentTimeMillis() + boundedTimeoutMs
    while (System.currentTimeMillis() < deadline) {
        val allPortsReady = ports.all { port ->
            isLocalPortReady(port)
        }
        if (allPortsReady) {
            return true
        }
        delay(50)
    }
    Log.e(SingBoxCore.TAG, "Batch test: ports not ready after ${boundedTimeoutMs}ms")
    return false
}

private fun SingBoxCore.isLocalPortReady(port: Int): Boolean {
    return try {
        Socket().use { s ->
            s.soTimeout = 50
            s.connect(InetSocketAddress("127.0.0.1", port), 50)
        }
        true
    } catch (_: Exception) {
        false
    }
}

private suspend fun SingBoxCore.runPreciseLatencyTests(
    portsWithTags: List<Pair<Int, String>>,
    request: LatencyBatchRequest
) {
    val semaphore = Semaphore(request.settings.latencyTestConcurrency)
    val standard = latencyStandardForMethod(request.settings.latencyTestMethod)
    val timeoutMs = request.settings.latencyTestTimeout
    coroutineScope {
        portsWithTags.forEach { (port, tag) ->
            launch {
                semaphore.withPermit {
                    val result = PreciseLatencyTester.test(
                        proxyPort = port,
                        url = request.targetUrl,
                        timeoutMs = timeoutMs,
                        standard = standard,
                        warmup = false
                    )
                    val succeeded = result.isSuccess && result.latencyMs <= timeoutMs
                    request.onResult(tag, if (succeeded) result.latencyMs else -1L)
                }
            }
        }
    }
}
private fun SingBoxCore.allocateMultipleLocalPorts(count: Int): List<Int> {
    val ports = mutableListOf<Int>()
    val sockets = mutableListOf<ServerSocket>()
    try {
        for (i in 0 until count) {
            val socket = ServerSocket(0)
            socket.reuseAddress = true
            ports.add(socket.localPort)
            sockets.add(socket)
        }
    } catch (e: Exception) {
        sockets.forEach { runCatching { it.close() } }
        throw RuntimeException("Failed to allocate $count ports (allocated ${ports.size})", e)
    }
    sockets.forEach { runCatching { it.close() } }
    return ports
}
