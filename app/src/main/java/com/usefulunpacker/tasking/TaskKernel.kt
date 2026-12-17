package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal enum class TaskSource { UI, CLI, MCP, AGENT, UUT, SYSTEM }

internal enum class TaskState {
    QUEUED, RUNNING, PAUSING, PAUSED, SUCCESS, PARTIAL_FAILURE, FAILED,
    CANCELLED, INTERRUPTED, SKIPPED, RESOLVED;

    val active: Boolean get() = this == QUEUED || this == RUNNING || this == PAUSING || this == PAUSED
    val recoverable: Boolean get() = this in setOf(FAILED, PARTIAL_FAILURE, CANCELLED, INTERRUPTED)
}

internal data class TaskStepRecord(
    val name: String,
    val state: String,
    val startedAt: Long,
    val finishedAt: Long? = null,
    val detail: String? = null,
)

internal data class TaskQuota(
    val maxActive: Int = 4,
    val perSource: Map<TaskSource, Int> = mapOf(
        TaskSource.UI to 4, TaskSource.CLI to 4, TaskSource.MCP to 2,
        TaskSource.AGENT to 2, TaskSource.UUT to 2, TaskSource.SYSTEM to 2,
    ),
    val maxSteps: Int = 64,
    val maxOutputs: Int = 64,
    val maxTracked: Int = 200,
    val maxWorkflowSteps: Int = 32,
    val maxOutputBytes: Long = 512L * 1024 * 1024,
    val maxThreads: Int = 32,
    val maxMemoryBytes: Long = 256L * 1024 * 1024,
    val maxDiskBytes: Long = 4L * 1024 * 1024 * 1024,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("maxActive", maxActive)
        .put("perSource", JSONObject().apply { perSource.forEach { (source, limit) -> put(source.name, limit) } })
        .put("maxSteps", maxSteps)
        .put("maxOutputs", maxOutputs)
        .put("maxTracked", maxTracked)
        .put("maxWorkflowSteps", maxWorkflowSteps)
        .put("maxOutputBytes", maxOutputBytes)
        .put("maxThreads", maxThreads)
        .put("maxMemoryBytes", maxMemoryBytes)
        .put("maxDiskBytes", maxDiskBytes)
}

internal const val TASK_STORE_SCHEMA = 2

internal data class TaskRecord(
    val id: String,
    val feature: String,
    val source: TaskSource,
    val state: TaskState,
    val priority: Int,
    val workspace: String?,
    val plan: List<String>,
    val steps: List<TaskStepRecord>,
    val outputs: List<String>,
    val errorCode: String?,
    val errorDetail: String?,
    val recovery: JSONObject?,
    val createdAt: Long,
    val updatedAt: Long,
    val finishedAt: Long?,
    val retryOf: String?,
    val manualResolution: String?,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("id", id)
        .put("feature", feature)
        .put("source", source.name)
        .put("state", state.name)
        .put("priority", priority)
        .put("workspace", workspace ?: JSONObject.NULL)
        .put("plan", JSONArray(plan))
        .put("steps", JSONArray(steps.map { step ->
            JSONObject().put("name", step.name).put("state", step.state)
                .put("startedAt", step.startedAt).put("finishedAt", step.finishedAt ?: JSONObject.NULL)
                .put("detail", step.detail ?: JSONObject.NULL)
        }))
        .put("outputs", JSONArray(outputs))
        .put("errorCode", errorCode ?: JSONObject.NULL)
        .put("errorDetail", errorDetail ?: JSONObject.NULL)
        .put("retrySpec", recovery ?: JSONObject.NULL)
        .put("recovery", recovery ?: JSONObject.NULL)
        .put("createdAt", createdAt)
        .put("updatedAt", updatedAt)
        .put("finishedAt", finishedAt ?: JSONObject.NULL)
        .put("retryOf", retryOf ?: JSONObject.NULL)
        .put("manualResolution", manualResolution ?: JSONObject.NULL)

    companion object {
        fun fromJson(obj: JSONObject): TaskRecord? {
            val id = obj.optString("id").takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,80}")) } ?: return null
            val feature = obj.optString("feature").takeIf { it.isNotBlank() } ?: return null
            val source = TaskSource.entries.firstOrNull { it.name == obj.optString("source") } ?: TaskSource.UI
            val state = TaskState.entries.firstOrNull { it.name == obj.optString("state") } ?: TaskState.INTERRUPTED
            val steps = obj.optJSONArray("steps")?.let { array ->
                buildList {
                    for (i in 0 until minOf(array.length(), 64)) {
                        val s = array.optJSONObject(i) ?: continue
                        val name = s.optString("name").takeIf { it.isNotBlank() } ?: continue
                        val stepState = s.optString("state").takeIf { it.isNotBlank() } ?: "RUNNING"
                        val started = s.optLong("startedAt", 0L)
                        val finished = if (s.has("finishedAt") && !s.isNull("finishedAt")) s.optLong("finishedAt") else null
                        val detail = if (s.has("detail") && !s.isNull("detail")) s.optString("detail").take(512) else null
                        add(TaskStepRecord(name.take(160), stepState.take(32), started, finished, detail))
                    }
                }
            }.orEmpty()
            val plan = obj.optJSONArray("plan")?.let { array ->
                (0 until minOf(array.length(), 64)).mapNotNull { array.optString(it).takeIf(String::isNotBlank)?.take(160) }
            }.orEmpty()
            val outputs = obj.optJSONArray("outputs")?.let { array ->
                (0 until minOf(array.length(), 64)).mapNotNull { array.optString(it).takeIf(String::isNotBlank) }.distinct()
            }.orEmpty()
            return TaskRecord(
                id = id, feature = feature.take(160), source = source, state = state,
                priority = obj.optInt("priority", 0),
                workspace = if (obj.has("workspace") && !obj.isNull("workspace")) obj.optString("workspace").takeIf(String::isNotBlank) else null,
                plan = plan, steps = steps, outputs = outputs,
                errorCode = if (obj.has("errorCode") && !obj.isNull("errorCode")) obj.optString("errorCode").take(120) else null,
                errorDetail = if (obj.has("errorDetail") && !obj.isNull("errorDetail")) obj.optString("errorDetail").take(512) else null,
                recovery = obj.optJSONObject("retrySpec") ?: obj.optJSONObject("recovery"),
                createdAt = obj.optLong("createdAt", 0L), updatedAt = obj.optLong("updatedAt", 0L),
                finishedAt = if (obj.has("finishedAt") && !obj.isNull("finishedAt")) obj.optLong("finishedAt") else null,
                retryOf = if (obj.has("retryOf") && !obj.isNull("retryOf")) obj.optString("retryOf") else null,
                manualResolution = if (obj.has("manualResolution") && !obj.isNull("manualResolution")) obj.optString("manualResolution").take(240) else null,
            )
        }
    }
}

/**
 * One persistent, observable task chain shared by UI, CLI/UU, UUT, MCP and the
 * in-app Agent. AppDiagnostics chains register here automatically; workflow,
 * plugin and workspace tools write their plan/steps/outputs/recovery state.
 */
internal object TaskKernel {
    private data class ResourceUse(val threads: Int, val memoryBytes: Long, val diskBytes: Long)

    private val lock = Any()
    private val records = LinkedHashMap<String, TaskRecord>()
    private val resources = HashMap<String, ResourceUse>()
    private val recoveryHandlers = ConcurrentHashMap<String, (JSONObject, TaskRecord) -> Boolean>()
    private val liveRetryActions = ConcurrentHashMap<String, () -> Boolean>()
    private val admissions = HashMap<String, TaskSource>()
    private val sourceHint = ThreadLocal<TaskSource?>()
    private var quota: TaskQuota = TaskQuota()
    private var file: File? = null
    private var initializedFor: String? = null
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "uu-task-kernel").apply { isDaemon = true } }
    private val dirty = AtomicBoolean(false)

    fun init(directory: File) {
        val target = File(directory, "task-kernel.json").absoluteFile
        synchronized(lock) {
            if (initializedFor == target.path) return
            file = target
            initializedFor = target.path
            records.clear()
            admissions.clear()
            resources.clear()
            loadLocked()
        }
    }

    internal fun resetForTests(directory: File, testQuota: TaskQuota = TaskQuota()) {
        val target = File(directory, "task-kernel.json").absoluteFile
        // Wait for pending writes without holding the state lock: the writer
        // acquires that lock to snapshot records.
        try { writer.submit {}.get(3, TimeUnit.SECONDS) } catch (_: Exception) { }
        synchronized(lock) {
            file = target
            initializedFor = target.path
            records.clear()
            admissions.clear()
            resources.clear()
            quota = testQuota
            loadLocked()
        }
    }

    internal fun resetQuotaForTests() { synchronized(lock) { quota = TaskQuota() } }

    /** Applies a validated policy/document quota override; callers restore with default on reset. */
    internal fun applyQuota(next: TaskQuota) { synchronized(lock) { quota = next } }

    internal fun quotaSnapshot(): TaskQuota = synchronized(lock) { quota }

    internal fun <T> withSource(source: TaskSource, block: () -> T): T {
        val previous = sourceHint.get()
        sourceHint.set(source)
        try { return block() } finally { sourceHint.set(previous) }
    }

    internal fun currentSourceHint(): TaskSource? = sourceHint.get()

    fun currentPriority(): Int {
        val trace = AppDiagnostics.currentTrace()
        if (trace != null) get(trace.id)?.let { return it.priority }
        return sourceHint.get()?.let { defaultPriority(it) } ?: 50
    }

    internal fun inferSource(feature: String): TaskSource = when {
        feature.startsWith("agent_") -> TaskSource.AGENT
        feature == "mcp_uut" || feature.startsWith("uut") || feature.startsWith("workflow") -> TaskSource.UUT
        feature.startsWith("mcp_") -> TaskSource.MCP
        feature.startsWith("uu_") -> TaskSource.CLI
        else -> TaskSource.UI
    }

    private fun defaultPriority(source: TaskSource): Int = when (source) {
        TaskSource.UI -> 100
        TaskSource.CLI -> 80
        TaskSource.UUT -> 60
        TaskSource.AGENT -> 40
        TaskSource.MCP -> 30
        TaskSource.SYSTEM -> 20
    }

    fun startChain(
        id: String,
        feature: String,
        workspace: File? = WorkspaceContext.current(),
        priority: Int? = null,
    ): TaskRecord {
        val now = System.currentTimeMillis()
        val source = sourceHint.get() ?: inferSource(feature)
        val canonicalWorkspace = try { workspace?.canonicalFile } catch (_: Exception) { workspace }
        var created: TaskRecord? = null
        synchronized(lock) {
            val existing = records[id]
            if (existing != null) return existing
            val record = TaskRecord(
                id = id, feature = feature, source = source, state = TaskState.RUNNING,
                priority = priority ?: defaultPriority(source),
                workspace = canonicalWorkspace?.absolutePath,
                plan = emptyList(), steps = emptyList(), outputs = emptyList(),
                errorCode = null, errorDetail = null, recovery = null,
                createdAt = now, updatedAt = now, finishedAt = null, retryOf = null, manualResolution = null,
            )
            records[id] = record
            trimLocked()
            schedulePersistLocked()
            created = record
        }
        return created!!
    }

    fun finishChain(id: String, status: String) {
        val now = System.currentTimeMillis()
        var finished: TaskRecord? = null
        synchronized(lock) {
            val current = records[id] ?: return
            val nextState = when (status.uppercase()) {
                "CANCELLED" -> TaskState.CANCELLED
                "FAILED" -> TaskState.FAILED
                "PARTIAL_FAILURE" -> TaskState.PARTIAL_FAILURE
                "SKIPPED" -> TaskState.SKIPPED
                else -> if (current.state == TaskState.RESOLVED || current.state == TaskState.SKIPPED) current.state else TaskState.SUCCESS
            }
            val updated = current.copy(
                state = nextState,
                updatedAt = now,
                finishedAt = now,
                recovery = if (nextState == TaskState.SUCCESS) null else current.recovery,
            )
            records[id] = updated
            admissions.remove(id)
            resources.remove(id)
            schedulePersistLocked()
            finished = updated
        }
        finished?.let { recordWorkspaceChain(it) }
    }

    fun recordFailure(id: String, code: String, stage: String) {
        synchronized(lock) {
            val current = records[id] ?: return
            if (current.errorCode != null) return
            records[id] = current.copy(
                errorCode = code.take(120),
                errorDetail = stage.take(512),
                updatedAt = System.currentTimeMillis(),
            )
            schedulePersistLocked()
        }
    }

    fun setWorkspace(id: String, workspace: File?) {
        if (workspace == null) return
        val canonical = try { workspace.canonicalFile.absolutePath } catch (_: Exception) { workspace.absolutePath }
        synchronized(lock) {
            val current = records[id] ?: return
            if (current.workspace == canonical) return
            records[id] = current.copy(workspace = canonical, updatedAt = System.currentTimeMillis())
            schedulePersistLocked()
        }
    }

    fun attachPlan(id: String, steps: List<String>) {
        synchronized(lock) {
            val current = records[id] ?: return
            val plan = steps.mapNotNull { it.trim().takeIf(String::isNotEmpty)?.take(160) }.take(quota.maxSteps)
            records[id] = current.copy(plan = plan, updatedAt = System.currentTimeMillis())
            schedulePersistLocked()
        }
    }

    fun setRetryOf(id: String, parentId: String) {
        if (!parentId.matches(Regex("[A-Za-z0-9_-]{1,80}"))) return
        synchronized(lock) {
            val current = records[id] ?: return
            records[id] = current.copy(retryOf = parentId, updatedAt = System.currentTimeMillis())
            schedulePersistLocked()
        }
    }

    fun attachRecovery(id: String, spec: JSONObject?) {
        synchronized(lock) {
            val current = records[id] ?: return
            if (spec != null && (current.state == TaskState.SUCCESS || current.state == TaskState.SKIPPED || current.state == TaskState.RESOLVED)) return
            records[id] = current.copy(recovery = spec, updatedAt = System.currentTimeMillis())
            schedulePersistLocked()
        }
    }

    fun noteStep(id: String, name: String, state: String, detail: String? = null) {
        val now = System.currentTimeMillis()
        synchronized(lock) {
            val current = records[id] ?: return
            if (current.steps.size >= quota.maxSteps && state.equals("RUNNING", ignoreCase = true)) return
            val steps = current.steps.toMutableList()
            val normalizedState = state.uppercase()
            if (normalizedState == "RUNNING") {
                steps.add(TaskStepRecord(name.take(160), "RUNNING", now))
            } else {
                val idx = steps.indexOfLast { it.name == name && it.state == "RUNNING" }
                    .takeIf { it >= 0 } ?: steps.indexOfLast { it.name == name }
                if (idx >= 0) {
                    steps[idx] = steps[idx].copy(state = normalizedState.take(32), finishedAt = now, detail = detail?.take(512) ?: steps[idx].detail)
                } else if (steps.size < quota.maxSteps) {
                    steps.add(TaskStepRecord(name.take(160), normalizedState.take(32), now, now, detail?.take(512)))
                }
            }
            records[id] = current.copy(steps = steps, updatedAt = now)
            schedulePersistLocked()
        }
    }

    /** Update the running step detail without adding another diagnostic log line. */
    fun updateStep(id: String, name: String, detail: String) {
        synchronized(lock) {
            val current = records[id] ?: return
            val idx = current.steps.indexOfLast { it.name == name && it.state == "RUNNING" }.takeIf { it >= 0 } ?: return
            val steps = current.steps.toMutableList()
            steps[idx] = steps[idx].copy(detail = detail.take(512))
            records[id] = current.copy(steps = steps, updatedAt = System.currentTimeMillis())
            schedulePersistLocked()
        }
    }

    fun addOutput(id: String, output: String) {
        if (!File(output).isAbsolute) return
        synchronized(lock) {
            val current = records[id] ?: return
            if (output in current.outputs || current.outputs.size >= quota.maxOutputs) return
            val used = current.outputs.sumOf { outputSize(File(it), quota.maxDiskBytes + 1) }
            val added = outputSize(File(output), quota.maxDiskBytes + 1)
            if (added > 0 && used + added > quota.maxDiskBytes) return
            records[id] = current.copy(outputs = current.outputs + output, updatedAt = System.currentTimeMillis())
            schedulePersistLocked()
        }
    }

    /** Bounded recursive size for quota checks; never follows symbolic links. */
    private fun outputSize(file: File, cap: Long): Long {
        if (!file.exists()) return 0L
        if (file.isFile) return file.length().coerceIn(0L, cap)
        if (!file.isDirectory) return 0L
        var total = 0L
        try {
            Files.walk(file.toPath()).use { stream ->
                val iterator = stream.iterator()
                var visited = 0
                while (iterator.hasNext() && visited++ < 20000 && total < cap) {
                    val path = iterator.next()
                    if (Files.isRegularFile(path) && !Files.isSymbolicLink(path)) {
                        total = (total + Files.size(path)).coerceAtMost(cap)
                    }
                }
            }
        } catch (_: Exception) {
            return total
        }
        return total.coerceAtMost(cap)
    }

    fun get(id: String): TaskRecord? = synchronized(lock) { records[id] }

    fun list(limit: Int = 80): List<TaskRecord> = synchronized(lock) {
        records.values.sortedWith(compareByDescending<TaskRecord> { it.updatedAt }.thenByDescending { it.createdAt })
            .take(limit.coerceIn(1, quota.maxTracked))
    }

    fun listJson(
        limit: Int = 80,
        stateFilter: String = "",
        sourceFilter: String = "",
        workspaceFilter: String = "",
    ): JSONObject {
        val filter = stateFilter.trim().uppercase()
        val source = sourceFilter.trim().uppercase()
        val workspace = workspaceFilter.trim()
        val safeLimit = limit.coerceIn(1, quota.maxTracked)
        val matched = synchronized(lock) {
            records.values.asSequence()
                .sortedWith(compareByDescending<TaskRecord> { it.updatedAt }.thenByDescending { it.createdAt })
                .filter { record ->
                    (filter.isEmpty() || record.state.name == filter) &&
                        (source.isEmpty() || record.source.name == source) &&
                        (workspace.isEmpty() || record.workspace == workspace)
                }
                .take(safeLimit)
                .toList()
        }
        val avg = synchronized(lock) { averageDurationMsLocked() }
        val active = synchronized(lock) { records.values.count { it.state.active || it.state == TaskState.INTERRUPTED } }
        val etaById = synchronized(lock) {
            val ordered = records.values.filter { it.state == TaskState.QUEUED || it.state == TaskState.RUNNING }
                .sortedWith(compareByDescending<TaskRecord> { it.priority }.thenBy { it.createdAt })
            val map = HashMap<String, Long>()
            var ahead = 0
            for (rec in ordered.take(32)) {
                if (rec.state == TaskState.QUEUED) {
                    val factor = (ahead + 1).coerceAtMost(32)
                    map[rec.id] = avg.coerceAtLeast(500L)
                        .let { if (it > Long.MAX_VALUE / factor) Long.MAX_VALUE else it * factor }
                }
                ahead++
            }
            map
        }
        return JSONObject()
            .put("schemaVersion", TASK_STORE_SCHEMA)
            .put("totalTracked", synchronized(lock) { records.size })
            .put("activeCount", active)
            .put("averageDurationMs", avg)
            .put("tasks", JSONArray(matched.map { record ->
                val json = record.toJson()
                if (record.state == TaskState.QUEUED) json.put("etaMs", etaById[record.id] ?: avg.coerceAtLeast(500))
                json
            }))
    }

    private fun averageDurationMsLocked(): Long {
        val durations = records.values.mapNotNull { record ->
            val finished = record.finishedAt ?: return@mapNotNull null
            if (record.createdAt <= 0L || finished < record.createdAt) null
            else (finished - record.createdAt).coerceAtMost(24L * 60 * 60 * 1000)
        }.sorted().takeLast(20)
        return if (durations.isEmpty()) 0L else (durations.sum() / durations.size).coerceAtLeast(500L)
    }

    /** Drop retained finished/interrupted/cancelled records; returns the number removed. */
    fun clearFinished(): Int {
        val removed = synchronized(lock) {
            val ids = records.values.filter { !it.state.active }.map { it.id }
            ids.forEach { id ->
                records.remove(id)
                admissions.remove(id)
                resources.remove(id)
            }
            if (ids.isNotEmpty()) schedulePersistLocked()
            ids.size
        }
        return removed
    }

    fun registerRecoveryHandler(type: String, handler: (JSONObject, TaskRecord) -> Boolean) {
        recoveryHandlers[type] = handler
    }

    fun registerRetryAction(id: String, action: () -> Boolean): AutoCloseable {
        liveRetryActions[id] = action
        return AutoCloseable { liveRetryActions.remove(id, action) }
    }

    private fun recoveryHandlerFor(record: TaskRecord): Pair<JSONObject, (JSONObject, TaskRecord) -> Boolean>? {
        val spec = record.recovery ?: return null
        val type = spec.optString("type")
        val handler = recoveryHandlers[type] ?: return null
        return spec to handler
    }

    fun canRetry(id: String): Boolean {
        val record = get(id) ?: return false
        if (!record.state.recoverable) return false
        return liveRetryActions.containsKey(id) || recoveryHandlerFor(record) != null
    }

    fun canSkip(id: String): Boolean {
        val record = get(id) ?: return false
        return record.state.recoverable || record.state == TaskState.SUCCESS
    }

    /** Run from a worker thread; returns false when no retry action/spec exists. */
    fun retry(id: String): Boolean {
        val record = get(id) ?: return false
        if (!record.state.recoverable) return false
        liveRetryActions[id]?.let { action -> return action() }
        val resolved = recoveryHandlerFor(record) ?: return false
        val (spec, handler) = resolved
        val copy = JSONObject(spec.toString())
        copy.put("action", "retry")
        return handler(copy, record)
    }

    /** Continue a recoverable workflow after skipping the failed step; otherwise mark SKIPPED. */
    fun skip(id: String): Boolean {
        val record = get(id) ?: return false
        val resolved = recoveryHandlerFor(record)
        if (record.state.recoverable && resolved != null) {
            val (spec, handler) = resolved
            val copy = JSONObject(spec.toString())
            copy.put("action", "skip")
            return handler(copy, record)
        }
        if (!record.state.recoverable) return false
        synchronized(lock) {
            val current = records[id] ?: return false
            records[id] = current.copy(
                state = TaskState.SKIPPED,
                manualResolution = "skipped",
                updatedAt = System.currentTimeMillis(),
                finishedAt = System.currentTimeMillis(),
                recovery = null,
            )
            admissions.remove(id)
            resources.remove(id)
            schedulePersistLocked()
        }
        return true
    }

    /** Mark a recoverable/interrupted task as manually handled (no automatic retry). */
    fun resolve(id: String, note: String = "manual"): Boolean {
        synchronized(lock) {
            val current = records[id] ?: return false
            records[id] = current.copy(
                state = TaskState.RESOLVED,
                manualResolution = note.take(240).ifBlank { "manual" },
                updatedAt = System.currentTimeMillis(),
                finishedAt = System.currentTimeMillis(),
                recovery = null,
            )
            admissions.remove(id)
            resources.remove(id)
            schedulePersistLocked()
        }
        return true
    }

    fun tryAcquireQuota(chainId: String, source: TaskSource): Boolean {
        synchronized(lock) {
            if (chainId in admissions) return true
            val limits = quota
            if (admissions.size >= limits.maxActive) return false
            val sourceLimit = limits.perSource[source] ?: limits.maxActive
            if (admissions.values.count { it == source } >= sourceLimit) return false
            admissions[chainId] = source
            return true
        }
    }

    fun releaseQuota(chainId: String) { synchronized(lock) { admissions.remove(chainId) } }

    /**
     * Reserves cumulative per-chain thread/memory/disk quotas. Reservations are
     * released on finish/branch cleanup; a failing reservation leaves usage unchanged.
     */
    fun tryReserveResources(
        chainId: String,
        threads: Int = 1,
        memoryBytes: Long = 0L,
        diskBytes: Long = 0L,
    ): Boolean {
        if (threads < 0 || memoryBytes < 0L || diskBytes < 0L) return false
        synchronized(lock) {
            if (chainId !in records) return false
            val current = resources[chainId] ?: ResourceUse(0, 0L, 0L)
            if (threads > Int.MAX_VALUE - current.threads) return false
            val nextThreads = current.threads + threads
            val nextMemory = if (memoryBytes > Long.MAX_VALUE - current.memoryBytes) Long.MAX_VALUE else current.memoryBytes + memoryBytes
            val nextDisk = if (diskBytes > Long.MAX_VALUE - current.diskBytes) Long.MAX_VALUE else current.diskBytes + diskBytes
            val limits = quota
            val totalThreads = resources.values.sumOf { it.threads } - current.threads + nextThreads
            val totalMemory = resources.values.sumOf { it.memoryBytes } - current.memoryBytes + nextMemory
            val totalDisk = resources.values.sumOf { it.diskBytes } - current.diskBytes + nextDisk
            if (totalThreads > limits.maxThreads || totalMemory > limits.maxMemoryBytes || totalDisk > limits.maxDiskBytes) return false
            resources[chainId] = ResourceUse(nextThreads, nextMemory, nextDisk)
            return true
        }
    }

    fun releaseResources(chainId: String) { synchronized(lock) { resources.remove(chainId) } }

    internal fun resourceUsage(): Triple<Int, Long, Long> = synchronized(lock) {
        Triple(
            resources.values.sumOf { it.threads },
            resources.values.sumOf { it.memoryBytes },
            resources.values.sumOf { it.diskBytes },
        )
    }

    internal fun usageSnapshotForTests(): Pair<Int, TaskQuota> = synchronized(lock) { admissions.size to quota }

    private fun recordWorkspaceChain(record: TaskRecord) {
        val workspace = record.workspace?.let(::File) ?: return
        try { WorkspaceProject.recordChain(workspace, record.toJson()) } catch (_: Exception) { }
    }

    private fun trimLocked() {
        while (records.size > quota.maxTracked) {
            val victim = records.entries.firstOrNull { !it.value.state.active }?.key
                ?: records.keys.firstOrNull() ?: break
            records.remove(victim)
            admissions.remove(victim)
            resources.remove(victim)
        }
    }

    private fun loadLocked() {
        val source = file?.takeIf { it.isFile } ?: return
        if (source.length() > 4L * 1024 * 1024) return
        try {
            val raw = source.readText(Charsets.UTF_8).trimStart()
            val array = if (raw.startsWith("[")) {
                // v1 flat array; upgraded to the versioned object on next write.
                JSONArray(raw)
            } else {
                val wrapper = JSONObject(raw)
                val schema = wrapper.optInt("schema", 1)
                if (schema !in 1..TASK_STORE_SCHEMA) return
                wrapper.optJSONArray("tasks") ?: JSONArray()
            }
            val now = System.currentTimeMillis()
            for (i in 0 until minOf(array.length(), 400)) {
                val parsed = array.optJSONObject(i)?.let(TaskRecord::fromJson) ?: continue
                val loaded = if (parsed.state.active) parsed.copy(
                    state = TaskState.INTERRUPTED,
                    errorCode = parsed.errorCode ?: "INTERRUPTED",
                    errorDetail = parsed.errorDetail ?: "HOST_PROCESS_EXITED",
                    updatedAt = now,
                    finishedAt = now,
                ) else parsed
                records[loaded.id] = loaded
            }
            trimLocked()
        } catch (_: Exception) {
            records.clear()
        }
    }

    private fun schedulePersistLocked() {
        if (file == null || !dirty.compareAndSet(false, true)) return
        writer.execute {
            while (true) {
                dirty.set(false)
                val target = file
                val payload = synchronized(lock) {
                    JSONObject()
                        .put("schema", TASK_STORE_SCHEMA)
                        .put("tasks", JSONArray(records.values.map { it.toJson() }))
                        .toString()
                }
                if (target != null) {
                    try {
                        val parent = target.parentFile
                        if (parent != null && !parent.isDirectory) parent.mkdirs()
                        if (parent != null && parent.isDirectory) {
                            val temp = Files.createTempFile(parent.toPath(), ".task-kernel-", ".tmp")
                            try {
                                temp.toFile().writeText(payload, Charsets.UTF_8)
                                Files.move(temp, target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                            } finally {
                                Files.deleteIfExists(temp)
                            }
                        }
                    } catch (_: Exception) { }
                }
                if (!dirty.get()) break
            }
        }
    }

    internal fun flushForTests() {
        try { writer.submit {}.get(3, TimeUnit.SECONDS) } catch (_: Exception) { }
    }
}
