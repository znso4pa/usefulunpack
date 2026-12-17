package com.usefulunpacker

import com.usefulunpacker.skills.AppSkillDefinition
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

internal data class WorkflowStep(val name: String, val command: String) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("command", command)
}

internal data class WorkflowPackage(
    val schema: Int = 1,
    val id: String,
    val name: String,
    val version: String = "1.0",
    val description: String = "",
    val steps: List<WorkflowStep>,
) {
    fun toJson(): JSONObject = JSONObject()
        .put("schema", schema)
        .put("id", id)
        .put("name", name)
        .put("version", version)
        .put("description", description)
        .put("steps", JSONArray(steps.map { it.toJson() }))

    fun skillName(): String = "WORKFLOW_" + id.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9_]"), "_")
}

internal object WorkflowSupport {
    fun workflowSkills(): List<AppSkillDefinition> = WorkflowRepository.skills()
}

/**
 * App-private store for small, shareable `.uuwf` workflow packages. Packages
 * contain only literal `uu` commands (no shell) and are validated before being
 * stored or run. Export installs/returns JSON text for the user to share.
 */
internal object WorkflowRepository {
    private const val MAX_PACKAGE_BYTES = 64 * 1024
    private val ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")
    private val lock = Any()
    private var directory: File? = null
    private var initializedFor: String? = null

    private val builtins = listOf(
        WorkflowPackage(
            id = "workspace-overview",
            name = "初始化并检查项目工作区",
            version = "1.0",
            description = "Init a workspace project layout (sources/edits/tools/artifacts/chains), show status and list source folders.",
            steps = listOf(
                WorkflowStep("初始化项目工作区", "uu workspace init"),
                WorkflowStep("查看项目状态", "uu workspace status"),
                WorkflowStep("列出源码目录", "uu tree sources 2"),
            ),
        ),
    )

    fun init(dir: File) {
        val target = dir.absoluteFile
        synchronized(lock) {
            if (initializedFor == target.path) return
            directory = target
            initializedFor = target.path
            if (!target.isDirectory) target.mkdirs()
            seedBuiltinsLocked()
        }
    }

    internal fun resetForTests(dir: File) {
        val target = dir.absoluteFile
        synchronized(lock) {
            directory = target
            initializedFor = target.path
            if (!target.isDirectory) target.mkdirs()
            seedBuiltinsLocked()
        }
    }

    private fun seedBuiltinsLocked() {
        val dir = directory ?: return
        if (!dir.isDirectory) return
        for (pkg in builtins) {
            val file = File(dir, "${pkg.id}.json")
            if (!file.exists()) {
                try { writeAtomic(file, pkg.toJson().toString()) } catch (_: Exception) { }
            }
        }
    }

    private fun writeAtomic(file: File, text: String) {
        val parent = file.parentFile ?: throw IOException("No workflow directory")
        if (!parent.isDirectory && !parent.mkdirs()) throw IOException("Cannot create workflow directory")
        val temp = Files.createTempFile(parent.toPath(), ".workflow-", ".tmp")
        try {
            temp.toFile().writeText(text, Charsets.UTF_8)
            Files.move(temp, file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    fun parse(text: String): WorkflowPackage {
        if (text.length > MAX_PACKAGE_BYTES) throw McpInputException("Workflow package exceeds 64 KiB")
        val json = try { JSONObject(text) } catch (_: Exception) { throw McpInputException("Workflow package is not valid JSON") }
        if (json.optInt("schema", 1) != 1) throw McpInputException("Unsupported workflow schema")
        val id = json.optString("id").trim()
        if (!ID.matches(id)) throw McpInputException("Invalid workflow id (lowercase letters, digits, ._-)")
        val name = json.optString("name").trim().takeIf { it.isNotEmpty() && it.length <= 80 }
            ?: throw McpInputException("Workflow name must be 1..80 characters")
        val version = json.optString("version", "1.0").trim().take(32).ifEmpty { "1.0" }
        val description = json.optString("description", "").trim().take(512)
        val stepsJson = json.optJSONArray("steps") ?: throw McpInputException("Workflow needs a steps array")
        if (stepsJson.length() !in 1..TaskQuota().maxWorkflowSteps) {
            throw McpInputException("Workflow must contain 1..${TaskQuota().maxWorkflowSteps} steps")
        }
        val steps = ArrayList<WorkflowStep>()
        for (index in 0 until stepsJson.length()) {
            val item = stepsJson.optJSONObject(index) ?: throw McpInputException("Workflow step ${index + 1} must be an object")
            val stepName = item.optString("name", "Step ${index + 1}").trim().take(80).ifEmpty { "Step ${index + 1}" }
            val command = item.optString("command").trim()
            if (command.isEmpty() || command.length > 512) throw McpInputException("Workflow step ${index + 1} command must be 1..512 characters")
            validateWorkflowCommandText(command, index + 1)
            steps.add(WorkflowStep(stepName, command))
        }
        return WorkflowPackage(1, id, name, version, description, steps)
    }

    private fun validateWorkflowCommandText(command: String, stepNumber: Int) {
        if (command.any { it == '\n' || it == '\r' || it == '\u0000' }) {
            throw McpInputException("Workflow step $stepNumber command must be a single line")
        }
        val tokens = when (val result = CliTokenizer().tokenize(command)) {
            is CliTokenizer.Out.Ok -> result.tokens
            is CliTokenizer.Out.Bad -> throw McpInputException("Workflow step $stepNumber has an unclosed quote")
        }
        if (tokens.firstOrNull() != "uu") throw McpInputException("Workflow step $stepNumber must start with uu")
        if (tokens.any { it in setOf(";", "&&", "||", "|", ">", ">>") }) {
            throw McpInputException("Workflow step $stepNumber cannot use chaining, pipes or redirection")
        }
        try {
            val parsed = McpCommand.parse(tokens)
            if (parsed.pathsToCheck.any { path ->
                    path.startsWith('/') || path.contains('\\') || path.split('/').any { it == ".." }
                }) {
                throw McpInputException("Workflow step $stepNumber contains a path outside the workspace")
            }
        } catch (e: McpInputException) {
            throw McpInputException("Workflow step $stepNumber: ${e.message}")
        }
    }

    fun list(): List<WorkflowPackage> = synchronized(lock) {
        val dir = directory ?: return emptyList()
        if (!dir.isDirectory) return emptyList()
        dir.listFiles { file -> file.isFile && file.name.endsWith(".uuwf.json") || file.isFile && file.name.endsWith(".json") }
            ?.sortedBy { it.name }
            ?.mapNotNull { file ->
                if (file.length() > MAX_PACKAGE_BYTES) return@mapNotNull null
                try { parse(file.readText(Charsets.UTF_8)) } catch (_: Exception) { null }
            }.orEmpty()
    }

    fun get(id: String): WorkflowPackage? {
        if (!ID.matches(id)) return null
        return synchronized(lock) {
            val dir = directory ?: return@synchronized null
            val file = File(dir, "$id.json")
            if (!file.isFile || file.length() > MAX_PACKAGE_BYTES) return@synchronized null
            try { parse(file.readText(Charsets.UTF_8)) } catch (_: Exception) { null }
        }
    }

    fun install(text: String): WorkflowPackage {
        val pkg = parse(text)
        synchronized(lock) {
            val dir = directory ?: throw IOException("Workflow repository is not initialized")
            if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Cannot create workflow directory")
            writeAtomic(File(dir, "${pkg.id}.json"), pkg.toJson().toString())
        }
        return pkg
    }

    fun installFile(file: File): WorkflowPackage {
        if (!file.isFile || file.length() > MAX_PACKAGE_BYTES) throw McpInputException("Workflow file is missing or too large")
        return install(file.readText(Charsets.UTF_8))
    }

    fun remove(id: String): Boolean {
        if (!ID.matches(id)) return false
        synchronized(lock) {
            val dir = directory ?: return false
            val file = File(dir, "$id.json")
            if (!file.isFile) return false
            return deleteOutputChecked(file)
        }
    }

    fun exportText(id: String): String? = get(id)?.toJson()?.toString(2)

    fun skills(): List<AppSkillDefinition> = list().map { pkg ->
        val schema = JSONObject().put("type", "object").put("properties", JSONObject()).put("required", JSONArray()).put("additionalProperties", false)
        AppSkillDefinition(
            pkg.skillName(),
            "Run shared workflow \"${pkg.name}\" (${pkg.id} v${pkg.version}, ${pkg.steps.size} steps): ${pkg.description}".take(600),
            schema,
        )
    }
}

internal object WorkflowRunner {
    init {
        TaskKernel.registerRecoveryHandler("workflow") { spec, record ->
            val id = spec.optString("workflowId")
            val workspace = File(spec.optString("workspace"))
            val next = spec.optInt("nextStep", 0).coerceAtLeast(0)
            val action = spec.optString("action", "retry")
            val pkg = WorkflowRepository.get(id) ?: return@registerRecoveryHandler false
            if (!workspace.isDirectory) return@registerRecoveryHandler false
            runPackage(pkg, workspace, startStep = next, skipStep = action == "skip", source = record.source, retryOf = record.id)
            TaskKernel.resolve(record.id, if (action == "skip") "skipped-step" else "retried")
            true
        }
    }

    fun ensureRegistered() { }

    fun validateCommand(workspaceRoot: File, command: String): List<String> {
        val tokens = when (val result = CliTokenizer().tokenize(command)) {
            is CliTokenizer.Out.Ok -> result.tokens
            is CliTokenizer.Out.Bad -> throw McpInputException("Unclosed quote in workflow step")
        }
        if (tokens.firstOrNull() != "uu") throw McpInputException("Workflow step must start with uu")
        if (tokens.any { it in setOf(";", "&&", "||", "|", ">", ">>") }) {
            throw McpInputException("Workflow step cannot chain commands or use pipes/redirection")
        }
        val parsed = McpCommand.parse(tokens)
        val workspace = McpWorkspace(workspaceRoot)
        for (path in parsed.pathsToCheck) workspace.resolveFrom(workspaceRoot, path)
        return tokens.drop(1)
    }

    fun runSkill(id: String, workspace: File, source: TaskSource = TaskSource.UUT): JSONObject {
        val pkg = WorkflowRepository.get(id) ?: return JSONObject().put("state", "FAILED").put("errorCode", "UNKNOWN_WORKFLOW")
        return runPackage(pkg, workspace, source = source)
    }

    fun runPackage(
        pkg: WorkflowPackage,
        workspaceRoot: File,
        startStep: Int = 0,
        skipStep: Boolean = false,
        source: TaskSource = TaskSource.UUT,
        retryOf: String? = null,
    ): JSONObject {
        val root = try { workspaceRoot.canonicalFile } catch (_: Exception) { workspaceRoot }
        if (!root.isDirectory) return JSONObject().put("state", "FAILED").put("errorCode", "WORKSPACE_MISSING")
        return PluginAccess.automated {
            WorkspaceContext.with(root) {
                TaskKernel.withSource(source) {
                    runPackageSandboxed(pkg, root, startStep, skipStep, source, retryOf)
                }
            }
        }
    }

    private fun runPackageSandboxed(
        pkg: WorkflowPackage,
        root: File,
        startStep: Int,
        skipStep: Boolean,
        source: TaskSource,
        retryOf: String?,
    ): JSONObject {
        val app = App.instanceOrNull()
        val prefs = app?.getSharedPreferences("bm", android.content.Context.MODE_PRIVATE)
        val str: StrFn = if (app != null) { id, args -> app.getString(id, *args) } else { id, _ -> "!str:$id" }
        val project = WorkspaceProject.open(root)
        val context = UuCommands.Ctx(
            prefs = prefs,
            cwd = root,
            str = str,
            defaultOutDir = project?.artifactsDir,
            draftDir = app?.let { File(it.noBackupFilesDir, "translation-drafts") },
            draftRoot = root,
            onOutput = { file -> AppDiagnostics.currentTrace()?.publishOutput(file) },
            checkCancelled = { AppDiagnostics.isCancellationRequested() },
        )
        val scope = AppDiagnostics.enterIntent("workflow_${pkg.id}", newChain = true)
        var result = JSONObject()
        try {
            val trace = scope.trace
            val chainId = trace.id
            TaskKernel.attachPlan(chainId, pkg.steps.map { it.name })
            val recovery = JSONObject()
                .put("type", "workflow")
                .put("workflowId", pkg.id)
                .put("workspace", root.absolutePath)
                .put("nextStep", startStep.coerceIn(0, pkg.steps.size - 1))
            TaskKernel.attachRecovery(chainId, recovery)
            if (retryOf != null) TaskKernel.setRetryOf(chainId, retryOf)
            val recordSource = TaskKernel.get(chainId)?.source ?: source
            if (!TaskKernel.tryAcquireQuota(chainId, recordSource)) {
                trace.fail(FailureCode.UNSUPPORTED, "QUOTA_EXCEEDED", notifyUser = false)
                return JSONObject().put("state", "FAILED").put("errorCode", "QUOTA_EXCEEDED").put("taskId", chainId)
            }
            val stdout = StringBuilder()
            var failureStep = -1
            var failureCode = ""
            val start = startStep.coerceIn(0, pkg.steps.size)
            for (index in start until pkg.steps.size) {
                val step = pkg.steps[index]
                val stageName = "step_${index + 1}_" + step.name.take(60)
                if (skipStep && index == start) {
                    val skipped = AppDiagnostics.begin(stageName)
                    skipped.skipped()
                    continue
                }
                val stepTrace = AppDiagnostics.begin(stageName)
                try {
                    val argv = AppDiagnostics.withTrace(stepTrace) { validateCommand(root, step.command) }
                    val dispatched = AppDiagnostics.withTrace(stepTrace) {
                        UuCommands.dispatch(argv, context)
                    }
                    if (dispatched.exitCode != 0) {
                        val detail = dispatched.text.take(300).ifEmpty { "exit ${dispatched.exitCode}" }
                        stepTrace.fail(FailureCode.COMMAND, detail, notifyUser = false)
                        failureStep = index
                        failureCode = "STEP_FAILED"
                    } else {
                        stepTrace.success()
                        if (dispatched.text.isNotEmpty() && stdout.length < 16 * 1024) {
                            stdout.append(dispatched.text.take(16 * 1024 - stdout.length)).append('\n')
                        }
                    }
                } catch (e: McpInputException) {
                    stepTrace.fail(e.errorCode, e.diagnosticDetail ?: e.message ?: "INVALID_STEP", notifyUser = false)
                    failureStep = index
                    failureCode = e.errorCode.name
                } catch (e: java.util.concurrent.CancellationException) {
                    stepTrace.cancelled()
                    throw e
                } catch (e: Exception) {
                    stepTrace.fail(FailureCode.IO, e.message ?: e.javaClass.simpleName, notifyUser = false)
                    failureStep = index
                    failureCode = "STEP_FAILED"
                }
                if (failureStep >= 0) {
                    TaskKernel.attachRecovery(chainId, JSONObject(recovery.toString()).put("nextStep", failureStep))
                    result = JSONObject().put("state", "FAILED").put("errorCode", failureCode)
                        .put("taskId", chainId).put("failedStep", failureStep + 1)
                        .put("stdout", stdout.toString())
                    break
                }
            }
            if (failureStep < 0) {
                TaskKernel.attachRecovery(chainId, null)
                trace.success()
                result = JSONObject().put("state", "SUCCESS").put("taskId", chainId)
                    .put("workflowId", pkg.id).put("steps", pkg.steps.size)
                    .put("stdout", stdout.toString())
                    .put("outputs", JSONArray(TaskKernel.get(chainId)?.outputs.orEmpty()))
            }
        } catch (e: java.util.concurrent.CancellationException) {
            scope.trace.cancelled()
            result = JSONObject().put("state", "CANCELLED").put("errorCode", "CANCELLED").put("taskId", scope.trace.id)
        } catch (e: Exception) {
            val failure = scope.trace.fail(FailureCode.IO, e.message ?: e.javaClass.simpleName, notifyUser = false)
            result = JSONObject().put("state", "FAILED").put("errorCode", failure.code.name).put("taskId", scope.trace.id)
        } finally {
            AppDiagnostics.leaveIntent(scope)
        }
        return result
    }
}
