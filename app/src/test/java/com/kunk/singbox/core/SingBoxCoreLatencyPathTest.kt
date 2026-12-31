package com.kunk.singbox.core

import com.kunk.singbox.model.AppSettings
import com.kunk.singbox.model.DnsConfig
import com.kunk.singbox.model.DnsRule
import com.kunk.singbox.model.DnsServer
import com.kunk.singbox.model.DomainResolveConfig
import com.kunk.singbox.model.Outbound
import com.kunk.singbox.model.RoutingMode
import com.kunk.singbox.model.WireGuardPeer
import com.kunk.singbox.repository.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SingBoxCoreLatencyPathTest {

    @Test
    fun healthyLatencyBatchStartsServiceOnlyOnce() = runBlocking {
        val batches = mutableListOf<List<Int>>()

        runBatchIsolatingFailures((1..141).toList(), { batches += it; true }, { error("unexpected failure: $it") })

        assertEquals(1, batches.size)
        assertEquals(141, batches.single().size)
    }

    @Test
    fun brokenNodesDoNotFailTheRestOfLatencyBatch() = runBlocking {
        val broken = setOf(3, 77)
        val tested = mutableListOf<Int>()
        val failed = mutableListOf<Int>()

        runBatchIsolatingFailures(
            items = (1..141).toList(),
            run = { part -> part.none { it in broken }.also { ok -> if (ok) tested += part } },
            onFailed = { failed += it }
        )

        assertEquals(broken.toList(), failed)
        assertEquals((1..141).filterNot { it in broken }, tested)
    }

    @Test
    fun testLatencyDnsConfigUsesConfiguredLocalDns() {
        val config = SingBoxCore.buildLatencyTestDnsConfig(
            AppSettings(localDns = "udp://47.110.75.65:8053")
        )

        val localServer = config.servers?.firstOrNull { it.tag == "local" }
        val bootstrapServer = config.servers?.firstOrNull {
            it.tag == ConfigRepository.DEFAULT_ROUTE_DOMAIN_RESOLVER_TAG
        }

        assertNotNull(localServer)
        assertEquals("udp", localServer?.type)
        assertEquals("47.110.75.65", localServer?.server)
        assertEquals(8053, localServer?.serverPort)
        assertEquals("udp", bootstrapServer?.type)
        assertEquals("47.110.75.65", bootstrapServer?.server)
        assertEquals(8053, bootstrapServer?.serverPort)
        assertEquals("local", config.finalServer)
        assertTrue(config.rules.orEmpty().any { it.queryType == listOf("A", "AAAA") && it.server == "local" })
    }

    @Test
    fun testLatencyDnsConfigUsesSystemBootstrapWhenConfiguredDnsHostsNeedResolution() {
        val config = SingBoxCore.buildLatencyTestDnsConfig(
            AppSettings(
                localDns = "https://dns.example.com/dns-query",
                remoteDns = "https://dns.google/dns-query"
            )
        )

        val bootstrapServer = config.servers?.firstOrNull {
            it.tag == ConfigRepository.DEFAULT_ROUTE_DOMAIN_RESOLVER_TAG
        }

        assertEquals("local", bootstrapServer?.type)
        assertNull(bootstrapServer?.server)
        assertFalse(config.servers.orEmpty().any { it.server == "223.5.5.5" || it.server == "119.29.29.29" })
    }

    @Test
    fun testLatencyOutboundDomainResolverUsesBootstrapDnsForNodeDomain() {
        val outbound = Outbound(
            type = "vless",
            tag = "airport-node",
            server = "fly-nnca.bestvmr.com"
        )

        val actual = SingBoxCore.applyLatencyBootstrapDomainResolver(outbound)

        assertEquals(ConfigRepository.DEFAULT_ROUTE_DOMAIN_RESOLVER_TAG, actual.domainResolver?.server)
    }

    @Test
    fun testLatencyOutboundDomainResolverPreservesCustomResolver() {
        val outbound = Outbound(
            type = "vless",
            tag = "airport-node",
            server = "fly-nnca.bestvmr.com",
            domainResolver = DomainResolveConfig(server = "airport-dns")
        )

        val actual = SingBoxCore.applyLatencyBootstrapDomainResolver(outbound)

        assertEquals("airport-dns", actual.domainResolver?.server)
    }

    @Test
    fun testLatencyDnsConfigIncludesDnsOverrideServerAndNodeResolverRuleBeforeLocalFallback() {
        val outbounds = listOf(
            Outbound(
                type = "vless",
                tag = "airport-node",
                server = "fly-nnca.bestvmr.com",
                domainResolver = DomainResolveConfig(server = "bestvmr-dns", strategy = "prefer_ipv4")
            )
        )
        val override = DnsConfig(
            servers = listOf(DnsServer(tag = "bestvmr-dns", address = "udp://47.110.75.65:8053")),
            rules = listOf(DnsRule(domainSuffix = listOf(".bestvmr.com"), server = "bestvmr-dns"))
        )

        val config = SingBoxCore.buildLatencyTestDnsConfig(
            settings = AppSettings(localDns = "local"),
            outbounds = outbounds,
            dnsOverride = override
        ) { server ->
            ConfigRepository.sanitizeInjectedDnsServerForRuntime(
                server = server,
                routingMode = RoutingMode.GLOBAL_DIRECT,
                proxyDetourTag = "direct"
            )
        }
        val privateDns = config.servers?.firstOrNull { it.tag == "bestvmr-dns" }
        val nodeRuleIndex = config.rules.orEmpty().indexOfFirst {
            it.domain == listOf("fly-nnca.bestvmr.com") && it.server == "bestvmr-dns"
        }
        val localFallbackIndex = config.rules.orEmpty().indexOfFirst {
            it.queryType == listOf("A", "AAAA") && it.server == "local" && it.domain == null
        }

        assertEquals("udp", privateDns?.type)
        assertEquals("47.110.75.65", privateDns?.server)
        assertEquals(8053, privateDns?.serverPort)
        assertTrue(nodeRuleIndex >= 0)
        assertTrue(localFallbackIndex >= 0)
        assertTrue(nodeRuleIndex < localFallbackIndex)
        assertNull(config.rules?.get(nodeRuleIndex)?.strategy)
        assertEquals("prefer_ipv4", outbounds.first().domainResolver?.strategy)
    }

    @Test
    fun latencyProbePartsMovesWireGuardToEndpoints() {
        val wireguard = Outbound(
            type = "wireguard",
            tag = "wg-us",
            localAddress = listOf("10.2.0.2/32"),
            privateKey = listOf("private"),
            peers = listOf(
                WireGuardPeer(
                    server = "149.22.88.129",
                    serverPort = 51820,
                    publicKey = "public",
                    allowedIps = listOf("0.0.0.0/0", "::/0")
                )
            )
        )
        val vless = Outbound(
            type = "vless",
            tag = "vless-node",
            server = "1.2.3.4",
            serverPort = 443
        )

        val parts = SingBoxCore.buildLatencyProbeParts(listOf(wireguard, vless))

        assertNotNull(parts)
        assertEquals(listOf("wg-us"), parts?.endpoints?.map { it.tag })
        assertEquals("wireguard", parts?.endpoints?.single()?.type)
        assertTrue(parts?.outbounds.orEmpty().none { it.type.equals("wireguard", ignoreCase = true) })
        assertEquals(setOf("vless-node", "direct"), parts?.outbounds?.map { it.tag }?.toSet())
    }

    @Test
    fun wireGuardLatencyTargetFillsAllowedIpsAndDomainResolver() {
        val outbound = Outbound(
            type = "wireguard",
            tag = "wg-domain",
            localAddress = listOf("10.2.0.2/32"),
            privateKey = listOf("private"),
            peers = listOf(
                WireGuardPeer(
                    server = "vpn.example.com",
                    serverPort = 51820,
                    publicKey = "public"
                )
            )
        )

        val prepared = SingBoxCore.prepareWireGuardLatencyTarget(outbound)

        assertEquals(
            listOf("0.0.0.0/0", "::/0"),
            prepared?.peers?.single()?.allowedIps
        )
        assertEquals(
            ConfigRepository.DEFAULT_ROUTE_DOMAIN_RESOLVER_TAG,
            prepared?.domainResolver?.server
        )
    }

    @Test
    fun protectLatencySocketPrefersInProcessVpnAndFallsBackToIpc() {
        var ipcCalled = false
        val inProcessProtected = protectLatencySocket(
            fd = 42,
            protectInProcess = { true },
            protectViaIpc = {
                ipcCalled = true
                true
            }
        )
        assertTrue(inProcessProtected)
        assertFalse(ipcCalled)

        var ipcFd = -1
        val ipcProtected = protectLatencySocket(
            fd = 77,
            protectInProcess = { null },
            protectViaIpc = { fd ->
                ipcFd = fd
                true
            }
        )
        assertTrue(ipcProtected)
        assertEquals(77, ipcFd)
    }

    @Test
    fun resolveKernelMemoryLimitBoundsLowRamAndStandardDevices() {
        assertEquals(
            SingBoxCore.LOW_RAM_KERNEL_MEMORY_LIMIT_BYTES,
            SingBoxCore.resolveKernelMemoryLimitBytes(isLowRamDevice = true, memoryClassMb = 512)
        )
        assertEquals(
            SingBoxCore.LOW_RAM_KERNEL_MEMORY_LIMIT_BYTES,
            SingBoxCore.resolveKernelMemoryLimitBytes(isLowRamDevice = false, memoryClassMb = 128)
        )
        assertEquals(
            SingBoxCore.DEFAULT_KERNEL_MEMORY_LIMIT_BYTES,
            SingBoxCore.resolveKernelMemoryLimitBytes(isLowRamDevice = false, memoryClassMb = 256)
        )
    }
}
