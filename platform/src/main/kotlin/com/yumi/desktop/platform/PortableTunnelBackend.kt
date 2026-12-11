package com.yumi.desktop.platform

import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.platform.win32.Shell32
import com.sun.jna.platform.win32.ShellAPI
import com.sun.jna.platform.win32.WinUser
import com.yumi.desktop.model.ProbeResultItem
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import java.io.File
import java.io.RandomAccessFile
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFileAttributeView
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

enum class PortableHelperStartOutcome {
    AlreadyRunning,
    StartedTun,
    StartedProxyFallback,
    MissingService,
    Failed,
}

internal enum class ElevatedStartResult {
    Started,
    Declined,
    Failed,
}

/**
 * Ephemeral portable service controller and [TunnelBackend].
 *
 * Keeps portable instances isolated from any installed OS service:
 * - Never registers a Windows SCM service, Linux systemd unit, or macOS launchd plist.
 * - Uses per-session pipe / socket endpoints and stores service state under `<portableData>/service`.
 * - Launches elevated TUN on demand on first Connect; falls back cleanly to unprivileged
 *   `yumi-service --portable --proxy` (System Proxy / local proxy mode) when elevation is declined or unavailable.
 */
class PortableTunnelBackend(
    val portable: PortableEnvironment,
    private val os: PlatformOs = PortableDetector.currentOs(),
    private val serviceExeProvider: () -> File? = { DesktopPlatform.serviceExecutable() },
    private val ownerProvider: (File) -> String? = { DesktopPlatform.currentUserOwner(it) },
    private val elevatedCheck: () -> Boolean = { DesktopPlatform.isProcessElevated() },
    private val disconnectedGeoUpdater: ((File, File) -> String?)? = null,
    private val macElevatedRunner: (String) -> ServiceRepair = { DesktopPlatform.elevatedRunMac(it) },
    private val unprivilegedProxyStarter: (suspend (File, String, File, Long) -> Boolean)? = null,
) : StreamingProbeBackend {
    private val lifecycleLock = Mutex()
    private val random = SecureRandom()
    private val geoUpdateRunning = AtomicBoolean(false)

    @Volatile private var activeBackend: TunnelBackend? = null
    @Volatile private var helperProcess: Process? = null
    @Volatile private var geoUpdateProcess: Process? = null
    @Volatile private var geoUpdateError: String? = null
    @Volatile private var tempSocketDir: File? = null
    @Volatile private var currentSocketPath: Path? = null
    @Volatile private var cachedOwnerExePath: String? = null
    @Volatile private var cachedOwner: String? = null
    @Volatile var activeMode: String = ""
        private set
    @Volatile var elevationDeclinedThisSession: Boolean = false
        private set

    fun serviceStateDirectory(): File = File(requireNotNull(portable.dataDirectory), "service")

    override suspend fun request(request: ServiceRequest): ServiceStatus {
        val exe = serviceExeProvider()
        if (exe == null) {
            return ServiceStatus(state = "unavailable", error = "service_missing", mode = "portable")
        }
        val current = activeBackend
        if (current == null) {
            return when (request.command) {
                "status" -> idleStatus()
                "disconnect", "shutdown", "adapters" -> idleStatus()
                "logs" -> idleStatus().copy(logs = withContext(Dispatchers.IO) { readPortableJournalTail() })
                // Leave probeResults null while idle so DesktopModel falls back to unprivileged `yumi-service --probe`
                // without prompting for UAC elevation just to ping servers.
                "probe" -> idleStatus()
                "geo_update" -> {
                    startDisconnectedGeoUpdate(exe)
                    idleStatus()
                }
                "connect" -> {
                    val outcome = ensureStarted()
                    val started = activeBackend
                    if (started == null || outcome == PortableHelperStartOutcome.Failed || outcome == PortableHelperStartOutcome.MissingService) {
                        ServiceStatus(state = "unavailable", error = "service_unavailable", mode = "portable")
                    } else {
                        started.request(request)
                    }
                }
                else -> idleStatus()
            }
        }
        val reply = current.request(request)
        if (reply.state == "unavailable" && helperProcess?.isAlive == false) {
            lifecycleLock.withLock {
                if (activeBackend === current) {
                    activeBackend = null
                    helperProcess = null
                    activeMode = ""
                }
            }
            if (request.command == "status") return idleStatus()
        }
        return reply
    }

    override suspend fun probeStream(
        request: ServiceRequest,
        onItem: (ProbeResultItem) -> Unit,
    ): ServiceStatus {
        val exe = serviceExeProvider()
        if (exe == null) {
            return ServiceStatus(state = "unavailable", error = "service_missing", mode = "portable")
        }
        val current = activeBackend ?: return idleStatus()
        if (current !is StreamingProbeBackend) {
            return ServiceStatus(state = "failed", error = "unknown_command", mode = "portable")
        }
        val reply = current.probeStream(request, onItem)
        if (reply.state == "unavailable" && helperProcess?.isAlive == false) {
            lifecycleLock.withLock {
                if (activeBackend === current) {
                    activeBackend = null
                    helperProcess = null
                    activeMode = ""
                }
            }
        }
        return reply
    }

    /** Starts the ephemeral portable helper if not yet running; returns how it started so UI can explain proxy fallback. */
    suspend fun ensureStarted(): PortableHelperStartOutcome = lifecycleLock.withLock {
        val existing = activeBackend
        if (existing != null) {
            val ping = existing.request(ServiceRequest(command = "status"))
            if (ping.state != "unavailable") return@withLock PortableHelperStartOutcome.AlreadyRunning
            cleanupLocked()
        }
        val exe = serviceExeProvider() ?: return@withLock PortableHelperStartOutcome.MissingService
        val exePath = exe.absolutePath
        val owner = if (cachedOwnerExePath == exePath && cachedOwner != null) {
            cachedOwner
        } else {
            withContext(Dispatchers.IO) { ownerProvider(exe) }?.also {
                cachedOwnerExePath = exePath
                cachedOwner = it
            }
        } ?: return@withLock PortableHelperStartOutcome.Failed
        val stateDir = serviceStateDirectory().apply { mkdirs() }
        val parentPid = ProcessHandle.current().pid()

        // 1. Try elevated TUN unless the user explicitly declined elevation in this session.
        // Technical launch failures (e.g. ServiceRepair.Unavailable) fall back for this connect
        // without locking out future elevation attempts for the entire session.
        if (!elevationDeclinedThisSession) {
            when (startElevatedTunLocked(exe, owner, stateDir, parentPid)) {
                ElevatedStartResult.Started -> {
                    activeMode = "tun"
                    return@withLock PortableHelperStartOutcome.StartedTun
                }
                ElevatedStartResult.Declined -> elevationDeclinedThisSession = true
                ElevatedStartResult.Failed -> Unit
            }
        }

        // 2. Graceful non-admin fallback: unprivileged proxy mode (--portable --proxy).
        val proxyStarted = unprivilegedProxyStarter?.invoke(exe, owner, stateDir, parentPid)
            ?: startUnprivilegedProxyLocked(exe, owner, stateDir, parentPid)
        if (proxyStarted) {
            activeMode = "proxy"
            return@withLock PortableHelperStartOutcome.StartedProxyFallback
        }
        PortableHelperStartOutcome.Failed
    }

    suspend fun shutdown() = lifecycleLock.withLock {
        val current = activeBackend
        if (current != null) {
            runCatching { current.request(ServiceRequest(command = "shutdown")) }
        }
        cleanupLocked()
    }

    private fun startDisconnectedGeoUpdate(exe: File) {
        if (!geoUpdateRunning.compareAndSet(false, true)) return
        geoUpdateError = null
        val stateDir = serviceStateDirectory().apply { mkdirs() }
        thread(isDaemon = true, name = "yumi-portable-geo-update") {
            try {
                val error = if (disconnectedGeoUpdater != null) {
                    disconnectedGeoUpdater.invoke(exe, stateDir)
                } else {
                    runOneShotPortableGeoUpdate(exe, stateDir)
                }
                geoUpdateError = error?.takeIf { it.isNotBlank() }
            } catch (error: Exception) {
                geoUpdateError = error.message?.takeIf { it.isNotBlank() } ?: "geo_update_failed"
            } finally {
                geoUpdateProcess = null
                geoUpdateRunning.set(false)
            }
        }
    }

    private fun runOneShotPortableGeoUpdate(exe: File, stateDir: File): String? {
        val proc = ProcessBuilder(
            exe.absolutePath,
            "--portable",
            "--geo-update",
            "--state-dir", stateDir.absolutePath,
        ).redirectErrorStream(true).start()
        geoUpdateProcess = proc
        val output = runCatching { proc.inputStream.bufferedReader().use { it.readText().trim() } }.getOrDefault("")
        val finished = proc.waitFor(10, TimeUnit.MINUTES)
        if (!finished) {
            proc.destroyForcibly()
            return "geo update timed out"
        }
        return if (proc.exitValue() == 0) null else output.ifBlank { "geo update failed (${proc.exitValue()})" }
    }

    private fun readPortableJournalTail(maxBytes: Int = 64 * 1024): String = runCatching {
        val logPath = File(serviceStateDirectory(), "worker.log").toPath()
        if (!Files.exists(logPath) || Files.isSymbolicLink(logPath) || !Files.isRegularFile(logPath)) return ""
        val size = Files.size(logPath)
        if (size <= 0L) return ""
        val truncated = size > maxBytes
        val offset = if (truncated) size - maxBytes else 0L
        val length = (size - offset).toInt()
        val buf = ByteArray(length)
        RandomAccessFile(logPath.toFile(), "r").use { raf ->
            if (offset > 0L) raf.seek(offset)
            raf.readFully(buf)
        }
        val start = if (truncated) {
            val nl = buf.indexOf('\n'.code.toByte())
            if (nl >= 0 && nl + 1 < buf.size) nl + 1 else 0
        } else 0
        String(buf, start, buf.size - start, Charsets.UTF_8)
    }.getOrDefault("")

    private fun idleStatus(): ServiceStatus {
        val geoDir = File(serviceStateDirectory(), "geo")
        val geoip = File(geoDir, "geoip.dat")
        val geosite = File(geoDir, "geosite.dat")
        val geoReady = geoip.isFile && geoip.length() >= 100_000L && geosite.isFile && geosite.length() >= 100_000L
        val geoBytes = if (geoReady) geoip.length() + geosite.length() else 0L
        val geoUpdated = if (geoReady) maxOf(geoip.lastModified(), geosite.lastModified()) else 0L
        return ServiceStatus(
            state = "disconnected",
            mode = "portable",
            geoReady = geoReady,
            geoUpdating = geoUpdateRunning.get(),
            geoBytes = geoBytes,
            geoUpdatedAt = geoUpdated,
            geoError = geoUpdateError,
        )
    }

    private suspend fun startElevatedTunLocked(
        exe: File,
        owner: String,
        stateDir: File,
        parentPid: Long,
    ): ElevatedStartResult {
        val sessionId = randomHex(16)
        return when (os) {
            PlatformOs.Windows -> {
                val pipeName = "\\\\.\\pipe\\YumiPortable-$sessionId"
                val backend = WindowsTunnelBackend(
                    pipeName = pipeName,
                    timeoutMillis = 15_000L,
                    expectedOwnerSids = setOf(DesktopPlatform.LOCAL_SYSTEM_SID, DesktopPlatform.BUILTIN_ADMINISTRATORS_SID),
                )
                val alreadyAdmin = withContext(Dispatchers.IO) { elevatedCheck() }
                if (alreadyAdmin) {
                    val proc = runCatching {
                        ProcessBuilder(
                            exe.absolutePath,
                            "--portable",
                            "--owner", owner,
                            "--state-dir", stateDir.absolutePath,
                            "--pipe", pipeName,
                            "--parent-pid", parentPid.toString(),
                        ).start()
                    }.getOrNull() ?: return ElevatedStartResult.Failed
                    helperProcess = proc
                    activeBackend = backend
                    if (awaitHelperReady(backend, proc)) return ElevatedStartResult.Started
                    cleanupLocked()
                    ElevatedStartResult.Failed
                } else {
                    val params = buildWindowsPortableArgs(owner, stateDir, pipeName, parentPid, proxy = false)
                    val launch = withContext(Dispatchers.IO) { launchWindowsElevated(exe, params) }
                    if (launch != ServiceRepair.Done) {
                        return if (launch == ServiceRepair.Declined) ElevatedStartResult.Declined else ElevatedStartResult.Failed
                    }
                    activeBackend = backend
                    if (awaitHelperReady(backend, null)) return ElevatedStartResult.Started
                    cleanupLocked()
                    ElevatedStartResult.Failed
                }
            }
            PlatformOs.Linux -> {
                val (socketPath, tempDir) = allocateUnixSocketPath(sessionId)
                tempSocketDir = tempDir
                currentSocketPath = socketPath
                val backend = UnixTunnelBackend(socketPath)
                val args = listOf(
                    exe.absolutePath,
                    "--portable",
                    "--owner", owner,
                    "--state-dir", stateDir.absolutePath,
                    "--socket", socketPath.toString(),
                    "--parent-pid", parentPid.toString(),
                )
                val alreadyRoot = withContext(Dispatchers.IO) { elevatedCheck() }
                val cmd = if (alreadyRoot) args else listOf("pkexec") + args
                val proc = runCatching { ProcessBuilder(cmd).redirectErrorStream(true).start() }.getOrNull()
                if (proc == null) {
                    cleanupLocked()
                    return ElevatedStartResult.Failed
                }
                helperProcess = proc
                activeBackend = backend
                if (awaitHelperReady(backend, proc, maxAttempts = 60)) return ElevatedStartResult.Started
                val declined = !alreadyRoot && !proc.isAlive && runCatching { proc.exitValue() == 126 }.getOrDefault(false)
                cleanupLocked()
                if (declined) ElevatedStartResult.Declined else ElevatedStartResult.Failed
            }
            PlatformOs.Mac -> {
                val (socketPath, tempDir) = allocateUnixSocketPath(sessionId)
                tempSocketDir = tempDir
                currentSocketPath = socketPath
                val backend = UnixTunnelBackend(socketPath)
                val alreadyRoot = withContext(Dispatchers.IO) { elevatedCheck() }
                if (alreadyRoot) {
                    val logFile = File(stateDir, ELEVATED_LAUNCH_LOG_NAME)
                    val proc = runCatching {
                        ProcessBuilder(
                            exe.absolutePath,
                            "--portable",
                            "--owner", owner,
                            "--state-dir", stateDir.absolutePath,
                            "--socket", socketPath.toString(),
                            "--parent-pid", parentPid.toString(),
                        )
                            .redirectErrorStream(true)
                            .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
                            .start()
                    }.getOrNull()
                    if (proc == null) {
                        appendElevatedLaunchLog(stateDir, "failed to launch portable helper directly as root")
                        cleanupLocked()
                        return ElevatedStartResult.Failed
                    }
                    helperProcess = proc
                    activeBackend = backend
                    if (awaitHelperReady(backend, proc)) return ElevatedStartResult.Started
                    appendElevatedLaunchLog(stateDir, "portable helper launched as root did not open socket in time")
                    cleanupLocked()
                    ElevatedStartResult.Failed
                } else {
                    val shellCmd = buildMacPortableElevateShellCommand(exe, owner, stateDir, socketPath, parentPid)
                    val repair = withContext(Dispatchers.IO) { macElevatedRunner(shellCmd) }
                    if (repair != ServiceRepair.Done) {
                        if (repair == ServiceRepair.Unavailable) {
                            appendElevatedLaunchLog(
                                stateDir,
                                DesktopPlatform.lastElevationError() ?: "elevated macOS portable launch failed",
                            )
                        }
                        cleanupLocked()
                        return if (repair == ServiceRepair.Declined) ElevatedStartResult.Declined else ElevatedStartResult.Failed
                    }
                    activeBackend = backend
                    if (awaitHelperReady(backend, null)) return ElevatedStartResult.Started
                    appendElevatedLaunchLog(stateDir, "elevated macOS portable helper did not open socket in time")
                    cleanupLocked()
                    ElevatedStartResult.Failed
                }
            }
        }
    }

    private fun appendElevatedLaunchLog(stateDir: File, line: String) {
        runCatching {
            stateDir.mkdirs()
            val logFile = File(stateDir, ELEVATED_LAUNCH_LOG_NAME)
            val stamp = java.time.Instant.now().toString()
            logFile.appendText("[$stamp] $line\n", Charsets.UTF_8)
        }
    }

    private suspend fun startUnprivilegedProxyLocked(exe: File, owner: String, stateDir: File, parentPid: Long): Boolean {
        val sessionId = randomHex(16)
        return when (os) {
            PlatformOs.Windows -> {
                val pipeName = "\\\\.\\pipe\\YumiPortable-$sessionId"
                val backend = WindowsTunnelBackend(
                    pipeName = pipeName,
                    timeoutMillis = 15_000L,
                    expectedOwnerSids = setOf(owner),
                )
                val proc = runCatching {
                    ProcessBuilder(
                        exe.absolutePath,
                        "--portable",
                        "--proxy",
                        "--owner", owner,
                        "--state-dir", stateDir.absolutePath,
                        "--pipe", pipeName,
                        "--parent-pid", parentPid.toString(),
                    ).start()
                }.getOrNull() ?: return false
                helperProcess = proc
                activeBackend = backend
                if (awaitHelperReady(backend, proc)) return true
                cleanupLocked()
                false
            }
            PlatformOs.Linux, PlatformOs.Mac -> {
                val (socketPath, tempDir) = allocateUnixSocketPath(sessionId)
                tempSocketDir = tempDir
                currentSocketPath = socketPath
                val backend = UnixTunnelBackend(socketPath)
                val proc = runCatching {
                    ProcessBuilder(
                        exe.absolutePath,
                        "--portable",
                        "--proxy",
                        "--owner", owner,
                        "--state-dir", stateDir.absolutePath,
                        "--socket", socketPath.toString(),
                        "--parent-pid", parentPid.toString(),
                    ).start()
                }.getOrNull()
                if (proc == null) {
                    cleanupLocked()
                    return false
                }
                helperProcess = proc
                activeBackend = backend
                if (awaitHelperReady(backend, proc)) return true
                cleanupLocked()
                false
            }
        }
    }

    private suspend fun awaitHelperReady(backend: TunnelBackend, proc: Process?, maxAttempts: Int = 40): Boolean {
        val budgetMillis = maxAttempts.coerceAtLeast(1) * 250L
        var waitedMillis = 0L
        var attempt = 0
        while (waitedMillis < budgetMillis) {
            if (proc != null && !proc.isAlive) return false
            val reply = backend.request(ServiceRequest(command = "status"))
            if (reply.state != "unavailable") return true
            val step = when {
                attempt < 10 -> 30L
                attempt < 20 -> 60L
                else -> 120L
            }
            attempt++
            val sleepMs = minOf(step, budgetMillis - waitedMillis)
            if (sleepMs <= 0L) break
            delay(sleepMs)
            waitedMillis += sleepMs
        }
        return false
    }

    internal fun allocateUnixSocketPath(sessionId: String): Pair<Path, File?> {
        val runDir = File(requireNotNull(portable.dataDirectory), "run")
        val candidate = File(runDir, "t-$sessionId.sock").toPath()
        if (candidate.toString().toByteArray(Charsets.UTF_8).size <= 96 && supportsUnixSockets(runDir)) {
            runCatching { Files.setPosixFilePermissions(runDir.toPath(), PosixFilePermissions.fromString("rwx------")) }
            return candidate to null
        }
        // Fallback for deep paths (>96B SUN_LEN) or non-socket USB drives (FAT32/exFAT):
        // always inside a private 0700 directory, never a bare /tmp/*.sock file.
        val privateDir = Files.createTempDirectory("yumi-p-").toFile()
        runCatching { Files.setPosixFilePermissions(privateDir.toPath(), PosixFilePermissions.fromString("rwx------")) }
        return File(privateDir, "t.sock").toPath() to privateDir
    }

    private fun supportsUnixSockets(dir: File): Boolean = runCatching {
        if (!dir.exists() && !dir.mkdirs()) return@runCatching false
        val fsType = Files.getFileStore(dir.toPath()).type().lowercase()
        if (fsType in setOf("vfat", "msdos", "fat", "fat32", "exfat", "ntfs", "fuseblk", "cifs", "smb", "smbfs")) {
            return@runCatching false
        }
        val probe = File(dir, ".sock-probe-${randomHex(4)}").toPath()
        try {
            ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { channel ->
                channel.bind(UnixDomainSocketAddress.of(probe))
            }
            true
        } finally {
            Files.deleteIfExists(probe)
        }
    }.getOrDefault(false)

    private fun cleanupLocked() {
        val geoProc = geoUpdateProcess
        geoUpdateProcess = null
        if (geoProc != null) {
            runCatching {
                geoProc.destroy()
                if (!geoProc.waitFor(1, TimeUnit.SECONDS)) geoProc.destroyForcibly()
            }
        }
        val proc = helperProcess
        helperProcess = null
        activeBackend = null
        activeMode = ""
        if (proc != null) {
            runCatching {
                if (!proc.waitFor(2, TimeUnit.SECONDS)) {
                    proc.destroy()
                    if (!proc.waitFor(1, TimeUnit.SECONDS)) proc.destroyForcibly()
                }
            }
        }
        currentSocketPath?.let { runCatching { Files.deleteIfExists(it) } }
        currentSocketPath = null
        tempSocketDir?.let { runCatching { it.deleteRecursively() } }
        tempSocketDir = null
    }

    private fun randomHex(bytes: Int): String {
        val data = ByteArray(bytes)
        random.nextBytes(data)
        return data.joinToString("") { "%02x".format(it) }
    }

    private fun launchWindowsElevated(exe: File, params: String): ServiceRepair = runCatching {
        val request = ShellAPI.SHELLEXECUTEINFO()
        request.lpVerb = "runas"
        request.lpFile = exe.absolutePath
        request.lpParameters = params
        request.nShow = WinUser.SW_HIDE
        request.fMask = 0x00000040 // SEE_MASK_NOCLOSEPROCESS
        if (!Shell32.INSTANCE.ShellExecuteEx(request)) {
            return if (Kernel32.INSTANCE.GetLastError() == 1223 /* ERROR_CANCELLED */) {
                ServiceRepair.Declined
            } else {
                ServiceRepair.Unavailable
            }
        }
        request.hProcess?.let { Kernel32.INSTANCE.CloseHandle(it) }
        ServiceRepair.Done
    }.getOrDefault(ServiceRepair.Unavailable)

    companion object {
        internal const val ELEVATED_LAUNCH_LOG_NAME = "elevated-launch.log"
        internal fun windowsQuoteArg(value: String): String {
            if (value.isEmpty()) return "\"\""
            if (value.none { it == ' ' || it == '\t' || it == '"' }) return value
            val sb = StringBuilder("\"")
            var backslashes = 0
            for (ch in value) {
                when (ch) {
                    '\\' -> backslashes++
                    '"' -> {
                        repeat(backslashes * 2 + 1) { sb.append('\\') }
                        sb.append('"')
                        backslashes = 0
                    }
                    else -> {
                        repeat(backslashes) { sb.append('\\') }
                        backslashes = 0
                        sb.append(ch)
                    }
                }
            }
            repeat(backslashes * 2) { sb.append('\\') }
            sb.append('"')
            return sb.toString()
        }

        internal fun buildWindowsPortableArgs(
            owner: String,
            stateDir: File,
            pipeName: String,
            parentPid: Long,
            proxy: Boolean,
        ): String = buildList {
            add("--portable")
            if (proxy) add("--proxy")
            add("--owner"); add(windowsQuoteArg(owner))
            add("--state-dir"); add(windowsQuoteArg(stateDir.absolutePath))
            add("--pipe"); add(windowsQuoteArg(pipeName))
            add("--parent-pid"); add(parentPid.toString())
        }.joinToString(" ")

        internal fun buildMacPortableElevateShellCommand(
            exe: File,
            owner: String,
            stateDir: File,
            socketPath: Path,
            parentPid: Long,
        ): String = buildMacPortableElevateShellCommand(
            exePath = exe.absolutePath,
            owner = owner,
            stateDirPath = stateDir.absolutePath,
            socketPath = socketPath.toString(),
            parentPid = parentPid,
        )

        internal fun buildMacPortableElevateShellCommand(
            exePath: String,
            owner: String,
            stateDirPath: String,
            socketPath: String,
            parentPid: Long,
        ): String {
            val q = DesktopPlatform::shellQuote
            val logPath = stateDirPath.trimEnd('/') + "/$ELEVATED_LAUNCH_LOG_NAME"
            val cmd = listOf(
                q(exePath),
                "--portable",
                "--owner", q(owner),
                "--state-dir", q(stateDirPath),
                "--socket", q(socketPath),
                "--parent-pid", parentPid.toString(),
            ).joinToString(" ")
            return "mkdir -p ${q(stateDirPath)} && nohup $cmd >>${q(logPath)} 2>&1 </dev/null & exit 0"
        }
    }
}
