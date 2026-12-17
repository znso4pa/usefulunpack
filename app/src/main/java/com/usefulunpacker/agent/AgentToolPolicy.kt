package com.usefulunpacker

import com.usefulunpacker.skills.AppSkillDefinition
import com.usefulunpacker.skills.AppSkillResult
import org.json.JSONArray
import org.json.JSONObject
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS

/** A session's task mode narrows the tool list after permission checks. */
internal enum class AgentTaskMode(val labelId: Int, private val names: Set<String>? = null) {
    GENERAL(R.string.agent_mode_general),
    LOOKUP(R.string.agent_mode_lookup, setOf("WORKSPACE_LIST", "ARCHIVE_LIST", "DETECT_GAME_ENGINE", "SCAN",
        "BINARY_INSPECT", "BINARY_READ", "BINARY_ENTROPY", "BINARY_STRINGS", "BINARY_STRUCT", "BINARY_DISASM", "COMPARE_DIRECTORY", "PLUGIN_LIST", "TASK_LIST")),
    ARCHIVES(R.string.agent_mode_archives, setOf("WORKSPACE_LIST", "ARCHIVE_LIST", "SCAN", "PLUGIN_LIST",
        "BINARY_INSPECT", "BINARY_READ", "BINARY_ENTROPY", "BINARY_STRINGS", "BINARY_STRUCT", "BINARY_DISASM", "EXTRACT", "COMPRESS",
        "WORKSPACE_PROJECT", "WORKFLOW", "TASK_LIST")),
    LOCALIZATION(R.string.agent_mode_localization, setOf("WORKSPACE_LIST", "ARCHIVE_LIST", "DETECT_GAME_ENGINE", "PLUGIN_LIST",
        "VN_INSPECT", "LOCALIZATION_CHECK", "COMPARE_DIRECTORY", "REFERENCE_SEARCH", "REFERENCE_READ", "WRITE_TEXT", "EXTRACT", "COMPRESS",
        "WORKSPACE_PROJECT", "WORKFLOW", "TASK_LIST")),
    SCRIPTS(R.string.agent_mode_scripts, setOf("WORKSPACE_LIST", "REFERENCE_SEARCH", "REFERENCE_READ", "RUN_UU", "RUN_UUT", "PLUGIN_LIST", "WORKFLOW", "TASK_LIST"));

    fun includes(name: String): Boolean {
        if (names == null || name in names) return true
        if (name.startsWith("PLUGIN_") && this in setOf(ARCHIVES, LOCALIZATION)) return true
        if (name.startsWith("WORKFLOW_") && this in setOf(ARCHIVES, LOCALIZATION, SCRIPTS)) return true
        return false
    }
}

/** Machine-readable policy document: checked in code and exposed for audit/docs/tests. */
internal object AgentToolPolicy {
    const val SCHEMA_VERSION = 1
    val forbiddenTools: Set<String> = linkedSetOf(
        "RUN_SHELL", "WRITE_OUTSIDE_WORKSPACE", "UNRESTRICTED_SHELL", "PLUGIN_UNVERIFIED",
    )

    fun allows(permission: AgentPermission, mode: AgentTaskMode, toolName: String): Boolean {
        if (toolName in forbiddenTools) return false
        if (toolName.startsWith("PLUGIN_") && toolName != "PLUGIN_LIST") return permission >= AgentPermission.ARCHIVES && mode.includes(toolName)
        if (toolName.startsWith("WORKFLOW_")) return permission >= AgentPermission.EDIT_FILES && mode.includes(toolName)
        return true
    }

    fun document(): JSONObject {
        val permissions = JSONObject()
        for (permission in AgentPermission.entries) {
            permissions.put(permission.name, JSONArray(permission.tools(emptyList()).keys.toList()))
        }
        val modes = JSONObject()
        for (mode in AgentTaskMode.entries) {
            modes.put(mode.name, JSONObject()
                .put("general", mode == AgentTaskMode.GENERAL)
                .put("pluginTools", mode in setOf(AgentTaskMode.ARCHIVES, AgentTaskMode.LOCALIZATION))
                .put("workflowTools", mode in setOf(AgentTaskMode.ARCHIVES, AgentTaskMode.LOCALIZATION, AgentTaskMode.SCRIPTS)))
        }
        return JSONObject()
            .put("schemaVersion", SCHEMA_VERSION)
            .put("forbid", JSONArray(forbiddenTools.toList()))
            .put("approvalTiers", JSONObject()
                .put("WORKSPACE_WRITE", JSONObject().put("requiresConfirmation", true).put("examples", JSONArray(listOf("WRITE_TEXT", "COMPRESS", "WORKSPACE_PROJECT"))))
                .put("DESTRUCTIVE", JSONObject().put("requiresConfirmation", true).put("examples", JSONArray(listOf("DELETE_FILE", "RUN_UU", "RUN_UUT"))))
                .put("PLUGIN_EXEC", JSONObject().put("requiresConfirmation", true).put("examples", JSONArray(listOf("PLUGIN_*", "WORKFLOW", "WORKFLOW_*")))))
            .put("permissions", permissions)
            .put("modes", modes)
            .put("pathBoundary", "workspace-root")
            .put("planRequiredForTiers", JSONArray(listOf("DESTRUCTIVE", "PLUGIN_EXEC")))
            .put("maxRounds", 12)
            .put("maxToolCallsPerRound", 4)
            .put("quotas", JSONObject()
                .put("maxActiveTasks", TaskQuota().maxActive)
                .put("maxStepsPerTask", TaskQuota().maxSteps)
                .put("maxOutputsPerTask", TaskQuota().maxOutputs)
                .put("maxWorkflowSteps", TaskQuota().maxWorkflowSteps)
                .put("maxOutputBytes", TaskQuota().maxOutputBytes))
    }
}

internal enum class AgentApprovalTier(val labelRes: Int) {
    WORKSPACE_WRITE(R.string.agent_tier_write),
    DESTRUCTIVE(R.string.agent_tier_destructive),
    PLUGIN_EXEC(R.string.agent_tier_plugin),
}

internal fun agentApprovalTier(name: String, input: JSONObject): AgentApprovalTier = when {
    name == "DELETE_FILE" || name == "RUN_UU" || name == "RUN_UUT" ||
        (name == "WRITE_TEXT" && input.optBoolean("overwrite", false)) -> AgentApprovalTier.DESTRUCTIVE
    name.startsWith("PLUGIN_") || name.startsWith("WORKFLOW_") || name == "WORKFLOW" -> AgentApprovalTier.PLUGIN_EXEC
    else -> AgentApprovalTier.WORKSPACE_WRITE
}

internal enum class AgentPermission {
    READ_ONLY, ARCHIVES, EDIT_FILES, FULL_LOCAL;

    fun tools(skills: List<AppSkillDefinition>, mode: AgentTaskMode = AgentTaskMode.GENERAL): Map<String, AgentTool> {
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
            add(tools, registered, "WORKSPACE_PROJECT", setOf("action", "name", "key", "value"))
            add(tools, registered, "WORKFLOW", setOf("action", "id", "path", "text", "taskId", "note"))
            skills.filter { it.name.startsWith("WORKFLOW_") }.forEach { addFullSkill(tools, it) }
            tools.add(AgentTool("DELETE_FILE", functionSchema("DELETE_FILE",
                "Permanently delete one regular file inside the workspace after confirmation.",
                JSONObject().put("path", JSONObject().put("type", "string")), setOf("path"))))
        }
        if (this == FULL_LOCAL) {
            add(tools, registered, "RUN_UU", setOf("argv"))
            add(tools, registered, "RUN_UUT", setOf("script", "args"), required = setOf("script"))
        }
        return tools.filter { mode.includes(it.name) && AgentToolPolicy.allows(this, mode, it.name) }.associateBy { it.name }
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
        fields.forEach { key -> properties.put(key, source.getJSONObject(key)) }
        val original = skill.inputSchema.getJSONArray("required")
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
