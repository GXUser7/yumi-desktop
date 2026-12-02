package com.yumi.desktop.platform

import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

object PortableUpdater {
    private const val MAX_ENTRIES = 50_000
    private const val MAX_UNCOMPRESSED_BYTES = 1_500_000_000L

    internal val windowsManagedEntries = listOf(
        "Yumi.exe", "app", "runtime", "service", "licenses", "LICENSE", "README.md", PortableDetector.MARKER_FILE_NAME,
    )
    internal val linuxManagedEntries = listOf(
        "yumi", "bin", "lib", "licenses", "LICENSE", "README.md", PortableDetector.MARKER_FILE_NAME,
    )
    internal val macManagedEntries = listOf(
        "Yumi.app", "licenses", "LICENSE", "README.md", PortableDetector.MARKER_FILE_NAME,
    )

    fun managedEntries(os: PlatformOs): List<String> = when (os) {
        PlatformOs.Windows -> windowsManagedEntries
        PlatformOs.Linux -> linuxManagedEntries
        PlatformOs.Mac -> macManagedEntries
    }

    internal fun isPortableArchiveForOs(file: File, os: PlatformOs): Boolean {
        val lower = file.name.lowercase()
        return when (os) {
            PlatformOs.Windows, PlatformOs.Mac -> lower.endsWith(".zip")
            PlatformOs.Linux -> lower.endsWith(".tar.gz")
        }
    }

    internal fun validateEntryName(raw: String): String {
        val name = raw.replace('\\', '/').trimEnd('/')
        require(name.isNotEmpty()) { "Empty archive entry" }
        require('\u0000' !in name) { "Null byte in archive entry" }
        require(!name.startsWith("/")) { "Absolute archive path: $raw" }
        require(!(name.length >= 2 && name[0].isLetter() && name[1] == ':')) { "Drive-prefixed archive path: $raw" }
        val segments = name.split('/')
        require(segments.none { it == ".." || it.isEmpty() }) { "Unsafe archive traversal path: $raw" }
        return name
    }

    internal fun validateTarLinkTarget(entryPath: String, linkTarget: String, isHardLink: Boolean) {
        val target = linkTarget.replace('\\', '/')
        require(target.isNotEmpty() && '\u0000' !in target) { "Invalid archive link target" }
        require(!target.startsWith("/")) { "Absolute archive link target: $linkTarget" }
        require(!(target.length >= 2 && target[0].isLetter() && target[1] == ':')) { "Drive-prefixed link target: $linkTarget" }
        if (isHardLink) {
            validateEntryName(target)
            return
        }
        val baseSegments = entryPath.replace('\\', '/').trimEnd('/').split('/').dropLast(1)
        val stack = ArrayDeque(baseSegments)
        for (part in target.split('/')) {
            when (part) {
                "", "." -> Unit
                ".." -> {
                    require(stack.isNotEmpty()) { "Symlink escapes archive root: $entryPath -> $linkTarget" }
                    stack.removeLast()
                }
                else -> stack.addLast(part)
            }
        }
    }

    internal fun validateZipArchive(archive: File) {
        var entries = 0
        var totalBytes = 0L
        ZipInputStream(BufferedInputStream(FileInputStream(archive))).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                entries++
                require(entries <= MAX_ENTRIES) { "Too many archive entries" }
                val raw = entry.name
                if (raw.isNotEmpty() && raw != "./" && raw != ".") {
                    validateEntryName(raw.removePrefix("./"))
                }
                if (!entry.isDirectory) {
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = zip.read(buf)
                        if (n < 0) break
                        totalBytes += n
                        require(totalBytes <= MAX_UNCOMPRESSED_BYTES) { "Archive exceeds size limit" }
                    }
                }
                zip.closeEntry()
            }
        }
        require(entries > 0) { "Empty zip archive" }
    }

    internal fun validateTarGzArchive(archive: File) {
        var entries = 0
        var totalBytes = 0L
        GZIPInputStream(BufferedInputStream(FileInputStream(archive))).use { gz ->
            val header = ByteArray(512)
            var pendingLongName: String? = null
            var pendingLongLink: String? = null
            var pendingPaxPath: String? = null
            var pendingPaxLink: String? = null
            while (true) {
                val read = readExactOrEof(gz, header)
                if (read == 0) break
                require(read == 512) { "Truncated tar header" }
                if (header.all { it == 0.toByte() }) break

                val rawName = readTarString(header, 0, 100)
                val prefix = readTarString(header, 345, 155)
                val typeFlag = header[156].toInt().toChar()
                val size = parseTarSize(header, 124, 12)
                require(size in 0..MAX_UNCOMPRESSED_BYTES) { "Invalid tar entry size" }
                val rawLink = readTarString(header, 157, 100)

                val dataBytes = if (typeFlag == 'L' || typeFlag == 'K' || typeFlag == 'x' || typeFlag == 'g') {
                    require(size <= 1_048_576L) { "Oversized tar metadata entry" }
                    val payload = ByteArray(size.toInt())
                    require(readExactOrEof(gz, payload) == payload.size) { "Truncated tar metadata" }
                    skipTarPadding(gz, size)
                    payload
                } else {
                    totalBytes += size
                    require(totalBytes <= MAX_UNCOMPRESSED_BYTES) { "Archive exceeds size limit" }
                    skipFully(gz, size)
                    skipTarPadding(gz, size)
                    null
                }

                when (typeFlag) {
                    'L' -> {
                        pendingLongName = dataBytes!!.toString(Charsets.UTF_8).trimEnd('\u0000')
                        continue
                    }
                    'K' -> {
                        pendingLongLink = dataBytes!!.toString(Charsets.UTF_8).trimEnd('\u0000')
                        continue
                    }
                    'x' -> {
                        val pax = parsePaxHeaders(dataBytes!!.toString(Charsets.UTF_8))
                        pax["path"]?.let { pendingPaxPath = it }
                        pax["linkpath"]?.let { pendingPaxLink = it }
                        continue
                    }
                    'g' -> continue
                    '3', '4', '6' -> error("Device/FIFO entry forbidden in portable archive")
                }

                val fullName = (pendingPaxPath ?: pendingLongName ?: if (prefix.isNotEmpty()) "$prefix/$rawName" else rawName)
                    .removePrefix("./")
                val linkTarget = pendingPaxLink ?: pendingLongLink ?: rawLink
                pendingLongName = null
                pendingLongLink = null
                pendingPaxPath = null
                pendingPaxLink = null

                entries++
                require(entries <= MAX_ENTRIES) { "Too many archive entries" }
                if (fullName.isNotEmpty() && fullName != ".") {
                    val normalized = validateEntryName(fullName)
                    if (typeFlag == '1' || typeFlag == '2') {
                        validateTarLinkTarget(normalized, linkTarget, isHardLink = typeFlag == '1')
                    }
                }
            }
        }
        require(entries > 0) { "Empty tar.gz archive" }
    }

    internal fun extractZipSafe(archive: File, destDir: File) {
        destDir.mkdirs()
        val canonicalRoot = destDir.canonicalPath
        val prefix = if (canonicalRoot.endsWith(File.separator)) canonicalRoot else canonicalRoot + File.separator
        var entries = 0
        var totalBytes = 0L
        ZipInputStream(BufferedInputStream(FileInputStream(archive))).use { zip ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val entry = zip.nextEntry ?: break
                entries++
                require(entries <= MAX_ENTRIES) { "Too many archive entries" }
                val raw = entry.name.removePrefix("./")
                if (raw.isEmpty() || raw == ".") {
                    zip.closeEntry()
                    continue
                }
                val clean = validateEntryName(raw)
                val out = File(destDir, clean)
                val canonicalOut = out.canonicalPath
                require(canonicalOut.startsWith(prefix)) { "Zip entry escaped destination: $raw" }
                if (entry.isDirectory) {
                    out.mkdirs()
                } else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { output ->
                        while (true) {
                            val n = zip.read(buf)
                            if (n < 0) break
                            totalBytes += n
                            require(totalBytes <= MAX_UNCOMPRESSED_BYTES) { "Archive exceeds size limit" }
                            output.write(buf, 0, n)
                        }
                    }
                }
                zip.closeEntry()
            }
        }
        require(entries > 0) { "Empty zip archive" }
    }

    internal fun resolvePayloadRoot(stagingDir: File, os: PlatformOs): File {
        val topEntries = stagingDir.listFiles()?.filter { it.name != "__MACOSX" }.orEmpty()
        val candidate = if (topEntries.size == 1 && topEntries.first().isDirectory) topEntries.first() else stagingDir
        require(File(candidate, PortableDetector.MARKER_FILE_NAME).isFile) {
            "Portable archive missing ${PortableDetector.MARKER_FILE_NAME}"
        }
        when (os) {
            PlatformOs.Windows -> {
                require(File(candidate, "Yumi.exe").isFile) { "Windows portable archive missing Yumi.exe" }
                require(File(candidate, "service/yumi-service.exe").isFile) { "Windows portable archive missing service/yumi-service.exe" }
            }
            PlatformOs.Linux -> {
                require(File(candidate, "yumi").isFile) { "Linux portable archive missing yumi launcher" }
                require(File(candidate, "bin/Yumi").isFile) { "Linux portable archive missing bin/Yumi" }
            }
            PlatformOs.Mac -> {
                require(File(candidate, "Yumi.app/Contents/MacOS/Yumi").isFile) { "macOS portable archive missing Yumi.app" }
            }
        }
        return candidate
    }

    internal fun psSingleQuote(value: String): String = "'" + value.replace("'", "''") + "'"

    internal fun buildWindowsSwapScript(
        pid: Long,
        payloadDir: File,
        stagingDir: File,
        targetRoot: File,
        relaunch: Boolean,
    ): String {
        val entriesLiteral = windowsManagedEntries.joinToString(", ") { psSingleQuote(it) }
        val relaunchBlock = if (relaunch) {
            """
            |${'$'}exe = Join-Path ${'$'}targetRoot 'Yumi.exe'
            |if (Test-Path -LiteralPath ${'$'}exe) {
            |    Start-Process -FilePath ${'$'}exe -WorkingDirectory ${'$'}targetRoot | Out-Null
            |}
            """.trimMargin()
        } else {
            ""
        }
        return """
            |${'$'}ErrorActionPreference = 'Stop'
            |${'$'}targetPid = $pid
            |${'$'}payloadDir = ${psSingleQuote(payloadDir.absolutePath)}
            |${'$'}stagingDir = ${psSingleQuote(stagingDir.absolutePath)}
            |${'$'}targetRoot = ${psSingleQuote(targetRoot.absolutePath)}
            |${'$'}entries = @($entriesLiteral)
            |for (${'$'}i = 0; ${'$'}i -lt 90; ${'$'}i++) {
            |    if (-not (Get-Process -Id ${'$'}targetPid -ErrorAction SilentlyContinue)) { break }
            |    Start-Sleep -Milliseconds 500
            |}
            |Start-Sleep -Milliseconds 500
            |try {
            |    foreach (${'$'}entry in ${'$'}entries) {
            |        if (${'$'}entry -ieq 'data') { continue }
            |        ${'$'}src = Join-Path ${'$'}payloadDir ${'$'}entry
            |        if (-not (Test-Path -LiteralPath ${'$'}src)) { continue }
            |        ${'$'}dst = Join-Path ${'$'}targetRoot ${'$'}entry
            |        for (${'$'}attempt = 0; ${'$'}attempt -lt 20; ${'$'}attempt++) {
            |            try {
            |                if (Test-Path -LiteralPath ${'$'}dst) {
            |                    Remove-Item -LiteralPath ${'$'}dst -Recurse -Force
            |                }
            |                Move-Item -LiteralPath ${'$'}src -Destination ${'$'}dst -Force
            |                break
            |            } catch {
            |                if (${'$'}attempt -eq 19) { throw }
            |                Start-Sleep -Milliseconds 300
            |            }
            |        }
            |    }
            |    $relaunchBlock
            |} finally {
            |    Remove-Item -LiteralPath ${'$'}stagingDir -Recurse -Force -ErrorAction SilentlyContinue
            |    Remove-Item -LiteralPath ${'$'}PSCommandPath -Force -ErrorAction SilentlyContinue
            |}
        """.trimMargin() + "\n"
    }

    internal fun buildUnixSwapScript(
        os: PlatformOs,
        pid: Long,
        payloadDir: File,
        stagingDir: File,
        targetRoot: File,
        scriptPath: File,
        relaunch: Boolean,
    ): String = buildUnixSwapScript(
        os = os,
        pid = pid,
        payloadPath = payloadDir.absolutePath,
        stagingPath = stagingDir.absolutePath,
        targetPath = targetRoot.absolutePath,
        scriptPath = scriptPath.absolutePath,
        relaunch = relaunch,
    )

    internal fun buildUnixSwapScript(
        os: PlatformOs,
        pid: Long,
        payloadPath: String,
        stagingPath: String,
        targetPath: String,
        scriptPath: String,
        relaunch: Boolean,
    ): String {
        val entries = managedEntries(os).joinToString(" ") { DesktopPlatform.shellQuote(it) }
        val postCopy = if (os == PlatformOs.Linux) {
            """
            |chmod +x "${'$'}target/yumi" "${'$'}target/bin/Yumi" 2>/dev/null || true
            |[ -f "${'$'}target/lib/app/resources/service/yumi-service" ] && chmod +x "${'$'}target/lib/app/resources/service/yumi-service" 2>/dev/null || true
            """.trimMargin()
        } else {
            ""
        }
        val relaunchCmd = when {
            !relaunch -> ""
            os == PlatformOs.Mac -> """open -n "${'$'}target/Yumi.app" >/dev/null 2>&1 </dev/null &"""
            else -> """"${'$'}target/yumi" >/dev/null 2>&1 </dev/null &"""
        }
        return """
            |#!/bin/sh
            |set -eu
            |payload=${DesktopPlatform.shellQuote(payloadPath)}
            |staging=${DesktopPlatform.shellQuote(stagingPath)}
            |target=${DesktopPlatform.shellQuote(targetPath)}
            |self=${DesktopPlatform.shellQuote(scriptPath)}
            |trap 'rm -rf "${'$'}staging" "${'$'}self"' EXIT
            |i=0
            |while kill -0 $pid 2>/dev/null && [ "${'$'}i" -lt 90 ]; do
            |    sleep 0.5
            |    i=${'$'}((i + 1))
            |done
            |sleep 0.3
            |for entry in $entries; do
            |    [ "${'$'}entry" = "data" ] && continue
            |    src="${'$'}payload/${'$'}entry"
            |    dst="${'$'}target/${'$'}entry"
            |    [ -e "${'$'}src" ] || continue
            |    rm -rf -- "${'$'}dst"
            |    mv -- "${'$'}src" "${'$'}dst" 2>/dev/null || { cp -Rp -- "${'$'}src" "${'$'}dst" && rm -rf -- "${'$'}src"; }
            |done
            |$postCopy
            |$relaunchCmd
        """.trimMargin() + "\n"
    }

    internal fun writeWindowsSwapScript(scriptFile: File, content: String) {
        // Windows PowerShell 5.1 decodes BOM-less .ps1 files using the legacy ANSI codepage,
        // corrupting non-ASCII paths (e.g. Cyrillic usernames). Always emit UTF-8 with BOM.
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        scriptFile.outputStream().use { out ->
            out.write(bom)
            out.write(content.toByteArray(Charsets.UTF_8))
        }
    }

    fun installPortableUpdate(
        archive: File,
        expectedSha256: String,
        relaunch: Boolean,
        env: PortableEnvironment = DesktopPlatform.portableEnvironment(),
        os: PlatformOs = PortableDetector.currentOs(),
    ): Boolean {
        if (!env.canSelfUpdate) return false
        val targetRoot = env.rootDirectory ?: return false
        val dataDir = env.dataDirectory ?: return false
        if (!archive.isFile || !isPortableArchiveForOs(archive, os)) return false
        val stagingParent = File(dataDir, "updates").apply { mkdirs() }
        val stagingDir = File(stagingParent, ".staging-${UUID.randomUUID()}")
        var launched = false
        return try {
            val payloadDir = when (os) {
                PlatformOs.Windows -> {
                    var extracted: File? = null
                    val verified = DesktopPlatform.withLockedWindowsUpdateFile(archive, expectedSha256) {
                        extractZipSafe(archive, stagingDir)
                        extracted = resolvePayloadRoot(stagingDir, os)
                        true
                    }
                    val found = extracted
                    if (!verified || found == null) return false
                    found
                }
                PlatformOs.Linux, PlatformOs.Mac -> {
                    stagingDir.mkdirs()
                    setPrivatePosixDir(stagingDir)
                    val stagedArchive = File(stagingDir, archive.name)
                    Files.copy(archive.toPath(), stagedArchive.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    if (expectedSha256.isNotBlank()) {
                        val actual = sha256File(stagedArchive)
                        if (!actual.equals(expectedSha256, ignoreCase = true)) return false
                    }
                    val extractDir = File(stagingDir, "extract").apply { mkdirs() }
                    if (os == PlatformOs.Linux) {
                        validateTarGzArchive(stagedArchive)
                        val proc = ProcessBuilder("tar", "-xzf", stagedArchive.absolutePath, "-C", extractDir.absolutePath, "--no-same-owner")
                            .redirectErrorStream(true).start()
                        if (!proc.waitFor(2, TimeUnit.MINUTES) || proc.exitValue() != 0) return false
                    } else {
                        validateZipArchive(stagedArchive)
                        val proc = ProcessBuilder("ditto", "-x", "-k", stagedArchive.absolutePath, extractDir.absolutePath)
                            .redirectErrorStream(true).start()
                        if (!proc.waitFor(2, TimeUnit.MINUTES) || proc.exitValue() != 0) return false
                    }
                    stagedArchive.delete()
                    resolvePayloadRoot(extractDir, os)
                }
            }
            val pid = ProcessHandle.current().pid()
            when (os) {
                PlatformOs.Windows -> {
                    val script = Files.createTempFile("yumi-portable-update-", ".ps1").toFile()
                    writeWindowsSwapScript(script, buildWindowsSwapScript(pid, payloadDir, stagingDir, targetRoot, relaunch))
                    val ps = File(System.getenv("SystemRoot") ?: "C:\\Windows", "System32\\WindowsPowerShell\\v1.0\\powershell.exe")
                        .takeIf { it.isFile }?.absolutePath ?: "powershell.exe"
                    ProcessBuilder(ps, "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-WindowStyle", "Hidden", "-File", script.absolutePath)
                        .start()
                    launched = true
                    true
                }
                PlatformOs.Linux, PlatformOs.Mac -> {
                    val script = Files.createTempFile("yumi-portable-update-", ".sh").toFile()
                    script.writeText(buildUnixSwapScript(os, pid, payloadDir, stagingDir, targetRoot, script, relaunch), Charsets.UTF_8)
                    runCatching { script.setExecutable(true, true) }
                    ProcessBuilder("sh", "-c", "nohup sh ${DesktopPlatform.shellQuote(script.absolutePath)} >/dev/null 2>&1 </dev/null &")
                        .start()
                    launched = true
                    true
                }
            }
        } catch (_: Exception) {
            false
        } finally {
            if (!launched) {
                stagingDir.deleteRecursively()
            }
        }
    }

    private fun setPrivatePosixDir(dir: File) {
        runCatching {
            val path = dir.toPath()
            if (Files.getFileStore(path).supportsFileAttributeView(PosixFileAttributeView::class.java)) {
                Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rwx------"))
            }
        }
    }

    private fun sha256File(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun readExactOrEof(input: InputStream, dest: ByteArray): Int {
        var offset = 0
        while (offset < dest.size) {
            val n = input.read(dest, offset, dest.size - offset)
            if (n < 0) return offset
            offset += n
        }
        return offset
    }

    private fun skipFully(input: InputStream, count: Long) {
        var remaining = count
        val buf = ByteArray(16 * 1024)
        while (remaining > 0) {
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, want)
            require(n > 0) { "Unexpected EOF in tar entry" }
            remaining -= n
        }
    }

    private fun skipTarPadding(input: InputStream, size: Long) {
        val rem = (size % 512L).toInt()
        if (rem != 0) skipFully(input, (512 - rem).toLong())
    }

    private fun readTarString(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val max = offset + length
        while (end < max && header[end] != 0.toByte()) end++
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    private fun parseTarSize(header: ByteArray, offset: Int, length: Int): Long {
        if ((header[offset].toInt() and 0x80) != 0) {
            var value = 0L
            for (i in offset + 1 until offset + length) {
                value = (value shl 8) or (header[i].toLong() and 0xFFL)
            }
            return value
        }
        val text = readTarString(header, offset, length).trim()
        if (text.isEmpty()) return 0L
        return text.toLong(8)
    }

    private fun parsePaxHeaders(text: String): Map<String, String> {
        val result = mutableMapOf<String, String>()
        var idx = 0
        while (idx < text.length) {
            val space = text.indexOf(' ', idx)
            if (space <= idx) break
            val len = text.substring(idx, space).toIntOrNull() ?: break
            if (len <= 0 || idx + len > text.length) break
            val record = text.substring(space + 1, idx + len).trimEnd('\n')
            val eq = record.indexOf('=')
            if (eq > 0) result[record.substring(0, eq)] = record.substring(eq + 1)
            idx += len
        }
        return result
    }
}
