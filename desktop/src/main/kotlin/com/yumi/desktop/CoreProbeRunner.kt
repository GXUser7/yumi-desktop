package com.yumi.desktop

import com.yumi.desktop.model.ProbeResultItem
import com.yumi.desktop.model.ProbeSpec
import com.yumi.desktop.model.ServiceRequest
import com.yumi.desktop.model.ServiceStatus
import com.yumi.desktop.platform.probeServiceExecutable
import java.io.File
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
    val concurrency = spec.concurrency.coerceIn(1, 16)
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
                ProbeCliOutcome.UnavailableOrTimedOut
            } finally {
                cancelWatcher.cancel()
                if (process.isAlive) process.destroyForcibly()
            }
        }
    }
    result ?: ProbeCliOutcome.UnavailableOrTimedOut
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
            if (reply == null || reply.state == "unavailable" || reply.error == "unknown_command") {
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
