package com.usefulunpacker

import org.json.JSONObject
import java.io.File

/**
 * Persistent recovery specs for tasks created by Agent/MCP/UU tools.
 * The spec stores only the skill name, sanitized input and workspace path;
 * operations carrying passwords never get a persisted spec.
 */
internal object McpTaskRecovery {
    private const val MAX_SPEC_BYTES = 16 * 1024
    private const val MAX_WAIT_MS = 120_000

    fun ensureRegistered() {
        TaskKernel.registerRecoveryHandler("ui_command") { spec, record ->
            val workspace = spec.optString("workspace").trim().takeIf { it.isNotEmpty() }?.let(::File)
            val rawArgs = spec.optJSONArray("argv")
            val args = rawArgs?.let { array ->
                (0 until minOf(array.length(), 32)).mapNotNull { array.opt(it) as? String }
            }
            if (workspace == null || args.isNullOrEmpty() || args.size != (rawArgs?.length() ?: 0) || !workspace.isDirectory) {
                false
            } else {
                runUiReplay(record, workspace, args)
            }
        }
        TaskKernel.registerRecoveryHandler("mcp_tool") { spec, record ->
            val skill = spec.optString("skill").trim()
            val input = spec.optJSONObject("input")
            val workspace = spec.optString("workspace").trim().takeIf { it.isNotEmpty() }?.let(::File)
            if (skill.isEmpty() || input == null || workspace == null || !workspace.isDirectory) {
                false
            } else {
                runRetry(skill, input, workspace, record)
            }
        }
    }

    fun specFor(skill: String, input: JSONObject, workspace: File): JSONObject? {
        if (containsSecretKey(input)) return null
        val copy = JSONObject(input.toString())
        val spec = JSONObject()
            .put("type", "mcp_tool")
            .put("skill", skill.take(128))
            .put("input", copy)
            .put("workspace", workspace.absolutePath)
        if (spec.toString().toByteArray(Charsets.UTF_8).size > MAX_SPEC_BYTES) return null
        return spec
    }

    private fun containsSecretKey(value: Any?): Boolean = when (value) {
        is JSONObject -> value.keys().asSequence().any { key ->
            key.lowercase().contains("password") || key.lowercase().contains("secret") || containsSecretKey(value.opt(key))
        }
        is org.json.JSONArray -> (0 until value.length()).any { containsSecretKey(value.opt(it)) }
        else -> false
    }

    private fun runUiReplay(original: TaskRecord, workspaceRoot: File, args: List<String>): Boolean {
        val root = try { workspaceRoot.canonicalFile } catch (_: Exception) { workspaceRoot }
        val app = App.instanceOrNull()
        val prefs = app?.getSharedPreferences("bm", android.content.Context.MODE_PRIVATE)
        val draftDir = app?.let { File(it.noBackupFilesDir, "translation-drafts") }
        val str: StrFn = if (app != null) strFnOf(app) else { id, a -> "!str:$id" + a.joinToString("") { "[$it]" } }
        val cache = File(root, ".uu-replay-${System.nanoTime()}")
        val scope = AppDiagnostics.enterIntent("ui_retry_${original.feature.take(80)}", newChain = true)
        try {
            val trace = scope.trace
            TaskKernel.setWorkspace(trace.id, root)
            TaskKernel.setRetryOf(trace.id, original.id)
            attachUiReplaySpec(trace, root, args)
            val ctx = UuCommands.Ctx(
                prefs = prefs,
                cwd = root,
                activity = null,
                str = str,
                cacheDir = cache,
                defaultOutDir = WorkspaceProject.open(root)?.artifactsDir,
                draftDir = draftDir,
                draftRoot = root,
                scheduleHeadless = true,
                checkCancelled = { AppDiagnostics.isCancellationRequested() },
                onOutput = { file -> AppDiagnostics.currentTrace()?.publishOutput(file) },
            )
            val result = AppDiagnostics.withTrace(trace) { UuCommands.dispatch(args, ctx) }
            if (result.exitCode != 0) {
                if (!trace.chain?.isCancelled().orFalse()) {
                    trace.fail(FailureCode.COMMAND, "UI replay exited with code ${result.exitCode}", notifyUser = false)
                }
            }
            TaskKernel.resolve(original.id, "retried")
            return true
        } catch (_: Exception) {
            TaskKernel.resolve(original.id, "retried")
            return true
        } finally {
            AppDiagnostics.leaveIntent(scope)
            deleteOutputChecked(cache, recursive = true)
        }
    }

    private fun Boolean?.orFalse(): Boolean = this == true

    private fun runRetry(skill: String, input: JSONObject, workspaceRoot: File, original: TaskRecord): Boolean {
        val root = try { workspaceRoot.canonicalFile } catch (_: Exception) { workspaceRoot }
        val workspace = McpWorkspace(root)
        val app = App.instanceOrNull()
        val prefs = app?.getSharedPreferences("bm", android.content.Context.MODE_PRIVATE)
        val draftDir = app?.let { File(it.noBackupFilesDir, "translation-drafts") }
        val str: StrFn = if (app != null) strFnOf(app) else { id, args -> "!str:$id" + args.joinToString("") { "[$it]" } }
        val worker = McpArchiveWorker(workspace, prefs, str, draftDir)
        val tasks = McpTasks(
            workspaceRoot = root,
            stagingRoot = root,
            execute = worker::execute,
        )
        return try {
            val runtime = WorkspaceSkillRuntime(workspace, tasks, prefs, draftDir = draftDir)
            val result = runtime.invokeSkill(skill, JSONObject(input.toString()))
            val newId = result.data.optString("taskId")
            if (newId.isNotEmpty() && newId != original.id) TaskKernel.setRetryOf(newId, original.id)
            // Wait for an asynchronous retry task so the original state reflects the result.
            if (newId.isNotEmpty()) {
                var waited = 0
                while (waited < MAX_WAIT_MS) {
                    val current = TaskKernel.get(newId) ?: break
                    if (current.state != TaskState.QUEUED && current.state != TaskState.RUNNING &&
                        current.state != TaskState.PAUSING && current.state != TaskState.PAUSED) break
                    Thread.sleep(100)
                    waited += 100
                }
            }
            TaskKernel.resolve(original.id, "retried")
            !result.isError
        } catch (_: Exception) {
            false
        } finally {
            try { tasks.close() } catch (_: Exception) { }
        }
    }
}

/** Validate and attach a headless `uu` replay spec for a UI-driven task chain. */
internal fun attachUiReplaySpec(trace: OperationTrace, cwd: File, args: List<String>): Boolean {
    if (args.isEmpty() || args.size > 24 || args.any { it.length > 512 || it.any(Char::isISOControl) }) return false
    if (args.any { it in setOf("-p", "--password", "-k", "--key") }) return false
    val root = try { cwd.canonicalFile } catch (_: Exception) { return false }
    if (!root.isDirectory) return false
    try {
        val parsed = McpCommand.parse(listOf("uu") + args)
        val ws = McpWorkspace(root)
        for (path in parsed.pathsToCheck) ws.resolveFrom(root, path)
    } catch (_: Exception) {
        return false
    }
    val spec = JSONObject()
        .put("type", "ui_command")
        .put("workspace", root.absolutePath)
        .put("argv", org.json.JSONArray(args))
    if (spec.toString().toByteArray(Charsets.UTF_8).size > 8192) return false
    TaskKernel.attachRecovery(trace.id, spec)
    TaskKernel.setWorkspace(trace.id, root)
    return true
}

/** Replayable headless extract command when archive and output share a parent directory. */
internal fun attachExtractUiReplay(trace: OperationTrace, src: File, out: File, entries: List<String> = emptyList()): Boolean {
    val parent = src.parentFile?.takeIf { it.isDirectory } ?: out.parentFile?.takeIf { it.isDirectory } ?: return false
    val root = try { parent.canonicalFile } catch (_: Exception) { return false }
    val relSrc = try { src.canonicalFile.relativeTo(root).path } catch (_: Exception) { return false }
    val relOut = try { out.canonicalFile.relativeTo(root).path } catch (_: Exception) { return false }
    if (relSrc.startsWith("..") || relOut.startsWith("..")) return false
    val args = mutableListOf("x", relSrc, "-o", relOut)
    args.addAll(entries)
    return attachUiReplaySpec(trace, root, args)
}

/** Attach a persistent retry spec to `result` when it created a task chain. */
internal fun attachTaskRetrySpec(result: com.usefulunpacker.skills.AppSkillResult, skill: String, input: JSONObject, workspaceRoot: File) {
    if (result.isError) return
    val taskId = result.data.optString("taskId").ifEmpty { result.data.optString("chainId") }
    if (taskId.isEmpty()) return
    val record = TaskKernel.get(taskId) ?: return
    if (!record.state.active && !record.state.recoverable) return
    if (record.recovery != null) return
    val spec = McpTaskRecovery.specFor(skill, input, workspaceRoot) ?: return
    TaskKernel.attachRecovery(taskId, spec)
    TaskKernel.setWorkspace(taskId, workspaceRoot)
}
