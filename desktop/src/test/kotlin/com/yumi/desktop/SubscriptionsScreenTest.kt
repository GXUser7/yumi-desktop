package com.yumi.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import com.mydrop.vpn.core.model.*
import com.mydrop.vpn.data.ProfileRepository
import com.mydrop.vpn.data.SettingsRepository
import com.mydrop.vpn.shared.R
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.PortableEnvironment
import com.yumi.desktop.platform.TunnelBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import java.nio.file.Files
import kotlin.test.*

@OptIn(ExperimentalTestApi::class)
class SubscriptionsScreenTest {

    private fun sampleNode(name: String, host: String, subId: String): ProxyNode = ProxyNode(
        id = "",
        name = name,
        server = host,
        port = 443,
        settings = ProxySettings.Vless(uuid = "11111111-2222-3333-4444-555555555555", flow = "xtls-rprx-vision"),
        tls = TlsOptions(serverName = "sni.example.com"),
        subscriptionId = subId,
    ).identified()

    /* ── Pure SubscriptionHelpers unit tests ────────────────────────────────────────────── */

    @Test fun extractHostNormalizesAndStripsWwwAndRejectsMalformedUrls() {
        assertEquals("quattrovpn.net", SubscriptionHelpers.extractHost("https://www.QuattroVPN.net/sub/abc?token=1"))
        assertEquals("sub.yumi.cloud", SubscriptionHelpers.extractHost("  https://sub.yumi.cloud:8443/profile  "))
        assertNull(SubscriptionHelpers.extractHost(""))
        assertNull(SubscriptionHelpers.extractHost("not a url ::"))
        assertNull(SubscriptionHelpers.extractHost("mailto:test@example.com"))
    }

    @Test fun evaluateQuotaClassifiesNormalWarningCriticalExpiredAndUnlimited() {
        val now = 1_750_000_000_000L
        val nowSec = now / 1000L
        val gb = 1024L * 1024L * 1024L

        assertNull(SubscriptionHelpers.evaluateQuota(null, now))
        assertNull(SubscriptionHelpers.evaluateQuota(SubscriptionUserInfo(), now))

        val normal = SubscriptionHelpers.evaluateQuota(
            SubscriptionUserInfo(uploadBytes = 10 * gb, downloadBytes = 30 * gb, totalBytes = 100 * gb, expiresAtEpochSeconds = nowSec + 20 * 86_400L),
            now,
        )
        assertNotNull(normal)
        assertEquals(40, normal.percent)
        assertEquals(20L, normal.daysLeft)
        assertFalse(normal.isExpired)
        assertEquals(QuotaSeverity.Normal, normal.severity)

        val warningByQuota = SubscriptionHelpers.evaluateQuota(
            SubscriptionUserInfo(downloadBytes = 80 * gb, totalBytes = 100 * gb, expiresAtEpochSeconds = nowSec + 25 * 86_400L),
            now,
        )
        assertEquals(QuotaSeverity.Warning, warningByQuota?.severity)

        val warningByDays = SubscriptionHelpers.evaluateQuota(
            SubscriptionUserInfo(downloadBytes = 20 * gb, totalBytes = 100 * gb, expiresAtEpochSeconds = nowSec + 4 * 86_400L),
            now,
        )
        assertEquals(QuotaSeverity.Warning, warningByDays?.severity)

        val critical = SubscriptionHelpers.evaluateQuota(
            SubscriptionUserInfo(downloadBytes = 94 * gb, totalBytes = 100 * gb, expiresAtEpochSeconds = nowSec + 18 * 86_400L),
            now,
        )
        assertEquals(QuotaSeverity.Critical, critical?.severity)

        val expired = SubscriptionHelpers.evaluateQuota(
            SubscriptionUserInfo(downloadBytes = 20 * gb, totalBytes = 100 * gb, expiresAtEpochSeconds = nowSec - 3600L),
            now,
        )
        assertTrue(expired!!.isExpired)
        assertEquals(QuotaSeverity.Expired, expired.severity)

        val unlimited = SubscriptionHelpers.evaluateQuota(
            SubscriptionUserInfo(expiresAtEpochSeconds = nowSec + 15 * 86_400L),
            now,
        )
        assertNotNull(unlimited)
        assertNull(unlimited.usedFraction)
        assertEquals(15L, unlimited.daysLeft)
        assertEquals(QuotaSeverity.Normal, unlimited.severity)
    }

    @Test fun columnBreakpointMatchesWideVsNarrowAndCompactLayouts() {
        assertTrue(SubscriptionHelpers.shouldUseTwoColumns(954.dp, compact = false))
        assertTrue(SubscriptionHelpers.shouldUseTwoColumns(850.dp, compact = false))
        assertFalse(SubscriptionHelpers.shouldUseTwoColumns(734.dp, compact = false))
        assertFalse(SubscriptionHelpers.shouldUseTwoColumns(954.dp, compact = true))
    }

    /* ── Compose UI tests ───────────────────────────────────────────────────────────────── */

    @Test fun emptyStateShowsAddAndPairActionsAndDisablesRefreshAll() {
        val directory = Files.createTempDirectory("yumi-subs-empty-ui-").toFile()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        val model = DesktopModel(DemoBackend(), directory, scope)
        model.settings.update { it.copy(deviceId = "subs-empty", subscriptionAutoUpdate = false, language = AppLanguage.Russian) }
        var addClicks = 0
        var pairClicks = 0

        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        YumiTheme(model.settings.value, model.desktop.value.palette) {
                            Box(Modifier.requiredSize(960.dp, 680.dp)) {
                                SubscriptionsScreen(
                                    m = model,
                                    onAdd = { addClicks++ },
                                    onPair = { pairClicks++ },
                                )
                            }
                        }
                    }
                }

                onNodeWithTag("page-header").assertIsDisplayed()
                onNodeWithTag("page-title").assertIsDisplayed()
                onNodeWithTag("subs-empty-state").assertIsDisplayed()
                onNodeWithTag("subs-refresh-all").assertIsNotEnabled()

                onNodeWithTag("subs-empty-add").assertIsDisplayed().performClick()
                onNodeWithTag("subs-empty-pair").assertIsDisplayed().performClick()
                onNodeWithTag("subs-add").assertIsDisplayed().performClick()
                onNodeWithTag("subs-pair-phone").assertIsDisplayed().performClick()

                assertEquals(2, addClicks)
                assertEquals(2, pairClicks)
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun responsiveGridToggleCopyBillingAndDeleteConfirmationWorkCleanly() {
        val directory = Files.createTempDirectory("yumi-subs-ui-").toFile()
        val model = DesktopModel(DemoBackend(), directory)
        model.settings.update { it.copy(deviceId = "subs-ui", subscriptionAutoUpdate = false, language = AppLanguage.Russian) }
        val now = System.currentTimeMillis()
        val nowSec = now / 1000L
        val gb = 1024L * 1024L * 1024L

        val sub1 = model.profiles.upsertSubscriptionSource(
            name = "Quattro VPN",
            url = "https://www.quattrovpn.example/sub/primary",
            userAgentOverride = null,
            headers = emptyMap(),
        )
        val sub2 = model.profiles.upsertSubscriptionSource(
            name = "Yumi Backup",
            url = "https://backup.yumi.example/feed",
            userAgentOverride = null,
            headers = emptyMap(),
        )
        model.profiles.applySubscriptionUpdate(
            subscriptionId = sub1.id,
            fetchedNodes = listOf(
                sampleNode("🇩🇪 Frankfurt", "198.51.100.1", sub1.id),
                sampleNode("🇳🇱 Amsterdam", "198.51.100.2", sub1.id),
            ),
            userInfo = SubscriptionUserInfo(
                uploadBytes = 12 * gb,
                downloadBytes = 34 * gb,
                totalBytes = 100 * gb,
                expiresAtEpochSeconds = nowSec + 24 * 86_400L,
            ),
            remoteTitle = "🔥 Quattro VPN",
            webPageUrl = "https://account.quattrovpn.example",
            billingManifestUrl = "https://billing.quattrovpn.example/manifest.json",
            supportUrl = "https://support.quattrovpn.example",
        )
        model.profiles.applySubscriptionUpdate(
            subscriptionId = sub2.id,
            fetchedNodes = listOf(sampleNode("🇫🇮 Helsinki", "198.51.100.3", sub2.id)),
            userInfo = SubscriptionUserInfo(
                uploadBytes = 5 * gb,
                downloadBytes = 82 * gb,
                totalBytes = 100 * gb,
                expiresAtEpochSeconds = nowSec + 3 * 86_400L,
            ),
            remoteTitle = "Yumi Backup",
            webPageUrl = null,
        )
        model.profiles.recordSubscriptionError(sub2.id, "HTTP 503", null)

        val copiedUrls = mutableListOf<String>()

        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        YumiTheme(model.settings.value, model.desktop.value.palette) {
                            Box(Modifier.requiredSize(960.dp, 680.dp)) {
                                SubscriptionsScreen(
                                    m = model,
                                    onAdd = {},
                                    onPair = {},
                                    copyLink = { url -> copiedUrls += url; true },
                                )
                            }
                        }
                    }
                }

                // Wide layout (>= 850dp content) lays out 2 cards side by side in 2 columns.
                val card1Bounds = onNodeWithTag("sub-card-${sub1.id}").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val card2Bounds = onNodeWithTag("sub-card-${sub2.id}").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertEquals(card1Bounds.top, card2Bounds.top, 2f, "Wide Subscriptions screen must use 2 columns")
                assertTrue(card2Bounds.left > card1Bounds.right, "Second card must sit in the second column")

                // Anti-slop: zero duplicate counter pills in header, zero positive "Активна" status slop on enabled cards.
                onNodeWithTag("subs-summary-sources").assertDoesNotExist()
                onNodeWithTag("subs-summary-servers").assertDoesNotExist()
                onNodeWithText(model.strings.get(R.string.subscriptions_status_active)).assertDoesNotExist()
                onNodeWithTag("sub-paused-${sub1.id}").assertDoesNotExist()

                // Verify rich card metadata & controls exist.
                onNodeWithTag("sub-host-${sub1.id}").assertIsDisplayed()
                onNodeWithTag("sub-quota-bar-${sub1.id}").assertIsDisplayed()
                onNodeWithTag("sub-expiry-${sub1.id}").assertIsDisplayed()
                onNodeWithTag("sub-servers-${sub1.id}").assertIsDisplayed()
                onNodeWithTag("sub-billing-${sub1.id}").assertIsDisplayed()
                onNodeWithTag("sub-account-${sub1.id}").assertIsDisplayed()
                onNodeWithTag("sub-support-${sub1.id}").assertIsDisplayed()
                onNodeWithTag("sub-error-${sub2.id}").assertIsDisplayed()
                onNodeWithTag("sub-retry-${sub2.id}").assertIsDisplayed()
                onNodeWithTag("subs-summary-errors").assertIsDisplayed()

                // Copy link button copies exact subscription URL.
                onNodeWithTag("sub-copy-${sub1.id}").assertIsDisplayed().performClick()
                assertEquals(listOf("https://www.quattrovpn.example/sub/primary"), copiedUrls)

                // Toggle M3 Switch disables (shows muted "Отключена" exception label) and re-enables (back to silence).
                onNodeWithTag("sub-toggle-${sub1.id}").performClick()
                waitUntil(timeoutMillis = 3_000) {
                    model.profiles.state.value.subscriptions.first { it.id == sub1.id }.enabled.not()
                }
                onNodeWithTag("sub-paused-${sub1.id}")
                    .assertIsDisplayed()
                    .assertTextEquals(model.strings.get(R.string.subscriptions_status_paused))

                onNodeWithTag("sub-toggle-${sub1.id}").performClick()
                waitUntil(timeoutMillis = 3_000) {
                    model.profiles.state.value.subscriptions.first { it.id == sub1.id }.enabled
                }
                onNodeWithTag("sub-paused-${sub1.id}").assertDoesNotExist()
                onNodeWithText(model.strings.get(R.string.subscriptions_status_active)).assertDoesNotExist()

                // Billing action opens BillingDialog state.
                onNodeWithTag("sub-billing-${sub1.id}").performClick()
                waitUntil(timeoutMillis = 3_000) { model.billingSheet.value?.subscription?.id == sub1.id }
                runOnIdle { model.dismissBillingSheet() }

                // Delete opens confirmation dialog; Cancel keeps it, Confirm deletes it.
                onNodeWithTag("sub-delete-${sub2.id}").performClick()
                onNodeWithTag("sub-delete-dialog").assertIsDisplayed()
                onNodeWithTag("sub-delete-cancel").performClick()
                onNodeWithTag("sub-delete-dialog").assertDoesNotExist()
                assertEquals(2, model.profiles.state.value.subscriptions.size)

                onNodeWithTag("sub-delete-${sub2.id}").performClick()
                onNodeWithTag("sub-delete-confirm").performClick()
                waitUntil(timeoutMillis = 3_000) {
                    model.profiles.state.value.subscriptions.none { it.id == sub2.id }
                }
                onNodeWithTag("sub-card-${sub2.id}").assertDoesNotExist()
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun narrowWindowStacksSubscriptionCardsIntoSingleColumn() {
        val directory = Files.createTempDirectory("yumi-subs-narrow-ui-").toFile()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher())
        val model = DesktopModel(DemoBackend(), directory, scope)
        model.settings.update { it.copy(deviceId = "subs-narrow", subscriptionAutoUpdate = false, language = AppLanguage.Russian) }
        val sub1 = model.profiles.upsertSubscriptionSource("One", "https://one.example/sub", null, emptyMap())
        val sub2 = model.profiles.upsertSubscriptionSource("Two", "https://two.example/sub", null, emptyMap())
        model.status.value = ServiceStatus(state = "disconnected", geoReady = true)

        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        Box(Modifier.requiredSize(860.dp, 720.dp)) {
                            YumiApp(model, Page.Subscriptions)
                        }
                    }
                }

                val card1 = onNodeWithTag("sub-card-${sub1.id}").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                val card2 = onNodeWithTag("sub-card-${sub2.id}").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                assertTrue(card2.top >= card1.bottom, "Narrow 860dp window must stack cards in 1 column")
                assertEquals(card1.left, card2.left, 2f)
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }

    @Test fun startupRefreshUpdatesUiTimestampToJustImmediatelyInPortableModeWithPeriodicOff() {
        val directory = Files.createTempDirectory("yumi-subs-startup-ui-").toFile()
        val seedScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            SettingsRepository(directory, seedScope).update {
                it.copy(
                    deviceId = "subs-startup",
                    language = AppLanguage.Russian,
                    subscriptionAutoUpdate = false,
                    subscriptionUpdateOnStart = true,
                )
            }
            val twoMinAgo = System.currentTimeMillis() - 125_000L
            val sub = Subscription("sub-start", "Quattro VPN", "https://example.com/sub", enabled = true, lastUpdatedEpochMillis = twoMinAgo)
            ProfileRepository(directory, seedScope).addSubscription(sub)
        } finally {
            seedScope.cancel()
        }

        val backend = object : TunnelBackend {
            override suspend fun request(request: ServiceRequest) = ServiceStatus(state = "disconnected", geoReady = true)
        }
        val model = DesktopModel(
            backend = backend,
            directory = directory,
            portable = PortableEnvironment(enabled = true, rootDirectory = directory, dataDirectory = directory),
            fetchSubscription = { s ->
                SubscriptionUpdate.Success(s, listOf(sampleNode("🇩🇪 Berlin", "198.51.100.1", s.id)), 1, 0)
            },
        )
        try {
            runComposeUiTest {
                setContent {
                    CompositionLocalProvider(
                        LocalAnimationsActive provides false,
                        LocalBackdropDispatcher provides Dispatchers.Unconfined,
                    ) {
                        YumiTheme(model.settings.value, model.desktop.value.palette) {
                            Box(Modifier.requiredSize(960.dp, 680.dp)) {
                                SubscriptionsScreen(m = model, onAdd = {}, onPair = {})
                            }
                        }
                    }
                }

                val expected = model.strings.get(R.string.subscriptions_updated_at, model.strings.get(R.string.time_just_now))
                waitUntil(timeoutMillis = 3_000) {
                    val ts = model.profiles.state.value.subscriptions.firstOrNull { it.id == "sub-start" }?.lastUpdatedEpochMillis
                    ts != null && System.currentTimeMillis() - ts < 60_000L
                }
                onNodeWithTag("sub-updated-sub-start").assertIsDisplayed().assertTextEquals(expected)
            }
        } finally {
            runBlocking { model.close() }
            directory.deleteRecursively()
        }
    }
}
