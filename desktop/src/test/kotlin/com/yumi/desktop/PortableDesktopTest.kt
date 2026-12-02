package com.yumi.desktop

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import com.mydrop.vpn.core.model.AppLanguage
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.PortableEnvironment
import com.yumi.desktop.platform.PortableReadOnlyReason
import com.yumi.desktop.platform.TunnelBackend
import com.yumi.desktop.update.DesktopRelease
import com.yumi.desktop.update.DesktopUpdater
import com.yumi.desktop.update.GitHubUpdates
import com.yumi.desktop.update.UpdateSource
import com.yumi.desktop.update.UpdateTransport
import com.yumi.desktop.update.VerifiedUpdate
import com.yumi.desktop.update.assetName
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class PortableDesktopTest {

    @Test fun resolvesExactPortableAndInstalledAssetNamesAcrossAllPlatformsAndArchitectures() {
        assertEquals(
            "Yumi-Desktop-1.0.6-windows-x64-portable.zip",
            assetName("1.0.6", portable = true, osName = "Windows 11", osArch = "amd64"),
        )
        assertEquals(
            "Yumi-Desktop-1.0.6-windows-x64-setup.exe",
            assetName("1.0.6", portable = false, osName = "Windows 11", osArch = "amd64"),
        )
        assertEquals(
            "Yumi-Desktop-1.0.6-linux-amd64-portable.tar.gz",
            assetName("1.0.6", portable = true, osName = "Linux", osArch = "amd64"),
        )
        assertEquals(
            "Yumi-Desktop-1.0.6-linux-arm64-portable.tar.gz",
            assetName("1.0.6", portable = true, osName = "Linux", osArch = "aarch64"),
        )
        assertEquals(
            "Yumi-Desktop-1.0.6-linux-amd64.deb",
            assetName("1.0.6", portable = false, osName = "Linux", osArch = "amd64", isDebianLike = true),
        )
        assertEquals(
            "Yumi-Desktop-1.0.6-linux-amd64.rpm",
            assetName("1.0.6", portable = false, osName = "Linux", osArch = "amd64", isDebianLike = false),
        )
        assertEquals(
            "Yumi-Desktop-1.0.6-macos-arm64-portable.zip",
            assetName("1.0.6", portable = true, osName = "Mac OS X", osArch = "aarch64"),
        )
        assertEquals(
            "Yumi-Desktop-1.0.6-macos-x64-portable.zip",
            assetName("1.0.6", portable = true, osName = "Mac OS X", osArch = "x86_64"),
        )
        assertEquals(
            "Yumi-Desktop-1.0.6-macos-arm64.pkg",
            assetName("1.0.6", portable = false, osName = "Mac OS X", osArch = "aarch64"),
        )
    }

    @Test fun githubUpdatesMatchesPortableArchivesOnlyAndVerifiesSha256() = runTest {
        val payload = "portable-archive-payload".toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }
        val setupName = "Yumi-Desktop-1.1.0-windows-x64-setup.exe"
        val portableName = "Yumi-Desktop-1.1.0-windows-x64-portable.zip"

        val releaseWithOnlySetup = JsonArray(listOf(buildJsonObject {
            put("tag_name", "v1.1.0"); put("draft", false); put("body", "Notes")
            putJsonArray("assets") {
                for (name in listOf(setupName, "$setupName.sha256")) addJsonObject {
                    put("name", name); put("size", payload.size)
                    put("browser_download_url", "https://github.com/GXUser7/yumi-desktop/releases/download/v1.1.0/$name")
                }
            }
        }))
        // Portable mode must NEVER select setup.exe.
        assertNull(GitHubUpdates.parseReleases(releaseWithOnlySetup.toString(), "", portable = true, osName = "Windows 11", osArch = "amd64"))

        val releaseWithBoth = JsonArray(listOf(buildJsonObject {
            put("tag_name", "v1.1.0"); put("draft", false); put("body", "Notes")
            putJsonArray("assets") {
                for (name in listOf(setupName, "$setupName.sha256", portableName, "$portableName.sha256")) addJsonObject {
                    put("name", name); put("size", payload.size)
                    put("browser_download_url", "https://github.com/GXUser7/yumi-desktop/releases/download/v1.1.0/$name")
                }
            }
        }))
        val parsed = assertNotNull(
            GitHubUpdates.parseReleases(releaseWithBoth.toString(), "", portable = true, osName = "Windows 11", osArch = "amd64"),
        )
        assertEquals(portableName, parsed.fileName)
        assertTrue(parsed.installerUrl.endsWith("/$portableName"))

        val dir = Files.createTempDirectory("yumi-port-dl-").toFile()
        try {
            val transport = UpdateTransport { url ->
                when (url) {
                    parsed.checksumUrl -> ByteArrayInputStream("$hash  $portableName\n".toByteArray())
                    parsed.installerUrl -> ByteArrayInputStream(payload)
                    else -> error("Unexpected URL: $url")
                }
            }
            val verified = GitHubUpdates(dir, transport, "", portable = true).download(parsed) { _, _ -> }
            assertEquals(portableName, verified.file.name)
            assertTrue(verified.verify())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun desktopModelDisablesAutostartAndWarnsOnReadOnlyTranslocatedPortable() = runTest {
        val dir = Files.createTempDirectory("yumi-port-model-").toFile()
        val dataDir = File(dir, "data").apply { mkdirs() }
        val idleBackend = object : TunnelBackend {
            override suspend fun request(request: ServiceRequest) = ServiceStatus(state = "disconnected", mode = "portable")
        }
        val portableEnv = PortableEnvironment(enabled = true, rootDirectory = dir, dataDirectory = dataDir)
        val model = DesktopModel(idleBackend, dataDir, backgroundScope, portable = portableEnv)
        try {
            assertTrue(model.isPortable)
            assertTrue(model.updates.portable)
            assertTrue(model.updates.installed)
            assertFalse(model.updates.readOnlyPortable)

            model.changeDesktop({ it.copy(launchAtLogin = true) }).join()
            assertFalse(model.desktop.value.launchAtLogin)
            assertNotNull(model.message.value)
        } finally {
            model.close()
        }

        val roDir = Files.createTempDirectory("yumi-port-ro-").toFile()
        val roEnv = PortableEnvironment(
            enabled = true,
            rootDirectory = dir,
            dataDirectory = roDir,
            readOnlyReason = PortableReadOnlyReason.AppTranslocation,
        )
        val roModel = DesktopModel(idleBackend, roDir, backgroundScope, portable = roEnv)
        try {
            assertTrue(roModel.updates.portable)
            assertTrue(roModel.updates.readOnlyPortable)
            assertFalse(roModel.updates.installed)
            assertTrue(roModel.message.value.orEmpty().contains("App Translocation"))
        } finally {
            roModel.close()
            dir.deleteRecursively()
            roDir.deleteRecursively()
        }
    }

    @Test fun updatePanelDisplaysPortableStatusAndReadOnlyNotice() {
        org.junit.Assume.assumeFalse(System.getProperty("os.name") == "Mac OS X")
        val dir = Files.createTempDirectory("yumi-port-ui-").toFile()
        val dataDir = File(dir, "data").apply { mkdirs() }
        seedDemo(dataDir)
        val env = PortableEnvironment(enabled = true, rootDirectory = dir, dataDirectory = dataDir)
        val model = DesktopModel(DemoBackend(), dataDir, portable = env)
        val dummySource = object : UpdateSource {
            override suspend fun latest(): DesktopRelease? = null
            override suspend fun download(release: DesktopRelease, progress: (Long, Long) -> Unit): VerifiedUpdate = error("unused")
        }
        val writableUpdater = DesktopUpdater(model.scope, dummySource, model.desktop.state, AppVersion, installed = true, automatic = false, portable = true, readOnlyPortable = false)
        try {
            runComposeUiTest {
                setContent {
                    val settings by model.settings.settings.collectAsState()
                    val desktop by model.desktop.state.collectAsState()
                    YumiTheme(settings, desktop.palette) { UpdatePanel(model, desktop, {}, writableUpdater) }
                }
                onNodeWithText("YUMI DESKTOP $AppVersion · PORTABLE").assertExists()
                onNodeWithTag("portable-mode-status").assertExists()
                runBlocking { model.changeSettings({ it.copy(language = AppLanguage.English) }).join() }
                onNodeWithText("Portable Mode · data stored in ${dataDir.absolutePath}").assertExists()
                onNodeWithText("Update automatically").assertExists()
            }
        } finally {
            runBlocking { model.close() }
            dir.deleteRecursively()
        }
    }
}
