package com.yumi.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.mydrop.vpn.core.model.*
import com.yumi.desktop.model.Palette
import com.yumi.desktop.model.ServiceStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

@Suppress("DEPRECATION")
class ServersScreenshotsTest {

    private fun seedRealisticServers(model: DesktopModel, connected: Boolean = true) {
        val now = System.currentTimeMillis()
        val sub = model.profiles.upsertSubscriptionSource(
            name = "🔥 Quattro VPN",
            url = "https://subscription.example/quattro",
            userAgentOverride = null,
            headers = emptyMap(),
        )
        val extraSub = model.profiles.upsertSubscriptionSource(
            name = "Yumi Cloud",
            url = "https://subscription.example/yumi",
            userAgentOverride = null,
            headers = emptyMap(),
        )

        fun memberList(prefix: String, count: Int, baseIp: Int): List<ProxyNode> = List(count) { i ->
            ProxyNode(
                id = "",
                name = "$prefix #$i",
                server = "198.51.${baseIp + i / 200}.${(i % 200) + 10}",
                port = 443,
                settings = ProxySettings.Vless(
                    uuid = "11111111-2222-3333-4444-${(baseIp * 1000 + i).toString().padStart(12, '0')}",
                    flow = "xtls-rprx-vision",
                ),
                tls = TlsOptions(
                    serverName = "edge.example.com",
                    fingerprint = "edge",
                    reality = RealityOptions(publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", shortId = "0a"),
                ),
                subscriptionId = sub.id,
            ).identified()
        }

        val featured = listOf(
            ProxyNode(
                id = "",
                name = "🇪🇺 Авто | Самый быстрый",
                server = "198.51.100.1",
                port = 443,
                settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-000000000001"),
                tls = TlsOptions(serverName = "eu.example.com", fingerprint = "edge"),
                transport = TransportOptions.Grpc(serviceName = "grpc"),
                subscriptionId = sub.id,
                group = NodeGroup(members = memberList("eu", 12, 10), strategy = NodeGroup.STRATEGY_FASTEST),
            ).identified(),
            ProxyNode(
                id = "",
                name = "🇳🇱 ⚡ ⭐ LTE Авто - Нидерланды",
                server = "198.51.100.2",
                port = 443,
                settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-000000000002", flow = "xtls-rprx-vision"),
                tls = TlsOptions(
                    serverName = "nl.example.com",
                    fingerprint = "edge",
                    reality = RealityOptions(publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", shortId = "1b"),
                ),
                subscriptionId = sub.id,
                group = NodeGroup(members = memberList("nl", 7, 20), strategy = NodeGroup.STRATEGY_COST),
            ).identified(),
            ProxyNode(
                id = "",
                name = "🇸🇪 🌿 ⚡ ⭐ LTE Авто - Швеция",
                server = "198.51.100.3",
                port = 443,
                settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-000000000003"),
                tls = TlsOptions(serverName = "se.example.com", fingerprint = "edge"),
                transport = TransportOptions.Grpc(serviceName = "se-grpc"),
                subscriptionId = sub.id,
                group = NodeGroup(members = memberList("se", 11, 30), strategy = NodeGroup.STRATEGY_COST),
            ).identified(),
            ProxyNode(
                id = "",
                name = "🇩🇪 🌿 ⚡ ⭐ LTE Авто - Германия",
                server = "198.51.100.4",
                port = 443,
                settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-000000000004", flow = "xtls-rprx-vision"),
                tls = TlsOptions(
                    serverName = "de.example.com",
                    fingerprint = "edge",
                    reality = RealityOptions(publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", shortId = "2c"),
                ),
                subscriptionId = sub.id,
                group = NodeGroup(members = memberList("de", 9, 40), strategy = NodeGroup.STRATEGY_COST),
            ).identified(),
            ProxyNode(
                id = "",
                name = "🇩🇪 🌿 ⚡ ⭐ LTE Авто - Германия #2",
                server = "198.51.100.5",
                port = 443,
                settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-000000000005", flow = "xtls-rprx-vision"),
                tls = TlsOptions(
                    serverName = "de2.example.com",
                    fingerprint = "edge",
                    reality = RealityOptions(publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", shortId = "3d"),
                ),
                subscriptionId = sub.id,
                group = NodeGroup(members = memberList("de2", 9, 50), strategy = NodeGroup.STRATEGY_COST),
            ).identified(),
            ProxyNode(
                id = "",
                name = "🇫🇮 Финляндия · Хельсинки ⚡",
                server = "198.51.100.6",
                port = 443,
                settings = ProxySettings.Hysteria2(password = "hy2-demo-1"),
                tls = TlsOptions(serverName = "fi.example.com"),
                subscriptionId = sub.id,
            ).identified(),
            ProxyNode(
                id = "",
                name = "🇱🇻 🌿 ⚡ ⭐ LTE Авто - Латвия",
                server = "198.51.100.7",
                port = 443,
                settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-000000000007", flow = "xtls-rprx-vision"),
                tls = TlsOptions(
                    serverName = "lv.example.com",
                    fingerprint = "edge",
                    reality = RealityOptions(publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", shortId = "4e"),
                ),
                subscriptionId = sub.id,
                group = NodeGroup(members = memberList("lv", 9, 60), strategy = NodeGroup.STRATEGY_COST),
            ).identified(),
            ProxyNode(
                id = "",
                name = "🇹🇷 Турция · Стамбул",
                server = "198.51.100.8",
                port = 443,
                settings = ProxySettings.Trojan(password = "tr-demo"),
                tls = TlsOptions(serverName = "tr.example.com"),
                subscriptionId = extraSub.id,
            ).identified(),
            ProxyNode(
                id = "",
                name = "🇺🇸 США · Нью-Йорк",
                server = "198.51.100.9",
                port = 443,
                settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-000000000009", flow = "xtls-rprx-vision"),
                tls = TlsOptions(
                    serverName = "us.example.com",
                    fingerprint = "chrome",
                    reality = RealityOptions(publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", shortId = "5f"),
                ),
                subscriptionId = extraSub.id,
            ).identified(),
            ProxyNode(
                id = "",
                name = "🇯🇵 Япония · Токио ⭐",
                server = "198.51.100.10",
                port = 443,
                settings = ProxySettings.Shadowsocks(method = "2022-blake3-aes-256-gcm", password = "ss-demo"),
                subscriptionId = extraSub.id,
            ).identified(),
        )

        val templates = listOf(
            "🇩🇪 Германия · Франкфурт" to Protocol.VLESS,
            "🇳🇱 Нидерланды · Амстердам" to Protocol.VLESS,
            "🇸🇪 Швеция · Стокгольм" to Protocol.HYSTERIA2,
            "🇫🇮 Финляндия · Хельсинки" to Protocol.HYSTERIA2,
            "🇱🇻 Латвия · Рига" to Protocol.VLESS,
            "🇹🇷 Турция · Стамбул" to Protocol.TROJAN,
            "🇺🇸 США · Нью-Йорк" to Protocol.VLESS,
            "🇬🇧 Великобритания · Лондон" to Protocol.VLESS,
            "🇸🇬 Сингапур" to Protocol.SHADOWSOCKS,
            "🇯🇵 Япония · Токио" to Protocol.TUIC,
        )

        val generated = List(591) { idx ->
            val (label, proto) = templates[idx % templates.size]
            val settings: ProxySettings = when (proto) {
                Protocol.HYSTERIA2 -> ProxySettings.Hysteria2(password = "hy2-$idx")
                Protocol.TROJAN -> ProxySettings.Trojan(password = "tr-$idx")
                Protocol.SHADOWSOCKS -> ProxySettings.Shadowsocks(method = "aes-256-gcm", password = "ss-$idx")
                Protocol.TUIC -> ProxySettings.Tuic(uuid = "22222222-2222-3333-4444-${idx.toString().padStart(12, '0')}", password = "tuic-$idx")
                else -> ProxySettings.Vless(
                    uuid = "33333333-2222-3333-4444-${idx.toString().padStart(12, '0')}",
                    flow = if (idx % 2 == 0) "xtls-rprx-vision" else "",
                )
            }
            ProxyNode(
                id = "",
                name = "$label #${idx + 11}",
                server = "192.0.${(idx / 240) + 1}.${(idx % 240) + 1}",
                port = 443,
                settings = settings,
                tls = if (proto == Protocol.SHADOWSOCKS) null else TlsOptions(
                    serverName = "node$idx.example.com",
                    fingerprint = if (proto == Protocol.VLESS) "chrome" else "",
                    reality = if (proto == Protocol.VLESS && idx % 2 == 0) RealityOptions(publicKey = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", shortId = "0a") else null,
                ),
                transport = if (proto == Protocol.VLESS && idx % 3 == 0) TransportOptions.Grpc("svc") else null,
                subscriptionId = if (idx < 480) sub.id else extraSub.id,
            ).identified()
        }

        val quattroNodes = featured.filter { it.subscriptionId == sub.id } + generated.filter { it.subscriptionId == sub.id }
        val yumiNodes = featured.filter { it.subscriptionId == extraSub.id } + generated.filter { it.subscriptionId == extraSub.id }
        model.profiles.applySubscriptionUpdate(sub.id, quattroNodes, null, "🔥 Quattro VPN", null)
        model.profiles.applySubscriptionUpdate(extraSub.id, yumiNodes, null, "Yumi Cloud", null)

        val chosen = featured[1] // 🇳🇱 ⚡ ⭐ LTE Авто - Нидерланды
        model.profiles.selectNode(chosen.id)

        val latencies = buildList {
            add(LatencyResult(featured[0].id, 34, now))
            add(LatencyResult(featured[1].id, 42, now))
            add(LatencyResult(featured[2].id, 58, now))
            add(LatencyResult(featured[3].id, 76, now))
            add(LatencyResult(featured[4].id, 184, now))
            add(LatencyResult(featured[5].id, 29, now))
            add(LatencyResult(featured[6].id, 468, now))
            add(LatencyResult(featured[7].id, 0, now, failed = true))
            // featured[8] deliberately unmeasured ("—")
            add(LatencyResult(featured[9].id, 245, now))
            generated.take(60).forEachIndexed { idx, node ->
                val ms = listOf(38, 52, 84, 165, 290, 440)[idx % 6]
                add(LatencyResult(node.id, ms, now, failed = idx % 17 == 16))
            }
        }
        model.profiles.recordLatencies(latencies)

        if (connected) {
            model.status.value = ServiceStatus(
                state = "connected",
                nodeId = chosen.id,
                connectedAt = now - 754_000,
                geoReady = true,
            )
            model.activeNode.value = chosen
            model.connectionHealth.value = ConnectionHealth.Reachable
            model.activeLatency.value = LatencyResult(chosen.id, 42, now)
        }
    }

    private fun renderSceneToPng(
        width: Int,
        height: Int,
        theme: ThemeMode,
        language: AppLanguage,
        outFile: File?,
        openCountryPopover: Boolean = false,
        configure: (DesktopModel) -> Unit = {},
    ) {
        val directory = Files.createTempDirectory("yumi-servers-shot-").toFile()
        val model = DesktopModel(DemoBackend(), directory)
        model.settings.update {
            it.copy(
                deviceId = "shot-demo",
                themeMode = theme,
                language = language,
                subscriptionAutoUpdate = false,
            )
        }
        model.desktop.update {
            it.copy(
                palette = Palette.Glacier,
                liveBackdrop = false,
            )
        }
        seedRealisticServers(model, connected = true)
        configure(model)

        val scene = ImageComposeScene(width = width, height = height, density = Density(1f)) {
            CompositionLocalProvider(
                LocalAnimationsActive provides true,
                LocalBackdropDispatcher provides Dispatchers.Unconfined,
                LocalInitialCountryMenuOpen provides openCountryPopover,
            ) {
                Box(Modifier.requiredSize(width.dp, height.dp)) {
                    YumiApp(model, Page.Servers)
                }
            }
        }
        try {
            var time = 0L
            repeat(if (openCountryPopover) 18 else 12) {
                Snapshot.sendApplyNotifications()
                scene.render(time).close()
                time += 16_666_667L
            }
            Snapshot.sendApplyNotifications()
            scene.render(time).use { image ->
                val data = checkNotNull(image.encodeToData(EncodedImageFormat.PNG))
                data.use { bytes ->
                    assertTrue(bytes.size > 1024, "Rendered screenshot should not be empty")
                    if (outFile != null) {
                        outFile.parentFile?.mkdirs()
                        outFile.writeBytes(bytes.bytes)
                    }
                }
            }
        } finally {
            scene.close()
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun captureServersScreenshotsWhenRequested() {
        val dir = System.getenv("YUMI_CAPTURE_DIR")?.takeIf { it.isNotBlank() }?.let(::File)
        val stage = System.getenv("YUMI_CAPTURE_STAGE")?.takeIf { it.isNotBlank() } ?: "check"

        renderSceneToPng(
            width = 1080,
            height = 720,
            theme = ThemeMode.Dark,
            language = AppLanguage.Russian,
            outFile = dir?.let { File(it, "servers-$stage-dark.png") },
        )

        if (stage == "after" && dir != null) {
            renderSceneToPng(
                width = 1080,
                height = 720,
                theme = ThemeMode.Light,
                language = AppLanguage.Russian,
                outFile = File(dir, "servers-$stage-light.png"),
            )
            renderSceneToPng(
                width = 680,
                height = 600,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                outFile = File(dir, "servers-$stage-compact.png"),
            )
            renderSceneToPng(
                width = 1080,
                height = 720,
                theme = ThemeMode.Dark,
                language = AppLanguage.English,
                outFile = File(dir, "servers-$stage-dark-en.png"),
            )
            renderSceneToPng(
                width = 860,
                height = 720,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                outFile = File(dir, "servers-$stage-narrow-860.png"),
            )
            renderSceneToPng(
                width = 1080,
                height = 720,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                outFile = File(dir, "servers-$stage-country-popover.png"),
                openCountryPopover = true,
                configure = { model -> model.toggleCountryFilter("NL") },
            )
        }
    }
}
