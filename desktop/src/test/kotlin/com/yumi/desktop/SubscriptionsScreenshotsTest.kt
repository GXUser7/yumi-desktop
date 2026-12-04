package com.yumi.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.mydrop.vpn.core.model.*
import com.yumi.desktop.model.Palette
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.TunnelBackend
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

@Suppress("DEPRECATION")
class SubscriptionsScreenshotsTest {

    private fun seedRealisticSubscriptions(model: DesktopModel, language: AppLanguage = AppLanguage.Russian) {
        val now = System.currentTimeMillis()
        val nowSec = now / 1000L
        val gb = 1024L * 1024L * 1024L

        fun makeNodes(subId: String, count: Int, baseIp: Int): List<ProxyNode> = List(count) { i ->
            ProxyNode(
                id = "",
                name = "🇪🇺 Node #${i + 1}",
                server = "198.51.$baseIp.${i + 10}",
                port = 443,
                settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-${(baseIp * 1000 + i).toString().padStart(12, '0')}"),
                tls = TlsOptions(serverName = "edge.example.com"),
                subscriptionId = subId,
            ).identified()
        }

        // 1. Healthy primary subscription with quota bar, 24d remaining, provider routing, plans + account + support.
        val quattro = model.profiles.upsertSubscriptionSource(
            name = "Quattro VPN",
            url = "https://sub.quattrovpn.net/v2/profile/abc123",
            userAgentOverride = null,
            headers = emptyMap(),
        )
        val quattroNodes = makeNodes(quattro.id, 48, 10)
        model.profiles.applySubscriptionUpdate(
            subscriptionId = quattro.id,
            fetchedNodes = quattroNodes,
            userInfo = SubscriptionUserInfo(
                uploadBytes = 14 * gb,
                downloadBytes = 70 * gb,
                totalBytes = 200 * gb,
                expiresAtEpochSeconds = nowSec + 24 * 86_400L,
            ),
            remoteTitle = "🔥 Quattro VPN · Pro",
            webPageUrl = "https://my.quattrovpn.net",
            providerRouting = ProviderRouting(
                profiles = mapOf(
                    "default" to ProviderProfile(
                        rules = listOf(
                            ProviderRule(
                                match = JsonObject(mapOf("domain" to JsonPrimitive("geosite:category-ru"))),
                                target = ProviderTarget.Direct,
                            ),
                        ),
                    ),
                ),
                byNode = quattroNodes.associate { it.id to "default" },
            ),
            billingManifestUrl = "https://billing.quattrovpn.net/manifest.json",
            supportUrl = "https://t.me/quattrovpn_support",
        )

        // 2. Warning state: 84% traffic consumed + 4 days left, Plans + Account.
        val yumiCloud = model.profiles.upsertSubscriptionSource(
            name = "Yumi Cloud",
            url = "https://portal.yumicloud.io/sub/main",
            userAgentOverride = null,
            headers = emptyMap(),
        )
        model.profiles.applySubscriptionUpdate(
            subscriptionId = yumiCloud.id,
            fetchedNodes = makeNodes(yumiCloud.id, 18, 20),
            userInfo = SubscriptionUserInfo(
                uploadBytes = 16 * gb,
                downloadBytes = 152 * gb,
                totalBytes = 200 * gb,
                expiresAtEpochSeconds = nowSec + 4 * 86_400L,
            ),
            remoteTitle = "❄️ Yumi Cloud · Europe",
            webPageUrl = "https://portal.yumicloud.io/account",
            paymentUrl = "https://portal.yumicloud.io/pay",
        )

        // 3. Expired + refresh error state with Renew CTA.
        val reserve = model.profiles.upsertSubscriptionSource(
            name = "Nordic Reserve",
            url = "https://edge.nordic-relay.org/link/user42",
            userAgentOverride = null,
            headers = emptyMap(),
        )
        model.profiles.applySubscriptionUpdate(
            subscriptionId = reserve.id,
            fetchedNodes = makeNodes(reserve.id, 6, 30),
            userInfo = SubscriptionUserInfo(
                uploadBytes = 5 * gb,
                downloadBytes = 95 * gb,
                totalBytes = 100 * gb,
                expiresAtEpochSeconds = nowSec - 2 * 86_400L,
            ),
            remoteTitle = "⚡ Nordic Reserve",
            webPageUrl = "https://nordic-relay.org/account",
            paymentUrl = "https://nordic-relay.org/renew",
            supportUrl = "https://nordic-relay.org/help",
        )
        model.profiles.recordSubscriptionError(
            reserve.id,
            if (language == AppLanguage.English) "HTTP 403 · Subscription expired — renew your plan"
            else "HTTP 403 · Подписка истекла — продлите тариф",
            null,
        )

        // 4. Paused / disabled subscription with no quota reported.
        val lab = model.profiles.upsertSubscriptionSource(
            name = "Self-hosted Home Lab",
            url = "https://vpn.homelab.dev/subscription",
            userAgentOverride = null,
            headers = emptyMap(),
        )
        model.profiles.applySubscriptionUpdate(
            subscriptionId = lab.id,
            fetchedNodes = makeNodes(lab.id, 4, 40),
            userInfo = null,
            remoteTitle = "🏠 Home Lab",
            webPageUrl = null,
        )
        model.profiles.setSubscriptionEnabled(lab.id, false)
    }

    private class StaticStatusBackend(var currentStatus: ServiceStatus = ServiceStatus(state = "disconnected", geoReady = true)) : TunnelBackend {
        override suspend fun request(request: ServiceRequest): ServiceStatus = currentStatus
    }

    private fun seedBugVerificationServers(model: DesktopModel, backend: StaticStatusBackend, switching: Boolean) {
        val now = System.currentTimeMillis()
        val sub = model.profiles.upsertSubscriptionSource(
            name = "🔥 Quattro VPN",
            url = "https://sub.quattrovpn.net/profile",
            userAgentOverride = null,
            headers = emptyMap(),
        )
        val tlsReality = TlsOptions(
            serverName = "edge.example.com",
            fingerprint = "edge",
            reality = RealityOptions("AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", "0a"),
        )
        val atlanta = ProxyNode(
            id = "",
            name = "🇺🇸 ⚡ ⭐ США, Атланта | Hysteria2",
            server = "198.51.100.1",
            port = 443,
            settings = ProxySettings.Hysteria2(password = "hy2-atl"),
            tls = TlsOptions(serverName = "atl.example.com"),
            subscriptionId = sub.id,
        ).identified()
        val denver = ProxyNode(
            id = "",
            name = "🇺🇸 ⚡ ⭐ США, Денвер",
            server = "198.51.100.2",
            port = 443,
            settings = ProxySettings.Vless("11111111-2222-3333-4444-000000000002", flow = "xtls-rprx-vision"),
            tls = tlsReality,
            subscriptionId = sub.id,
        ).identified()
        val ashburn = ProxyNode(
            id = "",
            name = "🇺🇸 ⚡ ⭐ США, Эшберн",
            server = "198.51.100.3",
            port = 443,
            settings = ProxySettings.Vless("11111111-2222-3333-4444-000000000003", flow = "xtls-rprx-vision"),
            tls = tlsReality,
            subscriptionId = sub.id,
        ).identified()
        val finland = ProxyNode(
            id = "",
            name = "🇫🇮 🎮 ⚡ ⭐ Финляндия",
            server = "198.51.100.4",
            port = 443,
            settings = ProxySettings.Vless("11111111-2222-3333-4444-000000000004", flow = "xtls-rprx-vision"),
            tls = tlsReality,
            subscriptionId = sub.id,
        ).identified()

        model.profiles.applySubscriptionUpdate(sub.id, listOf(atlanta, denver, ashburn, finland), null, "🔥 Quattro VPN", null)
        // Atlanta is connected, Finland is selected (selectedId != connectedId)
        model.profiles.selectNode(finland.id)
        model.profiles.recordLatencies(
            listOf(
                LatencyResult(atlanta.id, 134, now),
                LatencyResult(denver.id, 0, now, failed = true),
                LatencyResult(ashburn.id, 0, now, failed = true),
                LatencyResult(finland.id, 38, now),
            ),
        )
        val connectedStatus = ServiceStatus(
            state = "connected",
            nodeId = atlanta.id,
            connectedAt = now - 320_000,
            geoReady = true,
        )
        backend.currentStatus = connectedStatus
        model.status.value = connectedStatus
        model.activeNode.value = atlanta
        model.connectionHealth.value = ConnectionHealth.Reachable
        model.activeLatency.value = LatencyResult(atlanta.id, 134, now)
        model.switching.value = switching
    }

    private fun renderSceneToPng(
        width: Int,
        height: Int,
        theme: ThemeMode,
        language: AppLanguage,
        page: Page,
        outFile: File?,
        hoverAt: Offset? = null,
        backend: TunnelBackend = DemoBackend(),
        configure: (DesktopModel) -> Unit,
    ) {
        val directory = Files.createTempDirectory("yumi-subs-shot-").toFile()
        val model = DesktopModel(backend, directory)
        model.settings.update {
            it.copy(
                deviceId = "subs-shot-demo",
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
        configure(model)

        val scene = ImageComposeScene(width = width, height = height, density = Density(1f)) {
            CompositionLocalProvider(
                LocalAnimationsActive provides true,
                LocalBackdropDispatcher provides Dispatchers.Unconfined,
            ) {
                Box(Modifier.requiredSize(width.dp, height.dp)) {
                    YumiApp(model, page)
                }
            }
        }
        try {
            var time = 0L
            repeat(12) {
                Snapshot.sendApplyNotifications()
                scene.render(time).close()
                time += 16_666_667L
            }
            if (hoverAt != null) {
                scene.sendPointerEvent(PointerEventType.Enter, hoverAt)
                scene.sendPointerEvent(PointerEventType.Move, hoverAt)
                Snapshot.sendApplyNotifications()
                scene.render(time).close()
                // Wait past DefaultTooltipDelayMillis (500ms) so TooltipArea opens its popup on canvas.
                Thread.sleep(650)
                repeat(6) {
                    time += 16_666_667L
                    Snapshot.sendApplyNotifications()
                    scene.render(time).close()
                }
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

    @Test fun captureSubscriptionsAndBugFixScreenshotsWhenRequested() {
        val dir = System.getenv("YUMI_CAPTURE_DIR")?.takeIf { it.isNotBlank() }?.let(::File)
        val stage = System.getenv("YUMI_CAPTURE_STAGE")?.takeIf { it.isNotBlank() } ?: "check"

        // Always smoke-render primary Dark RU Subscriptions view in normal test runs.
        renderSceneToPng(
            width = 1080,
            height = 720,
            theme = ThemeMode.Dark,
            language = AppLanguage.Russian,
            page = Page.Subscriptions,
            outFile = dir?.let { File(it, "subscriptions-$stage-dark-ru.png") },
            configure = ::seedRealisticSubscriptions,
        )

        if (stage == "after" && dir != null) {
            renderSceneToPng(
                width = 1080,
                height = 720,
                theme = ThemeMode.Light,
                language = AppLanguage.Russian,
                page = Page.Subscriptions,
                outFile = File(dir, "subscriptions-$stage-light-ru.png"),
                configure = ::seedRealisticSubscriptions,
            )
            renderSceneToPng(
                width = 1080,
                height = 720,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                page = Page.Subscriptions,
                outFile = File(dir, "subscriptions-$stage-empty.png"),
                configure = {},
            )
            renderSceneToPng(
                width = 680,
                height = 600,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                page = Page.Subscriptions,
                outFile = File(dir, "subscriptions-$stage-compact-680.png"),
                configure = ::seedRealisticSubscriptions,
            )
            renderSceneToPng(
                width = 860,
                height = 720,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                page = Page.Subscriptions,
                outFile = File(dir, "subscriptions-$stage-narrow-860.png"),
                configure = ::seedRealisticSubscriptions,
            )
            renderSceneToPng(
                width = 1080,
                height = 720,
                theme = ThemeMode.Dark,
                language = AppLanguage.English,
                page = Page.Subscriptions,
                outFile = File(dir, "subscriptions-$stage-dark-en.png"),
                configure = { seedRealisticSubscriptions(it, AppLanguage.English) },
            )
            // Bug-fix verification screenshots on ServersScreen:
            // 1. Selected != Connected (only Finland selected with checkmark + outline; Atlanta unchecked + Connected badge)
            //    with hover over SelectedServerJumpPill to show non-overlapping tooltip below pill!
            val mismatchBackend = StaticStatusBackend()
            renderSceneToPng(
                width = 1080,
                height = 720,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                page = Page.Servers,
                outFile = File(dir, "servers-$stage-bugfix-selection-and-tooltip.png"),
                hoverAt = Offset(940f, 65f),
                backend = mismatchBackend,
                configure = { seedBugVerificationServers(it, mismatchBackend, switching = false) },
            )
            // 2. Light theme tooltip check on ServersScreen
            val lightTooltipBackend = StaticStatusBackend()
            renderSceneToPng(
                width = 1080,
                height = 720,
                theme = ThemeMode.Light,
                language = AppLanguage.Russian,
                page = Page.Servers,
                outFile = File(dir, "servers-$stage-bugfix-tooltip-light.png"),
                hoverAt = Offset(940f, 65f),
                backend = lightTooltipBackend,
                configure = { seedBugVerificationServers(it, lightTooltipBackend, switching = false) },
            )
            // 3. Active mid-switch state (Finland shows Switching badge + spinner; Atlanta shows unchecked + Connected)
            val switchingBackend = StaticStatusBackend()
            renderSceneToPng(
                width = 1080,
                height = 720,
                theme = ThemeMode.Dark,
                language = AppLanguage.Russian,
                page = Page.Servers,
                outFile = File(dir, "servers-$stage-bugfix-switching.png"),
                backend = switchingBackend,
                configure = { seedBugVerificationServers(it, switchingBackend, switching = true) },
            )
        }
    }
}
