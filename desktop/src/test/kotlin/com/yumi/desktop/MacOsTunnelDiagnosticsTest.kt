package com.yumi.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertContentDescriptionContains
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.mydrop.vpn.core.model.AppLanguage
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.identified
import com.mydrop.vpn.data.ProfileRepository
import com.mydrop.vpn.data.SettingsRepository
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.PortableEnvironment
import com.yumi.desktop.platform.ServiceRepair
import com.yumi.desktop.platform.TunnelBackend
import java.nio.file.Files
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalCoroutinesApi::class)
class MacOsTunnelDiagnosticsTest {

    @Test fun wideAndCompactConnectPagesShowConnectionProblemAlongsideActiveKillSwitch() {
        for ((width, height, isCompact) in listOf(
            Triple(1024.dp, 768.dp, false),
            Triple(680.dp, 600.dp, true),
        )) {
            val directory = Files.createTempDirectory("yumi-ks-err-ui-").toFile()
            seedDemo(directory)
            val failingBackend = object : TunnelBackend {
                override suspend fun request(request: ServiceRequest) = ServiceStatus(
                    state = "failed",
                    error = "dns_configuration_failed",
                    detail = "networksetup failed on Wi-Fi",
                    killSwitch = true,
                    geoReady = true,
                )
            }
            val model = DesktopModel(failingBackend, directory)
            try {
                runComposeUiTest {
                    setContent {
                        CompositionLocalProvider(
                            LocalAnimationsActive provides false,
                            LocalBackdropDispatcher provides Dispatchers.Unconfined,
                        ) {
                            Box(Modifier.requiredSize(width, height)) { YumiApp(model) }
                        }
                    }
                    waitUntil(timeoutMillis = 3_000L) { model.status.value.state == "failed" }
                    if (isCompact) {
                        onNodeWithTag("lift-kill-switch").assertIsDisplayed()
                    } else {
                        onNodeWithTag("kill-switch-note").assertIsDisplayed()
                    }
                    onNodeWithTag("connection-problem").assertIsDisplayed()
                    onNodeWithText("networksetup failed on Wi-Fi", substring = true).assertIsDisplayed()
                }
            } finally {
                runBlocking { model.close() }
                directory.deleteRecursively()
            }
        }
    }

    @Test fun localProxyOnlyModeDisplaysHonestStatusAndNoticeWithoutClaimingSystemProxy() {
        val directory = Files.createTempDirectory("yumi-local-proxy-ui-").toFile()
        seedDemo(directory)
        val node = ProfileRepository(directory, kotlinx.coroutines.CoroutineScope(Dispatchers.Unconfined)).nodes.first()
        val localProxyStatus = ServiceStatus(
            state = "connected",
            nodeId = node.id,
            connectedAt = System.currentTimeMillis(),
            probePort = 18080,
            probeUser = "u",
            probePassword = "p",
            mode = "local_proxy",
            proxyAddress = "127.0.0.1:10809",
            socksAddress = "127.0.0.1:10808",
            geoReady = true,
        )
        val backend = object : TunnelBackend {
            override suspend fun request(request: ServiceRequest) = localProxyStatus
        }
        val portableEnv = PortableEnvironment(enabled = true, rootDirectory = directory, dataDirectory = directory)
        val model = DesktopModel(backend, directory, portable = portableEnv, checkTunnel = { true })
        try {
            val ruNotice = model.proxyFallbackNotice(localProxyStatus, macOs = true)
            assertTrue(ruNotice.contains("127.0.0.1:10809"))
            assertTrue(ruNotice.contains("127.0.0.1:10808"))
            assertTrue(ruNotice.contains("Системный прокси ОС не настроен"))

            runBlocking { model.changeSettings({ it.copy(language = AppLanguage.English) }).join() }
            val enNotice = model.proxyFallbackNotice(localProxyStatus, macOs = true)
            assertTrue(enNotice.contains("OS system-wide proxy was not configured automatically"))
            assertTrue(enNotice.contains("127.0.0.1:10809"))

            val systemProxyNotice = model.proxyFallbackNotice(
                localProxyStatus.copy(mode = "proxy"),
                macOs = false,
            )
            assertTrue(systemProxyNotice.contains("System Proxy mode"))

            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        Box(Modifier.requiredSize(1024.dp, 768.dp)) { YumiApp(model) }
                    }
                }
                waitUntil(timeoutMillis = 3_000L) {
                    model.status.value.mode == "local_proxy" && model.connectionHealth.value == ConnectionHealth.Reachable
                }
                onNodeWithTag("local-proxy-note").assertIsDisplayed()
                onNodeWithText("LOCAL PROXY · 127.0.0.1:10809").assertIsDisplayed()
                onNodeWithTag("tunnel-status").assertContentDescriptionContains("Local proxy (127.0.0.1:10809)", substring = true)
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun desktopModelLogsTunnelLifecycleAndDeduplicatesRepeatedFailurePolls() = runTest {
        val directory = Files.createTempDirectory("yumi-tunnel-logs-").toFile()
        try {
            SettingsRepository(directory, backgroundScope).update {
                it.copy(deviceId = "test", subscriptionAutoUpdate = false, subscriptionUpdateOnStart = false)
            }
            val node = ProxyNode(
                "",
                "SecretNodeName",
                "198.51.100.77",
                443,
                ProxySettings.Vless("11111111-2222-3333-4444-555555555555"),
            ).identified()
            ProfileRepository(directory, backgroundScope).addNodes(listOf(node))

            var currentStatus = ServiceStatus(state = "disconnected", geoReady = true)
            val backend = object : TunnelBackend {
                override suspend fun request(request: ServiceRequest): ServiceStatus {
                    when (request.command) {
                        "connect" -> {
                            currentStatus = ServiceStatus(
                                state = "failed",
                                error = "tunnel_start_failed",
                                detail = "utun69 busy\nline2",
                                killSwitch = true,
                                geoReady = true,
                            )
                        }
                        "disconnect" -> {
                            currentStatus = ServiceStatus(state = "disconnected", geoReady = true)
                        }
                    }
                    return currentStatus
                }
            }
            var repairOutcome = ServiceRepair.Declined
            val model = DesktopModel(
                backend = backend,
                directory = directory,
                scope = backgroundScope,
                serviceInstaller = { repairOutcome },
            )
            try {
                runCurrent()
                model.toggleConnection().join()
                // Advance through several 1s status polls to verify deduplication.
                advanceTimeBy(5_500)
                runCurrent()

                val failureLinesAfterFirst = model.logs.entries.value.filter {
                    it.contains("T/YumiTunnel: status: state=failed error=tunnel_start_failed")
                }
                assertEquals(1, failureLinesAfterFirst.size, "Repeated polls must not spam identical tunnel failures")
                assertTrue(failureLinesAfterFirst.single().contains("killSwitch=true"))
                assertTrue(failureLinesAfterFirst.single().contains("detail=utun69 busy line2"))
                assertTrue(model.logs.entries.value.any { it.contains("T/YumiTunnel: connect: start") })
                assertFalse(
                    model.logs.entries.value.any { it.contains("198.51.100.77") || it.contains("SecretNodeName") },
                    "Tunnel logs must never leak server IP or node name",
                )

                // A second explicit connect attempt logs its failure again (once, not per poll).
                model.toggleConnection().join()
                advanceTimeBy(3_500)
                runCurrent()
                val failureLinesAfterSecond = model.logs.entries.value.filter {
                    it.contains("T/YumiTunnel: status: state=failed error=tunnel_start_failed")
                }
                assertEquals(2, failureLinesAfterSecond.size)

                // Service repair outcomes and releaseKillSwitch are traced too.
                model.releaseKillSwitch().join()
                assertTrue(model.logs.entries.value.any { it.contains("T/YumiTunnel: disconnect: requested reason=release_kill_switch") })

                model.repairService().join()
                assertTrue(model.logs.entries.value.any { it.contains("T/YumiTunnel: repair: declined") })

                repairOutcome = ServiceRepair.Unavailable
                model.repairService().join()
                assertTrue(model.logs.entries.value.any { it.contains("T/YumiTunnel: repair: failed reason=unavailable") })
            } finally {
                model.close()
            }
        } finally {
            directory.deleteRecursively()
        }
    }
}
