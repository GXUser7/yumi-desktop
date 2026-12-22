package com.yumi.desktop

import com.mydrop.vpn.core.model.*
import com.mydrop.vpn.core.net.sanitizeBillingUrl
import com.mydrop.vpn.core.net.sanitizePortalUrl
import com.mydrop.vpn.core.parse.*
import com.mydrop.vpn.core.xray.XrayConfigFactory
import com.mydrop.vpn.data.*
import com.mydrop.vpn.pairing.*
import com.mydrop.vpn.shared.R
import com.yumi.desktop.model.*
import com.yumi.desktop.platform.*
import com.yumi.desktop.update.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

enum class ConnectionHealth { Unchecked, Checking, Reachable, Unreachable }

class DesktopModel(
    val backend: TunnelBackend = WindowsTunnelBackend(),
    val directory: File = DesktopPlatform.dataDirectory(),
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
    private val measureLatency: (suspend (ProxyNode, PingMode) -> LatencyResult)? = null,
    private val checkTunnel: suspend (ProbeEndpoint) -> Boolean = DefaultCheckTunnel,
    private val serviceInstaller: (suspend () -> ServiceRepair)? =
        if (backend is UnixTunnelBackend && DesktopPlatform.serviceExecutable() != null) ({ DesktopPlatform.repairService() }) else null,
    val portable: PortableEnvironment = DesktopPlatform.portableEnvironment(),
    private val settingsApplyDebounceMillis: Long = DEFAULT_SETTINGS_DEBOUNCE_MILLIS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sweepBudgetMillis: Long = AUTO_SELECT_SWEEP_BUDGET_MILLIS,
    private val fetchSubscription: (suspend (Subscription) -> SubscriptionUpdate)? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    val isPortable get() = portable.enabled
    val canInstallService get() = serviceInstaller != null
    val serviceInstalling = MutableStateFlow(false)
    val message = MutableStateFlow<String?>(null)
    val settings = SettingsRepository(directory, scope)
    val profiles = ProfileRepository(directory, scope)
    private val connection = JsonStore(File(directory, "active-connection.json"), ActiveConnection.serializer(), ActiveConnection(), scope)
    val activeNode = MutableStateFlow<ProxyNode?>(null)
    val activeLatency = MutableStateFlow<LatencyResult?>(null)
    val serverQuery = MutableStateFlow("")
    val serverSourceFilter = MutableStateFlow<String?>(null)
    val serverAutoOnly = MutableStateFlow(false)
    val serverGroupByCountry = MutableStateFlow(false)
    @Volatile private var requestedNode: ProxyNode? = null
    val desktop = JsonStore(File(directory, "desktop.json"), DesktopSettings.serializer(), DesktopSettings(), scope)
    val updates = DesktopUpdater(
        scope,
        GitHubUpdates(File(directory, "updates"), HttpsUpdateTransport(AppVersion), portable = portable.enabled),
        desktop.state,
        AppVersion,
        installed = if (portable.enabled) portable.canSelfUpdate else DesktopPlatform.installedDirectory() != null,
        automatic = backend !is DemoBackend && !portable.isReadOnly && (System.getProperty("jpackage.app-path") != null || portable.enabled),
        portable = portable.enabled,
        readOnlyPortable = portable.isReadOnly,
    )
    val strings = Strings { settings.value.language }
    val logs = LogRepository(strings, logFile = if (backend !is DemoBackend) File(directory, "app.log") else null)
    val status = MutableStateFlow(ServiceStatus(state = "unavailable"))
    /** Status without 1 Hz byte/second-resolution ticks so screens that do not display them stay idle. */
    val uiStatus: Flow<ServiceStatus> = status
        .map(ServiceStatus::forUi)
        .distinctUntilChanged()
    /** A running core is not proof that its server can carry traffic. Never changes the selected server. */
    val connectionHealth = MutableStateFlow(ConnectionHealth.Unchecked)
    val switching = MutableStateFlow(false)
    /** The physical adapters the service can send traffic out of, for the settings screen. */
    val adapters = MutableStateFlow<List<NetworkAdapter>>(emptyList())
    val traffic = MutableStateFlow(TrafficStats.Zero)
    /** Session history belongs to the connection, including while choosing a server or in the tray. */
    val trafficHistory = MutableStateFlow<List<TrafficStats>>(emptyList())
    private var trafficEpoch: Long? = null
    private val busyCount = AtomicInteger(0)
    val busy = MutableStateFlow(false)
    val pinging = MutableStateFlow(false)
    val pingProgress = MutableStateFlow<Pair<Int, Int>?>(null)
    val completedPingSequence = MutableStateFlow(0L)
    val pingingNodeIds = MutableStateFlow<Set<String>>(emptySet())
    private val singlePingJobs = java.util.concurrent.ConcurrentHashMap<String, Job>()
    val speed = MutableStateFlow(SpeedTestState())
    val localAddresses = MutableStateFlow<List<LocalAddress>>(emptyList())
    val selectedAddress = MutableStateFlow(localAddresses.value.firstOrNull())
    val pairing = PairingReceiver({ selectedAddress.value?.address }, scope) { transfer ->
        val subscription = profiles.upsertSubscriptionSource(transfer.name, transfer.url, transfer.userAgentOverride, transfer.headers)
        refresh(subscription)
        val latest = profiles.state.value.subscriptions.first { it.id == subscription.id }
        PairingResult(true, if (latest.lastError == null) "accepted" else "saved_refresh_failed", latest.remoteTitle ?: latest.name)
    }
    private val commands = Mutex()
    private val subscriptions = Mutex()
    private val toggleLock = Any()
    private val settingsLock = Any()
    private val speedLock = Any()
    private val connectionGen = AtomicLong(0)
    private val activeConnectJob = AtomicReference<Job?>(null)
    private val activeSwitchJob = AtomicReference<Job?>(null)
    private val activeDisconnectJob = AtomicReference<Job?>(null)
    private val disconnectInFlight = AtomicBoolean(false)
    private val settingsApplyGen = AtomicLong(0)
    private val selectNodeGen = AtomicLong(0)
    private var pendingSettingsWake: CompletableDeferred<Unit>? = null
    private var settingsBurstBaseKey: ConnectReconnectKey? = null
    private val statusPollWakeup = Channel<Unit>(Channel.CONFLATED)
    private data class PingRequest(
        val sequence: Long = 0,
        val nodes: List<ProxyNode> = emptyList(),
        val initialCompleted: Int = 0,
        val totalCount: Int = nodes.size,
        val isAutoContinuation: Boolean = false,
    )
    private data class ConnectResolution(
        val node: ProxyNode,
        val remainingToSweep: List<ProxyNode> = emptyList(),
        val sweepTotal: Int = 0,
        val checkContinuation: Boolean = false,
    )
    private val pingRequests = MutableStateFlow(PingRequest())
    @Volatile private var connectionProbe: Job? = null
    @Volatile private var tunnelMonitor: Job? = null
    @Volatile private var failoverSwitchJob: Job? = null
    @Volatile private var failoverHomeNode: ProxyNode? = null
    @Volatile private var failoverAutoChosenId: String? = null
    @Volatile private var failoverLastSwitchAtMillis: Long? = null
    private val failoverFailbacks = java.util.concurrent.ConcurrentHashMap<String, Int>()
    @Volatile private var speedJob: Job? = null
    @Volatile private var pairingStartJob: Job? = null
    private val statusJob: Job
    private val refreshJob: Job
    private val pingJob: Job
    private val startupRefresh: Job?
    @Volatile private var startupConnectPending = desktop.value.connectOnLaunch
    @Volatile private var settingsReconnectPending = false
    @Volatile private var proxyFallbackNotified = false
    @Volatile private var localProxyNotified = false
    private val tunnelLogLock = Any()
    private var lastLoggedTunnelFailure: Triple<String, String?, String?>? = null
    private val subscriptionService = SubscriptionService(logs, strings, identity = {
        DeviceIdentity(settings.value.deviceId, System.getProperty("os.name"), System.getProperty("os.version"), "Yumi Desktop")
    }, probeEndpoint = { status.value.probe() })
    val billingService = BillingService(logs, strings, probeEndpoint = { status.value.probe() })
    val billingSheet = MutableStateFlow<BillingDialogState?>(null)
    val serviceLogs = MutableStateFlow("")
    val serviceLogsRefreshing = MutableStateFlow(false)
    private val coreProber = CoreProber { nodes, currentSettings, timeoutMillis, concurrency, onResult ->
        val spec = ConnectRequestFactory.buildProbeSpec(nodes, currentSettings, desktop.value, timeoutMillis, concurrency)
        if (spec.targets.isEmpty()) return@CoreProber
        val streamIpc: (suspend (ServiceRequest, (ProbeResultItem) -> Unit) -> ServiceStatus?)? =
            (backend as? StreamingProbeBackend)?.let { streaming ->
                { req, onItem -> streaming.probeStream(req, onItem) }
            }
        runCoreProbeStream(
            spec = spec,
            streamIpc = streamIpc,
            requestIpc = { req -> backend.request(req) },
            onResult = onResult,
            onTrace = { logs.trace(PROBE_TAG, it) },
        )
    }
    private val latencyTester = LatencyTester(
        timeoutProvider = { settings.value.probeTimeoutMillis },
        settingsProvider = { settings.value },
        coreProber = coreProber,
        isTunnelRunning = { status.value.state == "connected" },
        resolveCoreInKotlin = false,
        onTrace = { logs.trace(PING_TAG, it) },
    )
    private suspend fun probeSingle(node: ProxyNode, mode: PingMode): LatencyResult =
        measureLatency?.invoke(node, mode)
            ?: if (backend is DemoBackend) backend.measureLatency(node, mode)
            else latencyTester.measure(node, mode)

    private suspend fun probeTunnelHealth(probe: ProbeEndpoint): Int? =
        DefaultProbe.probe(probe, settings.value.probeUrl)

    init {
        pingJob = scope.launch {
            pingRequests.filter { it.sequence > 0 }.collectLatest { request ->
                if (request.nodes.isEmpty()) {
                    pinging.value = false
                    pingProgress.value = null
                    return@collectLatest
                }
                val total = request.totalCount.coerceAtLeast(request.nodes.size)
                val baseCompleted = request.initialCompleted.coerceIn(0, total)
                pinging.value = true
                pingProgress.value = baseCompleted to total
                try {
                    measureServers(
                        nodes = request.nodes,
                        initialCompleted = baseCompleted,
                        totalCount = total,
                        isAutoContinuation = request.isAutoContinuation,
                    )
                    completedPingSequence.value = request.sequence
                }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (e: Exception) {
                    logs.trace(
                        PING_TAG,
                        "sweep: failed error=${e::class.simpleName} targets=${request.nodes.size} " +
                            "autoContinuation=${request.isAutoContinuation}",
                    )
                    message.value = text("Не удалось измерить задержку.", "Could not measure latency.")
                }
                finally {
                    pinging.value = false
                    pingProgress.value = null
                }
            }
        }
        val initialSettings = settings.value
        if (initialSettings.deviceId.isBlank() || initialSettings.mtu == ANDROID_DEFAULT_MTU) {
            settings.update { current ->
                when {
                    current.deviceId.isBlank() -> current.copy(
                        deviceId = UUID.randomUUID().toString(),
                        mtu = if (current.mtu == ANDROID_DEFAULT_MTU) DESKTOP_DEFAULT_MTU else current.mtu,
                        routingMode = RoutingMode.Global,
                    )
                    current.mtu == ANDROID_DEFAULT_MTU -> current.copy(mtu = DESKTOP_DEFAULT_MTU)
                    else -> current
                }
            }
        }
        if (portable.enabled && desktop.value.launchAtLogin) desktop.update { it.copy(launchAtLogin = false) }
        if (portable.isReadOnly && backend !is DemoBackend) {
            message.value = when (portable.readOnlyReason) {
                PortableReadOnlyReason.AppTranslocation -> text(
                    "Yumi запущен в изолированном режиме macOS (App Translocation) только для чтения — настройки и подписки не сохранятся. Переместите папку Yumi Portable через Finder в другое место или выполните xattr -dr com.apple.quarantine и запустите снова.",
                    "Yumi is running under macOS App Translocation (read-only) — settings and subscriptions will not be saved. Move the Yumi Portable folder in Finder or run xattr -dr com.apple.quarantine and relaunch.",
                )
                PortableReadOnlyReason.ReadOnlyDirectory -> text(
                    "Папка портативной версии недоступна для записи — настройки и подписки не сохранятся. Переместите папку Yumi в каталог с правами на запись.",
                    "The portable folder is read-only — settings and subscriptions will not be saved. Move the Yumi folder to a writable location.",
                )
                PortableReadOnlyReason.None -> null
            }
        }
        // Applications used to be kept as full paths; the rules are process names now.
        val normalized = desktop.value.normalizedApplications()
        if (normalized != desktop.value) desktop.update { normalized }
        // Once on launch, before any waiting, so startup auto-connect uses an up-to-date server list.
        // Deliberately independent of periodic subscriptionAutoUpdate: disabling the timed schedule
        // must not disable update-on-start, and launching refreshes enabled subscriptions immediately.
        startupRefresh = if (settings.value.subscriptionUpdateOnStart && backend !is DemoBackend) {
            scope.launch { refreshOnStartup() }
        } else null
        statusJob = scope.launch {
            var trafficAccumMs = STEADY_STATUS_POLL_MILLIS
            while (isActive) {
                try {
                    val genBeforeStatus = connectionGen.get()
                    if (!disconnectInFlight.get()) {
                        commands.withLock {
                            if (connectionGen.get() != genBeforeStatus || disconnectInFlight.get()) return@withLock
                            val polled = backend.request(ServiceRequest(command = "status"))
                            if (connectionGen.get() != genBeforeStatus || disconnectInFlight.get()) return@withLock
                            updateStatus(polled)
                            if (settingsReconnectPending && status.value.state == "connected") {
                                settingsReconnectPending = false
                                val base = synchronized(settingsLock) {
                                    val captured = settingsBurstBaseKey
                                    settingsBurstBaseKey = null
                                    captured
                                }
                                if (base == null || currentReconnectKey() != base) {
                                    cancelSpeed()
                                    reconnectActive()
                                }
                            } else if (status.value.state in listOf("disconnected", "failed")) {
                                settingsReconnectPending = false
                            }
                        }
                    }
                    if (startupConnectPending && status.value.state == "disconnected") {
                        if (startupRefresh?.isActive == true) withTimeoutOrNull(4_000) { startupRefresh.join() }
                        commands.withLock { connectOnStartup() }
                    } else {
                        commands.withLock { connectOnStartup() }
                    }
                    if (trafficAccumMs >= STEADY_STATUS_POLL_MILLIS ||
                        status.value.state !in listOf("connected", "connecting")
                    ) {
                        sampleTraffic()
                        trafficAccumMs = 0L
                    }
                    afterStatus()
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Keep polling even if a transient IPC/config error occurred during status or reconnect.
                }
                val waitMs = statusPollIntervalMillis()
                val woken = withTimeoutOrNull(waitMs) { statusPollWakeup.receive(); true } == true
                if (!woken) trafficAccumMs += waitMs
            }
        }
        refreshJob = scope.launch {
            startupRefresh?.join()
            // A minute at a time rather than one long sleep for the whole interval: sleeping the
            // interval meant that changing it in settings did nothing until the sleep already in
            // flight had run out, which on the six-hour setting is most of a day.
            while (isActive) {
                delay(60_000L)
                if (settings.value.subscriptionAutoUpdate) refreshDue()
            }
        }
    }

    /** Once per launch: the databases are fetched by themselves the first time they are missing. */
    private var geoAsked = false

    /**
     * What a fresh status sets in motion, beyond showing it.
     *
     * The databases are fetched without being asked the first time they turn out to be missing —
     * "Russian sites directly" is on by default and means nothing until they are there, and
     * nobody should have to find a button to make a default setting work. And when they arrive
     * while the tunnel is up, it is raised again once so that they apply now rather than at the
     * next connection.
     */
    private suspend fun afterStatus() {
        val current = status.value
        if (current.state == "unavailable") return
        if (!geoAsked && desktop.value.bypassRussia && !current.geoReady && !current.geoUpdating) {
            geoAsked = true
            commands.withLock { updateStatus(backend.request(ServiceRequest(command = "geo_update"))) }
        }
        val arrived = current.geoReady && !geoWasReady
        geoWasReady = current.geoReady
        if (arrived && geoSeen && current.state == "connected" && desktop.value.bypassRussia) {
            commands.withLock { if (status.value.state == "connected") { cancelSpeed(); reconnectActive() } }
        }
        geoSeen = true
    }
    private var geoWasReady = false
    private var geoSeen = false

    private suspend fun connectOnStartup() {
        if (!startupConnectPending || status.value.state == "unavailable") return
        startupConnectPending = false
        if (desktop.value.connectOnLaunch && status.value.state == "disconnected" && profiles.selectedNode() != null) {
            connectSelected(silentWhenEmpty = true)
        }
    }

    /** Fetches the routing databases again; the service reports progress on the status. */
    fun updateGeo() = action {
        commands.withLock { updateStatus(backend.request(ServiceRequest(command = "geo_update"))) }
    }

    /** Reads the adapters again: networks are plugged in and out while the window stays open. */
    fun refreshAdapters() = action {
        commands.withLock { adapters.value = backend.request(ServiceRequest(command = "adapters")).adapters }
    }

    /**
     * Takes the kill switch down without raising the tunnel: the way out of a blocked internet
     * when the server is the thing that is broken. The service lowers it on any disconnect.
     */
    fun releaseKillSwitch() = action {
        commands.withLock {
            cancelSpeed()
            logs.trace(TUNNEL_TAG, "disconnect: requested reason=release_kill_switch")
            updateStatus(backend.request(ServiceRequest(command = "disconnect")))
        }
    }

    /** The programs on this machine, for the split-tunnelling picker. Read off the UI thread. */
    suspend fun discoverApps(): List<DesktopApp> = withContext(Dispatchers.IO) { AppCatalog.discover() }.also { knownApps.value = it }

    /** The last list [discoverApps] found, for drawing chosen applications with their icons. */
    val knownApps = MutableStateFlow<List<DesktopApp>>(emptyList())

    fun text(ru: String, en: String) = strings.text(ru, en)
    fun action(block: suspend () -> Unit) = scope.launch(ioDispatcher) {
        try { block() } catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { message.value = text("Не удалось выполнить действие. Проверьте данные и повторите.", "Operation failed. Check your input and retry.") }
    }
    private fun sanitizeTunnelLogDetail(raw: String?): String? =
        raw?.replace(Regex("\\s+"), " ")?.trim()?.take(300)?.takeIf { it.isNotEmpty() }

    internal fun proxyFallbackNotice(status: ServiceStatus, macOs: Boolean = DesktopPlatform.isMac): String {
        val endpoints = listOfNotNull(
            status.proxyAddress.takeIf { it.isNotBlank() }?.let { "HTTP $it" },
            status.socksAddress.takeIf { it.isNotBlank() }?.let { "SOCKS5 $it" },
        ).joinToString(", ")
        val endpointSuffix = if (endpoints.isNotEmpty()) " ($endpoints)" else ""
        val localOnly = status.mode == "local_proxy" || (macOs && status.mode == "proxy")
        return if (localOnly) {
            text(
                "Запущен портативный локальный прокси$endpointSuffix без прав администратора. Системный прокси ОС не настроен автоматически — укажите этот адрес в браузере или приложении. Для полного TUN-туннеля, килл свитча и раздельного туннелирования приложений нужны права администратора.",
                "Started portable local proxy$endpointSuffix without administrator privileges. OS system-wide proxy was not configured automatically — set this address in your browser or app. Full TUN mode, kill switch, and per-app split tunneling require administrator privileges.",
            )
        } else {
            val httpEndpoint = status.proxyAddress.takeIf { it.isNotBlank() }?.let { " ($it)" }.orEmpty()
            text(
                "Подключение в портативном режиме системного прокси$httpEndpoint без прав администратора. Для полного TUN-туннеля, килл свитча и раздельного туннелирования приложений нужны права администратора.",
                "Connected in portable System Proxy mode$httpEndpoint without administrator privileges. Full TUN mode, kill switch, and per-app split tunneling require administrator privileges.",
            )
        }
    }

    private fun recordTunnelStatusTransition(old: ServiceStatus, next: ServiceStatus) {
        when (next.state) {
            "failed", "unavailable" -> {
                val failureKey = Triple(next.state, next.error, next.detail)
                val shouldLog = synchronized(tunnelLogLock) {
                    if (lastLoggedTunnelFailure == failureKey) {
                        false
                    } else {
                        lastLoggedTunnelFailure = failureKey
                        true
                    }
                }
                if (shouldLog) {
                    val errCode = next.error?.takeIf { it.isNotBlank() } ?: "none"
                    val modePart = next.mode.takeIf { it.isNotBlank() }?.let { " mode=$it" }.orEmpty()
                    val ksPart = if (next.killSwitch) " killSwitch=true" else ""
                    val detailPart = sanitizeTunnelLogDetail(next.detail)?.let { " detail=$it" }.orEmpty()
                    logs.trace(TUNNEL_TAG, "status: state=${next.state} error=$errCode$modePart$ksPart$detailPart")
                }
            }
            "connected" -> {
                synchronized(tunnelLogLock) { lastLoggedTunnelFailure = null }
                if (old.state != "connected") {
                    val modePart = next.mode.takeIf { it.isNotBlank() }?.let { " mode=$it" }.orEmpty()
                    logs.trace(TUNNEL_TAG, "status: state=connected$modePart")
                }
                if (next.mode == "local_proxy" && !localProxyNotified && (proxyFallbackNotified || backend is PortableTunnelBackend)) {
                    localProxyNotified = true
                    proxyFallbackNotified = true
                    message.value = proxyFallbackNotice(next)
                }
            }
            "disconnected" -> {
                synchronized(tunnelLogLock) { lastLoggedTunnelFailure = null }
            }
        }
    }

    private fun updateStatus(next: ServiceStatus) {
        val old = status.value
        val saved = connection.value
        val node = if (next.state in listOf("connected", "connecting", "disconnecting")) {
            saved.node?.takeIf { saved.serviceNodeId == next.nodeId && saved.connectedAt == next.connectedAt }
                ?: requestedNode?.takeIf { it.id == next.nodeId }
                ?: profiles.allNodes.firstOrNull { it.id == next.nodeId }
                ?: profiles.nodeIdMigration[next.nodeId]?.let { id -> profiles.allNodes.firstOrNull { it.id == id } }
        } else null
        activeNode.value = node
        if (next.state == "connected" && node != null) {
            val acknowledged = ActiveConnection(next.nodeId, next.connectedAt, node)
            if (saved != acknowledged) connection.update { acknowledged }
        } else if (next.state in listOf("disconnected", "failed") && saved != ActiveConnection()) {
            connection.update { ActiveConnection() }
        }
        traffic.value = TrafficStats(next.upload, next.download,
            if (next.connectedAt == old.connectedAt) (next.upload - old.upload).coerceAtLeast(0) else 0,
            if (next.connectedAt == old.connectedAt) (next.download - old.download).coerceAtLeast(0) else 0)
        status.value = next
        recordTunnelStatusTransition(old, next)
        if (next.state in listOf("connecting", "disconnecting") && old.state != next.state) {
            statusPollWakeup.trySend(Unit)
        }
        if (next.state == "connected" && next.nodeId != null &&
            (old.state != "connected" || old.nodeId != next.nodeId || old.connectedAt != next.connectedAt || old.probe() != next.probe())) {
            connectionProbe?.cancel()
            tunnelMonitor?.cancel()
            activeLatency.value = null
            if (next.groupLatency > 0) activeLatency.value = LatencyResult(node?.id ?: next.nodeId.orEmpty(),
                next.groupLatency, System.currentTimeMillis())
            connectionHealth.value = ConnectionHealth.Checking
            // When the live service exposes its loopback HTTP CONNECT probe, tunnelMonitor already
            // verifies real end-to-end tunnel reachability and RTT. Skip spinning up a second
            // ephemeral Xray core via probeSingle on every connect/swap unless a test or DemoBackend
            // requires it.
            val runSeparateEndpointProbe = node != null &&
                (next.probe() == null || measureLatency != null || backend is DemoBackend)
            if (runSeparateEndpointProbe) connectionProbe = scope.launch {
                val targetNode = node
                val result = try { probeSingle(targetNode, settings.value.pingMode) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { LatencyResult(targetNode.id, 0, System.currentTimeMillis(), failed = true) }
                ensureActive()
                if (status.value.nodeId == next.nodeId && status.value.connectedAt == next.connectedAt && activeLatency.value == null) {
                    activeLatency.value = result
                }
                if (profiles.allNodes.any { it.id == result.nodeId }) profiles.recordLatency(result)
                // Demo/older backends have no loopback probe. Production monitors actual
                // traffic below; keep the endpoint latency measurement once per connection.
                if (next.probe() == null) publishHealth(next, !result.failed, result.millis)
            }
            next.probe()?.let { probe ->
                tunnelMonitor = scope.launch {
                    var consecutiveFailures = 0
                    var consecutiveHomeRecoveries = 0
                    var lastDownloadBytes = status.value.download
                    var trafficVetoes = 0
                    var firstProbe = true
                    var firstProbeFailed = false
                    while (isActive) {
                        val rtt = try {
                            if (checkTunnel === DefaultCheckTunnel) {
                                probeTunnelHealth(probe)
                            } else {
                                val started = System.nanoTime()
                                if (checkTunnel(probe)) ((System.nanoTime() - started) / 1_000_000).toInt().coerceAtLeast(1) else null
                            }
                        } catch (cancelled: CancellationException) { throw cancelled }
                        catch (_: Exception) { null }
                        ensureActive()
                        publishHealth(next, rtt != null, rtt ?: 0)
                        if (rtt != null && !runSeparateEndpointProbe && node != null &&
                            profiles.allNodes.any { it.id == node.id }
                        ) {
                            val measuredAt = clock()
                            val existing = profiles.state.value.latencies[node.id]
                            if (shouldPersistMonitorLatency(existing, measuredAt)) {
                                profiles.recordLatency(
                                    LatencyResult(
                                        nodeId = node.id,
                                        millis = rtt.coerceAtLeast(1),
                                        measuredAtEpochMillis = measuredAt,
                                        failed = false,
                                    ),
                                )
                            }
                        }

                        val failoverEnabled = settings.value.autoFailover
                        if (failoverEnabled) {
                            val arrived = status.value.download
                            val sinceLastProbe = (arrived - lastDownloadBytes).coerceAtLeast(0L)
                            lastDownloadBytes = arrived
                            val alive = rtt != null
                            val vetoed = !alive &&
                                sinceLastProbe >= FailoverPolicy.TRAFFIC_VETO_BYTES &&
                                trafficVetoes < FailoverPolicy.MAX_TRAFFIC_VETOES
                            if (vetoed) {
                                trafficVetoes++
                            } else if (alive) {
                                trafficVetoes = 0
                            }
                            consecutiveFailures = if (alive || vetoed) 0 else consecutiveFailures + 1
                            if (firstProbe) firstProbeFailed = consecutiveFailures > 0
                            firstProbe = false

                            val currentNode = activeNode.value
                                ?: profiles.nodes.firstOrNull { it.id == next.nodeId }
                            if (currentNode != null) {
                                if (!alive && !vetoed && consecutiveFailures < FailoverPolicy.FAILURES_BEFORE_SWAP) {
                                    logs.debug(
                                        R.string.log_failover_no_traffic,
                                        currentNode.name,
                                        consecutiveFailures,
                                        FailoverPolicy.FAILURES_BEFORE_SWAP,
                                    )
                                }
                                if (failoverAutoChosenId != null && currentNode.id != failoverAutoChosenId) {
                                    forgetFailoverHome()
                                }
                                val currentSettings = settings.value
                                val home = if (currentSettings.returnHome) {
                                    failoverHomeNode
                                        ?.let { saved -> profiles.nodes.firstOrNull { it.id == saved.id } }
                                        ?.takeIf { it.id != currentNode.id }
                                        ?.takeIf { FailoverGroup.isAllowedAutomaticTarget(it, profiles.nodes, currentSettings) }
                                } else null
                                if (failoverHomeNode != null && home == null) {
                                    forgetFailoverHome()
                                }
                                if (home != null) {
                                    val revived = try {
                                        probeSingle(home, currentSettings.pingMode)
                                    } catch (cancelled: CancellationException) { throw cancelled }
                                    catch (_: Exception) { LatencyResult(home.id, 0, clock(), failed = true) }
                                    ensureActive()
                                    if (profiles.allNodes.any { it.id == revived.nodeId }) {
                                        val existing = profiles.state.value.latencies[revived.nodeId]
                                        if (shouldPersistMonitorLatency(existing, revived.measuredAtEpochMillis, failed = revived.failed)) {
                                            profiles.recordLatency(revived)
                                        }
                                    }
                                    consecutiveHomeRecoveries = if (revived.failed) 0 else consecutiveHomeRecoveries + 1
                                } else {
                                    consecutiveHomeRecoveries = 0
                                }

                                val sinceSwitch = failoverLastSwitchAtMillis?.let { monotonicMillis() - it } ?: Long.MAX_VALUE
                                val decision = FailoverPolicy.decide(
                                    consecutiveFailures = consecutiveFailures,
                                    consecutiveHomeRecoveries = consecutiveHomeRecoveries,
                                    hasHome = home != null,
                                    failbacksSoFar = home?.id?.let { failoverFailbacks[it] } ?: 0,
                                    millisSinceLastSwitch = sinceSwitch,
                                )
                                when (decision) {
                                    FailoverPolicy.Decision.Hold -> Unit
                                    FailoverPolicy.Decision.AbandonHome -> {
                                        if (home != null) {
                                            consecutiveHomeRecoveries = 0
                                            failoverFailbacks[home.id] = FailoverPolicy.MAX_FAILBACKS + 1
                                            forgetFailoverHome()
                                            logs.info(R.string.log_failover_home_abandoned, home.name)
                                        }
                                    }
                                    FailoverPolicy.Decision.ReturnHome -> {
                                        if (home != null) {
                                            consecutiveHomeRecoveries = 0
                                            failoverFailbacks[home.id] = (failoverFailbacks[home.id] ?: 0) + 1
                                            logs.info(R.string.log_failover_home_back, home.name)
                                            performFailoverSwitch(
                                                expectedConnection = next,
                                                target = home,
                                                rememberHome = null,
                                                markAsAutoChosen = false,
                                            )
                                        }
                                    }
                                    FailoverPolicy.Decision.LeaveCurrent -> {
                                        consecutiveFailures = 0
                                        if (firstProbeFailed && (failoverFailbacks[currentNode.id] ?: 0) > 0) {
                                            failoverFailbacks[currentNode.id] = FailoverPolicy.MAX_FAILBACKS + 1
                                        }
                                        swapAwayFrom(expectedConnection = next, dead = currentNode)
                                    }
                                }
                            }
                        } else {
                            consecutiveFailures = 0
                            consecutiveHomeRecoveries = 0
                            trafficVetoes = 0
                            firstProbe = false
                        }

                        val waitMillis = if (failoverEnabled && consecutiveFailures > 0) {
                            FailoverPolicy.SUSPECT_PROBE_INTERVAL_MILLIS
                        } else {
                            CONNECTION_CHECK_MILLIS
                        }
                        delay(waitMillis)
                    }
                }
            }
        } else if (next.state != "connected") {
            connectionProbe?.cancel()
            tunnelMonitor?.cancel()
            connectionHealth.value = ConnectionHealth.Unchecked
            activeLatency.value = null
            if (next.state in listOf("disconnected", "failed") && !switching.value) {
                resetFailoverSession()
            }
        }
    }

    private fun statusPollIntervalMillis(): Long = when {
        status.value.state in listOf("connecting", "disconnecting") || switching.value || serviceInstalling.value ->
            FAST_STATUS_POLL_MILLIS
        status.value.geoUpdating -> GEO_STATUS_POLL_MILLIS
        else -> STEADY_STATUS_POLL_MILLIS
    }

    private fun cancelPendingSwitchesAndApplies() {
        val wake: CompletableDeferred<Unit>?
        synchronized(settingsLock) {
            settingsApplyGen.incrementAndGet()
            selectNodeGen.incrementAndGet()
            wake = pendingSettingsWake
            pendingSettingsWake = null
            settingsBurstBaseKey = null
        }
        settingsReconnectPending = false
        wake?.complete(Unit)
    }
    private fun sampleTraffic() {
        val current = status.value
        if (current.state == "connected") {
            if (trafficEpoch != current.connectedAt) trafficHistory.value = emptyList()
            trafficEpoch = current.connectedAt
            trafficHistory.update { (it + traffic.value).takeLast(48) }
        } else if (current.state != "connecting") {
            trafficEpoch = null
            trafficHistory.value = emptyList()
        }
    }
    private suspend fun publishHealth(connection: ServiceStatus, reachable: Boolean, millis: Int) = commands.withLock {
        val current = status.value
        if (current.state == "connected" && current.nodeId == connection.nodeId &&
            current.connectedAt == connection.connectedAt && current.probe() == connection.probe()) {
            connectionHealth.value = if (reachable) ConnectionHealth.Reachable else ConnectionHealth.Unreachable
            activeLatency.value = LatencyResult(activeNode.value?.id ?: current.nodeId.orEmpty(),
                if (reachable) millis.coerceAtLeast(1) else 0, System.currentTimeMillis(), failed = !reachable)
        }
    }
    fun toggleConnection(): Job {
        val jobToStart: Job
        synchronized(toggleLock) {
            val currentState = status.value.state
            if (currentState == "disconnecting" || disconnectInFlight.get()) {
                return activeDisconnectJob.get() ?: CompletableDeferred(Unit)
            }
            startupConnectPending = false
            val gen = connectionGen.incrementAndGet()
            if (currentState in listOf("connected", "connecting")) {
                disconnectInFlight.set(true)
                // Cancel any in-flight connect, Wave 1 sweep, server switch, or failover BEFORE
                // waiting for `commands` so Disconnect never queues behind a slow probe or dead server.
                activeConnectJob.getAndSet(null)?.cancel()
                activeSwitchJob.getAndSet(null)?.cancel()
                failoverSwitchJob?.cancel()
                failoverSwitchJob = null
                cancelPendingSwitchesAndApplies()
                resetFailoverSession()
                cancelSpeed()
                if (pingRequests.value.isAutoContinuation && pinging.value) {
                    logs.trace(PING_TAG, "continuation: cancelled reason=disconnect")
                    cancelPing()
                }
                val job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                    try {
                        commands.withLock {
                            if (connectionGen.get() != gen) return@withLock
                            logs.trace(TUNNEL_TAG, "disconnect: requested reason=user")
                            updateStatus(backend.request(ServiceRequest(command = "disconnect")))
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        message.value = text(
                            "Не удалось выполнить действие. Проверьте данные и повторите.",
                            "Operation failed. Check your input and retry.",
                        )
                    }
                }
                job.invokeOnCompletion {
                    disconnectInFlight.set(false)
                    activeDisconnectJob.compareAndSet(job, null)
                    if (status.value.state == "disconnecting") {
                        statusPollWakeup.trySend(Unit)
                    }
                }
                activeDisconnectJob.set(job)
                jobToStart = job
                // Move UI state to "disconnecting" eagerly so ControlTile shows progress at once
                // and disables repeat clicks that would otherwise queue an immediate reconnect.
                updateStatus(status.value.copy(state = "disconnecting", error = null, detail = null))
            } else {
                activeConnectJob.getAndSet(null)?.cancel()
                failoverSwitchJob?.cancel()
                failoverSwitchJob = null
                lateinit var job: Job
                job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
                    try {
                        commands.withLock {
                            if (connectionGen.get() != gen) return@withLock
                            failoverSwitchJob?.cancel()
                            failoverSwitchJob = null
                            cancelSpeed()
                            if (status.value.state == "unavailable" && canInstallService && !prepareService()) return@withLock
                            if (connectionGen.get() != gen) return@withLock
                            if (status.value.state in listOf("connected", "connecting")) {
                                cancelPendingSwitchesAndApplies()
                                resetFailoverSession()
                                if (pingRequests.value.isAutoContinuation && pinging.value) {
                                    logs.trace(PING_TAG, "continuation: cancelled reason=disconnect")
                                    cancelPing()
                                }
                                logs.trace(TUNNEL_TAG, "disconnect: requested reason=user")
                                updateStatus(backend.request(ServiceRequest(command = "disconnect")))
                            } else {
                                connectSelected(expectedGen = gen)
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        message.value = text(
                            "Не удалось выполнить действие. Проверьте данные и повторите.",
                            "Operation failed. Check your input and retry.",
                        )
                    } finally {
                        activeConnectJob.compareAndSet(job, null)
                    }
                }
                activeConnectJob.set(job)
                jobToStart = job
            }
        }
        jobToStart.start()
        return jobToStart
    }
    private suspend fun connectSelected(silentWhenEmpty: Boolean = false, expectedGen: Long? = null) {
        val resolved = resolveForConnect(silentWhenEmpty) ?: return
        if (expectedGen != null && connectionGen.get() != expectedGen) return
        connectNode(resolved.node)
        if (expectedGen != null && connectionGen.get() != expectedGen) return
        if (!resolved.checkContinuation) return

        val currentSettings = settings.value
        if (!currentSettings.autoSelectFastest) return
        val currentFiltered = ServerFilter.filterNodes(profiles.nodes, currentSettings)
            .filter { it.settings != ProxySettings.Direct }
        val targets = reconcileDesktopContinuationTargets(
            queued = resolved.remainingToSweep,
            currentFiltered = currentFiltered,
            latencies = profiles.state.value.latencies,
            nowMillis = clock(),
        )
        if (targets.isEmpty()) {
            if (resolved.remainingToSweep.isNotEmpty()) {
                logs.trace(
                    PING_TAG,
                    "continuation: skipped reason=no_live_targets queued=${resolved.remainingToSweep.size} " +
                        "filtered=${currentFiltered.size}",
                )
            }
            return
        }
        val stateNow = status.value.state
        if (stateNow !in listOf("connected", "connecting")) {
            logs.trace(PING_TAG, "continuation: skipped reason=tunnel_$stateNow targets=${targets.size}")
            return
        }
        val replacingAuto = pinging.value && pingRequests.value.isAutoContinuation
        if (pinging.value && !replacingAuto) {
            logs.trace(PING_TAG, "continuation: skipped reason=manual_ping_running targets=${targets.size}")
            return
        }
        val queuedIds = resolved.remainingToSweep.mapTo(HashSet(resolved.remainingToSweep.size * 2)) { it.id }
        val addedFromRefresh = targets.count { it.id !in queuedIds }
        val total = maxOf(resolved.sweepTotal, currentFiltered.size, targets.size)
        val alreadyDone = (total - targets.size).coerceAtLeast(0)
        logs.trace(
            PING_TAG,
            "continuation: started queued=${resolved.remainingToSweep.size} targets=${targets.size} " +
                "addedFromRefresh=$addedFromRefresh total=$total alreadyDone=$alreadyDone " +
                "mode=${currentSettings.pingMode}" +
                if (replacingAuto) " replaced=true" else "",
        )
        pingRequests.update {
            PingRequest(
                sequence = it.sequence + 1,
                nodes = targets,
                initialCompleted = alreadyDone,
                totalCount = total,
                isAutoContinuation = true,
            )
        }
    }

    internal suspend fun resolveNodeForConnect(silentWhenEmpty: Boolean = false): ProxyNode? =
        resolveForConnect(silentWhenEmpty)?.node

    private suspend fun resolveForConnect(silentWhenEmpty: Boolean = false): ConnectResolution? {
        val nodes = profiles.nodes
        if (nodes.isEmpty()) {
            if (!silentWhenEmpty) {
                message.value = text("Добавьте подписку и выберите сервер.", "Add a subscription and choose a server.")
            }
            return null
        }
        val currentSettings = settings.value
        val selected = profiles.selectedNode()
        if (!currentSettings.autoSelectFastest) {
            if (selected == null && silentWhenEmpty) return null
            return ConnectResolution(selected ?: nodes.first())
        }

        val chosen = selected ?: nodes.first()
        val candidates = ServerFilter.filterNodes(nodes, currentSettings)
            .filter { it.settings != ProxySettings.Direct }
        if (candidates.isEmpty()) {
            logs.warn(R.string.log_autoselect_no_filtered)
            logs.trace(
                AUTO_SELECT_TAG,
                "resolve: no filtered candidates total=${nodes.size} " +
                    "protocols=${currentSettings.serverFilterProtocols.size} " +
                    "countries=${currentSettings.serverFilterCountries.size} " +
                    "countryMode=${currentSettings.serverFilterCountryMode}",
            )
            if (!silentWhenEmpty) {
                message.value = strings.get(R.string.error_no_filtered_servers)
            }
            return null
        }

        if (candidates.size == 1) {
            val only = candidates.first()
            val staleOrMissing = unmeasuredOrStaleCandidates(candidates, clock())
            logs.trace(
                AUTO_SELECT_TAG,
                "resolve: single candidate fresh=${staleOrMissing.isEmpty()} " +
                    "continuation=${staleOrMissing.size} mode=${currentSettings.pingMode} " +
                    "failover=${currentSettings.autoFailover}",
            )
            if (only.id != chosen.id) {
                logs.info(R.string.log_autoselect, only.name)
                profiles.selectNode(only.id)
            }
            return ConnectResolution(
                node = only,
                remainingToSweep = staleOrMissing,
                sweepTotal = if (staleOrMissing.isNotEmpty()) 1 else 0,
                checkContinuation = true,
            )
        }

        var activeCandidates = candidates
        var activeChosen = chosen
        var remainingToSweep: List<ProxyNode> = emptyList()
        var sweepTotal = 0
        val resolveNow = clock()
        val cachedFastest = fastestFreshNode(activeCandidates, resolveNow)
        val fastest = if (cachedFastest != null) {
            // A single fresh latency (for example from tunnelMonitor updating the connected node,
            // failover sampling, or a subscription refresh that kept one old node) lets connect
            // proceed immediately, but must still schedule the remaining unmeasured/stale filtered
            // candidates so no rows stay permanently blank.
            val latencies = profiles.state.value.latencies
            val freshEnough = resolveNow - AUTO_SELECT_FRESH_WINDOW_MILLIS
            var freshOk = 0
            var freshFail = 0
            var unmeasured = 0
            var stale = 0
            for (candidate in activeCandidates) {
                val result = latencies[candidate.id]
                when {
                    result == null -> unmeasured++
                    result.measuredAtEpochMillis < freshEnough -> stale++
                    result.failed -> freshFail++
                    else -> freshOk++
                }
            }
            val staleOrMissing = unmeasuredOrStaleCandidates(activeCandidates, resolveNow)
            if (staleOrMissing.isNotEmpty()) {
                remainingToSweep = prioritizeAutoSelectSweepOrder(staleOrMissing, activeChosen)
                sweepTotal = activeCandidates.size
            }
            logs.trace(
                AUTO_SELECT_TAG,
                "resolve: cache-hit candidates=${activeCandidates.size} freshOk=$freshOk " +
                    "freshFail=$freshFail unmeasured=$unmeasured stale=$stale " +
                    "continuation=${remainingToSweep.size} mode=${currentSettings.pingMode} " +
                    "failover=${currentSettings.autoFailover}",
            )
            cachedFastest
        } else {
            if (pingRequests.value.isAutoContinuation && pinging.value) {
                logs.trace(PING_TAG, "continuation: cancelled reason=wave1_start")
                cancelPing()
            }
            val ordered = prioritizeAutoSelectSweepOrder(activeCandidates, activeChosen)
            logs.info(R.string.log_autoselect_measuring, ordered.size)
            logs.trace(
                AUTO_SELECT_TAG,
                "resolve: wave1 start candidates=${activeCandidates.size} ordered=${ordered.size} " +
                    "budget=${sweepBudgetMillis}ms mode=${currentSettings.pingMode} " +
                    "failover=${currentSettings.autoFailover}",
            )
            val markedConnecting = status.value.state !in listOf("connected", "connecting", "disconnecting")
            if (markedConnecting) {
                // Transition to "connecting" before the quick ping sweep so the UI shows busy feedback
                // immediately and avoids queuing a second connect/disconnect click behind commands.withLock.
                updateStatus(status.value.copy(state = "connecting", nodeId = activeChosen.id, error = null, detail = null))
            }
            var keepConnecting = false
            try {
                val waveStarted = monotonicMillis()
                val measured = measureCandidateBatch(ordered, budgetMillis = sweepBudgetMillis)
                val waveElapsed = (monotonicMillis() - waveStarted).coerceAtLeast(0L)
                val okCount = measured.values.count { !it.failed && it.millis > 0 }
                val failCount = measured.size - okCount

                val refreshedNodes = profiles.nodes
                if (refreshedNodes.isEmpty()) {
                    if (!silentWhenEmpty) {
                        message.value = text("Добавьте подписку и выберите сервер.", "Add a subscription and choose a server.")
                    }
                    return null
                }
                val refreshedCandidates = ServerFilter.filterNodes(refreshedNodes, settings.value)
                    .filter { it.settings != ProxySettings.Direct }
                if (refreshedCandidates.isEmpty()) {
                    logs.warn(R.string.log_autoselect_no_filtered)
                    logs.trace(AUTO_SELECT_TAG, "resolve: wave1 refreshed candidates became empty total=${refreshedNodes.size}")
                    if (!silentWhenEmpty) {
                        message.value = strings.get(R.string.error_no_filtered_servers)
                    }
                    return null
                }
                activeCandidates = refreshedCandidates
                activeChosen = profiles.selectedNode() ?: refreshedNodes.first()
                val activeIdSet = activeCandidates.mapTo(HashSet()) { it.id }
                val orderedIds = ordered.mapTo(HashSet()) { it.id }
                remainingToSweep = ordered.filter { it.id in activeIdSet && it.id !in measured.keys } +
                    activeCandidates.filter { it.id !in orderedIds && it.id !in measured.keys }
                sweepTotal = activeCandidates.size
                val found = fastestFreshNode(activeCandidates)
                logs.trace(
                    AUTO_SELECT_TAG,
                    "resolve: wave1 done ordered=${ordered.size} measured=${measured.size} " +
                        "ok=$okCount fail=$failCount timedOut=${measured.size < ordered.size} " +
                        "elapsed=${waveElapsed}ms refreshedCandidates=${activeCandidates.size} " +
                        "continuation=${remainingToSweep.size} found=${found != null} " +
                        "mode=${currentSettings.pingMode} failover=${currentSettings.autoFailover}",
                )
                keepConnecting = true
                found
            } finally {
                if (!keepConnecting && markedConnecting && status.value.state == "connecting") {
                    updateStatus(status.value.copy(state = "disconnected", nodeId = null, error = null, detail = null))
                }
            }
        }

        val picked = fastest
            ?: if (activeCandidates.any { it.id == activeChosen.id }) activeChosen else activeCandidates.first()
        if (picked.id != activeChosen.id) {
            logs.info(R.string.log_autoselect, picked.name)
            profiles.selectNode(picked.id)
        }
        return ConnectResolution(
            node = picked,
            remainingToSweep = remainingToSweep,
            sweepTotal = sweepTotal,
            checkContinuation = true,
        )
    }

    internal fun unmeasuredOrStaleCandidates(
        candidates: List<ProxyNode>,
        nowMillis: Long = clock(),
    ): List<ProxyNode> {
        if (candidates.isEmpty()) return emptyList()
        val latencies = profiles.state.value.latencies
        val freshEnough = nowMillis - AUTO_SELECT_FRESH_WINDOW_MILLIS
        return candidates.filter { node ->
            val result = latencies[node.id]
            result == null || result.measuredAtEpochMillis < freshEnough
        }
    }

    internal fun fastestFreshNode(
        candidates: List<ProxyNode>,
        nowMillis: Long = clock(),
    ): ProxyNode? {
        if (candidates.isEmpty()) return null
        val latencies = profiles.state.value.latencies
        val freshEnough = nowMillis - AUTO_SELECT_FRESH_WINDOW_MILLIS
        return candidates
            .mapNotNull { node ->
                latencies[node.id]
                    ?.takeIf { !it.failed && it.millis > 0 && it.measuredAtEpochMillis >= freshEnough }
                    ?.let { node to it.millis }
            }
            .minByOrNull { it.second }
            ?.first
    }

    internal fun prioritizeAutoSelectSweepOrder(
        candidates: List<ProxyNode>,
        chosen: ProxyNode?,
    ): List<ProxyNode> {
        if (candidates.size <= 1) return candidates
        val latencies = profiles.state.value.latencies
        val chosenId = chosen?.id
        return candidates.withIndex()
            .sortedWith(
                compareBy<IndexedValue<ProxyNode>>(
                    { item ->
                        val result = latencies[item.value.id]
                        when {
                            item.value.id == chosenId && result?.failed != true -> 0
                            result != null && !result.failed -> 1
                            result == null -> 2
                            else -> 3
                        }
                    },
                    { item ->
                        val result = latencies[item.value.id]
                        if (result != null && !result.failed) result.millis else Int.MAX_VALUE
                    },
                    { item -> item.index },
                ),
            )
            .map { it.value }
    }

    private suspend fun measureCandidateBatch(
        nodes: List<ProxyNode>,
        budgetMillis: Long,
    ): Map<String, LatencyResult> {
        if (nodes.isEmpty()) return emptyMap()
        val lock = Any()
        val collected = LinkedHashMap<String, LatencyResult>()
        val pendingFlush = java.util.concurrent.ConcurrentLinkedQueue<LatencyResult>()
        val mode = settings.value.pingMode
        fun flushPending() {
            val batch = buildList { while (true) add(pendingFlush.poll() ?: break) }
            if (batch.isNotEmpty()) {
                val currentIds = profiles.allNodes.mapTo(HashSet()) { it.id }
                val surviving = batch.filter { it.nodeId in currentIds }
                if (surviving.isNotEmpty()) {
                    profiles.recordLatencies(surviving)
                }
            }
        }
        try {
            withTimeoutOrNull(budgetMillis) {
                coroutineScope {
                    val writer = launch {
                        while (isActive) {
                            delay(250)
                            flushPending()
                        }
                    }
                    try {
                        if (measureLatency == null && backend !is DemoBackend) {
                            latencyTester.measureAll(nodes, mode) { result ->
                                synchronized(lock) { collected[result.nodeId] = result }
                                pendingFlush.add(result)
                            }
                        } else {
                            coroutineScope {
                                val remaining = java.util.concurrent.ConcurrentLinkedQueue(nodes)
                                List(minOf(16, nodes.size)) {
                                    launch {
                                        while (isActive) {
                                            val node = remaining.poll() ?: break
                                            val result = try {
                                                probeSingle(node, mode)
                                            } catch (cancelled: CancellationException) {
                                                throw cancelled
                                            } catch (_: Exception) {
                                                LatencyResult(node.id, 0, clock(), failed = true)
                                            }
                                            synchronized(lock) { collected[result.nodeId] = result }
                                            pendingFlush.add(result)
                                        }
                                    }
                                }.joinAll()
                            }
                        }
                    } finally {
                        writer.cancel()
                    }
                }
            }
        } finally {
            flushPending()
        }
        return synchronized(lock) { LinkedHashMap(collected) }
    }

    private fun forgetFailoverHome() {
        failoverHomeNode = null
        failoverAutoChosenId = null
    }

    private fun resetFailoverSession() {
        forgetFailoverHome()
        failoverFailbacks.clear()
        failoverLastSwitchAtMillis = null
    }

    private suspend fun swapAwayFrom(expectedConnection: ServiceStatus, dead: ProxyNode) {
        val currentSettings = settings.value
        val eligible = FailoverGroup.candidates(
            nodes = profiles.nodes,
            selected = dead,
            latencies = profiles.state.value.latencies,
            limit = FailoverGroup.SWITCHABLE,
            chosen = currentSettings.failoverNodeIds,
            filterSettings = currentSettings,
        )
        val candidates = FailoverGroup.sample(eligible)
        if (candidates.isEmpty()) {
            logs.warn(R.string.log_failover_nothing_to_swap, dead.name)
            logs.trace(FAILOVER_TAG, "swap: no eligible candidates")
            failoverLastSwitchAtMillis = monotonicMillis()
            return
        }
        logs.warn(R.string.log_failover_probing, dead.name, candidates.size)
        val budget = maxOf(
            currentSettings.probeTimeoutMillis.toLong() + 2_000L,
            FailoverPolicy.CORE_URLTEST_BUDGET_MILLIS,
        )
        val fresh = measureCandidateBatch(candidates, budgetMillis = budget)
        val okCount = fresh.values.count { !it.failed && it.millis > 0 }
        val winner = FailoverChoice.pick(candidates, fresh)
        if (winner == null) {
            logs.warn(R.string.log_failover_all_dead, dead.name)
            logs.trace(FAILOVER_TAG, "swap: all dead sampled=${candidates.size} measured=${fresh.size} ok=$okCount")
            failoverLastSwitchAtMillis = monotonicMillis()
            return
        }
        val latencyMs = fresh[winner.id]?.millis ?: 0
        logs.trace(FAILOVER_TAG, "swap: switching sampled=${candidates.size} measured=${fresh.size} ok=$okCount ms=$latencyMs")
        logs.info(R.string.log_failover_switching, winner.name, latencyMs.toString())
        val homeToRemember = if (
            failoverHomeNode == null &&
            currentSettings.returnHome &&
            (failoverFailbacks[dead.id] ?: 0) < FailoverPolicy.MAX_FAILBACKS
        ) dead else failoverHomeNode
        performFailoverSwitch(
            expectedConnection = expectedConnection,
            target = winner,
            rememberHome = homeToRemember,
            markAsAutoChosen = true,
        )
    }

    private suspend fun performFailoverSwitch(
        expectedConnection: ServiceStatus,
        target: ProxyNode,
        rememberHome: ProxyNode?,
        markAsAutoChosen: Boolean,
    ) {
        val job = scope.launch {
            commands.withLock {
                val current = status.value
                if (!settings.value.autoFailover ||
                    current.state != "connected" ||
                    current.nodeId != expectedConnection.nodeId ||
                    current.connectedAt != expectedConnection.connectedAt
                ) {
                    return@withLock
                }
                if (profiles.nodes.none { it.id == target.id }) return@withLock
                val prevHome = failoverHomeNode
                val prevAutoChosen = failoverAutoChosenId
                val prevSelectedId = profiles.state.value.selectedNodeId
                failoverLastSwitchAtMillis = monotonicMillis()
                if (markAsAutoChosen) {
                    failoverHomeNode = rememberHome
                    failoverAutoChosenId = target.id
                } else {
                    forgetFailoverHome()
                }
                cancelSpeed()
                profiles.selectNode(target.id)
                connectNode(target)
                val after = status.value
                if (after.state in listOf("disconnected", "failed", "unavailable")) {
                    // connectNode called updateStatus(reply) while switching.value was still true,
                    // which skipped resetFailoverSession(); clear failover tracking now that the tunnel is down.
                    resetFailoverSession()
                } else if (after.state == "connected" && after.nodeId != target.id) {
                    // Hot-swap failed and the tunnel stayed on the previous server: restore failover tracking
                    // (while keeping failoverLastSwitchAtMillis stamped for cooldown protection).
                    failoverHomeNode = prevHome
                    failoverAutoChosenId = prevAutoChosen
                    if (prevSelectedId != null && profiles.nodes.any { it.id == prevSelectedId }) {
                        profiles.selectNode(prevSelectedId)
                    }
                }
            }
        }
        failoverSwitchJob = job
        try {
            job.join()
        } finally {
            if (failoverSwitchJob === job) failoverSwitchJob = null
        }
    }

    private fun pruneStaleFailoverNodes() {
        val current = settings.value
        if (current.failoverNodeIds.isEmpty()) return
        val aliveIds = profiles.allNodes.mapTo(HashSet()) { it.id }
        val pruned = StaleSelection.prune(current.failoverNodeIds, emptySet(), aliveIds) ?: return
        settings.update { it.copy(failoverNodeIds = pruned.failover) }
        if (pruned.failoverEmptied) {
            logs.warn(R.string.log_failover_pruned_all, pruned.lostFailover)
        } else if (pruned.lostFailover > 0) {
            logs.info(R.string.log_failover_pruned, pruned.lostFailover)
        }
    }

    private suspend fun reconnectActive() {
        val node = activeNode.value
        if (node == null) {
            message.value = text("Активного сервера больше нет в подписке. Выберите сервер для переподключения.",
                "The active server is no longer in the subscription. Choose a server to reconnect.")
            return
        }
        connectNode(node)
    }

    private suspend fun connectNode(node: ProxyNode?) {
        if (node == null) { message.value = text("Добавьте подписку и выберите сервер.", "Add a subscription and choose a server."); return }
        settingsReconnectPending = false
        synchronized(settingsLock) { settingsBurstBaseKey = null }
        synchronized(tunnelLogLock) { lastLoggedTunnelFailure = null }
        var startedProxyFallback = false
        if (backend is PortableTunnelBackend) {
            serviceInstalling.value = true
            val outcome = try { backend.ensureStarted() } finally { serviceInstalling.value = false }
            when (outcome) {
                PortableHelperStartOutcome.MissingService -> {
                    logs.trace(TUNNEL_TAG, "portable: start failed reason=service_missing")
                    updateStatus(ServiceStatus(state = "unavailable", error = "service_missing", mode = "portable"))
                    return
                }
                PortableHelperStartOutcome.Failed -> {
                    val detail = sanitizeTunnelLogDetail(DesktopPlatform.lastElevationError())?.let { " detail=$it" }.orEmpty()
                    logs.trace(TUNNEL_TAG, "portable: start failed reason=helper_unavailable$detail")
                    updateStatus(ServiceStatus(state = "unavailable", error = "service_unavailable", mode = "portable"))
                    message.value = text(
                        "Не удалось запустить портативный туннель или прокси-режим Yumi.",
                        "Could not start the portable Yumi tunnel or proxy helper.",
                    )
                    return
                }
                PortableHelperStartOutcome.StartedProxyFallback -> {
                    startedProxyFallback = true
                    logs.trace(TUNNEL_TAG, "portable: started fallback=proxy")
                }
                PortableHelperStartOutcome.StartedTun, PortableHelperStartOutcome.AlreadyRunning -> Unit
            }
        }
        val request = try {
            ConnectRequestFactory.create(
                node = node,
                settings = settings.value,
                desktop = desktop.value,
                providerProfile = profiles.providerProfileFor(node),
                dnsOverride = profiles.selectedDnsProfile()?.url,
            )
        } catch (error: Exception) {
            logs.trace(TUNNEL_TAG, "connect: request_failed error=${error::class.simpleName}")
            throw error
        }
        // Preserve geo/service metadata while the connect command is in flight. Dropping it
        // makes afterStatus mistake the next poll for newly downloaded databases and reconnect.
        val hotSwap = status.value.state == "connected"
        val opts = request.options
        val provRules = opts?.providerProfile?.rules?.size ?: 0
        val provDns = opts?.providerProfile?.dns?.servers?.size ?: 0
        logs.trace(
            TUNNEL_TAG,
            "connect: start protocol=${node.protocol.label} hotSwap=$hotSwap " +
                "mode=${if (isPortable) "portable" else "service"} " +
                "split=${opts?.splitMode ?: "none"} apps=${opts?.applications?.size ?: 0} " +
                "providerRules=$provRules providerDns=$provDns",
        )
        if (hotSwap) {
            switching.value = true
        } else updateStatus(status.value.copy(state = "connecting", nodeId = node.id, error = null, detail = null))
        try {
            requestedNode = node
            val reply = backend.request(request)
            updateStatus(reply)
            if (startedProxyFallback && !proxyFallbackNotified) {
                proxyFallbackNotified = true
                if (reply.mode == "local_proxy" || DesktopPlatform.isMac) {
                    localProxyNotified = true
                }
                message.value = proxyFallbackNotice(reply)
            }
            val replyError = reply.error?.takeIf { it.isNotBlank() }
            if (replyError == "hot_swap_failed") {
                if (reply.nodeId != node.id) requestedNode = null
                val summary = text("Не удалось сменить сервер. Предыдущее соединение сохранено.", "Could not switch servers. The previous connection is still active.")
                val detail = reply.detail?.trim()?.takeIf { it.isNotEmpty() }
                logs.trace(
                    TUNNEL_TAG,
                    "connect: hot_swap_failed" + (sanitizeTunnelLogDetail(detail)?.let { " detail=$it" } ?: ""),
                )
                message.value = if (detail != null) "$summary\n\n$detail" else summary
            } else if (hotSwap && reply.state == "connected" && replyError != null) {
                if (reply.nodeId != node.id) requestedNode = null
                val detail = reply.detail?.trim()?.takeIf { it.isNotEmpty() }
                val summary = serviceError(this, replyError, includeUnknown = detail == null)
                logs.trace(
                    TUNNEL_TAG,
                    "connect: hot_swap_rejected error=$replyError" + (sanitizeTunnelLogDetail(detail)?.let { " detail=$it" } ?: ""),
                )
                message.value = if (detail != null) "$summary\n\n$detail" else summary
            }
        } finally { switching.value = false }
    }
    private data class QueuedSettingsApply(
        val immediate: Boolean,
        val gen: Long,
        val wake: CompletableDeferred<Unit>?,
        val prevWake: CompletableDeferred<Unit>?,
    )

    fun selectNode(id: String): Job {
        val gen = selectNodeGen.incrementAndGet()
        lateinit var job: Job
        job = scope.launch(ioDispatcher, start = CoroutineStart.LAZY) {
            try {
                val target = synchronized(settingsLock) {
                    if (selectNodeGen.get() != gen) return@launch
                    val node = profiles.nodes.firstOrNull { it.id == id } ?: return@launch
                    profiles.selectNode(id)
                    node
                }
                failoverSwitchJob?.cancel()
                failoverSwitchJob = null
                forgetFailoverHome()
                if (status.value.state !in listOf("connected", "connecting") && !serviceInstalling.value) return@launch
                commands.withLock {
                    if (selectNodeGen.get() != gen) return@withLock
                    if (status.value.state !in listOf("connected", "connecting")) return@withLock
                    failoverSwitchJob?.cancel()
                    failoverSwitchJob = null
                    forgetFailoverHome()
                    cancelSpeed()
                    connectNode(target)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message.value = text("Не удалось выполнить действие. Проверьте данные и повторите.", "Operation failed. Check your input and retry.")
            } finally {
                activeSwitchJob.compareAndSet(job, null)
            }
        }
        activeSwitchJob.set(job)
        job.start()
        return job
    }
    private fun currentReconnectKey(
        appSettings: AppSettings = settings.value,
        desktopSettings: DesktopSettings = desktop.value,
    ): ConnectReconnectKey = ConnectRequestFactory.reconnectKey(
        settings = appSettings,
        desktop = desktopSettings,
        dnsOverride = profiles.selectedDnsProfile()?.url,
        providerProfile = (activeNode.value ?: profiles.selectedNode())?.let(profiles::providerProfileFor),
    )

    fun changeSettings(transform: (AppSettings) -> AppSettings, reconnect: Boolean = false) = action {
        val queued = synchronized(settingsLock) {
            val previous = currentReconnectKey()
            settings.update(transform)
            val updated = settings.value
            if (!updated.autoFailover || !updated.returnHome) {
                forgetFailoverHome()
            }
            if (previous != currentReconnectKey()) prepareSettingsApplyLocked(previous) else null
        }
        // UI/client-only settings (theme, palette, language, ping mode, autoSelect/failover, etc.)
        // and no-op clicks never acquire the tunnel command lock or trigger a reconnect, even if reconnect=true.
        if (queued != null) finishSettingsApply(queued)
    }
    fun changeDesktop(next: DesktopSettings, reconnect: Boolean = false) = changeDesktop({ next }, reconnect)
    fun changeDesktop(transform: (DesktopSettings) -> DesktopSettings, reconnect: Boolean = false) = action {
        var loweringShield = false
        val queued = synchronized(settingsLock) {
            val before = desktop.value
            val previous = currentReconnectKey(desktopSettings = before)
            var next = transform(before).syncActiveRules()
            if (next.launchAtLogin != before.launchAtLogin) {
                if (portable.enabled && next.launchAtLogin) {
                    next = next.copy(launchAtLogin = false)
                    message.value = text(
                        "Автозапуск при входе отключён в портативном режиме, чтобы не оставлять записей в системе и не ломаться при переносе папки.",
                        "Launch at sign-in is disabled in Portable Mode so Yumi leaves no system entries and does not break when moved.",
                    )
                } else if (!portable.enabled) {
                    DesktopPlatform.setLaunchAtLogin(next.launchAtLogin)
                }
            }
            loweringShield = before.killSwitch && !next.killSwitch
            desktop.update { next }
            if (!next.connectOnLaunch) startupConnectPending = false
            if (previous != currentReconnectKey(desktopSettings = desktop.value)) prepareSettingsApplyLocked(previous) else null
        }
        if (queued != null) {
            finishSettingsApply(queued)
        } else if (loweringShield) {
            // Switching the kill switch off while it holds a dead tunnel means "give me my
            // internet back", not "next time": the block comes down now.
            commands.withLock {
                if (status.value.killSwitch && status.value.state != "connecting") {
                    updateStatus(backend.request(ServiceRequest(command = "disconnect")))
                }
            }
        }
    }

    private fun prepareSettingsApplyLocked(previous: ConnectReconnectKey): QueuedSettingsApply? {
        val initialState = status.value.state
        if (initialState !in listOf("connected", "connecting") && !serviceInstalling.value) return null
        if (settingsBurstBaseKey == null) settingsBurstBaseKey = previous
        val gen = settingsApplyGen.incrementAndGet()
        val prevWake = pendingSettingsWake
        if (initialState == "connecting") {
            pendingSettingsWake = null
            return QueuedSettingsApply(immediate = true, gen = gen, wake = null, prevWake = prevWake)
        }
        val wake = CompletableDeferred<Unit>()
        pendingSettingsWake = wake
        return QueuedSettingsApply(immediate = false, gen = gen, wake = wake, prevWake = prevWake)
    }

    private suspend fun finishSettingsApply(queued: QueuedSettingsApply) {
        queued.prevWake?.complete(Unit)
        if (queued.immediate) {
            commands.withLock { applyConnectionSettings() }
            return
        }
        val wake = queued.wake!!
        if (settingsApplyDebounceMillis > 0L) {
            withTimeoutOrNull(settingsApplyDebounceMillis) { wake.await() }
        }
        if (settingsApplyGen.get() != queued.gen) return
        commands.withLock {
            if (settingsApplyGen.get() != queued.gen) return@withLock
            val base = synchronized(settingsLock) {
                val captured = settingsBurstBaseKey
                settingsBurstBaseKey = null
                if (pendingSettingsWake === wake) pendingSettingsWake = null
                captured
            }
            val currentState = status.value.state
            if (currentState !in listOf("connected", "connecting")) {
                if (!desktop.value.killSwitch && status.value.killSwitch) {
                    updateStatus(backend.request(ServiceRequest(command = "disconnect")))
                }
                return@withLock
            }
            if (base != null && currentReconnectKey() == base) {
                // Net tunnel-affecting change cancelled out within the debounce window (e.g. A -> B -> A).
                settingsReconnectPending = false
                return@withLock
            }
            applyConnectionSettings()
        }
    }

    private suspend fun applyConnectionSettings() {
        if (status.value.state == "connected") {
            settingsReconnectPending = false
            cancelSpeed()
            reconnectActive()
        } else if (status.value.state == "connecting") {
            // The worker is still starting with the previous snapshot. Apply the latest saved
            // settings as soon as it acknowledges, including several changes made during startup.
            settingsReconnectPending = true
        }
    }
    private suspend inline fun <T> withBusy(block: () -> T): T {
        if (busyCount.incrementAndGet() > 0) busy.value = true
        try { return block() }
        finally { if (busyCount.decrementAndGet() == 0) busy.value = false }
    }

    private suspend fun importDns(dnsProfiles: List<DnsProfile>) {
        val first = dnsProfiles.firstOrNull() ?: error("No DNS profile")
        val queued = synchronized(settingsLock) {
            val previous = currentReconnectKey()
            profiles.addDnsProfiles(dnsProfiles)
            profiles.selectDnsProfile(first.id)
            settings.update { it.copy(remoteDns = first.url) }
            if (previous != currentReconnectKey()) prepareSettingsApplyLocked(previous) else null
        }
        if (queued != null) finishSettingsApply(queued)
    }

    fun addDnsProfile(raw: String): Boolean {
        val parsed = DnsUriParser.parse(raw) ?: return false
        action { importDns(listOf(parsed)) }
        return true
    }

    fun selectDnsProfile(id: String?) = action {
        val queued = synchronized(settingsLock) {
            val previous = currentReconnectKey()
            profiles.selectDnsProfile(id)
            if (previous != currentReconnectKey()) prepareSettingsApplyLocked(previous) else null
        }
        if (queued != null) finishSettingsApply(queued)
    }

    fun removeDnsProfile(id: String) = action {
        val queued = synchronized(settingsLock) {
            val previous = currentReconnectKey()
            profiles.removeDnsProfile(id)
            if (previous != currentReconnectKey()) prepareSettingsApplyLocked(previous) else null
        }
        if (queued != null) finishSettingsApply(queued)
    }

    fun addCustomRule(ruleAction: CustomRules.Action, raw: String): Boolean {
        val normalized = CustomRules.normalize(raw) ?: return false
        changeSettings({ it.copy(customRules = it.customRules.adding(ruleAction, normalized)) })
        return true
    }

    fun removeCustomRule(ruleAction: CustomRules.Action, entry: String) {
        changeSettings({ it.copy(customRules = it.customRules.removing(ruleAction, entry)) })
    }

    fun importText(raw: String) = action {
        val value = raw.trim()
        require(value.isNotEmpty())
        when (val deepLink = DeepLinkParser.parse(value)) {
            is DeepLinkPayload.AddSubscription -> {
                val transfer = SubscriptionTransfer(
                    name = deepLink.name ?: text("Подписка", "Subscription"),
                    url = deepLink.url,
                )
                val validated = requireNotNull(transfer.validate())
                val subscription = profiles.upsertSubscriptionSource(validated.name, validated.url, null, emptyMap())
                refresh(subscription, notifyOnFailure = true)
            }
            is DeepLinkPayload.AddNodes -> {
                val supported = deepLink.nodes.mapNotNull(XrayConfigFactory::carriable)
                require(supported.isNotEmpty())
                profiles.addNodes(supported.map { it.copy(subscriptionId = null) })
            }
            is DeepLinkPayload.AddDns -> importDns(deepLink.profiles)
            is DeepLinkPayload.BillingReturn -> {
                val subs = profiles.state.value.subscriptions
                val targets = subs.firstOrNull { it.id == deepLink.subscriptionId }?.let(::listOf)
                    ?: subs.filter { it.enabled }
                targets.forEach { refresh(it) }
                if (targets.isNotEmpty()) message.value = strings.get(R.string.billing_renewed_ok)
            }
            is DeepLinkPayload.Unsupported -> {
                val parsed = SubscriptionParser.parse(value, "manual")
                if (parsed is SubscriptionBody.Nodes) {
                    val supported = parsed.nodes.mapNotNull(XrayConfigFactory::carriable)
                    require(supported.isNotEmpty())
                    profiles.addNodes(supported.map { it.copy(subscriptionId = null) })
                } else {
                    val dns = DnsUriParser.parseAll(value)
                    if (dns.isNotEmpty()) importDns(dns)
                    else error("Unsupported import payload")
                }
            }
        }
    }

    suspend fun refresh(subscription: Subscription, notifyOnFailure: Boolean = false) = subscriptions.withLock {
        withBusy {
            when (val result = (fetchSubscription ?: subscriptionService::fetch).invoke(subscription)) {
                is SubscriptionUpdate.Success -> if (profiles.state.value.subscriptions.any { it.id == subscription.id }) {
                    val (added, removed) = profiles.applySubscriptionUpdate(
                        subscriptionId = subscription.id,
                        fetchedNodes = result.nodes,
                        userInfo = result.subscription.userInfo,
                        remoteTitle = result.subscription.remoteTitle,
                        webPageUrl = result.subscription.webPageUrl,
                        providerRouting = result.providerRouting,
                        billingManifestUrl = result.subscription.billingManifestUrl,
                        paymentUrl = result.subscription.paymentUrl,
                        supportUrl = result.subscription.supportUrl,
                    )
                    pruneStaleFailoverNodes()
                    logs.trace(
                        SUB_TAG,
                        "refresh: ok nodes=${result.nodes.size} added=$added removed=$removed " +
                            "latencies=${profiles.state.value.latencies.size}",
                    )
                }
                is SubscriptionUpdate.Failure -> {
                    val errorText = result.message.ifBlank { text("Не удалось обновить подписку", "Subscription refresh failed") }
                    profiles.recordSubscriptionError(subscription.id, errorText, result.metadata)
                    logs.trace(SUB_TAG, "refresh: failed")
                    if (notifyOnFailure) message.value = errorText
                }
            }
        }
    }

    fun openSubscriptionBilling(subscriptionId: String) {
        val sub = profiles.state.value.subscriptions.firstOrNull { it.id == subscriptionId } ?: return
        when {
            sub.billingManifestUrl != null -> {
                billingSheet.value = BillingDialogState(subscription = sub, loading = true)
                action { loadBillingManifest(sub) }
            }
            sub.paymentUrl != null -> {
                val safe = sanitizeBillingUrl(sub.paymentUrl)
                if (safe == null) {
                    message.value = strings.get(R.string.billing_error_unsafe_url)
                } else if (!openExternalUrl(safe)) {
                    message.value = strings.get(R.string.billing_error_browser_missing)
                }
            }
            sub.webPageUrl != null -> openSubscriptionPortal(subscriptionId)
        }
    }

    fun openSubscriptionPortal(subscriptionId: String) {
        val sub = profiles.state.value.subscriptions.firstOrNull { it.id == subscriptionId } ?: return
        openExternalBillingUrl(sub.webPageUrl.orEmpty())
    }

    fun openSubscriptionSupport(subscriptionId: String) {
        val sub = profiles.state.value.subscriptions.firstOrNull { it.id == subscriptionId } ?: return
        openExternalBillingUrl(sub.supportUrl.orEmpty())
    }

    fun openExternalBillingUrl(url: String) {
        val safe = sanitizePortalUrl(url)
        if (safe == null) {
            message.value = strings.get(R.string.billing_error_unsafe_url)
            return
        }
        billingSheet.value = null
        if (!openExternalUrl(safe)) {
            message.value = strings.get(R.string.billing_error_browser_missing)
        }
    }

    fun retryBillingManifest() {
        val sub = billingSheet.value?.subscription ?: return
        billingSheet.value = BillingDialogState(subscription = sub, loading = true)
        action { loadBillingManifest(sub) }
    }

    fun dismissBillingSheet() {
        billingSheet.value = null
    }

    fun clearBillingCheckoutError() {
        billingSheet.update { it?.copy(checkoutError = null) }
    }

    fun submitBillingCheckout(
        planId: String?,
        addonId: String?,
        paymentMethod: String,
        promoCode: String?,
    ) {
        val current = billingSheet.value ?: return
        val endpoint = current.manifest?.checkout?.endpoint
        if (endpoint.isNullOrBlank()) {
            billingSheet.update {
                it?.copy(checkoutError = strings.get(R.string.billing_error_no_checkout))
            }
            return
        }
        billingSheet.update { it?.copy(submitting = true, checkoutError = null) }
        action {
            val request = BillingCheckoutRequest(
                planId = planId,
                addonId = addonId,
                paymentMethod = paymentMethod,
                promoCode = promoCode?.trim()?.takeIf { it.isNotEmpty() },
                returnUrl = "yumi://billing/return?sub_id=${current.subscription.id}",
            )
            when (
                val result = billingService.createCheckout(
                    endpoint = endpoint,
                    request = request,
                    acceptLanguage = Locale.getDefault().toLanguageTag(),
                )
            ) {
                is BillingResult.Success -> {
                    billingSheet.value = null
                    if (!openExternalUrl(result.value.paymentUrl)) {
                        message.value = strings.get(R.string.billing_error_browser_missing)
                    }
                }
                is BillingResult.Failure -> {
                    billingSheet.update {
                        if (it?.subscription?.id == current.subscription.id) {
                            it.copy(submitting = false, checkoutError = result.message)
                        } else {
                            it
                        }
                    }
                }
            }
        }
    }

    private suspend fun loadBillingManifest(sub: Subscription) {
        val url = sub.billingManifestUrl ?: return
        val result = billingService.fetchManifest(
            manifestUrl = url,
            acceptLanguage = Locale.getDefault().toLanguageTag(),
        )
        billingSheet.update { state ->
            if (state?.subscription?.id != sub.id) {
                state
            } else {
                when (result) {
                    is BillingResult.Success -> state.copy(loading = false, manifest = result.value, loadError = null)
                    is BillingResult.Failure -> state.copy(loading = false, loadError = result.message)
                }
            }
        }
    }

    fun refreshAll() = action {
        withBusy {
            profiles.state.value.subscriptions.filter { it.enabled }.forEach { refresh(it) }
        }
    }

    /**
     * Registers the tunnel service to whoever is running this window.
     *
     * The service admits one account and it is picked when the service is installed — which, on a
     * machine where the elevation prompt is answered by a separate administrator, is not the
     * account that will ever open Yumi. Nothing in the old design could say so: the app was
     * refused, reported "service unavailable", and advised installing the service that was already
     * running. This is the way out of that, and it costs one elevation prompt.
     *
     * Nothing is reported on success. The status poll is running at one hertz and will say what
     * happened a second later, in the place the user is already looking.
     */
    fun repairService() = action { commands.withLock { prepareService() } }

    private suspend fun prepareService(): Boolean {
        serviceInstalling.value = true
        try {
            logs.trace(TUNNEL_TAG, "repair: start")
            when (serviceInstaller?.invoke() ?: DesktopPlatform.repairService()) {
                ServiceRepair.Done -> {
                    repeat(155) { attempt ->
                        updateStatus(backend.request(ServiceRequest(command = "status")))
                        if (status.value.state != "unavailable") {
                            logs.trace(TUNNEL_TAG, "repair: done state=${status.value.state}")
                            return true
                        }
                        delay(if (attempt < 10) 50L else 100L)
                    }
                    logs.trace(TUNNEL_TAG, "repair: failed reason=service_unresponsive_after_install")
                    message.value = text("Служба установлена, но не ответила. Повторите подключение.", "The service was installed but did not respond. Retry the connection.")
                }
                ServiceRepair.Declined -> {
                    logs.trace(TUNNEL_TAG, "repair: declined")
                }
                ServiceRepair.Unavailable -> {
                    val detail = sanitizeTunnelLogDetail(DesktopPlatform.lastElevationError())?.let { " detail=$it" }.orEmpty()
                    logs.trace(TUNNEL_TAG, "repair: failed reason=unavailable$detail")
                    message.value = text(
                        "Не удалось установить или запустить службу Yumi.",
                        "Could not install or start the Yumi service.",
                    )
                }
            }
            return false
        } finally { serviceInstalling.value = false }
    }

    /** Refreshes every enabled subscription immediately on launch without a staleness floor. */
    private suspend fun refreshOnStartup() {
        profiles.state.value.subscriptions
            .filter { it.enabled }
            .forEach { refresh(it) }
    }

    /**
     * Everything enabled that has gone longer than the chosen periodic interval without answering.
     *
     * Measured against each subscription's persisted `lastUpdatedEpochMillis`.
     */
    private suspend fun refreshDue() {
        val due = settings.value.subscriptionUpdateMinutes.coerceAtLeast(10) * 60_000L
        val now = clock()
        profiles.state.value.subscriptions
            .filter { it.enabled && now - (it.lastUpdatedEpochMillis ?: 0L) >= due }
            .forEach { refresh(it) }
    }
    private suspend fun disconnectIfMatches(matches: (ProxyNode) -> Boolean) {
        val active = activeNode.value
        val saved = connection.value.node
        if (((active != null && matches(active)) || (saved != null && matches(saved))) &&
            (status.value.state in listOf("connecting", "connected", "disconnecting") || status.value.killSwitch)
        ) {
            cancelSpeed()
            logs.trace(TUNNEL_TAG, "disconnect: requested reason=active_node_removed")
            updateStatus(backend.request(ServiceRequest(command = "disconnect")))
        }
    }

    fun removeSubscription(id: String) = action {
        commands.withLock {
            disconnectIfMatches { it.subscriptionId == id }
            profiles.removeSubscription(id)
            pruneStaleFailoverNodes()
            if (connection.value.node?.subscriptionId == id) {
                connection.update { ActiveConnection() }
            }
        }
    }

    fun setSubscriptionEnabled(id: String, enabled: Boolean) = action {
        commands.withLock {
            if (!enabled) {
                disconnectIfMatches { it.subscriptionId == id }
                if (connection.value.node?.subscriptionId == id) {
                    connection.update { ActiveConnection() }
                }
            }
            profiles.setSubscriptionEnabled(id, enabled)
        }
    }

    fun removeNode(id: String) = action {
        commands.withLock {
            disconnectIfMatches { it.id == id }
            profiles.removeNode(id)
            pruneStaleFailoverNodes()
            if (connection.value.node?.id == id) {
                connection.update { ActiveConnection() }
            }
        }
    }

    fun filteredServers(
        nodes: List<ProxyNode> = profiles.nodes,
        query: String = serverQuery.value,
        appSettings: AppSettings = settings.value,
        latencies: Map<String, LatencyResult> = profiles.state.value.latencies,
        sourceFilter: String? = serverSourceFilter.value,
        autoOnly: Boolean = serverAutoOnly.value,
        sources: Map<String, String> = profiles.state.value.subscriptions.associate { it.id to (it.remoteTitle ?: it.name) },
    ): List<ProxyNode> {
        val facetFiltered = ServerFilter.filterNodes(nodes, appSettings)
        val scoped = if (sourceFilter == null && !autoOnly) {
            facetFiltered
        } else {
            facetFiltered.filter { node ->
                if (autoOnly && node.group == null) return@filter false
                if (sourceFilter != null) {
                    val nodeSource = node.subscriptionId ?: MANUAL_SOURCE_FILTER
                    if (nodeSource != sourceFilter) return@filter false
                }
                true
            }
        }
        val needle = query.trim().lowercase(Locale.ROOT)
        val russian = strings.russian
        val europeLabel = if (russian) "Европа" else "Europe"
        val otherLabel = if (russian) "Другие" else "Other"
        val countryNameCache = if (needle.isNotEmpty()) HashMap<String, String>() else null
        val queried = if (needle.isEmpty()) {
            scoped
        } else {
            scoped.filter { node ->
                if (node.name.lowercase(Locale.ROOT).contains(needle)) return@filter true
                if (node.server.lowercase(Locale.ROOT).contains(needle)) return@filter true
                if (node.protocol.label.lowercase(Locale.ROOT).contains(needle)) return@filter true
                val sourceTitle = node.subscriptionId?.let { sources[it] }
                if (sourceTitle != null && sourceTitle.lowercase(Locale.ROOT).contains(needle)) return@filter true
                val iso = WorldMap.countryCodeOf(node.name)
                if (iso != null) {
                    if (iso.lowercase(Locale.ROOT) == needle) return@filter true
                    val localized = countryNameCache!!.getOrPut(iso) {
                        ServerListHelpers.countryDisplayName(iso, russian, europeLabel, otherLabel).lowercase(Locale.ROOT)
                    }
                    if (localized.contains(needle)) return@filter true
                }
                false
            }
        }
        return ServerListHelpers.sortNodes(queried, appSettings.serverSort, latencies)
    }

    /** collectLatest cancels and joins the previous sweep before starting this one. */
    fun matchingServers(): List<ProxyNode> = filteredServers()

    fun searchServers(query: String) {
        serverQuery.value = query
        if (pinging.value && !pingRequests.value.isAutoContinuation) ping()
    }

    fun setServerSourceFilter(sourceId: String?) {
        serverSourceFilter.value = sourceId
        if (pinging.value && !pingRequests.value.isAutoContinuation) ping()
    }

    fun setServerAutoOnly(enabled: Boolean) {
        serverAutoOnly.value = enabled
        if (pinging.value && !pingRequests.value.isAutoContinuation) ping()
    }

    fun setServerGroupByCountry(enabled: Boolean) {
        serverGroupByCountry.value = enabled
    }

    fun clearCountryFilter() {
        val hadCountries = settings.value.serverFilterCountries.isNotEmpty()
        settings.update { it.copy(serverFilterCountries = emptySet(), serverFilterCountryMode = CountryFilterMode.Include) }
        if (hadCountries && pinging.value) ping()
    }

    fun toggleProtocolFilter(protocol: Protocol) {
        settings.update { current ->
            val resolved = ServerFilter.resolveProtocols(profiles.nodes, current.serverFilterProtocols)
            val next = if (protocol in resolved) resolved - protocol else resolved + protocol
            current.copy(serverFilterProtocols = next)
        }
        if (pinging.value) ping()
    }

    fun toggleCountryFilter(code: String) {
        val clean = code.trim().uppercase()
        settings.update { current ->
            val resolved = ServerFilter.resolveCountries(profiles.nodes, current.serverFilterCountries)
            val next = if (clean in resolved) resolved - clean else resolved + clean
            current.copy(serverFilterCountries = next)
        }
        if (pinging.value) ping()
    }

    fun setCountryFilterMode(mode: CountryFilterMode) {
        settings.update { it.copy(serverFilterCountryMode = mode) }
        if (pinging.value) ping()
    }

    fun setCountryFilterSort(sort: CountryFilterSort) {
        settings.update { it.copy(serverFilterCountrySort = sort) }
    }

    fun setServerSort(sort: ServerSort) {
        settings.update { it.copy(serverSort = sort) }
    }

    fun resetServerFilters(clearQuery: Boolean = false) {
        val hadFacet = settings.value.serverFilterProtocols.isNotEmpty() ||
            settings.value.serverFilterCountries.isNotEmpty() ||
            serverSourceFilter.value != null ||
            serverAutoOnly.value ||
            (clearQuery && serverQuery.value.isNotBlank())
        if (clearQuery) serverQuery.value = ""
        serverSourceFilter.value = null
        serverAutoOnly.value = false
        settings.update {
            it.copy(
                serverFilterProtocols = emptySet(),
                serverFilterCountries = emptySet(),
                serverFilterCountryMode = CountryFilterMode.Include,
                serverSort = ServerSort.Default,
            )
        }
        if (hadFacet && pinging.value) ping()
    }

    fun selectFastestMatch(candidates: List<ProxyNode> = matchingServers()): ProxyNode? {
        val fastest = ServerListHelpers.findFastest(candidates, profiles.state.value.latencies) ?: return null
        selectNode(fastest.id)
        return fastest
    }

    fun selectFastestServer() {
        val candidates = filteredServers(query = "")
        if (profiles.nodes.isNotEmpty() && candidates.isEmpty()) {
            message.value = text("По активным фильтрам серверы не найдены.", "No servers match the active filters.")
            return
        }
        val fastest = ServerListHelpers.findFastest(candidates, profiles.state.value.latencies)
        if (fastest == null) {
            message.value = strings.get(R.string.message_measure_first)
            return
        }
        selectNode(fastest.id)
    }

    fun pingNode(id: String) {
        val node = profiles.nodes.firstOrNull { it.id == id } ?: return
        val mode = settings.value.pingMode
        lateinit var job: Job
        job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                val result = try { probeSingle(node, mode) }
                catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { LatencyResult(node.id, 0, System.currentTimeMillis(), failed = true) }
                ensureActive()
                if (profiles.allNodes.any { it.id == result.nodeId }) profiles.recordLatency(result)
            } finally {
                if (singlePingJobs.remove(id, job)) {
                    pingingNodeIds.update { it - id }
                }
            }
        }
        if (singlePingJobs.putIfAbsent(id, job) != null) {
            job.cancel()
            return
        }
        pingingNodeIds.update { it + id }
        job.start()
    }

    fun ping() { val nodes = matchingServers(); pingRequests.update { PingRequest(it.sequence + 1, nodes) } }
    fun pingAndTrack(): Long {
        val nodes = matchingServers()
        return pingRequests.updateAndGet { PingRequest(it.sequence + 1, nodes) }.sequence
    }
    fun pingAll() { val nodes = profiles.nodes; pingRequests.update { PingRequest(it.sequence + 1, nodes) } }
    fun cancelPing() { pingRequests.update { PingRequest(it.sequence + 1, emptyList()) } }

    fun diagnosticLogHeader(): String {
        val st = status.value
        val app = settings.value
        val desk = desktop.value
        val mode = st.mode.ifBlank { if (isPortable) "portable" else "service" }
        val err = st.error?.takeIf { it.isNotBlank() } ?: "none"
        return buildString {
            appendLine("# Yumi Desktop $AppVersion (${System.getProperty("os.name").orEmpty()} ${System.getProperty("os.version").orEmpty()})")
            append("# mode=$mode state=${st.state} error=$err split=${desk.splitMode} ")
            append("apps=${if (desk.applicationsEnabled) desk.applications.size else 0} ")
            append("domains=${if (desk.sitesEnabled) desk.domains.size else 0} ")
            append("networks=${if (desk.sitesEnabled) desk.networks.size else 0} ")
            append("providerRouting=${app.providerRouting} bypassRU=${desk.bypassRussia} geoReady=${st.geoReady}")
        }
    }

    fun exportDiagnosticLogs(content: String): File? = runCatching {
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd-HHmmss", Locale.US).format(java.util.Date())
        val downloads = File(System.getProperty("user.home").orEmpty(), "Downloads")
        val targetDir = if (downloads.isDirectory && downloads.canWrite()) downloads else directory
        targetDir.mkdirs()
        val out = File(targetDir, "yumi-desktop-$stamp.log.txt")
        out.writeText(content, Charsets.UTF_8)
        out
    }.getOrNull()

    fun refreshServiceLogs(): Job {
        serviceLogsRefreshing.value = true
        return scope.launch(ioDispatcher) {
            try {
                val reply = runCatching { backend.request(ServiceRequest(command = "logs")) }.getOrNull()
                if (reply?.logs != null) {
                    serviceLogs.value = reply.logs.orEmpty()
                }
            } finally {
                serviceLogsRefreshing.value = false
            }
        }
    }

    private suspend fun measureServers(
        nodes: List<ProxyNode>,
        initialCompleted: Int = 0,
        totalCount: Int = nodes.size,
        isAutoContinuation: Boolean = false,
    ) = coroutineScope {
        val pending = java.util.concurrent.ConcurrentLinkedQueue<LatencyResult>()
        val completed = AtomicInteger(0)
        val okCount = AtomicInteger(0)
        val failCount = AtomicInteger(0)
        var total = totalCount.coerceAtLeast(nodes.size)
        val startedAt = monotonicMillis()
        fun flush() {
            val batch = buildList { while (true) add(pending.poll() ?: break) }
            if (batch.isNotEmpty()) {
                val ids = profiles.allNodes.mapTo(HashSet()) { it.id }
                profiles.recordLatencies(batch.filter { it.nodeId in ids })
            }
            pingProgress.value = (initialCompleted + completed.get()).coerceAtMost(total) to total
        }
        val writer = launch { while (isActive) { delay(250); flush() } }
        val mode = settings.value.pingMode
        logs.trace(
            PING_TAG,
            "sweep: start targets=${nodes.size} initialCompleted=$initialCompleted total=$total " +
                "mode=$mode autoContinuation=$isAutoContinuation",
        )
        suspend fun runPass(passNodes: List<ProxyNode>) {
            if (passNodes.isEmpty()) return
            val remaining = java.util.concurrent.ConcurrentLinkedQueue(passNodes)
            if (measureLatency == null && backend !is DemoBackend) {
                latencyTester.measureAll(passNodes, mode) { result ->
                    pending.add(result)
                    completed.incrementAndGet()
                    if (result.failed) failCount.incrementAndGet() else okCount.incrementAndGet()
                }
            } else {
                coroutineScope {
                    List(minOf(16, passNodes.size)) {
                        launch {
                            while (isActive) {
                                val node = remaining.poll() ?: break
                                val result = probeSingle(node, mode)
                                ensureActive()
                                pending.add(result)
                                completed.incrementAndGet()
                                if (result.failed) failCount.incrementAndGet() else okCount.incrementAndGet()
                            }
                        }
                    }.joinAll()
                }
            }
        }
        var cancelled = false
        var followUpCount = 0
        try {
            runPass(nodes)
            flush()
            if (isAutoContinuation && isActive && settings.value.autoSelectFastest) {
                val attemptedIds = nodes.mapTo(HashSet(nodes.size * 2)) { it.id }
                val currentFiltered = ServerFilter.filterNodes(profiles.nodes, settings.value)
                    .filter { it.settings != ProxySettings.Direct }
                val latenciesNow = profiles.state.value.latencies
                val newlyAdded = reconcileDesktopContinuationTargets(
                    queued = emptyList(),
                    currentFiltered = currentFiltered,
                    latencies = latenciesNow,
                    nowMillis = clock(),
                    alreadyAttemptedIds = attemptedIds,
                )
                if (newlyAdded.isNotEmpty()) {
                    followUpCount = newlyAdded.size
                    total = maxOf(total, initialCompleted + completed.get() + newlyAdded.size)
                    logs.trace(
                        PING_TAG,
                        "continuation: follow-up probing ${newlyAdded.size} newly visible unmeasured/stale nodes",
                    )
                    runPass(newlyAdded)
                }
            }
            writer.cancelAndJoin()
            ensureActive()
            flush()
            profiles.flush()
        } catch (e: CancellationException) {
            cancelled = true
            throw e
        } finally {
            writer.cancel()
            val elapsedMillis = (monotonicMillis() - startedAt).coerceAtLeast(0L)
            logs.trace(
                PING_TAG,
                "sweep: end targets=${nodes.size + followUpCount} followUp=$followUpCount " +
                    "completed=${completed.get()} ok=${okCount.get()} fail=${failCount.get()} " +
                    "cancelled=$cancelled autoContinuation=$isAutoContinuation elapsed=${elapsedMillis}ms",
            )
            // Cancelled sweeps deliberately discard their unfinished batch.
        }
    }
    fun startPairing() {
        pairingStartJob?.cancel()
        pairingStartJob = action {
            val found = withContext(Dispatchers.IO) { DesktopPlatform.localAddresses() }
            localAddresses.value = found
            if (selectedAddress.value !in found) selectedAddress.value = found.firstOrNull()
            currentCoroutineContext().ensureActive()
            pairing.start("Yumi Desktop")
        }
    }
    fun stopPairing() {
        pairingStartJob?.cancel()
        pairingStartJob = null
        pairing.stop()
    }
    /**
     * Runs one measurement, keeping the trace the screen draws.
     *
     * The tester reports a rate per sample and no history; the phone's does the same and its
     * screen has [SpeedTestState.series] to draw from, so the samples are collected here as they
     * arrive and handed back on the state. A phase ending files its trace under that phase, which
     * is what lets the results panel show the shape each direction was measured at rather than
     * only the average it settled on.
     */
    fun startSpeed() {
        synchronized(speedLock) {
            speedJob?.cancel()
            speed.value = SpeedTestState()
            val current = status.value
            if (current.state in listOf("connecting", "disconnecting")) {
                speedJob = null
                return
            }
            val probe = current.probe()
            speedJob = action {
                val myJob = currentCoroutineContext()[Job]
                var live = emptyList<Long>()
                var download = emptyList<Long>()
                var upload = emptyList<Long>()
                var phase = SpeedPhase.Idle
                SpeedTester(logs, strings).measure(probe, activeNode.value?.name).collect { next ->
                    currentCoroutineContext().ensureActive()
                    if (speedJob !== myJob || status.value.state in listOf("connecting", "disconnecting")) return@collect
                    if (next.phase != phase) {
                        when (phase) {
                            SpeedPhase.Download -> download = live
                            SpeedPhase.Upload -> upload = live
                            else -> Unit
                        }
                        live = emptyList()
                        phase = next.phase
                    }
                    if (next.liveBytesPerSecond > 0) live = (live + next.liveBytesPerSecond).takeLast(240)
                    synchronized(speedLock) {
                        if (speedJob === myJob) {
                            speed.value = next.copy(series = live, downloadSeries = download, uploadSeries = upload)
                        }
                    }
                }
            }
        }
    }
    fun cancelSpeed() {
        synchronized(speedLock) {
            speedJob?.cancel()
            speedJob = null
            speed.value = SpeedTestState()
        }
    }
    suspend fun close() {
        connectionGen.incrementAndGet()
        activeConnectJob.getAndSet(null)?.cancel()
        activeSwitchJob.getAndSet(null)?.cancel()
        cancelPendingSwitchesAndApplies()
        pairingStartJob?.cancel()
        runCatching { pairing.stop() }
        cancelSpeed()
        statusJob.cancel()
        refreshJob.cancel()
        pingJob.cancel()
        singlePingJobs.values.toList().forEach { it.cancel() }
        singlePingJobs.clear()
        pingingNodeIds.value = emptySet()
        connectionProbe?.cancel()
        tunnelMonitor?.cancel()
        failoverSwitchJob?.cancel()
        failoverSwitchJob = null
        resetFailoverSession()
        try {
            withTimeoutOrNull(5_000) {
                commands.withLock {
                    if (status.value.state in listOf("connected", "connecting", "disconnecting") || status.value.killSwitch) {
                        updateStatus(backend.request(ServiceRequest(command = "disconnect")))
                    }
                    if (backend is PortableTunnelBackend) {
                        backend.shutdown()
                    }
                }
            }
        } finally {
            runCatching { profiles.flush() }
            runCatching { connection.update { ActiveConnection() } }
            activeNode.value = null
            requestedNode = null
            scope.cancel()
        }
    }

    private companion object {
        const val AUTO_SELECT_TAG = "YumiAutoSelect"
        const val PING_TAG = "YumiPing"
        const val PROBE_TAG = "YumiProbe"
        const val FAILOVER_TAG = "YumiFailover"
        const val SUB_TAG = "YumiSub"
        const val TUNNEL_TAG = "YumiTunnel"
        const val DEFAULT_SETTINGS_DEBOUNCE_MILLIS = 120L
        const val FAST_STATUS_POLL_MILLIS = 60L
        const val GEO_STATUS_POLL_MILLIS = 250L
        const val STEADY_STATUS_POLL_MILLIS = 1_000L
        const val CONNECTION_CHECK_MILLIS = 15_000L
        /** Default TUN MTU for desktop builds; existing profiles stuck on Android's 9000 default migrate once to this. */
        const val DESKTOP_DEFAULT_MTU = 1500
        const val ANDROID_DEFAULT_MTU = 9000
        /** Freshness window for cached latency when picking the fastest server before connect. */
        const val AUTO_SELECT_FRESH_WINDOW_MILLIS = 30 * 60_000L
        /** Time budget for the pre-connect ping sweep when cached latencies are missing or stale. */
        const val AUTO_SELECT_SWEEP_BUDGET_MILLIS = 6_000L
        val DefaultProbe = TunnelHealthProbe()
        val DefaultCheckTunnel: suspend (ProbeEndpoint) -> Boolean = { DefaultProbe.reachable(it) }
    }
}

/**
 * Reconciles queued continuation candidates against the current live filtered node list and
 * freshness window so subscription refreshes arriving between wave 1 and continuation start never
 * leave rotated or newly added filtered servers unmeasured.
 */
internal fun reconcileDesktopContinuationTargets(
    queued: List<ProxyNode>,
    currentFiltered: List<ProxyNode>,
    latencies: Map<String, LatencyResult>,
    nowMillis: Long,
    freshWindowMillis: Long = 30 * 60_000L,
    alreadyAttemptedIds: Set<String> = emptySet(),
): List<ProxyNode> {
    if (currentFiltered.isEmpty()) return emptyList()
    val freshEnough = nowMillis - freshWindowMillis
    val filteredById = currentFiltered.associateBy { it.id }
    val seen = HashSet<String>(currentFiltered.size * 2)
    val result = ArrayList<ProxyNode>(currentFiltered.size)

    fun needsProbe(nodeId: String): Boolean {
        if (nodeId in alreadyAttemptedIds) return false
        val existing = latencies[nodeId]
        return existing == null || existing.measuredAtEpochMillis < freshEnough
    }

    for (node in queued) {
        val live = filteredById[node.id] ?: continue
        if (needsProbe(live.id) && seen.add(live.id)) {
            result.add(live)
        }
    }
    for (node in currentFiltered) {
        if (needsProbe(node.id) && seen.add(node.id)) {
            result.add(node)
        }
    }
    return result
}

/** Minimum interval between steady-state tunnelMonitor latency writes to profiles.json. */
internal const val MONITOR_LATENCY_PERSIST_INTERVAL_MILLIS = 5 * 60_000L

internal fun shouldPersistMonitorLatency(
    existing: LatencyResult?,
    nowMillis: Long,
    failed: Boolean = false,
    minPersistIntervalMillis: Long = MONITOR_LATENCY_PERSIST_INTERVAL_MILLIS,
): Boolean {
    if (existing == null) return true
    if (existing.failed != failed) return true
    if (!failed && existing.millis <= 0) return true
    val ageMillis = nowMillis - existing.measuredAtEpochMillis
    return ageMillis < 0L || ageMillis >= minPersistIntervalMillis
}

internal fun ServiceStatus.forUi(): ServiceStatus = copy(
    upload = 0,
    download = 0,
    geoUpdatedAt = if (geoUpdatedAt > 0) geoUpdatedAt / 60_000 * 60_000 else geoUpdatedAt,
)
