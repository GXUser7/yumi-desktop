package com.yumi.desktop

import com.mydrop.vpn.core.model.AppLanguage
import com.mydrop.vpn.core.model.AppSettings
import com.mydrop.vpn.core.model.ProxyNode
import com.mydrop.vpn.core.model.ProxySettings
import com.mydrop.vpn.core.model.identified
import com.mydrop.vpn.data.LogRepository
import com.mydrop.vpn.data.ProfileRepository
import com.mydrop.vpn.data.SettingsRepository
import com.mydrop.vpn.data.Strings
import com.mydrop.vpn.shared.R
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.TunnelBackend
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class DiagnosticsAndLogsTest {

    @Test
    fun `LogRepository formats real messages, redacts secrets, and persists across restarts`() {
        val dir = Files.createTempDirectory("yumi-log-repo-test-").toFile()
        try {
            val file = File(dir, "app.log")
            val strings = Strings { AppLanguage.Russian }
            val repo = LogRepository(strings, logFile = file)

            repo.info("Скорость замерена: 120 Мбит/с")
            repo.warn(R.string.log_subscription_message, "Main", "https://panel.example.com/secret-token failed")
            repo.trace("YumiTunnel", "connect: start uri=vless://secret@198.51.100.1:443#Hidden")

            val lines = repo.entries.value
            assertEquals(3, lines.size)
            assertTrue(lines[0].contains("Скорость замерена: 120 Мбит/с"))
            assertFalse(lines[0].contains("Operation completed"))
            assertTrue(lines[1].contains("Main") && lines[1].contains("[redacted-url]"))
            assertFalse(lines[1].contains("Event ${R.string.log_subscription_message}"))
            assertFalse(lines[1].contains("secret-token"))
            assertTrue(lines[2].contains("[redacted-uri]"))
            assertFalse(lines[2].contains("secret@"))

            assertTrue(file.isFile && file.length() > 0L)

            // Reloading from disk recovers persisted log history.
            val reloaded = LogRepository(strings, logFile = file)
            assertEquals(3, reloaded.entries.value.size)
            assertEquals(lines, reloaded.entries.value)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `mergeDiagnosticLogs interleaves app and service logs chronologically`() {
        val appLines = listOf(
            "2026-12-22 17:30:01.100 T/YumiTunnel: connect: start",
            "2026-12-22 17:30:01.350 T/YumiTunnel: status: state=failed error=invalid_provider_rule",
        )
        val serviceRaw = """
            --- 2026-12-22T17:30:00+05:00 ---
            2026/12/22 17:30:00 Using existing driver 0.14
            2026-12-22 17:30:01.200 [service] request rejected (connect): invalid_provider_rule (rule #5 has 864 entries)
        """.trimIndent()

        val merged = mergeDiagnosticLogs(appLines, serviceRaw)
        assertEquals(5, merged.size)
        assertTrue(merged[0].contains("[worker] --- session ---"))
        assertTrue(merged[1].contains("[worker] Using existing driver 0.14"))
        assertTrue(merged[2].contains("[app] T/YumiTunnel: connect: start"))
        assertTrue(merged[3].contains("[service] request rejected (connect): invalid_provider_rule"))
        assertTrue(merged[4].contains("[app] T/YumiTunnel: status: state=failed"))
    }

    @Test
    fun `rejected hot-swap surfaces message without breaking connected state and serviceError maps provider codes`() = runTest {
        val dir = Files.createTempDirectory("yumi-hotswap-reject-test-").toFile()
        val modelScope = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext[Job]))
        try {
            SettingsRepository(dir, modelScope).update {
                it.copy(deviceId = "test", language = AppLanguage.Russian, subscriptionAutoUpdate = false, subscriptionUpdateOnStart = false)
            }
            val n1 = ProxyNode(
                id = "",
                name = "DE #1",
                server = "198.51.100.1",
                port = 443,
                settings = ProxySettings.Vless("11111111-2222-3333-4444-555555555555"),
            ).identified()
            val n2 = ProxyNode(
                id = "",
                name = "NL #2",
                server = "198.51.100.2",
                port = 443,
                settings = ProxySettings.Vless("11111111-2222-3333-4444-555555555555"),
            ).identified()
            val profiles = ProfileRepository(dir, modelScope)
            profiles.addNodes(listOf(n1, n2))

            val backend = object : TunnelBackend {
                override suspend fun request(request: ServiceRequest): ServiceStatus = when (request.command) {
                    "connect" -> ServiceStatus(
                        state = "connected",
                        nodeId = n1.id,
                        connectedAt = 1L,
                        error = "invalid_provider_rule",
                        detail = "provider rule #5 (domain) failed validation",
                        geoReady = true,
                    )
                    else -> ServiceStatus(state = "connected", nodeId = n1.id, connectedAt = 1L, geoReady = true)
                }
            }
            val model = DesktopModel(
                backend = backend,
                directory = dir,
                scope = modelScope,
                checkTunnel = { true },
            )
            try {
                runCurrent()
                assertEquals("connected", model.status.value.state)
                assertTrue(serviceError(model, "invalid_provider_rule").contains("Маршрутизацию оператора"))
                assertTrue(serviceError(model, "too_many_rules").contains("Маршрутизацию оператора"))
                assertTrue(serviceError(model, "frame_too_large").contains("слишком большой"))

                model.selectNode(n2.id).join()
                advanceTimeBy(1_500L)
                runCurrent()

                assertEquals("connected", model.status.value.state)
                val msg = model.message.value
                assertNotNull(msg, "Expected user-visible error message when hot-swap is rejected")
                assertTrue(msg.contains("Маршрутизацию оператора"), "Unexpected message: $msg")
                assertTrue(msg.contains("provider rule #5 (domain)"), "Expected detail in message: $msg")
            } finally {
                model.close()
            }
        } finally {
            modelScope.cancel()
            dir.deleteRecursively()
        }
    }
}
