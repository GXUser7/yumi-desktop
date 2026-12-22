package com.yumi.desktop.model

import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.NodeGroup
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectRequestTest {
    private fun server(host: String) = ProxyNode(
        id = host, name = host, server = host, port = 443,
        settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-555555555555"),
    )

    @Test fun autoSelectGroupCarriesEveryMemberAndTheProvidersSelectionPolicy() {
        val members = listOf(server("first.example.com"), server("second.example.com"), server("last.example.com"))
        val group = members.first().copy(id = "group", name = "LTE Авто", group = NodeGroup(members))
        val request = ConnectRequestFactory.create(group, AppSettings(mtu = 1500), DesktopSettings())
        assertEquals("group", request.nodeId)
        val address = request.outbound!!.getValue("settings").jsonObject.getValue("vnext").jsonArray.first()
            .jsonObject.getValue("address").jsonPrimitive.content
        assertEquals("first.example.com", address)
        assertEquals(3, request.group!!.members.size)
        assertEquals(NodeGroup.STRATEGY_COST, request.group!!.strategy)
        assertEquals(listOf("first.example.com", "second.example.com", "last.example.com"), request.group!!.members.map {
            it.getValue("settings").jsonObject.getValue("vnext").jsonArray.first().jsonObject.getValue("address").jsonPrimitive.content
        })
    }

    @Test fun applicationPathsFromOlderSettingsBecomeNames() {
        val desktop = DesktopSettings(applications = listOf("C:/Program Files/Google/Chrome/Application/chrome.exe", "chrome.exe", "Telegram"))
        val request = ConnectRequestFactory.create(server("a.example.com"), AppSettings(mtu = 1500), desktop)
        // Names arrive as the platform spells them: a name that carries its extension keeps it,
        // a bare one gains it where processes have extensions.
        val windows = System.getProperty("os.name").startsWith("Windows")
        assertEquals(listOf("chrome.exe", if (windows) "Telegram.exe" else "Telegram"), request.options!!.applications)
    }

    @Test fun chosenAdapterTravelsWithTheRequest() {
        val request = ConnectRequestFactory.create(
            server("a.example.com"),
            AppSettings(mtu = 1500),
            DesktopSettings(outboundAdapter = "Беспроводная сеть"),
        )
        assertEquals("Беспроводная сеть", request.options!!.outboundAdapter)
    }

    @Test fun createRejectsDirectAndUnsupportedNodesAndClampsMtu() {
        assertThrows(IllegalArgumentException::class.java) {
            ConnectRequestFactory.create(
                ProxyNode("d", "Direct", "127.0.0.1", 80, ProxySettings.Direct),
                AppSettings(),
                DesktopSettings(),
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            ConnectRequestFactory.create(
                ProxyNode("s4", "Socks4", "example.com", 1080, ProxySettings.Socks(version = "4")),
                AppSettings(),
                DesktopSettings(),
            )
        }
        val lowMtu = ConnectRequestFactory.create(server("a.example.com"), AppSettings(mtu = 500), DesktopSettings())
        assertEquals(1280, lowMtu.options!!.mtu)
        val highMtu = ConnectRequestFactory.create(server("a.example.com"), AppSettings(mtu = 20_000), DesktopSettings())
        assertEquals(9000, highMtu.options!!.mtu)
    }

    @Test fun disabledRoutingListsAreOmittedWithoutLosingSavedRules() {
        val base = DesktopSettings(
            splitMode = SplitMode.OnlySelected,
            applications = listOf("chrome.exe"),
            domains = listOf("example.com"),
            networks = listOf("192.0.2.0/24"),
        )
        val appsOff = ConnectRequestFactory.options(AppSettings(), base.copy(applicationsEnabled = false))
        assertEquals(emptyList<String>(), appsOff.applications)
        assertEquals(listOf("example.com"), appsOff.domains)
        assertEquals(listOf("192.0.2.0/24"), appsOff.networks)

        val sitesOff = ConnectRequestFactory.options(AppSettings(), base.copy(sitesEnabled = false))
        assertEquals(listOf("chrome.exe"), sitesOff.applications)
        assertEquals(emptyList<String>(), sitesOff.domains)
        assertEquals(emptyList<String>(), sitesOff.networks)

        val bothOff = ConnectRequestFactory.options(AppSettings(), base.copy(applicationsEnabled = false, sitesEnabled = false))
        assertEquals(emptyList<String>(), bothOff.applications)
        assertEquals(emptyList<String>(), bothOff.domains)
        assertEquals(emptyList<String>(), bothOff.networks)

        val legacy = Json.decodeFromString(
            DesktopSettings.serializer(),
            """{"applications":["chrome.exe"],"domains":["example.com"]}""",
        )
        assertTrue(legacy.applicationsEnabled)
        assertTrue(legacy.sitesEnabled)
    }

    @Test fun tlsOverrideFragmentRulesAndProbeSpecNeverEmitClientSockopt() {
        val node = server("edge.example.com").copy(
            tls = com.mydrop.vpn.core.model.TlsOptions(serverName = "edge.example.com", fingerprint = "chrome"),
            fragment = com.mydrop.vpn.core.model.FragmentOptions(packets = "1-2", length = "10-30", interval = "3-7"),
        )
        val settings = AppSettings(
            tlsFingerprint = com.mydrop.vpn.core.model.TlsFingerprintOverride.Firefox,
            fragmentMode = com.mydrop.vpn.core.model.FragmentMode.TcpSegments,
            fragmentScope = com.mydrop.vpn.core.model.FragmentScope.AllTcp,
            directDns = "9.9.9.9",
            hijackDns = false,
            blockQuic = true,
            blockAds = true,
            customRules = com.mydrop.vpn.core.model.CustomRules(
                proxy = listOf("domain:blocked.example"),
                direct = listOf("10.10.0.0/16"),
                block = listOf("domain:ads.example"),
            ),
            resolveServerAddress = true,
            resolveDohUrl = "https://dns.google/dns-query",
        )
        val req = ConnectRequestFactory.create(node, settings, DesktopSettings())
        val outboundJson = req.outbound!!.toString()
        assertTrue(!outboundJson.contains("\"sockopt\""))
        assertEquals("firefox", req.outbound!!.getValue("streamSettings").jsonObject.getValue("tlsSettings").jsonObject.getValue("fingerprint").jsonPrimitive.content)
        assertEquals("1-3", req.fragment!!.packets)
        assertEquals(settings.fragmentLength, req.fragment!!.length)
        assertEquals(settings.fragmentInterval, req.fragment!!.interval)

        val perNodeReq = ConnectRequestFactory.create(
            node,
            settings.copy(fragmentMode = com.mydrop.vpn.core.model.FragmentMode.Off),
            DesktopSettings(),
        )
        assertTrue(!perNodeReq.outbound!!.toString().contains("\"sockopt\""))
        assertEquals("1-2", perNodeReq.fragment!!.packets)
        assertEquals("10-30", perNodeReq.fragment!!.length)
        assertEquals("3-7", perNodeReq.fragment!!.interval)
        assertEquals("9.9.9.9", req.options!!.directDns)
        assertEquals(false, req.options!!.hijackDns)
        assertEquals(true, req.options!!.blockQuic)
        assertEquals(true, req.options!!.blockAds)
        assertEquals(listOf("domain:blocked.example"), req.options!!.customRules!!.proxy)
        assertEquals("https://dns.google/dns-query", req.options!!.resolveDohUrl)

        val probeSpec = ConnectRequestFactory.buildProbeSpec(listOf(node), settings, DesktopSettings(), 3500, 6)
        assertEquals(1, probeSpec.targets.size)
        assertEquals(3500, probeSpec.timeoutMillis)
        assertEquals(6, probeSpec.concurrency)
        assertTrue(!probeSpec.targets.single().outbound.toString().contains("\"sockopt\""))
    }

    @Test fun providerCatchAllRulesAreStrippedFromServiceOptions() {
        val provider = com.mydrop.vpn.core.model.ProviderProfile(
            rules = listOf(
                com.mydrop.vpn.core.model.ProviderRule(
                    match = kotlinx.serialization.json.buildJsonObject {
                        put("domain", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("domain:2ip.ru"))))
                    },
                    target = com.mydrop.vpn.core.model.ProviderTarget.Proxy,
                ),
                com.mydrop.vpn.core.model.ProviderRule(
                    match = kotlinx.serialization.json.buildJsonObject {
                        put("network", kotlinx.serialization.json.JsonPrimitive("tcp,udp"))
                    },
                    target = com.mydrop.vpn.core.model.ProviderTarget.Proxy,
                ),
            ),
        )
        val opts = ConnectRequestFactory.options(AppSettings(providerRouting = true), DesktopSettings(), providerProfile = provider)
        val carried = opts.providerProfile!!
        assertEquals(1, carried.rules.size)
        assertTrue("domain" in carried.rules.single().match)

        val catchAllOnly = com.mydrop.vpn.core.model.ProviderProfile(
            rules = listOf(
                com.mydrop.vpn.core.model.ProviderRule(
                    match = kotlinx.serialization.json.buildJsonObject {
                        put("network", kotlinx.serialization.json.JsonPrimitive("tcp,udp"))
                    },
                    target = com.mydrop.vpn.core.model.ProviderTarget.Proxy,
                ),
            ),
        )
        val stripped = ConnectRequestFactory.options(AppSettings(providerRouting = true), DesktopSettings(), providerProfile = catchAllOnly)
        assertEquals(null, stripped.providerProfile)
    }

    @Test fun providerSpecSanitizesExtAndCarriesLargeDomainLists() {
        val manyDomains = (1..1000).map { kotlinx.serialization.json.JsonPrimitive("domain:site-$it.example.ru") }
        val provider = com.mydrop.vpn.core.model.ProviderProfile(
            rules = listOf(
                com.mydrop.vpn.core.model.ProviderRule(
                    match = kotlinx.serialization.json.buildJsonObject {
                        put(
                            "domain",
                            kotlinx.serialization.json.JsonArray(
                                manyDomains + listOf(
                                    kotlinx.serialization.json.JsonPrimitive("ext:custom.dat:ru"),
                                    kotlinx.serialization.json.JsonPrimitive("   "),
                                ),
                            ),
                        )
                    },
                    target = com.mydrop.vpn.core.model.ProviderTarget.Direct,
                ),
                com.mydrop.vpn.core.model.ProviderRule(
                    match = kotlinx.serialization.json.buildJsonObject {
                        put("ip", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("ext:custom.dat:ip"))))
                    },
                    target = com.mydrop.vpn.core.model.ProviderTarget.Direct,
                ),
            ),
        )
        val opts = ConnectRequestFactory.options(AppSettings(providerRouting = true), DesktopSettings(), providerProfile = provider)
        val carried = opts.providerProfile!!
        assertEquals(1, carried.rules.size)
        val domains = carried.rules.single().match["domain"] as kotlinx.serialization.json.JsonArray
        assertEquals(1000, domains.size)
        assertTrue(domains.none { (it as kotlinx.serialization.json.JsonPrimitive).content.startsWith("ext:") })
    }
}
