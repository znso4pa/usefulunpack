package com.usefulunpacker

import com.usefulunpacker.skills.AppSkillDefinition
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale

internal data class WorkflowStep(
    val name: String,
    val command: String,
    val condition: String = "",
    val retries: Int = 0,
) {
    fun toJson(): JSONObject = JSONObject().put("name", name).put("command", command).apply {
        if (condition.isNotEmpty()) put("condition", condition)
        if (retries > 0) put("retries", retries)
    }
}

internal data class WorkflowPackage(
    val schema: Int = 1,
    val id: String,
    val name: String,
    val version: String = "1.0",
    val description: String = "",
    val steps: List<WorkflowStep>,
    val parameters: Map<String, String> = emptyMap(),
) {
    fun toJson(): JSONObject = JSONObject()
        .put("schema", schema)
        .put("id", id)
        .put("name", name)
        .put("version", version)
        .put("description", description)
        .put("parameters", JSONObject().apply { parameters.forEach { (key, value) -> put(key, value) } })
        .put("steps", JSONArray(steps.map { it.toJson() }))

    fun skillName(): String = "WORKFLOW_" + id.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9_]"), "_")
}

internal object WorkflowSupport {
    fun workflowSkills(): List<AppSkillDefinition> = WorkflowRepository.skills()
}

/**
 * App-private store for small, shareable `.uuwf` workflow packages. Packages
 * contain only literal `uu` commands (no shell) with optional declared
 * parameters, conditional steps and per-step retry counts. Export installs/returns
 * JSON text for the user to share.
 */
internal object WorkflowRepository {
    private const val MAX_PACKAGE_BYTES = 64 * 1024
    private const val MAX_PARAMETERS = 16
    private const val MAX_RETRIES = 3
    private val ID = Regex("[a-z0-9][a-z0-9._-]{0,63}")
    private val PARAM_NAME = Regex("[A-Za-z_][A-Za-z0-9_]{0,31}")
    private val VERSION = Regex("\\d+\\.\\d+(\\.\\d+)?([-+][A-Za-z0-9.-]+)?")
    private val PLACEHOLDER = Regex("\\$\\{([^}]*)\\}")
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
        WorkflowPackage(
            id = "localization-audit",
            name = "汉化检查模板",
            version = "1.0",
            description = "Check source and translation files when source/translation parameters are provided; initializes the project workspace first.",
            parameters = linkedMapOf("source" to "", "translation" to ""),
            steps = listOf(
                WorkflowStep("初始化项目工作区", "uu workspace init"),
                WorkflowStep("查看项目状态", "uu workspace status -j"),
                WorkflowStep("编码与占位符检查", "uu check ${'$'}{source} ${'$'}{translation} -j", condition = "source&&translation", retries = 0),
                WorkflowStep("检查译文副本", "uu check ${'$'}{source} ${'$'}{translation} --project -j", condition = "source&&translation"),
            ),
        ),
        WorkflowPackage(
            id = "unpack-repack-verify",
            name = "解包回封校验模板",
            version = "1.0",
            description = "Pack a source directory into artifacts/<archive>, hash and list the output when source and archive parameters are provided.",
            parameters = linkedMapOf("source" to "", "archive" to ""),
            steps = listOf(
                WorkflowStep("初始化项目工作区", "uu workspace init"),
                WorkflowStep("查看项目状态", "uu workspace status -j"),
                WorkflowStep("打包到项目产物", "uu c ${'$'}{source} artifacts/${'$'}{archive}", condition = "source&&archive", retries = 1),
                WorkflowStep("校验产物哈希", "uu hash artifacts/${'$'}{archive}", condition = "source&&archive"),
                WorkflowStep("列出产物目录", "uu tree artifacts 1"),
            ),
        ),
        WorkflowPackage(
            id = "translation-diff",
            name = "译文目录比对模板",
            version = "1.0",
            description = "Compare source and translation directories with read-only dircmp when both parameters are provided.",
            parameters = linkedMapOf("source" to "", "translation" to ""),
            steps = listOf(
                WorkflowStep("初始化项目工作区", "uu workspace init"),
                WorkflowStep("查看项目状态", "uu workspace status -j"),
                WorkflowStep("源码与译文目录比对", "uu dircmp ${'$'}{source} ${'$'}{translation} -j", condition = "source&&translation", retries = 1),
            ),
        ),
        WorkflowPackage(
            id = "script-extract",
            name = "脚本文本提取模板",
            version = "1.0",
            description = "Initialize the workspace, list script profiles, then export a dict or items translation template when source, profile and output are provided.",
            parameters = linkedMapOf("source" to "", "profile" to "", "format" to "dict", "output" to ""),
            steps = listOf(
                WorkflowStep("初始化项目工作区", "uu workspace init"),
                WorkflowStep("查看项目状态", "uu workspace status -j"),
                WorkflowStep("列出脚本 Profile", "uu script profiles -j"),
                WorkflowStep("导出词典模板", "uu script export ${'$'}{source} --profile ${'$'}{profile} --format dict -o ${'$'}{output} -j",
                    condition = "source&&profile&&output&&format!=items"),
                WorkflowStep("导出段落模板", "uu script export ${'$'}{source} --profile ${'$'}{profile} --format items -o ${'$'}{output} -j",
                    condition = "source&&profile&&output&&format=items"),
            ),
        ),
        WorkflowPackage(
            id = "script-compile",
            name = "脚本回写校验模板",
            version = "1.0",
            description = "Run a dry-run rewrite preflight and optionally write the output copy when write=yes, with source/profile/translations supplied.",
            parameters = linkedMapOf(
                "source" to "", "profile" to "", "translations" to "",
                "output" to "artifacts/script-output", "write" to "no",
            ),
            steps = listOf(
                WorkflowStep("初始化项目工作区", "uu workspace init"),
                WorkflowStep("查看项目状态", "uu workspace status -j"),
                WorkflowStep("列出脚本 Profile", "uu script profiles -j"),
                WorkflowStep("回写预检", "uu script compile ${'$'}{source} --profile ${'$'}{profile} --translations ${'$'}{translations} -o ${'$'}{output} --dry-run -j",
                    condition = "source&&profile&&translations"),
                WorkflowStep("写入输出副本", "uu script compile ${'$'}{source} --profile ${'$'}{profile} --translations ${'$'}{translations} -o ${'$'}{output} -j",
                    condition = "source&&profile&&translations&&write=yes", retries = 0),
                WorkflowStep("列出输出目录", "uu tree ${'$'}{output} 2",
                    condition = "source&&profile&&translations&&write=yes"),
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
        val schema = json.optInt("schema", 1)
        if (schema != 1) throw McpInputException("Unsupported workflow schema: $schema")
        val id = json.optString("id").trim()
        if (!ID.matches(id)) throw McpInputException("Invalid workflow id (lowercase letters, digits, ._-)")
        val name = json.optString("name").trim().takeIf { it.isNotEmpty() && it.length <= 80 }
            ?: throw McpInputException("Workflow name must be 1..80 characters")
        val version = json.optString("version", "1.0").trim().takeIf { it.isNotEmpty() } ?: "1.0"
        if (version.length > 32 || !VERSION.matches(version)) {
            throw McpInputException("Workflow version must look like 1.0 or 1.2.3")
        }
        val description = json.optString("description", "").trim().take(512)
        val parameters = parseParameters(json.optJSONObject("parameters"))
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
            if (command.any { it == '\n' || it == '\r' || it == '\u0000' }) {
                throw McpInputException("Workflow step ${index + 1} command must be a single line")
            }
            val condition = item.optString("condition", "").trim()
            validateCondition(condition, parameters, index + 1)
            val retries = when (val raw = item.opt("retries")) {
                null -> 0
                is Number -> {
                    val value = raw.toInt()
                    if (value.toDouble() != raw.toDouble() || value !in 0..MAX_RETRIES) {
                        throw McpInputException("Workflow step ${index + 1} retries must be 0..$MAX_RETRIES")
                    }
                    value
                }
                else -> throw McpInputException("Workflow step ${index + 1} retries must be an integer")
            }
            validateTemplate(command, parameters, index + 1)
            validateWorkflowCommandText(renderCommand(command, parameters.mapValues { "placeholder" }), index + 1)
            steps.add(WorkflowStep(stepName, command, condition, retries))
        }
        return WorkflowPackage(1, id, name, version, description, steps, parameters)
    }

    private fun parseParameters(raw: JSONObject?): Map<String, String> {
        if (raw == null) return emptyMap()
        if (raw.length() > MAX_PARAMETERS) throw McpInputException("Workflow supports at most $MAX_PARAMETERS parameters")
        val out = LinkedHashMap<String, String>()
        for (key in raw.keys()) {
            if (!PARAM_NAME.matches(key)) throw McpInputException("Invalid workflow parameter name: $key")
            val value = raw.opt(key) as? String ?: throw McpInputException("Workflow parameter $key must be a string")
            validateVariableValue(value, "Workflow parameter $key")
            out[key] = value
        }
        return out
    }

    internal fun validateVariableValue(value: String, label: String) {
        if (value.length > 240) throw McpInputException("$label is too long")
        if (value.any { it.isISOControl() } || value.any { it in ";|&<>`" } || "\${" in value) {
            throw McpInputException("$label contains unsupported characters")
        }
    }

    private data class ConditionSpec(val key: String, val op: String?, val value: String)

    private fun parseCondition(raw: String): ConditionSpec {
        val text = raw.trim()
        if (text.startsWith("!")) return ConditionSpec(text.drop(1).trim(), "!", "")
        val ne = text.indexOf("!=")
        if (ne > 0) return ConditionSpec(text.substring(0, ne).trim(), "!=", unquote(text.substring(ne + 2).trim()))
        val eq2 = text.indexOf("==")
        if (eq2 > 0) return ConditionSpec(text.substring(0, eq2).trim(), "=", unquote(text.substring(eq2 + 2).trim()))
        val eq = text.indexOf('=')
        if (eq > 0 && text.getOrNull(eq + 1) != '=') {
            return ConditionSpec(text.substring(0, eq).trim(), "=", unquote(text.substring(eq + 1).trim()))
        }
        return ConditionSpec(text, null, "")
    }

    private fun unquote(value: String): String =
        if (value.length >= 2 && ((value.startsWith("\"") && value.endsWith("\"")) || (value.startsWith("'") && value.endsWith("'")))) {
            value.substring(1, value.length - 1)
        } else value

    private fun validateCondition(condition: String, parameters: Map<String, String>, stepNumber: Int) {
        if (condition.isEmpty()) return
        if (condition.length > 120 || condition.any { it.isISOControl() }) {
            throw McpInputException("Workflow step $stepNumber condition is invalid")
        }
        val clauses = condition.split("&&").map { it.trim() }
        if (clauses.isEmpty() || clauses.size > 4 || clauses.any { it.isEmpty() }) {
            throw McpInputException("Workflow step $stepNumber condition is invalid")
        }
        for (clause in clauses) {
            val spec = parseCondition(clause)
            if (!PARAM_NAME.matches(spec.key) || spec.key !in parameters) {
                throw McpInputException("Workflow step $stepNumber condition references unknown parameter: ${spec.key}")
            }
            if (spec.op != null && spec.op != "!" && spec.value.length > 120) {
                throw McpInputException("Workflow step $stepNumber condition value is too long")
            }
        }
    }

    internal fun evaluateCondition(condition: String, variables: Map<String, String>): Boolean {
        if (condition.isBlank()) return true
        return condition.split("&&").all { clause -> evaluateClause(parseCondition(clause.trim()), variables) }
    }

    private fun evaluateClause(spec: ConditionSpec, variables: Map<String, String>): Boolean {
        val value = variables[spec.key] ?: ""
        return when (spec.op) {
            null -> value.isNotBlank() && !value.equals("false", ignoreCase = true) && value != "0"
            "!" -> value.isBlank() || value.equals("false", ignoreCase = true) || value == "0"
            "=" -> value == spec.value
            "!=" -> value != spec.value
            else -> false
        }
    }

    private fun validateTemplate(command: String, parameters: Map<String, String>, stepNumber: Int) {
        val withoutPlaceholders = PLACEHOLDER.replace(command) { match ->
            val key = match.groupValues[1]
            if (!PARAM_NAME.matches(key) || key !in parameters) {
                throw McpInputException("Workflow step $stepNumber uses undeclared parameter: $key")
            }
            "placeholder"
        }
        if ("\${" in withoutPlaceholders) {
            throw McpInputException("Workflow step $stepNumber has an unclosed parameter placeholder")
        }
    }

    internal fun renderCommand(template: String, variables: Map<String, String>): String {
        val rendered = PLACEHOLDER.replace(template) { match ->
            val key = match.groupValues[1]
            val value = variables[key] ?: throw McpInputException("Workflow parameter is missing: $key")
            validateVariableValue(value, "Workflow parameter $key")
            value
        }
        if ("\${" in rendered) throw McpInputException("Workflow step has an unresolved parameter placeholder")
        return rendered
    }

    internal fun parseVariableAssignments(args: List<String>, pkg: WorkflowPackage): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (arg in args) {
            val idx = arg.indexOf('=')
            if (idx <= 0) throw McpInputException("Workflow parameter must be key=value: $arg")
            val key = arg.substring(0, idx)
            if (key !in pkg.parameters) throw McpInputException("Unknown workflow parameter: $key")
            val value = arg.substring(idx + 1)
            validateVariableValue(value, "Workflow parameter $key")
            out[key] = value
        }
        return out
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
        dir.listFiles { file -> file.isFile && (file.name.endsWith(".uuwf.json") || file.name.endsWith(".json")) }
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
        val properties = JSONObject()
        for ((key, value) in pkg.parameters) {
            properties.put(key, JSONObject().put("type", "string").put("description", "Workflow parameter $key"))
        }
        val schema = JSONObject().put("type", "object").put("properties", properties)
            .put("required", JSONArray()).put("additionalProperties", false)
        val paramSummary = if (pkg.parameters.isEmpty()) "" else " Parameters: ${pkg.parameters.keys.joinToString(", ")}."
        AppSkillDefinition(
            pkg.skillName(),
            "Run shared workflow \"${pkg.name}\" (${pkg.id} v${pkg.version}, ${pkg.steps.size} steps): ${pkg.description}$paramSummary".take(600),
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
            val variables = spec.optJSONObject("variables")?.let { obj ->
                buildMap { obj.keys().forEach { key -> (obj.opt(key) as? String)?.let { put(key, it) } } }
            }.orEmpty()
            runPackage(pkg, workspace, startStep = next, skipStep = action == "skip",
                source = record.source, retryOf = record.id, variables = variables)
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

    fun runSkill(id: String, workspace: File, source: TaskSource = TaskSource.UUT, variables: Map<String, String> = emptyMap()): JSONObject {
        val pkg = WorkflowRepository.get(id) ?: return JSONObject().put("state", "FAILED").put("errorCode", "UNKNOWN_WORKFLOW")
        return runPackage(pkg, workspace, source = source, variables = variables)
    }

    fun runPackage(
        pkg: WorkflowPackage,
        workspaceRoot: File,
        startStep: Int = 0,
        skipStep: Boolean = false,
        source: TaskSource = TaskSource.UUT,
        retryOf: String? = null,
        variables: Map<String, String> = emptyMap(),
    ): JSONObject {
        val root = try { workspaceRoot.canonicalFile } catch (_: Exception) { workspaceRoot }
        if (!root.isDirectory) return JSONObject().put("state", "FAILED").put("errorCode", "WORKSPACE_MISSING")
        val effective = LinkedHashMap<String, String>()
        pkg.parameters.forEach { (key, default) -> effective[key] = default }
        for ((key, value) in variables) {
            if (key !in pkg.parameters) return JSONObject().put("state", "FAILED").put("errorCode", "UNKNOWN_PARAMETER").put("parameter", key)
            try { WorkflowRepository.validateVariableValue(value, "Workflow parameter $key") }
            catch (e: McpInputException) { return JSONObject().put("state", "FAILED").put("errorCode", "INVALID_PARAMETER").put("error", e.message) }
            effective[key] = value
        }
        return PluginAccess.automated {
            WorkspaceContext.with(root) {
                TaskKernel.withSource(source) {
                    AgentToolPolicy.applyQuotaFor(root)
                    runPackageSandboxed(pkg, root, startStep, skipStep, source, retryOf, effective)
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
        variables: Map<String, String>,
    ): JSONObject {
        val app = App.instanceOrNull()
        val prefs = app?.getSharedPreferences("bm", android.content.Context.MODE_PRIVATE)
        WorkspaceProject.applyRuntimeSettings(root, prefs)
        val str: StrFn = if (app != null) { id, args -> app.getString(id, *args) } else { id, _ -> "!str:$id" }
        val context = UuCommands.Ctx(
            prefs = prefs,
            cwd = root,
            str = str,
            defaultOutDir = WorkspaceProject.open(root)?.artifactsDir,
            draftDir = app?.let { File(it.noBackupFilesDir, "translation-drafts") },
            draftRoot = root,
            onOutput = { file -> AppDiagnostics.currentTrace()?.publishOutput(file) },
            checkCancelled = { AppDiagnostics.isCancellationRequested() },
        )
        val scope = AppDiagnostics.enterIntent("workflow_${pkg.id}", newChain = true)
        var result = JSONObject()
        var centerControl: AutoCloseable? = null
        try {
            val trace = scope.trace
            val chainId = trace.id
            TaskKernel.attachPlan(chainId, pkg.steps.map { it.name })
            val recovery = JSONObject()
                .put("type", "workflow")
                .put("workflowId", pkg.id)
                .put("workspace", root.absolutePath)
                .put("nextStep", startStep.coerceIn(0, pkg.steps.size - 1))
                .put("variables", JSONObject().apply { variables.forEach { (k, v) -> put(k, v) } })
            TaskKernel.attachRecovery(chainId, recovery)
            if (retryOf != null) TaskKernel.setRetryOf(chainId, retryOf)
            val recordSource = TaskKernel.get(chainId)?.source ?: source
            if (!TaskKernel.tryAcquireQuota(chainId, recordSource)) {
                trace.fail(FailureCode.UNSUPPORTED, "QUOTA_EXCEEDED", notifyUser = false)
                return JSONObject().put("state", "FAILED").put("errorCode", "QUOTA_EXCEEDED").put("taskId", chainId)
            }
            if (!TaskKernel.tryReserveResources(chainId, threads = 1, memoryBytes = 8L * 1024 * 1024)) {
                trace.fail(FailureCode.UNSUPPORTED, "QUOTA_EXCEEDED", notifyUser = false)
                return JSONObject().put("state", "FAILED").put("errorCode", "QUOTA_EXCEEDED").put("taskId", chainId)
            }
            centerControl = TaskCenterControls.register(chainId, state = { "RUNNING" }) {
                trace.cancelled()
            }
            val stdout = StringBuilder()
            var failureStep = -1
            var failureCode = ""
            val start = startStep.coerceIn(0, pkg.steps.size)
            for (index in start until pkg.steps.size) {
                if (AppDiagnostics.isCancellationRequested()) throw java.util.concurrent.CancellationException()
                val step = pkg.steps[index]
                val stageName = "step_${index + 1}_" + step.name.take(60)
                if (!WorkflowRepository.evaluateCondition(step.condition, variables)) {
                    val skipped = AppDiagnostics.begin(stageName)
                    skipped.skipped()
                    continue
                }
                if (skipStep && index == start) {
                    val skipped = AppDiagnostics.begin(stageName)
                    skipped.skipped()
                    continue
                }
                var stepFailed = true
                var lastDetail: String? = null
                var lastCode = "STEP_FAILED"
                val attempts = 1 + step.retries.coerceIn(0, 3)
                for (attempt in 1..attempts) {
                    val stepTrace = AppDiagnostics.begin(if (attempt == 1) stageName else "${stageName}_retry$attempt")
                    try {
                        val rendered = WorkflowRepository.renderCommand(step.command, variables)
                        val argv = AppDiagnostics.withTrace(stepTrace) { validateCommand(root, rendered) }
                        val dispatched = AppDiagnostics.withTrace(stepTrace) {
                            UuCommands.dispatch(argv, context)
                        }
                        if (dispatched.exitCode != 0) {
                            val detail = dispatched.text.take(300).ifEmpty { "exit ${dispatched.exitCode}" }
                            stepTrace.fail(FailureCode.COMMAND, detail, notifyUser = false)
                            lastDetail = detail
                            lastCode = "STEP_FAILED"
                        } else {
                            stepTrace.success()
                            stepFailed = false
                            if (dispatched.text.isNotEmpty() && stdout.length < 16 * 1024) {
                                stdout.append(dispatched.text.take(16 * 1024 - stdout.length)).append('\n')
                            }
                            break
                        }
                    } catch (e: McpInputException) {
                        stepTrace.fail(e.errorCode, e.diagnosticDetail ?: e.message ?: "INVALID_STEP", notifyUser = false)
                        lastDetail = e.message
                        lastCode = e.errorCode.name
                    } catch (e: java.util.concurrent.CancellationException) {
                        stepTrace.cancelled()
                        throw e
                    } catch (e: Exception) {
                        stepTrace.fail(FailureCode.IO, e.message ?: e.javaClass.simpleName, notifyUser = false)
                        lastDetail = e.message
                        lastCode = "STEP_FAILED"
                    }
                }
                if (stepFailed) {
                    failureStep = index
                    failureCode = lastCode
                    TaskKernel.attachRecovery(chainId, JSONObject(recovery.toString())
                        .put("nextStep", failureStep)
                        .put("variables", JSONObject().apply { variables.forEach { (k, v) -> put(k, v) } }))
                    result = JSONObject().put("state", "FAILED").put("errorCode", failureCode)
                        .put("taskId", chainId).put("failedStep", failureStep + 1)
                        .put("stdout", stdout.toString())
                        .apply { if (lastDetail != null) put("error", lastDetail) }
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
            centerControl?.close()
            AppDiagnostics.leaveIntent(scope)
        }
        return result
    }
}
