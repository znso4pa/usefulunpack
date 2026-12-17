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
)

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
                recovery = obj.optJSONObject("recovery"),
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
    private val lock = Any()
    private val records = LinkedHashMap<String, TaskRecord>()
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
            quota = testQuota
            loadLocked()
        }
    }

    internal fun resetQuotaForTests() { synchronized(lock) { quota = TaskQuota() } }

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

    fun addOutput(id: String, output: String) {
        if (!File(output).isAbsolute) return
        synchronized(lock) {
            val current = records[id] ?: return
            if (output in current.outputs || current.outputs.size >= quota.maxOutputs) return
            records[id] = current.copy(outputs = current.outputs + output, updatedAt = System.currentTimeMillis())
            schedulePersistLocked()
        }
    }

    fun get(id: String): TaskRecord? = synchronized(lock) { records[id] }

    fun list(limit: Int = 80): List<TaskRecord> = synchronized(lock) {
        records.values.sortedWith(compareByDescending<TaskRecord> { it.updatedAt }.thenByDescending { it.createdAt })
            .take(limit.coerceIn(1, quota.maxTracked))
    }

    fun listJson(limit: Int = 80, stateFilter: String = ""): JSONObject {
        val filter = stateFilter.trim().uppercase()
        val matched = list(limit).filter { filter.isEmpty() || it.state.name == filter }
        return JSONObject()
            .put("totalTracked", synchronized(lock) { records.size })
            .put("tasks", JSONArray(matched.map { it.toJson() }))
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
        }
    }

    private fun loadLocked() {
        val source = file?.takeIf { it.isFile } ?: return
        if (source.length() > 4L * 1024 * 1024) return
        try {
            val array = JSONArray(source.readText(Charsets.UTF_8))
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
                    JSONArray(records.values.map { it.toJson() }).toString()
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
