package com.yumi.desktop

import com.yumi.desktop.model.ProbeResultItem
import com.yumi.desktop.model.ProbeSpec
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.probeServiceExecutable
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

internal const val PROBE_BATCH_MAX_TARGETS = 24
internal const val PROBE_BATCH_MAX_BYTES = 256 * 1024
internal const val PROBE_STREAM_BATCH_MAX_TARGETS = 256
internal const val PROBE_STREAM_BATCH_MAX_BYTES = 512 * 1024

internal val PROBE_TARGET_VALIDATION_ERRORS = setOf(
    "forbidden_field",
    "invalid_host",
    "invalid_outbound",
    "invalid_headers",
    "invalid_probe_target",
    "invalid_fragment",
    "unsupported_protocol",
)

internal sealed interface ProbeCliOutcome {
    data class Results(val items: List<ProbeResultItem>) : ProbeCliOutcome
    data object ValidationError : ProbeCliOutcome
    data object UnavailableOrTimedOut : ProbeCliOutcome
}

internal sealed interface ProbeStreamOutcome {
    data object Completed : ProbeStreamOutcome
    data object ValidationError : ProbeStreamOutcome
    data object Unsupported : ProbeStreamOutcome
    data object UnavailableOrTimedOut : ProbeStreamOutcome
}

private val DefaultProbeJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }

/**
 * Splits a large [ProbeSpec] into bounded batches that stay comfortably below both the service's
 * 512-target validation cap and the 1 MiB IPC frame ceiling, while allowing progressive streaming
 * of latency results back to the UI.
 */
internal fun splitProbeBatches(
    spec: ProbeSpec,
    json: Json = DefaultProbeJson,
    maxTargets: Int = PROBE_BATCH_MAX_TARGETS,
    maxBytes: Int = PROBE_BATCH_MAX_BYTES,
): List<ProbeSpec> {
    if (spec.targets.isEmpty()) return emptyList()
    val limitTargets = maxTargets.coerceAtLeast(1)
    val batches = ArrayList<ProbeSpec>()
    var current = ArrayList<com.yumi.desktop.model.ProbeTargetSpec>(minOf(limitTargets, spec.targets.size))

    fun encodedBytes(targets: List<com.yumi.desktop.model.ProbeTargetSpec>): Int =
        json.encodeToString(ProbeSpec.serializer(), spec.copy(targets = targets)).toByteArray(Charsets.UTF_8).size

    for (target in spec.targets) {
        if (current.isEmpty()) {
            current.add(target)
            continue
        }
        val exceedsCount = current.size >= limitTargets
        val candidate = current + target
        if (exceedsCount || encodedBytes(candidate) > maxBytes) {
            batches.add(spec.copy(targets = current))
            current = ArrayList<com.yumi.desktop.model.ProbeTargetSpec>(limitTargets).apply { add(target) }
        } else {
            current.add(target)
        }
    }
    if (current.isNotEmpty()) {
        batches.add(spec.copy(targets = current))
    }
    return batches
}

/**
 * Parses `yumi-service --probe` stdout into [ProbeResultItem] entries.
 *
 * The Go CLI silences xray-core's default stdout logger, and this parser also defensively recovers
 * the JSON array payload if any stray diagnostic line precedes it (e.g. against an older binary).
 */
internal fun parseProbeCliOutput(raw: String, json: Json = DefaultProbeJson): List<ProbeResultItem>? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val serializer = ListSerializer(ProbeResultItem.serializer())
    runCatching { json.decodeFromString(serializer, trimmed) }.getOrNull()?.let { return it }
    val lines = trimmed.lineSequence().map(String::trim).filter(String::isNotEmpty).toList()
    for (line in lines.asReversed()) {
        if (line.startsWith("[") && line.endsWith("]")) {
            runCatching { json.decodeFromString(serializer, line) }.getOrNull()?.let { return it }
        }
    }
    return null
}

internal fun probeChunkTimeoutMillis(spec: ProbeSpec): Long {
    val perNode = spec.timeoutMillis.toLong().coerceAtLeast(500L)
    val targets = spec.targets.size.coerceAtLeast(1)
    val concurrency = spec.concurrency.coerceIn(1, 64)
    val waves = (targets + concurrency - 1) / concurrency
    return (perNode * waves + 20_000L).coerceIn(30_000L, 120_000L)
}

internal fun classifyProbeCliFailure(stderrText: String): ProbeCliOutcome {
    val firstLine = stderrText.lineSequence()
        .map(String::trim)
        .firstOrNull(String::isNotEmpty)
    return if (firstLine in PROBE_TARGET_VALIDATION_ERRORS) {
        ProbeCliOutcome.ValidationError
    } else {
        ProbeCliOutcome.UnavailableOrTimedOut
    }
}

internal suspend fun runProbeCliProcess(
    exe: File,
    spec: ProbeSpec,
    json: Json = DefaultProbeJson,
): ProbeCliOutcome = withContext(Dispatchers.IO) {
    val payload = json.encodeToString(ProbeSpec.serializer(), spec).toByteArray(Charsets.UTF_8)
    val timeoutMillis = probeChunkTimeoutMillis(spec)
    val result = withTimeoutOrNull(timeoutMillis) {
        val process = try {
            ProcessBuilder(exe.absolutePath, "--probe").start()
        } catch (_: Exception) {
            return@withTimeoutOrNull ProbeCliOutcome.UnavailableOrTimedOut
        }
        coroutineScope {
            val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    process.destroyForcibly()
                }
            }
            try {
                // Write stdin concurrently with draining stdout & stderr so OS pipe buffers cannot deadlock.
                val writer = launch {
                    runCatching {
                        process.outputStream.use { out ->
                            out.write(payload)
                            out.flush()
                        }
                    }
                }
                val stdout = async {
                    process.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
                }
                val stderr = async {
                    process.errorStream.use { stream ->
                        val cap = 4096
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(1024)
                        while (true) {
                            val n = stream.read(buf)
                            if (n < 0) break
                            val keep = (cap - out.size()).coerceAtLeast(0).coerceAtMost(n)
                            if (keep > 0) out.write(buf, 0, keep)
                        }
                        out.toString(Charsets.UTF_8)
                    }
                }
                writer.join()
                val text = stdout.await()
                val errText = stderr.await()
                val exitCode = process.waitFor()
                when {
                    exitCode == 0 -> parseProbeCliOutput(text, json)
                        ?.let { ProbeCliOutcome.Results(it) }
                        ?: ProbeCliOutcome.UnavailableOrTimedOut
                    else -> classifyProbeCliFailure(errText)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                ProbeCliOutcome.UnavailableOrTimedOut
            } finally {
                cancelWatcher.cancel()
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }
    result ?: ProbeCliOutcome.UnavailableOrTimedOut
}

internal fun parseProbeStreamLine(line: String, json: Json = DefaultProbeJson): ProbeResultItem? {
    val trimmed = line.trim()
    if (!trimmed.startsWith("{") || !trimmed.endsWith("}")) return null
    return runCatching { json.decodeFromString(ProbeResultItem.serializer(), trimmed) }.getOrNull()
}

internal fun classifyProbeStreamCliFailure(stderrText: String): ProbeStreamOutcome {
    if (stderrText.contains("flag provided but not defined", ignoreCase = true)) {
        return ProbeStreamOutcome.Unsupported
    }
    return when (classifyProbeCliFailure(stderrText)) {
        ProbeCliOutcome.ValidationError -> ProbeStreamOutcome.ValidationError
        else -> ProbeStreamOutcome.UnavailableOrTimedOut
    }
}

internal suspend fun runProbeCliStreamProcess(
    exe: File,
    spec: ProbeSpec,
    onItem: (ProbeResultItem) -> Unit,
    json: Json = DefaultProbeJson,
): ProbeStreamOutcome = withContext(Dispatchers.IO) {
    val payload = json.encodeToString(ProbeSpec.serializer(), spec).toByteArray(Charsets.UTF_8)
    val timeoutMillis = probeChunkTimeoutMillis(spec)
    val result = withTimeoutOrNull(timeoutMillis) {
        val process = try {
            ProcessBuilder(exe.absolutePath, "--probe-stream").start()
        } catch (_: Exception) {
            return@withTimeoutOrNull ProbeStreamOutcome.UnavailableOrTimedOut
        }
        coroutineScope {
            val cancelWatcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    process.destroyForcibly()
                }
            }
            try {
                val writer = launch {
                    runCatching {
                        process.outputStream.use { out ->
                            out.write(payload)
                            out.flush()
                        }
                    }
                }
                val stderr = async {
                    process.errorStream.use { stream ->
                        val cap = 4096
                        val out = java.io.ByteArrayOutputStream()
                        val buf = ByteArray(1024)
                        while (true) {
                            val n = stream.read(buf)
                            if (n < 0) break
                            val keep = (cap - out.size()).coerceAtLeast(0).coerceAtMost(n)
                            if (keep > 0) out.write(buf, 0, keep)
                        }
                        out.toString(Charsets.UTF_8)
                    }
                }
                process.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        currentCoroutineContext().ensureActive()
                        parseProbeStreamLine(line, json)?.let(onItem)
                    }
                }
                currentCoroutineContext().ensureActive()
                writer.join()
                val errText = stderr.await()
                val exitCode = process.waitFor()
                if (exitCode == 0) {
                    ProbeStreamOutcome.Completed
                } else {
                    classifyProbeStreamCliFailure(errText)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                ProbeStreamOutcome.UnavailableOrTimedOut
            } finally {
                cancelWatcher.cancel()
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }
    result ?: ProbeStreamOutcome.UnavailableOrTimedOut
}

/**
 * Executes a full URL-test sweep preferring true per-node streaming over service IPC (`probe_stream`)
 * or `yumi-service --probe-stream`, falling back cleanly to batched IPC (`probe`) or `--probe`
 * for older service binaries and mock backends, while bisecting any chunk rejected for a single
 * malformed target.
 */
internal suspend fun runCoreProbeStream(
    spec: ProbeSpec,
    streamIpc: (suspend (ServiceRequest, (ProbeResultItem) -> Unit) -> ServiceStatus?)? = null,
    requestIpc: suspend (ServiceRequest) -> ServiceStatus?,
    cliStreamRunner: (suspend (ProbeSpec, (ProbeResultItem) -> Unit) -> ProbeStreamOutcome)? = probeServiceExecutable()?.let { exe ->
        { chunk, onItem -> runProbeCliStreamProcess(exe, chunk, onItem) }
    },
    cliRunner: (suspend (ProbeSpec) -> ProbeCliOutcome)? = probeServiceExecutable()?.let { exe ->
        { chunk -> runProbeCliProcess(exe, chunk) }
    },
    onResult: (nodeId: String, millis: Int?) -> Unit,
    streamMaxTargets: Int = PROBE_STREAM_BATCH_MAX_TARGETS,
    streamMaxBytes: Int = PROBE_STREAM_BATCH_MAX_BYTES,
    batchMaxTargets: Int = PROBE_BATCH_MAX_TARGETS,
    batchMaxBytes: Int = PROBE_BATCH_MAX_BYTES,
    onTrace: ((String) -> Unit)? = null,
) {
    if (spec.targets.isEmpty()) return

    val startedAtNanos = System.nanoTime()
    val deliveredLock = Any()
    val delivered = HashSet<String>(spec.targets.size * 2)
    val okCount = AtomicInteger(0)
    val failCount = AtomicInteger(0)
    var lastPath = "none"
    fun trace(message: String) {
        runCatching { onTrace?.invoke(message) }
    }
    fun deliver(id: String, millis: Int?) {
        val first = synchronized(deliveredLock) { delivered.add(id) }
        if (first) {
            if (millis != null && millis > 0) okCount.incrementAndGet() else failCount.incrementAndGet()
            onResult(id, millis)
        }
    }

    fun undelivered(chunk: ProbeSpec): ProbeSpec {
        val remaining = synchronized(deliveredLock) {
            chunk.targets.filter { it.id !in delivered }
        }
        return chunk.copy(targets = remaining)
    }

    fun emitMissing(chunk: ProbeSpec) {
        undelivered(chunk).targets.forEach { deliver(it.id, null) }
    }

    var streamIpcAvailable = streamIpc != null
    var batchedIpcAvailable = true
    var cliStreamAvailable = cliStreamRunner != null
    val cliAvailable = cliRunner != null

    suspend fun runLegacyCli(chunk: ProbeSpec) {
        currentCoroutineContext().ensureActive()
        val pending = undelivered(chunk)
        if (pending.targets.isEmpty()) return
        val runner = cliRunner ?: run {
            trace("coreProbe: legacy CLI unavailable, failing ${pending.targets.size} targets")
            emitMissing(pending)
            return
        }
        lastPath = "cli"
        for (small in splitProbeBatches(pending, maxTargets = batchMaxTargets, maxBytes = batchMaxBytes)) {
            suspend fun probeSmall(sub: ProbeSpec) {
                currentCoroutineContext().ensureActive()
                val left = undelivered(sub)
                if (left.targets.isEmpty()) return
                when (val outcome = runner(left)) {
                    is ProbeCliOutcome.Results -> {
                        outcome.items.forEach { item -> deliver(item.id, item.millis.takeIf { it > 0 }) }
                        emitMissing(left)
                    }
                    ProbeCliOutcome.ValidationError -> {
                        trace("coreProbe: cli validation_error bisecting size=${left.targets.size}")
                        if (left.targets.size > 1) {
                            val mid = left.targets.size / 2
                            probeSmall(left.copy(targets = left.targets.subList(0, mid)))
                            probeSmall(left.copy(targets = left.targets.subList(mid, left.targets.size)))
                        } else {
                            emitMissing(left)
                        }
                    }
                    ProbeCliOutcome.UnavailableOrTimedOut -> {
                        trace("coreProbe: cli unavailable_or_timeout size=${left.targets.size}")
                        emitMissing(left)
                    }
                }
            }
            probeSmall(small)
        }
    }

    suspend fun runCliStream(chunk: ProbeSpec) {
        currentCoroutineContext().ensureActive()
        val pending = undelivered(chunk)
        if (pending.targets.isEmpty()) return
        if (!cliStreamAvailable) {
            if (cliAvailable) runLegacyCli(pending) else emitMissing(pending)
            return
        }
        val runner = cliStreamRunner ?: run {
            if (cliAvailable) runLegacyCli(pending) else emitMissing(pending)
            return
        }
        lastPath = "cli_stream"
        when (runner(pending) { item -> deliver(item.id, item.millis.takeIf { it > 0 }) }) {
            ProbeStreamOutcome.Completed -> emitMissing(pending)
            ProbeStreamOutcome.ValidationError -> {
                trace("coreProbe: cli_stream validation_error bisecting size=${pending.targets.size}")
                if (pending.targets.size > 1) {
                    val mid = pending.targets.size / 2
                    runCliStream(pending.copy(targets = pending.targets.subList(0, mid)))
                    runCliStream(pending.copy(targets = pending.targets.subList(mid, pending.targets.size)))
                } else {
                    emitMissing(pending)
                }
            }
            ProbeStreamOutcome.Unsupported -> {
                trace("coreProbe: cli_stream unsupported, falling back to legacy CLI")
                cliStreamAvailable = false
                if (cliAvailable) runLegacyCli(pending) else emitMissing(pending)
            }
            ProbeStreamOutcome.UnavailableOrTimedOut -> {
                trace("coreProbe: cli_stream unavailable_or_timeout size=${pending.targets.size}")
                emitMissing(pending)
            }
        }
    }

    suspend fun runBatchedIpc(chunk: ProbeSpec) {
        currentCoroutineContext().ensureActive()
        val pending = undelivered(chunk)
        if (pending.targets.isEmpty()) return
        lastPath = "ipc_probe"
        for (small in splitProbeBatches(pending, maxTargets = batchMaxTargets, maxBytes = batchMaxBytes)) {
            if (!batchedIpcAvailable) break
            suspend fun probeSmall(sub: ProbeSpec) {
                currentCoroutineContext().ensureActive()
                val left = undelivered(sub)
                if (left.targets.isEmpty() || !batchedIpcAvailable) return
                val reply = try {
                    requestIpc(ServiceRequest(command = "probe", probe = left))
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    trace("coreProbe: ipc_probe exception=${e::class.simpleName} size=${left.targets.size}")
                    null
                }
                val results = reply?.probeResults
                if (results != null) {
                    results.forEach { item -> deliver(item.id, item.millis.takeIf { it > 0 }) }
                    emitMissing(left)
                    return
                }
                if (reply?.error in PROBE_TARGET_VALIDATION_ERRORS) {
                    trace("coreProbe: ipc_probe validation_error=${reply?.error} bisecting size=${left.targets.size}")
                    if (left.targets.size > 1) {
                        val mid = left.targets.size / 2
                        probeSmall(left.copy(targets = left.targets.subList(0, mid)))
                        probeSmall(left.copy(targets = left.targets.subList(mid, left.targets.size)))
                    } else {
                        emitMissing(left)
                    }
                    return
                }
                if (reply == null || reply.state == "unavailable" || reply.error == "unknown_command" ||
                    reply.error == null
                ) {
                    trace(
                        "coreProbe: ipc_probe disabled state=${reply?.state ?: "null"} " +
                            "error=${reply?.error ?: "-"} size=${left.targets.size}",
                    )
                    batchedIpcAvailable = false
                    return
                }
                // Transient/non-validation failure on this small batch: fall through to CLI for it.
                trace("coreProbe: ipc_probe error=${reply.error} size=${left.targets.size}, falling back to CLI")
                runCliStream(left)
            }
            probeSmall(small)
        }
        val leftover = undelivered(pending)
        if (leftover.targets.isNotEmpty()) {
            runCliStream(leftover)
        }
    }

    suspend fun probeChunk(chunk: ProbeSpec) {
        currentCoroutineContext().ensureActive()
        val pending = undelivered(chunk)
        if (pending.targets.isEmpty()) return

        if (streamIpcAvailable) {
            val streamer = streamIpc
            if (streamer != null) {
                lastPath = "ipc_stream"
                var streamedAny = false
                val reply = try {
                    streamer(ServiceRequest(command = "probe_stream", probe = pending)) { item ->
                        streamedAny = true
                        deliver(item.id, item.millis.takeIf { it > 0 })
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    trace("coreProbe: ipc_stream exception=${e::class.simpleName} size=${pending.targets.size}")
                    null
                }
                if (reply?.state == "ok" && reply.error == null) {
                    emitMissing(pending)
                    return
                }
                if (reply?.error in PROBE_TARGET_VALIDATION_ERRORS) {
                    trace("coreProbe: ipc_stream validation_error=${reply?.error} bisecting size=${pending.targets.size}")
                    if (pending.targets.size > 1) {
                        val mid = pending.targets.size / 2
                        probeChunk(pending.copy(targets = pending.targets.subList(0, mid)))
                        probeChunk(pending.copy(targets = pending.targets.subList(mid, pending.targets.size)))
                    } else {
                        emitMissing(pending)
                    }
                    return
                }
                when {
                    reply?.error == "unknown_command" -> {
                        trace("coreProbe: ipc_stream unsupported, falling back to ipc_probe")
                        streamIpcAvailable = false
                    }
                    reply == null || reply.state == "unavailable" ||
                        (reply.error == null && reply.state != "ok" && !streamedAny) -> {
                        trace(
                            "coreProbe: ipc_stream unavailable state=${reply?.state ?: "null"} " +
                                "error=${reply?.error ?: "-"} streamedAny=$streamedAny, falling back to CLI",
                        )
                        streamIpcAvailable = false
                        batchedIpcAvailable = false
                    }
                    else -> {
                        trace(
                            "coreProbe: ipc_stream partial state=${reply.state} error=${reply.error ?: "-"} " +
                                "streamedAny=$streamedAny",
                        )
                    }
                }
            } else {
                streamIpcAvailable = false
            }
        }

        val afterStream = undelivered(pending)
        if (afterStream.targets.isEmpty()) return
        if (batchedIpcAvailable) {
            runBatchedIpc(afterStream)
        } else {
            runCliStream(afterStream)
        }
    }

    val batches = splitProbeBatches(spec, maxTargets = streamMaxTargets, maxBytes = streamMaxBytes)
    var cancelled = false
    try {
        for (batch in batches) {
            probeChunk(batch)
        }
    } catch (e: CancellationException) {
        cancelled = true
        throw e
    } finally {
        val elapsedMillis = (System.nanoTime() - startedAtNanos) / 1_000_000L
        val deliveredCount = synchronized(deliveredLock) { delivered.size }
        trace(
            "coreProbe: end targets=${spec.targets.size} delivered=$deliveredCount " +
                "ok=${okCount.get()} fail=${failCount.get()} batches=${batches.size} " +
                "path=$lastPath timeout=${spec.timeoutMillis}ms conc=${spec.concurrency} " +
                "cancelled=$cancelled elapsed=${elapsedMillis}ms",
        )
    }
}

/**
 * Executes a full URL-test sweep in bounded chunks over service IPC with transparent fallback to
 * `yumi-service --probe`, bisecting any chunk rejected for a single malformed target so one bad
 * node never fails the rest of the subscription.
 */
internal suspend fun runCoreProbeBatches(
    spec: ProbeSpec,
    requestIpc: suspend (ServiceRequest) -> ServiceStatus?,
    cliRunner: (suspend (ProbeSpec) -> ProbeCliOutcome)? = probeServiceExecutable()?.let { exe ->
        { chunk -> runProbeCliProcess(exe, chunk) }
    },
    onResult: (nodeId: String, millis: Int?) -> Unit,
    maxTargets: Int = PROBE_BATCH_MAX_TARGETS,
    maxBytes: Int = PROBE_BATCH_MAX_BYTES,
) {
    val batches = splitProbeBatches(spec, maxTargets = maxTargets, maxBytes = maxBytes)
    if (batches.isEmpty()) return

    var ipcAvailable = true
    var cliAvailable = cliRunner != null

    suspend fun emitMissing(chunk: ProbeSpec) {
        chunk.targets.forEach { onResult(it.id, null) }
    }

    suspend fun probeChunk(chunk: ProbeSpec) {
        currentCoroutineContext().ensureActive()
        if (chunk.targets.isEmpty()) return

        if (ipcAvailable) {
            val reply = try {
                requestIpc(ServiceRequest(command = "probe", probe = chunk))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                null
            }
            val results = reply?.probeResults
            if (results != null) {
                results.forEach { item -> onResult(item.id, item.millis.takeIf { it > 0 }) }
                return
            }
            if (reply?.error in PROBE_TARGET_VALIDATION_ERRORS) {
                if (chunk.targets.size > 1) {
                    val mid = chunk.targets.size / 2
                    probeChunk(chunk.copy(targets = chunk.targets.subList(0, mid)))
                    probeChunk(chunk.copy(targets = chunk.targets.subList(mid, chunk.targets.size)))
                } else {
                    emitMissing(chunk)
                }
                return
            }
            if (reply == null || reply.state == "unavailable" || reply.error == "unknown_command" ||
                reply.error == null
            ) {
                ipcAvailable = false
            }
        }

        if (!cliAvailable) {
            emitMissing(chunk)
            return
        }
        val runner = cliRunner ?: run {
            emitMissing(chunk)
            return
        }
        when (val outcome = runner(chunk)) {
            is ProbeCliOutcome.Results -> {
                outcome.items.forEach { item -> onResult(item.id, item.millis.takeIf { it > 0 }) }
            }
            ProbeCliOutcome.ValidationError -> {
                if (chunk.targets.size > 1) {
                    val mid = chunk.targets.size / 2
                    probeChunk(chunk.copy(targets = chunk.targets.subList(0, mid)))
                    probeChunk(chunk.copy(targets = chunk.targets.subList(mid, chunk.targets.size)))
                } else {
                    emitMissing(chunk)
                }
            }
            ProbeCliOutcome.UnavailableOrTimedOut -> {
                emitMissing(chunk)
            }
        }
    }

    for (batch in batches) {
        probeChunk(batch)
    }
}
