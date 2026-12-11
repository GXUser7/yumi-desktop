package com.yumi.desktop.platform

import com.yumi.desktop.model.ServiceRequest
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test

class PortableModeTest {

    @Test fun detectsPortableMarkerOnWindowsLinuxAndMac() {
        val root = Files.createTempDirectory("yumi-port-detect-").toFile()
        try {
            // 1. Windows: yumi.portable beside Yumi.exe
            val winDir = File(root, "win-portable").apply { mkdirs() }
            val winExe = File(winDir, "Yumi.exe").apply { writeText("exe") }
            val winMarker = File(winDir, PortableDetector.MARKER_FILE_NAME).apply { writeText("# portable") }
            val winEnv = PortableDetector.detect(
                os = PlatformOs.Windows,
                appPath = winExe,
                workingDir = root,
                env = { null },
                prop = { null },
            )
            assertTrue(winEnv.enabled)
            assertEquals(winDir.canonicalFile, winEnv.rootDirectory)
            assertEquals(File(winDir.canonicalFile, "data"), winEnv.dataDirectory)
            assertEquals(winMarker.canonicalFile, winEnv.markerFile?.canonicalFile)
            assertTrue(winEnv.canSelfUpdate)

            // 2. Linux: bin/Yumi with ../yumi.portable
            val linDir = File(root, "lin portable").apply { mkdirs() }
            val linExe = File(linDir, "bin/Yumi").apply { parentFile.mkdirs(); writeText("bin") }
            File(linDir, PortableDetector.MARKER_FILE_NAME).writeText("# portable")
            val linEnv = PortableDetector.detect(
                os = PlatformOs.Linux,
                appPath = linExe,
                workingDir = root,
                env = { null },
                prop = { null },
            )
            assertTrue(linEnv.enabled)
            assertEquals(linDir.canonicalFile, linEnv.rootDirectory)
            assertEquals(File(linDir.canonicalFile, "data"), linEnv.dataDirectory)

            // 3. macOS: sibling marker beside Yumi.app
            val macDir = File(root, "mac-sibling").apply { mkdirs() }
            val macExe = File(macDir, "Yumi.app/Contents/MacOS/Yumi").apply { parentFile.mkdirs(); writeText("bin") }
            File(macDir, PortableDetector.MARKER_FILE_NAME).writeText("# portable")
            val macSiblingEnv = PortableDetector.detect(
                os = PlatformOs.Mac,
                appPath = macExe,
                workingDir = root,
                env = { null },
                prop = { null },
            )
            assertTrue(macSiblingEnv.enabled)
            assertEquals(macDir.canonicalFile, macSiblingEnv.rootDirectory)
            assertEquals(File(macDir.canonicalFile, "data"), macSiblingEnv.dataDirectory)

            // 4. macOS: inside-bundle marker Yumi.app/Contents/Resources/yumi.portable
            val macBundleOnlyDir = File(root, "mac-bundle-only").apply { mkdirs() }
            val macBundleExe = File(macBundleOnlyDir, "Yumi.app/Contents/MacOS/Yumi").apply { parentFile.mkdirs(); writeText("bin") }
            File(macBundleOnlyDir, "Yumi.app/Contents/Resources/${PortableDetector.MARKER_FILE_NAME}")
                .apply { parentFile.mkdirs(); writeText("# portable") }
            val macInsideEnv = PortableDetector.detect(
                os = PlatformOs.Mac,
                appPath = macBundleExe,
                workingDir = root,
                env = { null },
                prop = { null },
            )
            assertTrue(macInsideEnv.enabled)
            assertEquals(macBundleOnlyDir.canonicalFile, macInsideEnv.rootDirectory)
            assertEquals(File(macBundleOnlyDir.canonicalFile, "data"), macInsideEnv.dataDirectory)

            // 5. No marker and no env/CLI/prop -> installed mode
            val plainDir = File(root, "plain").apply { mkdirs() }
            val plainExe = File(plainDir, "Yumi.exe").apply { writeText("exe") }
            val plainEnv = PortableDetector.detect(
                os = PlatformOs.Windows,
                appPath = plainExe,
                workingDir = root,
                env = { null },
                prop = { null },
            )
            assertFalse(plainEnv.enabled)
            assertNull(plainEnv.rootDirectory)
            assertNull(plainEnv.dataDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun supportsEnvPropAndCliTriggersAndPrecedence() {
        val root = Files.createTempDirectory("yumi-port-env-").toFile()
        val explicit = File(root, "explicit-root").apply { mkdirs() }
        try {
            val fromEnvDir = PortableDetector.detect(
                os = PlatformOs.Linux,
                appPath = null,
                workingDir = root,
                env = { if (it == PortableDetector.ENV_PORTABLE_DIR) explicit.absolutePath else null },
                prop = { null },
            )
            assertTrue(fromEnvDir.enabled)
            assertEquals(explicit.canonicalFile, fromEnvDir.rootDirectory)
            assertEquals(File(explicit.canonicalFile, "data"), fromEnvDir.dataDirectory)

            val fromCli = PortableDetector.detect(
                os = PlatformOs.Windows,
                appPath = null,
                workingDir = root,
                env = { null },
                prop = { null },
                cliPortable = true,
            )
            assertTrue(fromCli.enabled)
            assertEquals(root.canonicalFile, fromCli.rootDirectory)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test fun guardsMacAppTranslocationAndReadOnlyPortableDirectoriesWithoutHostFallback() {
        val tempFallback = Files.createTempDirectory("yumi-ro-fallback-").toFile()
        val root = Files.createTempDirectory("yumi-ro-root-").toFile()
        try {
            val translocatedExe = File("/private/var/folders/ab/cd/T/AppTranslocation/11111111-2222-3333-4444-555555555555/d/Yumi.app/Contents/MacOS/Yumi")
            val translocated = PortableDetector.detect(
                os = PlatformOs.Mac,
                appPath = translocatedExe,
                workingDir = root,
                env = { if (it == PortableDetector.ENV_PORTABLE) "1" else null },
                prop = { null },
                writableCheck = { true },
                tempDirFactory = { tempFallback },
            )
            assertTrue(translocated.enabled)
            assertTrue(translocated.isReadOnly)
            assertFalse(translocated.canSelfUpdate)
            assertEquals(PortableReadOnlyReason.AppTranslocation, translocated.readOnlyReason)
            assertEquals(tempFallback, translocated.dataDirectory)

            val readOnly = PortableDetector.detect(
                os = PlatformOs.Windows,
                appPath = File(root, "Yumi.exe"),
                workingDir = root,
                env = { null },
                prop = { null },
                cliPortable = true,
                writableCheck = { false },
                tempDirFactory = { tempFallback },
            )
            assertTrue(readOnly.enabled)
            assertTrue(readOnly.isReadOnly)
            assertFalse(readOnly.canSelfUpdate)
            assertEquals(PortableReadOnlyReason.ReadOnlyDirectory, readOnly.readOnlyReason)
            assertEquals(tempFallback, readOnly.dataDirectory)
            assertNotEquals(File(root, "data"), readOnly.dataDirectory)
        } finally {
            root.deleteRecursively()
            tempFallback.deleteRecursively()
        }
    }

    @Test fun desktopPlatformHonorsPortableIsolationAutostartAndRejectsInstallers() {
        val root = Files.createTempDirectory("yumi-dp-port-").toFile()
        val dataDir = File(root, "data")
        val prevDataProp = System.getProperty("yumi.dataDir")
        val prevAppProp = System.getProperty(PortableDetector.PROP_APP_PATH)
        try {
            System.clearProperty("yumi.dataDir")
            val fakeExe = File(root, if (DesktopPlatform.isWindows) "Yumi.exe" else "bin/Yumi").apply {
                parentFile.mkdirs(); writeText("app")
            }
            val fakeSvc = File(root, if (DesktopPlatform.isWindows) "service/yumi-service.exe" else "service/yumi-service").apply {
                parentFile.mkdirs(); writeText("svc")
            }
            System.setProperty(PortableDetector.PROP_APP_PATH, fakeExe.absolutePath)
            DesktopPlatform.resetPortableForTests(
                PortableEnvironment(
                    enabled = true,
                    rootDirectory = root,
                    dataDirectory = dataDir,
                    readOnlyReason = PortableReadOnlyReason.None,
                ),
            )
            assertTrue(DesktopPlatform.isPortable)
            assertNull(DesktopPlatform.installedDirectory())
            assertEquals(dataDir.canonicalFile, DesktopPlatform.dataDirectory().canonicalFile)
            assertEquals(fakeSvc.canonicalFile, DesktopPlatform.serviceExecutable()?.canonicalFile)

            // Autostart enabling must fail cleanly in portable mode; disabling is a no-op.
            var threw = false
            try {
                DesktopPlatform.setLaunchAtLogin(true)
            } catch (_: PortableFeatureUnavailableException) {
                threw = true
            }
            assertTrue("Expected PortableFeatureUnavailableException when enabling launch at login", threw)
            DesktopPlatform.setLaunchAtLogin(false)

            // Portable mode must NEVER launch an installer (.exe / .deb / .rpm / .pkg).
            for (ext in listOf(".exe", ".deb", ".rpm", ".pkg")) {
                val installer = File(root, "Yumi-Desktop-1.0.6$ext").apply { writeText("installer") }
                assertFalse("Portable mode must refuse $ext", DesktopPlatform.installUpdate(installer))
            }
        } finally {
            DesktopPlatform.resetPortableForTests(null)
            if (prevDataProp == null) System.clearProperty("yumi.dataDir") else System.setProperty("yumi.dataDir", prevDataProp)
            if (prevAppProp == null) System.clearProperty(PortableDetector.PROP_APP_PATH) else System.setProperty(PortableDetector.PROP_APP_PATH, prevAppProp)
            root.deleteRecursively()
        }
    }

    @Test fun portableUpdaterRejectsZipSlipAndMaliciousTarArchives() {
        val dir = Files.createTempDirectory("yumi-upd-sec-").toFile()
        try {
            // 1. Zip-slip rejection
            val badZip = File(dir, "evil.zip")
            ZipOutputStream(badZip.outputStream()).use { z ->
                z.putNextEntry(ZipEntry("Yumi-Portable/../../evil.exe"))
                z.write("boom".toByteArray())
                z.closeEntry()
            }
            assertTrue(runCatching { PortableUpdater.validateZipArchive(badZip) }.isFailure)
            assertTrue(runCatching { PortableUpdater.extractZipSafe(badZip, File(dir, "out")) }.isFailure)

            // 2. Tar.gz traversal & escaping symlink rejection
            val badTarTraverse = File(dir, "bad-traverse.tar.gz")
            writeTarGz(badTarTraverse, listOf(TarSpec("Yumi/../etc/passwd", '0', "x".toByteArray())))
            assertTrue(runCatching { PortableUpdater.validateTarGzArchive(badTarTraverse) }.isFailure)

            val badTarSymlink = File(dir, "bad-symlink.tar.gz")
            writeTarGz(badTarSymlink, listOf(TarSpec("Yumi/lib/link", '2', ByteArray(0), linkTarget = "../../../etc/passwd")))
            assertTrue(runCatching { PortableUpdater.validateTarGzArchive(badTarSymlink) }.isFailure)

            val badTarAbsLink = File(dir, "bad-abslink.tar.gz")
            writeTarGz(badTarAbsLink, listOf(TarSpec("Yumi/lib/link", '2', ByteArray(0), linkTarget = "/etc/shadow")))
            assertTrue(runCatching { PortableUpdater.validateTarGzArchive(badTarAbsLink) }.isFailure)

            // 3. Valid tar.gz with safe internal relative symlink passes validation
            val goodTar = File(dir, "good.tar.gz")
            writeTarGz(
                goodTar,
                listOf(
                    TarSpec("Yumi-Desktop-1.0.6-linux-amd64-portable/yumi", '0', "#!/bin/sh\n".toByteArray()),
                    TarSpec("Yumi-Desktop-1.0.6-linux-amd64-portable/lib/a.so", '0', "so".toByteArray()),
                    TarSpec("Yumi-Desktop-1.0.6-linux-amd64-portable/lib/b.so", '2', ByteArray(0), linkTarget = "a.so"),
                ),
            )
            PortableUpdater.validateTarGzArchive(goodTar)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun portableUpdaterExtractsValidWindowsZipUnderFileLockAndPreservesDataInSwapScripts() {
        val dir = Files.createTempDirectory("yumi-upd-valid-").toFile()
        try {
            val zipFile = File(dir, "Yumi-Desktop-1.0.6-windows-x64-portable.zip")
            ZipOutputStream(zipFile.outputStream()).use { z ->
                for ((name, body) in listOf(
                    "Yumi-Desktop-1.0.6-windows-x64-portable/Yumi.exe" to "new-exe",
                    "Yumi-Desktop-1.0.6-windows-x64-portable/yumi.portable" to "# portable",
                    "Yumi-Desktop-1.0.6-windows-x64-portable/service/yumi-service.exe" to "new-svc",
                    "Yumi-Desktop-1.0.6-windows-x64-portable/service/wintun.dll" to "wintun",
                )) {
                    z.putNextEntry(ZipEntry(name))
                    z.write(body.toByteArray())
                    z.closeEntry()
                }
            }
            val sha = MessageDigest.getInstance("SHA-256").digest(zipFile.readBytes()).joinToString("") { "%02x".format(it) }
            val staging = File(dir, "staging")

            if (DesktopPlatform.isWindows) {
                var payload: File? = null
                val ok = DesktopPlatform.withLockedWindowsUpdateFile(zipFile, sha) {
                    PortableUpdater.extractZipSafe(zipFile, staging)
                    payload = PortableUpdater.resolvePayloadRoot(staging, PlatformOs.Windows)
                    true
                }
                assertTrue("Locked zip extraction must succeed on Windows", ok)
                val found = payload
                assertNotNull(found)
                assertTrue(File(found, "Yumi.exe").isFile)
                assertTrue(File(found, "service/yumi-service.exe").isFile)
            } else {
                PortableUpdater.extractZipSafe(zipFile, staging)
                val payload = PortableUpdater.resolvePayloadRoot(staging, PlatformOs.Windows)
                assertTrue(File(payload, "Yumi.exe").isFile)
            }

            // Swap script safety check with spaces and apostrophes in paths.
            val targetWithQuotes = File(dir, "User's Yumi Portable")
            val winScript = PortableUpdater.buildWindowsSwapScript(
                pid = 4242L,
                payloadDir = File(staging, "Yumi's Payload"),
                stagingDir = staging,
                targetRoot = targetWithQuotes,
                relaunch = true,
            )
            assertTrue(winScript.contains("User''s Yumi Portable"))
            assertTrue(winScript.contains("if (\$entry -ieq 'data') { continue }"))
            assertTrue(winScript.contains("Start-Process -FilePath \$exe"))
            assertFalse(winScript.contains("Remove-Item -LiteralPath \$targetRoot"))

            val linuxScript = PortableUpdater.buildUnixSwapScript(
                os = PlatformOs.Linux,
                pid = 777L,
                payloadPath = "/tmp/Yumi's \$stage/payload",
                stagingPath = "/tmp/Yumi's \$stage",
                targetPath = "/home/user/My Yumi's App",
                scriptPath = "/tmp/upd.sh",
                relaunch = true,
            )
            assertTrue(linuxScript.contains("'/home/user/My Yumi'\\''s App'"))
            assertTrue(linuxScript.contains("[ \"\$entry\" = \"data\" ] && continue"))
            assertTrue(linuxScript.contains("chmod +x \"\$target/yumi\""))
            assertTrue(linuxScript.contains("\"\$target/yumi\" >/dev/null"))

            val macScript = PortableUpdater.buildUnixSwapScript(
                os = PlatformOs.Mac,
                pid = 888L,
                payloadPath = "/tmp/stage/payload",
                stagingPath = "/tmp/stage",
                targetPath = "/Volumes/My USB/Yumi's Portable",
                scriptPath = "/tmp/upd.sh",
                relaunch = true,
            )
            assertTrue(macScript.contains("'/Volumes/My USB/Yumi'\\''s Portable'"))
            assertTrue(macScript.contains("open -n \"\$target/Yumi.app\""))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun portableTunnelBackendHandlesQuotingIdleStateMissingServiceAndLongSocketFallback() {
        val dir = Files.createTempDirectory("yumi-ptb-").toFile()
        try {
            // Windows argument quoting with spaces and embedded quotes
            val winArgs = PortableTunnelBackend.buildWindowsPortableArgs(
                owner = "S-1-5-21-1-2-3-1001",
                stateDir = File("C:\\Users\\Alice Smith\\Yumi Portable\\data\\service"),
                pipeName = "\\\\.\\pipe\\YumiPortable-0123456789abcdef",
                parentPid = 1234L,
                proxy = false,
            )
            assertTrue(winArgs.contains("--portable"))
            assertTrue(winArgs.contains("--state-dir \""))
            assertTrue(winArgs.contains("--parent-pid 1234"))

            // macOS osascript shell quoting with spaces, apostrophes, and $ — must log stderr to stateDir, never /dev/null
            val macShell = PortableTunnelBackend.buildMacPortableElevateShellCommand(
                exePath = "/Volumes/Bob's Drive/Yumi \$1/Yumi.app/Contents/app/resources/service/yumi-service",
                owner = "501",
                stateDirPath = "/Volumes/Bob's Drive/Yumi \$1/data/service",
                socketPath = "/tmp/yumi-p/t.sock",
                parentPid = 555L,
            )
            assertTrue(macShell.contains("'/Volumes/Bob'\\''s Drive/Yumi \$1/Yumi.app/Contents/app/resources/service/yumi-service'"))
            assertTrue(macShell.contains("--parent-pid 555"))
            assertTrue(macShell.contains("'/Volumes/Bob'\\''s Drive/Yumi \$1/data/service/elevated-launch.log'"))
            assertFalse("Elevated launch must not discard stderr to /dev/null", macShell.contains(">/dev/null"))
            assertTrue(macShell.endsWith("& exit 0"))

            // Missing service binary -> honest service_missing
            val env = PortableEnvironment(enabled = true, rootDirectory = dir, dataDirectory = File(dir, "data"))
            val missingBackend = PortableTunnelBackend(portable = env, serviceExeProvider = { null })
            val missingStatus = runBlocking { missingBackend.request(ServiceRequest(command = "status")) }
            assertEquals("unavailable", missingStatus.state)
            assertEquals("service_missing", missingStatus.error)

            // Present service binary -> calm idle disconnected status (never triggers UAC on poll)
            val dummySvc = File(dir, "yumi-service").apply { writeText("bin") }
            val readyBackend = PortableTunnelBackend(portable = env, serviceExeProvider = { dummySvc })
            val idleStatus = runBlocking { readyBackend.request(ServiceRequest(command = "status")) }
            assertEquals("disconnected", idleStatus.state)
            assertEquals("portable", idleStatus.mode)

            // Deep path (>96 bytes) must fall back to a private temp socket directory
            val deepData = File(dir, "a".repeat(60) + File.separator + "b".repeat(50)).apply { mkdirs() }
            val deepEnv = PortableEnvironment(enabled = true, rootDirectory = dir, dataDirectory = deepData)
            val deepBackend = PortableTunnelBackend(portable = deepEnv, os = PlatformOs.Linux, serviceExeProvider = { dummySvc })
            val (socketPath, tempDir) = deepBackend.allocateUnixSocketPath("0123456789abcdef")
            try {
                assertNotNull("Expected private temp dir fallback for deep path", tempDir)
                assertTrue(socketPath.toString().toByteArray(Charsets.UTF_8).size <= 96)
                assertTrue(socketPath.startsWith(tempDir!!.toPath()))
            } finally {
                tempDir?.deleteRecursively()
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun windowsPipeMultiSidVerificationAcceptsListedOwnerAndRejectsUnlisted() {
        assumeTrue(DesktopPlatform.isWindows)
        fun withTempPipe(block: (String, String) -> Unit) {
            val pipeName = "\\\\.\\pipe\\yumi-multisid-test-${java.util.UUID.randomUUID()}"
            val pipe = com.sun.jna.platform.win32.Kernel32.INSTANCE.CreateNamedPipe(
                pipeName,
                com.sun.jna.platform.win32.WinBase.PIPE_ACCESS_DUPLEX,
                com.sun.jna.platform.win32.WinBase.PIPE_TYPE_BYTE or com.sun.jna.platform.win32.WinBase.PIPE_READMODE_BYTE or com.sun.jna.platform.win32.WinBase.PIPE_WAIT,
                1, 1024, 1024, 0, null,
            )
            assertTrue(pipe != com.sun.jna.platform.win32.WinBase.INVALID_HANDLE_VALUE)
            try {
                val selfSid = DesktopPlatform.readObjectOwnerSid(pipe)!!
                block(pipeName, selfSid)
            } finally {
                com.sun.jna.platform.win32.Kernel32.INSTANCE.CloseHandle(pipe)
            }
        }
        withTempPipe { pipeName, selfSid ->
            val accepted = DesktopPlatform.diagnoseWindowsPipe(pipeName, setOf(DesktopPlatform.LOCAL_SYSTEM_SID, selfSid))
            assertEquals("service_unavailable", accepted)
        }
        withTempPipe { pipeName, _ ->
            val denied = DesktopPlatform.diagnoseWindowsPipe(pipeName, setOf("S-1-5-21-0-0-0-999999"))
            assertEquals("service_denied", denied)
        }
    }

    @Test fun windowsSwapScriptWritesUtf8BomAndPreservesCyrillicPaths() {
        val dir = Files.createTempDirectory("yumi-bom-test-").toFile()
        try {
            val targetRoot = File(dir, "Иван\\Загрузки\\Yumi Portable")
            val script = File(dir, "swap.ps1")
            val content = PortableUpdater.buildWindowsSwapScript(
                pid = 1234L,
                payloadDir = File(dir, "payload"),
                stagingDir = File(dir, "staging"),
                targetRoot = targetRoot,
                relaunch = true,
            )
            PortableUpdater.writeWindowsSwapScript(script, content)
            val bytes = script.readBytes()
            assertTrue("Expected UTF-8 BOM + script bytes", bytes.size > 3)
            assertEquals(0xEF.toByte(), bytes[0])
            assertEquals(0xBB.toByte(), bytes[1])
            assertEquals(0xBF.toByte(), bytes[2])
            val decoded = String(bytes, 3, bytes.size - 3, Charsets.UTF_8)
            assertTrue("Expected Cyrillic path preserved in UTF-8 script", decoded.contains("Иван\\Загрузки\\Yumi Portable"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun portableUpdaterCleansStagingDirOnChecksumAndLayoutFailure() {
        val dir = Files.createTempDirectory("yumi-stage-clean-").toFile()
        try {
            val dataDir = File(dir, "data").apply { mkdirs() }
            val env = PortableEnvironment(enabled = true, rootDirectory = dir, dataDirectory = dataDir)
            val os = PortableDetector.currentOs()
            val ext = if (os == PlatformOs.Linux) ".tar.gz" else ".zip"
            val badArchive = File(dataDir, "updates/Yumi-Desktop-1.0.6-bad$ext").apply {
                parentFile.mkdirs()
                if (ext == ".zip") {
                    ZipOutputStream(outputStream()).use { z ->
                        z.putNextEntry(ZipEntry("Yumi-Desktop-1.0.6/README.md"))
                        z.write("missing marker and exe".toByteArray())
                        z.closeEntry()
                    }
                } else {
                    writeTarGz(this, listOf(TarSpec("Yumi-Desktop-1.0.6/README.md", '0', "missing".toByteArray())))
                }
            }
            // 1. Bad SHA-256 mismatch must fail and leave zero .staging-* dirs behind.
            assertFalse(PortableUpdater.installPortableUpdate(badArchive, expectedSha256 = "0".repeat(64), relaunch = false, env = env, os = os))
            val updatesDir = File(dataDir, "updates")
            assertTrue(
                "Staging directory leaked after checksum failure: ${updatesDir.list()?.toList()}",
                updatesDir.listFiles()?.none { it.name.startsWith(".staging-") } == true,
            )
            // 2. Valid SHA-256 on invalid layout (missing yumi.portable/exe) must also clean .staging-*.
            val goodSha = MessageDigest.getInstance("SHA-256").digest(badArchive.readBytes()).joinToString("") { "%02x".format(it) }
            assertFalse(PortableUpdater.installPortableUpdate(badArchive, expectedSha256 = goodSha, relaunch = false, env = env, os = os))
            assertTrue(
                "Staging directory leaked after invalid layout failure: ${updatesDir.list()?.toList()}",
                updatesDir.listFiles()?.none { it.name.startsWith(".staging-") } == true,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun portableTunnelBackendSupportsDisconnectedGeoUpdateWithoutLockingProxyMode() {
        val dir = Files.createTempDirectory("yumi-ptb-geo-").toFile()
        try {
            val dataDir = File(dir, "data").apply { mkdirs() }
            val dummySvc = File(dir, "yumi-service").apply { writeText("bin") }
            val env = PortableEnvironment(enabled = true, rootDirectory = dir, dataDirectory = dataDir)
            val started = java.util.concurrent.CountDownLatch(1)
            val finish = java.util.concurrent.CountDownLatch(1)
            var failNext = false
            var invocations = 0
            val backend = PortableTunnelBackend(
                portable = env,
                serviceExeProvider = { dummySvc },
                disconnectedGeoUpdater = { _, stateDir ->
                    invocations++
                    started.countDown()
                    finish.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    if (failNext) {
                        "network unreachable"
                    } else {
                        val geoDir = File(stateDir, "geo").apply { mkdirs() }
                        File(geoDir, "geoip.dat").writeBytes(ByteArray(120_000))
                        File(geoDir, "geosite.dat").writeBytes(ByteArray(130_000))
                        null
                    }
                },
            )
            runBlocking {
                val initial = backend.request(ServiceRequest(command = "geo_update"))
                assertEquals("disconnected", initial.state)
                assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
                assertTrue(backend.request(ServiceRequest(command = "status")).geoUpdating)
                finish.countDown()
                var settled = backend.request(ServiceRequest(command = "status"))
                repeat(40) {
                    if (!settled.geoUpdating) return@repeat
                    kotlinx.coroutines.delay(50)
                    settled = backend.request(ServiceRequest(command = "status"))
                }
                assertFalse(settled.geoUpdating)
                assertTrue(settled.geoReady)
                assertEquals(250_000L, settled.geoBytes)
                assertNull(settled.geoError)
                assertEquals(1, invocations)
                // Must NOT lock session into proxy mode or mark elevation declined!
                assertEquals("", backend.activeMode)
                assertFalse(backend.elevationDeclinedThisSession)

                // Verify failure surfaces truthful geoError cleanly.
                failNext = true
                backend.request(ServiceRequest(command = "geo_update"))
                var failed = backend.request(ServiceRequest(command = "status"))
                repeat(40) {
                    if (!failed.geoUpdating && failed.geoError != null) return@repeat
                    kotlinx.coroutines.delay(50)
                    failed = backend.request(ServiceRequest(command = "status"))
                }
                assertEquals("network unreachable", failed.geoError)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun portableBackendServesIdleLogsFromPortableStateDirAndLeavesIdleProbeForCliFallback() {
        val dir = Files.createTempDirectory("yumi-port-v110-").toFile()
        val dataDir = File(dir, "data").apply { mkdirs() }
        val serviceDir = File(dataDir, "service").apply { mkdirs() }
        val fakeExe = File(dir, "yumi-service").apply { writeText("stub") }
        File(serviceDir, "worker.log").writeText("line 1\nportable worker ready\n")
        try {
            val env = PortableEnvironment(enabled = true, rootDirectory = dir, dataDirectory = dataDir)
            val backend = PortableTunnelBackend(
                portable = env,
                serviceExeProvider = { fakeExe },
                ownerProvider = { "1000" },
                elevatedCheck = { false },
            )
            runBlocking {
                val logsReply = backend.request(ServiceRequest(command = "logs"))
                assertEquals("disconnected", logsReply.state)
                assertEquals("portable", logsReply.mode)
                assertTrue(logsReply.logs.orEmpty().contains("portable worker ready"))

                val probeReply = backend.request(ServiceRequest(command = "probe"))
                assertEquals("disconnected", probeReply.state)
                assertNull(probeReply.probeResults)
                assertEquals("", backend.activeMode)
                assertFalse(backend.elevationDeclinedThisSession)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun portableMacOnlyMarksElevationDeclinedOnExplicitUserCancelAndLogsTechnicalErrors() {
        assertEquals(PlatformOs.Mac, PortableDetector.currentOs("macOS"))
        assertEquals(PlatformOs.Mac, PortableDetector.currentOs("Mac OS X"))

        val dir = Files.createTempDirectory("yumi-port-mac-elev-").toFile()
        val dataDir = File(dir, "data").apply { mkdirs() }
        val fakeExe = File(dir, "yumi-service").apply { writeText("stub") }
        try {
            val env = PortableEnvironment(enabled = true, rootDirectory = dir, dataDirectory = dataDir)

            // 1. Technical launch error (ServiceRepair.Unavailable) falls back to proxy without locking out future elevation.
            var runnerCalls = 0
            val techFailBackend = PortableTunnelBackend(
                portable = env,
                os = PlatformOs.Mac,
                serviceExeProvider = { fakeExe },
                ownerProvider = { "501" },
                elevatedCheck = { false },
                macElevatedRunner = {
                    runnerCalls++
                    ServiceRepair.Unavailable
                },
                unprivilegedProxyStarter = { _, _, _, _ -> true },
            )
            runBlocking {
                val outcome = techFailBackend.ensureStarted()
                assertEquals(PortableHelperStartOutcome.StartedProxyFallback, outcome)
                assertEquals(1, runnerCalls)
                assertFalse(
                    "Technical elevation failure must not mark elevationDeclinedThisSession",
                    techFailBackend.elevationDeclinedThisSession,
                )
            }
            val elevLog = File(dataDir, "service/${PortableTunnelBackend.ELEVATED_LAUNCH_LOG_NAME}")
            assertTrue("Expected elevated-launch.log to record technical failure", elevLog.isFile && elevLog.readText().isNotBlank())

            // 2. Explicit user cancel (ServiceRepair.Declined) marks elevationDeclinedThisSession = true.
            var declineCalls = 0
            val declinedBackend = PortableTunnelBackend(
                portable = env,
                os = PlatformOs.Mac,
                serviceExeProvider = { fakeExe },
                ownerProvider = { "501" },
                elevatedCheck = { false },
                macElevatedRunner = {
                    declineCalls++
                    ServiceRepair.Declined
                },
                unprivilegedProxyStarter = { _, _, _, _ -> false },
            )
            runBlocking {
                assertEquals(PortableHelperStartOutcome.Failed, declinedBackend.ensureStarted())
                assertTrue("Explicit cancel must set elevationDeclinedThisSession", declinedBackend.elevationDeclinedThisSession)
                // Second attempt must skip macElevatedRunner now that user declined.
                assertEquals(PortableHelperStartOutcome.Failed, declinedBackend.ensureStarted())
                assertEquals(1, declineCalls)
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private data class TarSpec(val name: String, val typeFlag: Char, val data: ByteArray, val linkTarget: String = "")

    private fun writeTarGz(out: File, entries: List<TarSpec>) {
        val tar = ByteArrayOutputStream()
        for (entry in entries) {
            val header = ByteArray(512)
            val nameBytes = entry.name.toByteArray(Charsets.UTF_8)
            System.arraycopy(nameBytes, 0, header, 0, minOf(nameBytes.size, 100))
            "0000755\u0000".toByteArray().copyInto(header, 100)
            "0000000\u0000".toByteArray().copyInto(header, 108)
            "0000000\u0000".toByteArray().copyInto(header, 116)
            val sizeOctal = "%011o\u0000".format(entry.data.size)
            sizeOctal.toByteArray().copyInto(header, 124)
            "00000000000\u0000".toByteArray().copyInto(header, 136)
            for (i in 148 until 156) header[i] = ' '.code.toByte()
            header[156] = entry.typeFlag.code.toByte()
            if (entry.linkTarget.isNotEmpty()) {
                val linkBytes = entry.linkTarget.toByteArray(Charsets.UTF_8)
                System.arraycopy(linkBytes, 0, header, 157, minOf(linkBytes.size, 100))
            }
            "ustar\u000000".toByteArray().copyInto(header, 257)
            val checksum = header.sumOf { it.toInt() and 0xFF }
            "%06o\u0000 ".format(checksum).toByteArray().copyInto(header, 148)
            tar.write(header)
            if (entry.data.isNotEmpty()) {
                tar.write(entry.data)
                val pad = (512 - (entry.data.size % 512)) % 512
                if (pad > 0) tar.write(ByteArray(pad))
            }
        }
        tar.write(ByteArray(1024))
        GZIPOutputStream(out.outputStream()).use { it.write(tar.toByteArray()) }
    }
}
