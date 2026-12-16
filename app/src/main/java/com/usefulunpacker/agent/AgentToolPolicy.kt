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
        "BINARY_INSPECT", "BINARY_READ", "BINARY_ENTROPY", "BINARY_STRINGS", "BINARY_STRUCT", "BINARY_DISASM", "COMPARE_DIRECTORY")),
    ARCHIVES(R.string.agent_mode_archives, setOf("WORKSPACE_LIST", "ARCHIVE_LIST", "SCAN",
        "BINARY_INSPECT", "BINARY_READ", "BINARY_ENTROPY", "BINARY_STRINGS", "BINARY_STRUCT", "BINARY_DISASM", "EXTRACT", "COMPRESS")),
    LOCALIZATION(R.string.agent_mode_localization, setOf("WORKSPACE_LIST", "ARCHIVE_LIST", "DETECT_GAME_ENGINE",
        "VN_INSPECT", "LOCALIZATION_CHECK", "COMPARE_DIRECTORY", "REFERENCE_SEARCH", "REFERENCE_READ", "WRITE_TEXT", "EXTRACT", "COMPRESS")),
    SCRIPTS(R.string.agent_mode_scripts, setOf("WORKSPACE_LIST", "REFERENCE_SEARCH", "REFERENCE_READ", "RUN_UU", "RUN_UUT"));

    fun includes(name: String) = names == null || name in names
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
        }
        if (this >= EDIT_FILES) {
            add(tools, registered, "WRITE_TEXT", setOf("path", "text", "encoding", "bom", "overwrite"))
            tools.add(AgentTool("DELETE_FILE", functionSchema("DELETE_FILE",
                "Permanently delete one regular file inside the workspace after confirmation.",
                JSONObject().put("path", JSONObject().put("type", "string")), setOf("path"))))
        }
        if (this == FULL_LOCAL) {
            add(tools, registered, "RUN_UU", setOf("argv"))
            add(tools, registered, "RUN_UUT", setOf("script", "args"), required = setOf("script"))
        }
        return tools.filter { mode.includes(it.name) }.associateBy { it.name }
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

internal data class AgentApproval(val name: String, val input: JSONObject)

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
