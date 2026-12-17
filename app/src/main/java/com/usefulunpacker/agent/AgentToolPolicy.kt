package com.usefulunpacker

import com.usefulunpacker.skills.AppSkillDefinition
import com.usefulunpacker.skills.AppSkillResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.util.concurrent.ConcurrentHashMap

/** A session's task mode narrows the tool list after permission checks. */
internal enum class AgentTaskMode(val labelId: Int, private val names: Set<String>? = null) {
    GENERAL(R.string.agent_mode_general),
    LOOKUP(R.string.agent_mode_lookup, setOf("WORKSPACE_LIST", "ARCHIVE_LIST", "DETECT_GAME_ENGINE", "SCAN",
        "BINARY_INSPECT", "BINARY_READ", "BINARY_ENTROPY", "BINARY_STRINGS", "BINARY_STRUCT", "BINARY_DISASM", "COMPARE_DIRECTORY", "PLUGIN_LIST", "TASK_LIST")),
    ARCHIVES(R.string.agent_mode_archives, setOf("WORKSPACE_LIST", "ARCHIVE_LIST", "SCAN", "PLUGIN_LIST",
        "BINARY_INSPECT", "BINARY_READ", "BINARY_ENTROPY", "BINARY_STRINGS", "BINARY_STRUCT", "BINARY_DISASM", "EXTRACT", "COMPRESS",
        "WORKSPACE_PROJECT", "WORKFLOW", "TASK_LIST", "TASK_RETRY", "TASK_SKIP", "TASK_RESOLVE")),
    LOCALIZATION(R.string.agent_mode_localization, setOf("WORKSPACE_LIST", "ARCHIVE_LIST", "DETECT_GAME_ENGINE", "PLUGIN_LIST",
        "VN_INSPECT", "LOCALIZATION_CHECK", "COMPARE_DIRECTORY", "REFERENCE_SEARCH", "REFERENCE_READ", "WRITE_TEXT", "EXTRACT", "COMPRESS",
        "WORKSPACE_PROJECT", "WORKFLOW", "TASK_LIST", "TASK_RETRY", "TASK_SKIP", "TASK_RESOLVE")),
    SCRIPTS(R.string.agent_mode_scripts, setOf("WORKSPACE_LIST", "REFERENCE_SEARCH", "REFERENCE_READ", "RUN_UU", "RUN_UUT", "PLUGIN_LIST", "WORKFLOW",
        "TASK_LIST", "TASK_RETRY", "TASK_SKIP", "TASK_RESOLVE"));

    fun includes(name: String): Boolean {
        if (names == null || name in names) return true
        if (name.startsWith("PLUGIN_") && this in setOf(ARCHIVES, LOCALIZATION)) return true
        if (name.startsWith("WORKFLOW_") && this in setOf(ARCHIVES, LOCALIZATION, SCRIPTS)) return true
        return false
    }
}

internal enum class AgentApprovalTier(val labelRes: Int) {
    WORKSPACE_WRITE(R.string.agent_tier_write),
    DESTRUCTIVE(R.string.agent_tier_destructive),
    PLUGIN_EXEC(R.string.agent_tier_plugin),
}

internal data class AgentPolicyOverrides(
    val extraForbidden: Set<String> = emptySet(),
    val approvalOverrides: Map<String, AgentApprovalTier> = emptyMap(),
    val quotas: JSONObject? = null,
    val error: String? = null,
)

/** Machine-readable policy document plus optional workspace `.uu-policy.json` tightening. */
internal object AgentToolPolicy {
    const val SCHEMA_VERSION = 1
    const val POLICY_FILE_NAME = ".uu-policy.json"
    private const val MAX_POLICY_BYTES = 64 * 1024
    private val TOOL_PATTERN = Regex("[A-Z][A-Z0-9_*]{0,63}")
    private val TOOL_NAME = Regex("[A-Z][A-Z0-9_]{0,63}")
    private val TIERS = mapOf(
        "WORKSPACE_WRITE" to AgentApprovalTier.WORKSPACE_WRITE,
        "DESTRUCTIVE" to AgentApprovalTier.DESTRUCTIVE,
        "PLUGIN_EXEC" to AgentApprovalTier.PLUGIN_EXEC,
    )
    private val TASK_RECOVERY_TOOLS = setOf("TASK_RETRY", "TASK_SKIP", "TASK_RESOLVE")

    val forbiddenTools: Set<String> = linkedSetOf(
        "RUN_SHELL", "WRITE_OUTSIDE_WORKSPACE", "UNRESTRICTED_SHELL", "PLUGIN_UNVERIFIED",
    )

    private data class CacheEntry(val modified: Long, val length: Long, val overrides: AgentPolicyOverrides)
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val EMPTY = AgentPolicyOverrides()

    private fun policyFile(workspace: File?): File? {
        val root = workspace ?: return null
        val canonical = try { root.canonicalFile } catch (_: Exception) { return null }
        if (!canonical.isDirectory) return null
        val file = File(canonical, POLICY_FILE_NAME)
        if (!file.isFile || Files.isSymbolicLink(file.toPath()) || file.length() > MAX_POLICY_BYTES) return null
        return file
    }

    internal fun overrides(workspace: File?): AgentPolicyOverrides {
        val file = policyFile(workspace) ?: return EMPTY
        val modified = file.lastModified()
        val length = file.length()
        cache[file.path]?.takeIf { it.modified == modified && it.length == length }?.let { return it.overrides }
        val parsed = parseOverrides(file)
        cache[file.path] = CacheEntry(modified, length, parsed)
        return parsed
    }

    internal fun invalidate(workspace: File?) {
        workspace?.let { root ->
            try { cache.remove(File(root.canonicalFile, POLICY_FILE_NAME).path) } catch (_: Exception) { }
        }
    }

    private fun parseOverrides(file: File): AgentPolicyOverrides = try {
        val obj = JSONObject(file.readText(Charsets.UTF_8))
        if (obj.optInt("schema", 1) != SCHEMA_VERSION) {
            AgentPolicyOverrides(error = "UNSUPPORTED_SCHEMA")
        } else {
            val forbid = obj.optJSONArray("forbid")?.let { array ->
                (0 until minOf(array.length(), 128)).mapNotNull { index ->
                    (array.opt(index) as? String)?.trim()?.takeIf { TOOL_PATTERN.matches(it) }
                }.toSet()
            }.orEmpty()
            val approval = HashMap<String, AgentApprovalTier>()
            obj.optJSONObject("approvalTiers")?.let { tiers ->
                for (key in tiers.keys()) {
                    val tier = TIERS[key.uppercase()] ?: continue
                    val names = tiers.optJSONArray(key) ?: continue
                    for (index in 0 until minOf(names.length(), 128)) {
                        val pattern = (names.opt(index) as? String)?.trim()?.takeIf { TOOL_PATTERN.matches(it) } ?: continue
                        val previous = approval[pattern]
                        if (previous == null || tier.ordinal > previous.ordinal) approval[pattern] = tier
                    }
                }
            }
            val quotas = obj.optJSONObject("quotas")
            AgentPolicyOverrides(forbid, approval, quotas, error = null)
        }
    } catch (_: Exception) {
        AgentPolicyOverrides(error = "INVALID_JSON")
    }

    private fun matches(pattern: String, toolName: String): Boolean =
        if (pattern.endsWith("*")) toolName.startsWith(pattern.dropLast(1)) else pattern == toolName

    fun isForbidden(toolName: String, workspace: File? = WorkspaceContext.current()): Boolean =
        toolName in forbiddenTools || overrides(workspace).extraForbidden.any { matches(it, toolName) }

    fun allows(
        permission: AgentPermission,
        mode: AgentTaskMode,
        toolName: String,
        workspace: File? = WorkspaceContext.current(),
    ): Boolean {
        if (isForbidden(toolName, workspace)) return false
        if (toolName in TASK_RECOVERY_TOOLS) return permission >= AgentPermission.EDIT_FILES && mode.includes(toolName)
        if (toolName.startsWith("PLUGIN_") && toolName != "PLUGIN_LIST") {
            return permission >= AgentPermission.ARCHIVES && mode.includes(toolName)
        }
        if (toolName.startsWith("WORKFLOW_")) return permission >= AgentPermission.EDIT_FILES && mode.includes(toolName)
        return true
    }

    internal fun overrideTier(name: String, workspace: File?): AgentApprovalTier? =
        overrides(workspace).approvalOverrides.entries
            .filter { matches(it.key, name) }
            .maxByOrNull { it.value.ordinal }?.value

    fun effectiveQuota(workspace: File? = WorkspaceContext.current()): TaskQuota {
        val base = TaskQuota()
        val quotas = overrides(workspace).quotas ?: return base
        fun int(key: String, default: Int): Int {
            val value = quotas.opt(key) as? Number ?: return default
            val n = value.toInt()
            return if (value.toDouble() == n.toDouble() && n > 0) minOf(n, default) else default
        }
        fun long(key: String, default: Long): Long {
            val value = quotas.opt(key) as? Number ?: return default
            val n = value.toLong()
            return if (value.toDouble() == n.toDouble() && n > 0L) minOf(n, default) else default
        }
        val perSourceJson = quotas.optJSONObject("perSource")
        val perSource = base.perSource.mapValues { (source, default) ->
            val value = perSourceJson?.opt(source.name) as? Number ?: return@mapValues default
            val n = value.toInt()
            if (value.toDouble() == n.toDouble() && n > 0) minOf(n, default) else default
        }
        return base.copy(
            maxActive = int("maxActive", base.maxActive),
            perSource = perSource,
            maxSteps = int("maxSteps", base.maxSteps),
            maxOutputs = int("maxOutputs", base.maxOutputs),
            maxTracked = int("maxTracked", base.maxTracked),
            maxWorkflowSteps = int("maxWorkflowSteps", base.maxWorkflowSteps),
            maxOutputBytes = long("maxOutputBytes", base.maxOutputBytes),
            maxThreads = int("maxThreads", base.maxThreads),
            maxMemoryBytes = long("maxMemoryBytes", base.maxMemoryBytes),
            maxDiskBytes = long("maxDiskBytes", base.maxDiskBytes),
        )
    }

    /** Apply workspace quota tightening without overwriting test/baseline quotas when no policy quotas exist. */
    fun applyQuotaFor(workspace: File?) {
        if (overrides(workspace).quotas != null) TaskKernel.applyQuota(effectiveQuota(workspace))
    }

    fun document(workspace: File? = WorkspaceContext.current()): JSONObject {
        val override = overrides(workspace)
        val permissions = JSONObject()
        for (permission in AgentPermission.entries) {
            permissions.put(permission.name, JSONArray(permission.tools(emptyList(), AgentTaskMode.GENERAL, workspace).keys.toList()))
        }
        val modes = JSONObject()
        for (mode in AgentTaskMode.entries) {
            modes.put(mode.name, JSONObject()
                .put("general", mode == AgentTaskMode.GENERAL)
                .put("pluginTools", mode in setOf(AgentTaskMode.ARCHIVES, AgentTaskMode.LOCALIZATION))
                .put("workflowTools", mode in setOf(AgentTaskMode.ARCHIVES, AgentTaskMode.LOCALIZATION, AgentTaskMode.SCRIPTS))
                .put("taskRecovery", mode in setOf(AgentTaskMode.ARCHIVES, AgentTaskMode.LOCALIZATION, AgentTaskMode.SCRIPTS)))
        }
        val destructive = linkedSetOf("DELETE_FILE", "RUN_UU", "RUN_UUT", "TASK_RETRY")
        val pluginExec = linkedSetOf("PLUGIN_*", "WORKFLOW", "WORKFLOW_*")
        val workspaceWrite = linkedSetOf("WRITE_TEXT", "COMPRESS", "WORKSPACE_PROJECT", "TASK_SKIP", "TASK_RESOLVE")
        override.approvalOverrides.forEach { (pattern, tier) ->
            when (tier) {
                AgentApprovalTier.DESTRUCTIVE -> destructive.add(pattern)
                AgentApprovalTier.PLUGIN_EXEC -> pluginExec.add(pattern)
                AgentApprovalTier.WORKSPACE_WRITE -> workspaceWrite.add(pattern)
            }
        }
        val effectiveForbidden = linkedSetOf<String>().apply {
            addAll(forbiddenTools)
            addAll(override.extraForbidden)
        }
        val quota = effectiveQuota(workspace)
        val doc = JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("forbid", JSONArray(effectiveForbidden.toList()))
            .put("approvalTiers", JSONObject()
                .put("WORKSPACE_WRITE", JSONObject().put("requiresConfirmation", true).put("examples", JSONArray(workspaceWrite.toList())))
                .put("DESTRUCTIVE", JSONObject().put("requiresConfirmation", true).put("examples", JSONArray(destructive.toList())))
                .put("PLUGIN_EXEC", JSONObject().put("requiresConfirmation", true).put("examples", JSONArray(pluginExec.toList()))))
            .put("permissions", permissions)
            .put("modes", modes)
            .put("pathBoundary", "workspace-root")
            .put("planRequiredForTiers", JSONArray(listOf("DESTRUCTIVE", "PLUGIN_EXEC")))
            .put("maxRounds", MAX_ROUNDS)
            .put("maxToolCallsPerRound", MAX_CALLS)
            .put("quotas", quota.toJson())
            .put("policyFile", POLICY_FILE_NAME)
            .put("overridesApplied", override.error == null && (override.extraForbidden.isNotEmpty() || override.approvalOverrides.isNotEmpty() || override.quotas != null))
            .put("overridePolicy", "tighten-only")
        override.error?.let { doc.put("policyError", it) }
        return doc
    }
}

internal fun agentApprovalTier(
    name: String,
    input: JSONObject,
    workspace: File? = WorkspaceContext.current(),
): AgentApprovalTier {
    val base = when {
        name == "DELETE_FILE" || name == "RUN_UU" || name == "RUN_UUT" || name == "TASK_RETRY" ||
            (name == "WRITE_TEXT" && input.optBoolean("overwrite", false)) -> AgentApprovalTier.DESTRUCTIVE
        name.startsWith("PLUGIN_") || name.startsWith("WORKFLOW_") || name == "WORKFLOW" -> AgentApprovalTier.PLUGIN_EXEC
        else -> AgentApprovalTier.WORKSPACE_WRITE
    }
    val override = AgentToolPolicy.overrideTier(name, workspace)
    return if (override != null && override.ordinal > base.ordinal) override else base
}

internal enum class AgentPermission {
    READ_ONLY, ARCHIVES, EDIT_FILES, FULL_LOCAL;

    fun tools(
        skills: List<AppSkillDefinition>,
        mode: AgentTaskMode = AgentTaskMode.GENERAL,
        workspace: File? = WorkspaceContext.current(),
    ): Map<String, AgentTool> {
        val registered = skills.associateBy { it.name }
        val tools = AgentReadTool.entries.filter { it.name in registered && (it.taskModes == null || mode in it.taskModes) }.map { read ->
            AgentTool(read.name, read.schema(), read = read)
        }.toMutableList()
        if (this >= ARCHIVES) {
            add(tools, registered, "COMPRESS", setOf("source", "output", "format", "encryption"))
            add(tools, registered, "EXTRACT", setOf("archive", "output", "entries"))
            if (this >= ARCHIVES) skills.filter { it.name.startsWith("PLUGIN_") }.forEach { addFullSkill(tools, it) }
        }
        if (this >= EDIT_FILES) {
            add(tools, registered, "WRITE_TEXT", setOf("path", "text", "encoding", "bom", "overwrite"))
            add(tools, registered, "WORKSPACE_PROJECT", setOf("action", "name", "key", "value", "text"))
            add(tools, registered, "WORKFLOW", setOf("action", "id", "path", "text", "taskId", "note", "parameters"))
            add(tools, registered, "TASK_RETRY", setOf("taskId"), setOf("taskId"))
            add(tools, registered, "TASK_SKIP", setOf("taskId"), setOf("taskId"))
            add(tools, registered, "TASK_RESOLVE", setOf("taskId", "note"), setOf("taskId"))
            skills.filter { it.name.startsWith("WORKFLOW_") }.forEach { addFullSkill(tools, it) }
            tools.add(AgentTool("DELETE_FILE", functionSchema("DELETE_FILE",
                "Permanently delete one regular file inside the workspace after confirmation.",
                JSONObject().put("path", JSONObject().put("type", "string")), setOf("path"))))
        }
        if (this == FULL_LOCAL) {
            add(tools, registered, "RUN_UU", setOf("argv"))
            add(tools, registered, "RUN_UUT", setOf("script", "args"), required = setOf("script"))
        }
        return tools.filter { mode.includes(it.name) && AgentToolPolicy.allows(this, mode, it.name, workspace) }.associateBy { it.name }
    }

    private fun addFullSkill(tools: MutableList<AgentTool>, skill: AppSkillDefinition) {
        val schema = skill.inputSchema
        val properties = schema.optJSONObject("properties") ?: JSONObject()
        val requiredJson = schema.optJSONArray("required") ?: JSONArray()
        val required = (0 until requiredJson.length()).map { requiredJson.optString(it) }.toSet()
        tools.add(AgentTool(skill.name, functionSchema(skill.name, skill.description, properties, required)))
    }

    private fun add(
        tools: MutableList<AgentTool>,
        registered: Map<String, AppSkillDefinition>,
        name: String,
        fields: Set<String>,
        required: Set<String>? = null,
    ) {
        val skill = registered[name] ?: return
        val source = skill.inputSchema.getJSONObject("properties")
        val properties = JSONObject()
        fields.forEach { key -> source.optJSONObject(key)?.let { properties.put(key, it) } }
        val original = skill.inputSchema.optJSONArray("required") ?: JSONArray()
        val mandatory = required ?: (0 until original.length()).map { original.getString(it) }.filter { it in fields }.toSet()
        tools.add(AgentTool(name, functionSchema(name, skill.description, properties, mandatory)))
    }
}

internal data class AgentApproval(
    val name: String,
    val input: JSONObject,
    val tier: AgentApprovalTier = AgentApprovalTier.WORKSPACE_WRITE,
)

/** Show direction-changing and other invisible formatting characters literally in approvals. */
internal fun visibleAgentText(text: String, keepNewlines: Boolean = false): String = buildString(text.length) {
    text.codePoints().forEach { codePoint ->
        val hidden = when (Character.getType(codePoint)) {
            Character.CONTROL.toInt() -> !(keepNewlines && codePoint == '\n'.code)
            Character.FORMAT.toInt(), Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt() -> true
            else -> false
        }
        if (!hidden) appendCodePoint(codePoint)
        else if (codePoint <= 0xffff) append("\\u").append(codePoint.toString(16).padStart(4, '0'))
        else append("\\u{").append(codePoint.toString(16)).append('}')
    }
}

internal data class AgentTool(val name: String, val schema: JSONObject, val read: AgentReadTool? = null) {
    fun accepts(input: JSONObject): Boolean {
        val parameters = schema.getJSONObject("function").getJSONObject("parameters")
        val properties = parameters.getJSONObject("properties")
        val required = parameters.getJSONArray("required")
        fun valid(value: Any?, schema: JSONObject?): Boolean {
            if (schema == null) return false
            return when (schema.optString("type")) {
                "string" -> value is String
                "boolean" -> value is Boolean
                "integer" -> when (value) {
                    is Int, is Long -> true
                    is Number -> value.toDouble().let { it.isFinite() && it == Math.floor(it) && it >= Int.MIN_VALUE && it <= Long.MAX_VALUE }
                    else -> false
                }
                "array" -> value is JSONArray && (0 until value.length()).all {
                    valid(value.opt(it), schema.optJSONObject("items"))
                }
                "object" -> value is JSONObject
                else -> false
            }
        }
        return (0 until required.length()).all { input.has(required.getString(it)) } &&
            input.keys().asSequence().all { key ->
                valid(input.opt(key), properties.optJSONObject(key))
            } && (name != "RUN_UU" || !callsScriptFile(input.getJSONArray("argv")))
    }

    private fun callsScriptFile(argv: JSONArray): Boolean {
        val start = if (argv.opt(0) == "uu") 1 else 0
        return argv.opt(start) == "run"
    }
}

private fun functionSchema(name: String, description: String, properties: JSONObject, required: Set<String>) =
    JSONObject().put("type", "function").put("function", JSONObject()
        .put("name", name).put("description", description)
        .put("parameters", JSONObject().put("type", "object").put("properties", properties)
            .put("required", JSONArray(required.toList())).put("additionalProperties", false)))

internal fun deleteAgentFile(workspace: McpWorkspace, input: JSONObject): AppSkillResult {
    val path = input.getString("path")
    return try {
        val file = workspace.resolve(path)
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) {
            throw mcpInputError("Choose an existing regular file to delete")
        }
        if (!deleteOutputChecked(file, cleanup = false)) throw mcpInputError("File deletion failed", FailureCode.IO)
        AppSkillResult(JSONObject().put("state", "SUCCESS"))
    } catch (e: McpInputException) {
        val failure = AppDiagnostics.begin("delete_file").fail(e.errorCode, e.diagnosticDetail ?: "Invalid file path", notifyUser = false)
        AppSkillResult(JSONObject().withMcpFailure(failure), true)
    }
}
