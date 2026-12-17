package com.usefulunpacker

import com.usefulunpacker.WorkspaceTool as Tool
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.Locale
import java.util.TreeMap
import com.usefulunpacker.skills.AppSkillDefinition
import com.usefulunpacker.skills.AppSkillRuntime
import com.usefulunpacker.skills.AppSkillResult

internal const val MCP_TEXT_FILE_LIMIT = 2 * 1024 * 1024

internal fun normalizeMcpEncoding(raw: String): String = when (raw.trim().uppercase(Locale.ROOT)) {
    "UTF-8", "UTF8" -> "UTF-8"
    "SHIFT-JIS", "SHIFT_JIS", "SHIFTJIS", "SJIS", "CP932", "MS932" -> "SHIFT-JIS"
    "GBK", "GB2312", "GB18030", "CP936" -> "GBK"
    "UTF-16", "UTF16", "UTF-16LE", "UTF16LE" -> "UTF-16"
    else -> throw McpInputException("Unsupported text encoding: $raw (supported: UTF-8, SHIFT-JIS, GBK, UTF-16)")
}

internal class WorkspaceSkillRuntime(
    private val workspace: McpWorkspace,
    private val tasks: McpTasks,
    private val prefs: SharedPreferences? = null,
    private val archiveLister: ((format: String, file: File, password: String) -> Pair<String, String>)? = null,
    private val signatureScanner: ((file: File) -> List<ScanHit>)? = null,
    private val draftDir: File? = null,
) : AppSkillRuntime {
    private val requestLogIds = LinkedHashSet<String>()
    private val memorySettings = java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun executeSkill(
        tool: Tool?,
        stage: String,
        args: JSONObject,
        usesTasks: Boolean,
        action: () -> JSONObject,
    ): AppSkillResult {
        val agentTrace = AppDiagnostics.currentTrace()?.takeIf { it.feature.startsWith("agent_session_") }
        val scope = if (agentTrace == null && (tool in setOf(Tool.ARCHIVE_LIST, Tool.SCAN, Tool.DETECT_GAME_ENGINE,
                Tool.VN_INSPECT, Tool.LOCALIZATION_CHECK, Tool.COMPARE_DIRECTORY, Tool.INSPECT_FILE, Tool.WRITE,
                Tool.BINARY_INSPECT, Tool.BINARY_READ, Tool.BINARY_ENTROPY, Tool.BINARY_STRINGS, Tool.BINARY_STRUCT,
                Tool.BINARY_DISASM, Tool.TRANSLATION_DRAFT, Tool.WORKSPACE_PROJECT, Tool.WORKFLOW, Tool.PLUGIN_LIST,
                Tool.TASK_RETRY, Tool.TASK_SKIP, Tool.TASK_RESOLVE) ||
                stage.startsWith("plugin_") || stage.startsWith("workflow_") || stage.startsWith("workspace_"))) {
            val password = args.opt("password") as? String
            AppDiagnostics.enterIntent("mcp_$stage", secrets = listOfNotNull(password), newChain = true)
        } else null
        val trace = scope?.trace ?: agentTrace
        trace?.let { TaskKernel.setWorkspace(it.id, workspace.root) }
        val previousFailure = trace?.chain?.firstFailure()
        fun failure(code: FailureCode, detail: String, causeType: String? = null): AppFailure {
            if (agentTrace != null) {
                val explanation = if (causeType == null) detail else "$detail ($causeType)"
                return agentTrace.fail(code, explanation, notifyUser = false)
            }
            return recordMcpFailure(stage, code, detail, causeType).also(::rememberRequestLog)
        }
        try {
            val result = PluginAccess.automated {
                WorkspaceContext.with(workspace.root) { action() }
            }
            val firstFailure = trace?.chain?.firstFailure()?.takeIf { it != previousFailure }
            val toolFailed = firstFailure != null && trace?.chain?.failureStatus() == ChainStatus.FAILED
            if (trace != null && firstFailure != null) {
                val (code, failedStage) = firstFailure
                val fault = AppFailure(code, failedStage, "", trace.id)
                if (agentTrace == null) rememberRequestLog(fault)
                result.withMcpFailure(fault)
            }
            if (toolFailed) result.put("error", "Tool operation failed. See local diagnostics.")
            if (usesTasks) {
                tasks.historyFailure()?.let {
                    rememberRequestLog(it)
                    result.put("historyError", JSONObject().put("error", it.detail).withMcpFailure(it))
                }
            }
            return AppSkillResult(result, toolFailed)
        } catch (e: McpInputException) {
            val message = e.message ?: "Invalid input"
            val data = buildInputErrorPayload(tool, AppDiagnostics.redact(message).take(2048))
            val scriptLine = data.optInt("line").takeIf { it > 0 }
            // The response can guide the caller with its own input. The log only records trusted metadata.
            val detail = e.diagnosticDetail ?: if (scriptLine == null) "Tool rejected the input or result"
                else "UUT validation failed at line $scriptLine"
            return AppSkillResult(data.withMcpFailure(failure(e.errorCode, detail)), true)
        } catch (e: LinkageError) {
            return AppSkillResult(JSONObject().put("error", "Native archive library unavailable.")
                .withMcpFailure(failure(FailureCode.UNSUPPORTED, "Native archive library unavailable", e.javaClass.simpleName)), true)
        } catch (e: java.util.concurrent.CancellationException) {
            trace?.let {
                trace.cancelled()
                if (agentTrace == null) rememberLogId(trace.id)
            }
            return AppSkillResult(JSONObject().put("error", "Tool cancelled").put("errorCode", "CANCELLED")
                .put("stage", stage).apply { trace?.let { put("logId", it.id) } }, true)
        } catch (e: Exception) {
            return AppSkillResult(JSONObject().put("error", "Tool operation failed. See local diagnostics.")
                .withMcpFailure(failure(FailureCode.IO, "Tool operation failed", e.javaClass.simpleName)), true)
        } finally {
            scope?.let(AppDiagnostics::leaveIntent)
        }
    }

    internal fun rememberRequestLog(failure: AppFailure) = rememberLogId(failure.logId)

    private fun rememberLogId(id: String): Unit = synchronized(requestLogIds) {
        requestLogIds.add(id)
        if (requestLogIds.size > 40) requestLogIds.remove(requestLogIds.first())
    }

    private fun call(tool: Tool, args: JSONObject): JSONObject {
        if (args.keys().asSequence().any { it !in tool.argumentNames }) {
            throw mcpInputError("Unexpected tool arguments")
        }
        fun argument(key: String = tool.key): String = args.opt(key) as? String
            ?: throw McpInputException("Expected string argument $key")
        return when (tool) {
            Tool.COMPARE_DIRECTORY -> {
                val after = if (args.has("after")) argument("after") else ""
                val offset = if (after.isEmpty()) 0 else after.toIntOrNull()?.takeIf { it in 0..2000 }
                    ?: throw mcpInputError("Invalid comparison cursor")
                val limit = if (args.has("limit")) intArgument(args, "limit", 1, 50) else 20
                val report = DirectoryComparator.compare(workspace.resolve(argument(), allowRoot = true),
                    workspace.resolve(argument("target"), allowRoot = true), maxReadBytes = 128L * 1024 * 1024, maxDurationMs = 5000)
                if (!report.complete) AppDiagnostics.begin("directory_compare").fail(FailureCode.PARTIAL_FAILURE,
                    "Directory comparison incomplete", notifyUser = false)
                report.json(offset, limit)
            }
            Tool.COMPRESS -> submitArchive(
                McpCommand.Action.PACK, argument("source"), argument("output"), args,
            )
            Tool.EXTRACT -> {
                val entries = if (!args.has("entries")) null else args.optJSONArray("entries")
                    ?: throw mcpInputError("Archive entries must be an array")
                submitArchive(McpCommand.Action.EXTRACT, argument("archive"), argument("output"), args, entries)
            }
            Tool.SCAN -> scanSignaturesTool(
                argument("path"),
                if (args.has("carveHitIndex")) intArgument(args, "carveHitIndex", 0, 10_000) else null,
                if (args.has("output")) argument("output") else null,
                if (args.has("overwrite")) boolArgument(args, "overwrite") else false,
            )
            Tool.DETECT_GAME_ENGINE -> detectGameEngine(workspace.resolve(argument(), allowRoot = true).toPath())
            Tool.VN_INSPECT -> inspectVnProject(workspace, argument())
            Tool.LOCALIZATION_CHECK -> {
                val after = if (args.has("after")) argument("after") else ""
                val offset = if (after.isEmpty()) 0 else after.toIntOrNull()?.takeIf { it in 0..1000 }
                    ?: throw mcpInputError("Invalid localization issue cursor")
                val limit = if (args.has("limit")) intArgument(args, "limit", 1, 50) else 20
                val scope=if(args.has("scope")) argument("scope") else "file"
                if(scope !in setOf("file","project")) throw mcpInputError("Invalid localization scope")
                val projectSourceEncoding = WorkspaceProject.findFor(workspace.root)?.config?.encoding
                    ?.takeIf { it in LOCALIZATION_ENCODINGS } ?: "auto"
                if(scope=="project") {
                    val report=try {LocalizationProject.check(workspace.resolve(argument(),allowRoot=true),workspace.resolve(argument("translation"),allowRoot=true),
                        if(args.has("sourceEncoding")) argument("sourceEncoding") else projectSourceEncoding,
                        if(args.has("translationEncoding")) argument("translationEncoding") else "auto",
                        if(args.has("targetEncoding")) argument("targetEncoding") else "translation",
                        if(args.has("profile")) argument("profile") else "encoding",maxDurationMs=5000)} catch(e:LocalizationCheckException) {throw mcpInputError("LOCALIZATION_${e.reason}")}
                    if(!report.complete) AppDiagnostics.begin("localization_project").fail(FailureCode.PARTIAL_FAILURE,"PROJECT_CHECK_INCOMPLETE",notifyUser=false)
                    return report.json(offset,limit)
                }
                val report = try {
                    LocalizationChecker.check(workspace.resolve(argument()), workspace.resolve(argument("translation")),
                        if (args.has("sourceEncoding")) argument("sourceEncoding") else projectSourceEncoding,
                        if (args.has("translationEncoding")) argument("translationEncoding") else "auto",
                        if (args.has("targetEncoding")) argument("targetEncoding") else "translation",
                        if (args.has("profile")) argument("profile") else "encoding")
                } catch (e: LocalizationCheckException) {
                    throw mcpInputError("LOCALIZATION_${e.reason}")
                }
                report.json(offset, limit)
            }
            Tool.REFERENCE_SEARCH -> {
                val query = argument().trim()
                if (query.isEmpty() || query.length > 160) throw mcpInputError("Expected a focused guide query")
                val matches = AgentReferenceDocument.search(query).map { document ->
                    JSONObject().put("documentId", document.id).put("title", document.catalogTitle)
                }
                JSONObject().put("documents", JSONArray(matches))
            }
            Tool.REFERENCE_READ -> {
                val reason = argument("reason").trim()
                if (reason.isEmpty() || reason.length > 240) throw mcpInputError("Give a brief reason to read this guide")
                val id = argument()
                val document = AgentReferenceDocument.entries.firstOrNull { it.id == id }
                    ?: throw mcpInputError("Unknown local reference document ID")
                JSONObject().put("documentId", document.id).put("title", document.catalogTitle).put("text", document.readText())
            }
            Tool.HELP -> {
                val allCommands = UuCommands.commandList().map { "${it.usage} — ${it.summary}" } +
                    "uu run [-k] <file.uut> [args...] — Run a UUT script inside the workspace"
                JSONObject()
                    .put("commands", JSONArray(allCommands))
                    .put("commandNames", JSONArray(UuCommands.commandList().map { it.name } + "run"))
                    .put("extractFormats", JSONArray(FORMAT_LABELS.keys.toList()))
                    .put("packFormats", JSONArray(COMPRESS_EXT.keys.toList()))
                    .put("xp3Schemes", JSONArray(listOf(
                        "cxdec", "HashCrypt", "FateCrypt", "AppliqueCrypt", "FlyingShineCrypt",
                        "AlteredPinkCrypt", "DameganeCrypt", "NatsupochiCrypt", "OkibaCrypt", "DieselmineCrypt",
                    )))
                    .put("textEncodings", JSONArray(TEXT_ENCODINGS.toList()))
                    .put("skillApi", "Discover named operations with skill_list and call them with skill_call. Archive operations use COMPRESS, EXTRACT and SCAN. Each uu command also has a UU_* skill.")
                    .put("uutSyntax", JSONArray(listOf(
                        "set <var> = <value> | set <var> = $(uu ...) | set <n> = \$n + 1 (+ - * / % ), other arithmetic ignored as text",
                        "if <var> =|!=|<|>|<=|>= <val or \$var> then <cmd> | if [not] exist <path> ... elif ... else ... end",
                        "assert <condition> (variable, numeric or exist; false stops with exit 1)",
                        "for <var> in <glob... | 1..N | \$(cmd)> ... end",
                        "while <cond> ... end (with break, continue, return [code])",
                        "Positional args: \$1..\$n, \$argc, \$args; last exit code: \$? / \$errorlevel",
                        "Chaining: cmd1 && cmd2 | cmd1 || cmd2 | cmd1 ; cmd2",
                        "Pipes & redirection: cmd | grep[-i|-v|-c|-n]/head[-n N]/tail[-n N]/wc[-l|-w|-c]/sort[-r|-n|-u]/uniq[-c|-d|-u]/json <path> > file.txt (or >> file.txt)",
                        "Allowed script commands: uu <any registered subcommand | run>, ls, cd, pwd, help, echo",
                    )))
                    .put("scriptRules", "Use .uut scripts for multi-step archive/localization workflows. Pass a workspace .uut path or inline script text to validate_uut and run_uut.")
            }
            Tool.ARCHIVE_LIST -> listArchive(
                argument("path"),
                if (args.has("password")) argument("password") else "",
                if (args.has("after")) argument("after") else "",
            )
            Tool.INSPECT_FILE -> inspectFileTool(
                argument("path"),
                if (args.has("hexBytes")) intArgument(args, "hexBytes", 16, 512) else 64,
            )
            Tool.BINARY_INSPECT -> BinaryAnalysis.inspect(binaryFile(argument()))
            Tool.BINARY_READ -> BinaryAnalysis.read(
                binaryFile(argument()),
                if (args.has("offset")) longArgument(args, "offset", 0, Long.MAX_VALUE) else 0L,
                if (args.has("length")) intArgument(args, "length", 1, BinaryAnalysis.MAX_READ_BYTES) else BinaryAnalysis.DEFAULT_READ_BYTES,
            )
            Tool.BINARY_ENTROPY -> BinaryAnalysis.entropy(
                binaryFile(argument()),
                if (args.has("offset")) longArgument(args, "offset", 0, Long.MAX_VALUE) else 0L,
                if (args.has("length")) intArgument(args, "length", 1, BinaryAnalysis.MAX_ENTROPY_SCAN) else null,
                if (args.has("blockSize")) intArgument(args, "blockSize", 64, 1024 * 1024) else 4096,
            )
            Tool.BINARY_STRINGS -> {
                val encoding = if (args.has("encoding")) argument("encoding") else "ascii"
                val normalized = try { BinaryAnalysis.normalizeStringEncoding(encoding) } catch (_: IllegalArgumentException) {
                    throw mcpInputError("Unsupported string encoding: $encoding")
                }
                BinaryAnalysis.strings(
                    binaryFile(argument()),
                    if (args.has("offset")) longArgument(args, "offset", 0, Long.MAX_VALUE) else 0L,
                    if (args.has("length")) intArgument(args, "length", 1, BinaryAnalysis.MAX_STRING_SCAN) else null,
                    if (args.has("minLength")) intArgument(args, "minLength", 1, 256) else 4,
                    normalized,
                    if (args.has("limit")) intArgument(args, "limit", 1, BinaryAnalysis.MAX_STRINGS) else 50,
                )
            }
            Tool.BINARY_STRUCT -> {
                val schema = args.optJSONObject("schema")
                    ?: throw mcpInputError("Expected object argument schema")
                BinaryAnalysis.struct(
                    binaryFile(argument()),
                    if (args.has("offset")) longArgument(args, "offset", 0, Long.MAX_VALUE) else 0L,
                    schema,
                    if (args.has("maxBytes")) intArgument(args, "maxBytes", 1, BinaryAnalysis.MAX_STRUCT_BYTES) else BinaryAnalysis.DEFAULT_STRUCT_BYTES,
                )
            }
            Tool.TRANSLATION_DRAFT -> {
                val tools = TranslationDraftTools(draftDir ?: File(workspace.root, ".uu-translation-drafts"), workspace.root)
                try {
                    tools.execute(args)
                } catch (e: McpInputException) {
                    throw e
                } catch (e: IllegalArgumentException) {
                    throw mcpInputError("TRANSLATION_DRAFT_${e.message ?: "INVALID"}")
                }
            }
            Tool.WORKSPACE_PROJECT -> workspaceProjectTool(args)
            Tool.WORKFLOW -> workflowTool(args)
            Tool.PLUGIN_LIST -> pluginListTool()
            Tool.BINARY_DISASM -> {
                val archRaw = if (args.has("arch")) argument("arch") else null
                val arch = try {
                    BinaryDisassembly.normalizeArch(archRaw)
                } catch (_: IllegalArgumentException) {
                    throw mcpInputError("Unsupported disassembly architecture: $archRaw")
                }
                BinaryDisassembly.disassemble(
                    binaryFile(argument()),
                    if (args.has("offset")) longArgument(args, "offset", 0, Long.MAX_VALUE) else null,
                    if (args.has("length")) intArgument(args, "length", 1, BinaryDisassembly.MAX_DISASM_BYTES) else null,
                    arch,
                    if (args.has("maxInstructions")) intArgument(args, "maxInstructions", 1, BinaryDisassembly.MAX_INSTRUCTIONS) else 64,
                )
            }
            Tool.APP_SETTINGS -> appSettingsTool(
                if (args.has("action")) argument("action") else "get",
                if (args.has("key")) argument("key") else "",
                if (args.has("value")) args.opt("value")?.toString().orEmpty() else null,
            )
            Tool.RUN -> {
                val argv = args.optJSONArray("argv") ?: throw mcpInputError("Expected argv array")
                if (argv.length() == 0) throw mcpInputError("Expected non-empty command arguments")
                val command = List(argv.length()) {
                    argv.opt(it) as? String ?: throw mcpInputError("Command arguments must be strings")
                }
                submitUu(command, args)
            }
            Tool.VALIDATE, Tool.SCRIPT -> {
                val hasPath = args.has("path")
                val hasScript = args.has("script")
                if (!hasPath && !hasScript) throw mcpInputError("Expected string argument path")
                if (hasPath && hasScript) throw mcpInputError("Provide either path or script, not both")
                val scriptText = if (hasPath) {
                    val scriptFile = workspace.resolve(argument("path"))
                    if (!scriptFile.isFile || !scriptFile.extension.equals("uut", ignoreCase = true)) {
                        throw mcpInputError("Expected a workspace .uut file")
                    }
                    readUtf8Script(scriptFile)
                } else {
                    argument("script").also {
                        if (it.toByteArray(Charsets.UTF_8).size > MCP_REQUEST_LIMIT) {
                            throw mcpInputError("Script exceeds 64 KiB")
                        }
                    }
                }
                val scriptArgs = if (tool == Tool.SCRIPT && args.has("args")) {
                    val arr = args.optJSONArray("args") ?: throw mcpInputError("Expected args array")
                    if (arr.length() > 32) throw mcpInputError("Too many script arguments")
                    List(arr.length()) {
                        arr.opt(it) as? String ?: throw mcpInputError("Expected string script arguments")
                    }
                } else emptyList()
                val keepGoing = if (tool == Tool.SCRIPT && args.has("keepGoing")) {
                    boolArgument(args, "keepGoing")
                } else false
                val dryRun = if (tool == Tool.SCRIPT && args.has("dryRun")) {
                    boolArgument(args, "dryRun")
                } else false
                val commands = McpCommand.script(scriptText, scriptArgs, keepGoing)
                validatePaths(commands)
                if (tool == Tool.SCRIPT && !dryRun) {
                    val key = if (args.has("idempotencyKey")) argument("idempotencyKey") else ""
                    val waitMs = if (args.has("waitMs")) intArgument(args, "waitMs", 0, MCP_MAX_WAIT_MS) else 0
                    tasks.submit(commands, script = true, idempotencyKey = key, waitMs = waitMs)
                } else JSONObject().put("valid", true).put("steps", commands.size).apply {
                    if (dryRun) put("dryRun", true)
                }
            }
            Tool.STATUS -> {
                val id = argument()
                val task = try { tasks.get(id) } catch (e: McpInputException) {
                    val record = TaskKernel.get(id) ?: throw e
                    return JSONObject(record.toJson().toString()).put("taskId", record.id).put("chainId", record.id)
                }
                val waitMs = if (args.has("waitMs")) intArgument(args, "waitMs", 0, MCP_MAX_WAIT_MS) else 0
                if (waitMs > 0) task.awaitDone(waitMs)
                task.snapshot()
            }
            Tool.TASK_LIST -> {
                val state = if (args.has("state")) argument("state") else ""
                val source = if (args.has("source")) argument("source") else ""
                val workspaceFilter = if (args.has("workspace")) argument("workspace") else ""
                val limit = if (args.has("limit")) intArgument(args, "limit", 1, 32) else 32
                val mcpList = tasks.list(state, limit)
                JSONObject()
                    .put("tasks", mcpList.optJSONArray("tasks") ?: JSONArray())
                    .put("totalTracked", mcpList.optInt("totalTracked"))
                    .put("chains", TaskKernel.listJson(limit = minOf(limit, 80), stateFilter = state,
                        sourceFilter = source, workspaceFilter = workspaceFilter).optJSONArray("tasks") ?: JSONArray())
            }
            Tool.TASK_RETRY -> {
                val id = argument()
                if (!TaskKernel.retry(id)) throw mcpInputError("No retry spec or handler available for task $id")
                TaskKernel.get(id)?.toJson() ?: throw mcpInputError("Task not found: $id")
            }
            Tool.TASK_SKIP -> {
                val id = argument()
                if (!TaskKernel.skip(id)) throw mcpInputError("Task cannot be skipped: $id")
                TaskKernel.get(id)?.toJson() ?: throw mcpInputError("Task not found: $id")
            }
            Tool.TASK_RESOLVE -> {
                val id = argument()
                val note = if (args.has("note")) argument("note") else "manual"
                if (!TaskKernel.resolve(id, note)) throw mcpInputError("Task not found: $id")
                TaskKernel.get(id)?.toJson() ?: throw mcpInputError("Task not found: $id")
            }
            Tool.CANCEL -> tasks.cancel(argument())
            Tool.LOG -> {
                val id = argument()
                if (!synchronized(requestLogIds) { id in requestLogIds } && !tasks.canReadLog(id)) {
                    throw mcpInputError("Unknown or expired log ID")
                }
                val entry = AppDiagnostics.store?.readEntry(id)?.takeIf { it.feature.startsWith("mcp_") }
                    ?: throw mcpInputError("The task log is unavailable or has rotated")
                JSONObject().put("chainId", id).put("log", entry.text.takeLast(8192))
                    .put("truncated", entry.text.length > 8192)
            }
            Tool.LIST -> listDirectory(argument(), if (args.has("after")) argument("after") else "")
            Tool.READ -> readTextTool(
                argument("path"),
                if (args.has("encoding")) argument("encoding") else "auto",
                if (args.has("offset")) intArgument(args, "offset", 0, Int.MAX_VALUE) else 0,
                if (args.has("limit")) intArgument(args, "limit", 1, MCP_REQUEST_LIMIT) else MCP_REQUEST_LIMIT,
            )
            Tool.WRITE -> writeText(
                argument("path"),
                argument("text"),
                if (args.has("encoding")) argument("encoding") else "auto",
                if (args.has("bom")) boolArgument(args, "bom") else null,
                if (args.has("overwrite")) boolArgument(args, "overwrite") else false,
            )
        }
    }

    override fun skills(): List<AppSkillDefinition> {
        val toolSkills = Tool.entries.map { tool ->
            AppSkillDefinition(tool.skillId, tool.detail, tool.inputSchema())
        }
        val uuSkills = (UuCommands.commandList().map { it.name to "${it.usage} — ${it.summary}" } +
            ("run" to "uu run [-k] <file.uut> [args...] — Execute a UUT file from this workspace"))
            .map { (command, description) ->
                val properties = JSONObject()
                    .put("args", JSONObject().put("type", "array")
                        .put("items", JSONObject().put("type", "string")))
                    .put("idempotencyKey", JSONObject().put("type", "string"))
                    .put("waitMs", JSONObject().put("type", "integer"))
                val schema = JSONObject().put("type", "object").put("properties", properties)
                    .put("required", JSONArray().put("args")).put("additionalProperties", false)
                AppSkillDefinition("UU_${command.uppercase(Locale.ROOT)}", description, schema)
            }
        return toolSkills + uuSkills + pluginSkills() + workflowSkills()
    }

    internal fun protocolTools(): List<AppSkillDefinition> =
        Tool.entries.map { AppSkillDefinition(it.wireName, it.detail, it.inputSchema()) } + pluginSkills() + workflowSkills()

    internal fun pluginSkillName(id: String): String =
        "PLUGIN_" + id.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9_]"), "_")

    internal fun pluginSkills(): List<AppSkillDefinition> = PluginRegistry.automationPlugins()
        .filter { it.canList || it.canExtract || it.canPack }
        .map { plugin ->
            val actions = ArrayList<String>()
            if (plugin.canList && PluginRegistry.can(plugin.id, PluginCapability.LIST)) actions.add("list")
            if (plugin.canExtract && PluginRegistry.can(plugin.id, PluginCapability.EXTRACT)) actions.add("extract")
            if (plugin.canPack && PluginRegistry.can(plugin.id, PluginCapability.PACK)) actions.add("pack")
            if (actions.isEmpty()) return@map null
            val properties = JSONObject()
                .put("action", JSONObject().put("type", "string").put("enum", JSONArray(actions)))
                .put("archive", JSONObject().put("type", "string"))
                .put("output", JSONObject().put("type", "string"))
                .put("source", JSONObject().put("type", "string"))
                .put("entries", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")))
            val schema = JSONObject().put("type", "object").put("properties", properties)
                .put("required", JSONArray().put("action")).put("additionalProperties", false)
            AppSkillDefinition(
                pluginSkillName(plugin.id),
                "Local plugin ${plugin.name} ${plugin.version} (.${plugin.extensions.joinToString(".")}): ${actions.joinToString("/")}. Requires explicit per-capability Agent/MCP/UU permission in Settings; workspace project whitelist is enforced.",
                schema,
            )
        }.filterNotNull()

    internal fun workflowSkills(): List<AppSkillDefinition> = WorkflowSupport.workflowSkills()

    private fun pluginFromSkill(normalized: String): LocalPlugin? {
        if (!normalized.startsWith("PLUGIN_")) return null
        return PluginRegistry.automationPlugins().firstOrNull { pluginSkillName(it.id) == normalized }
    }

    private fun callPluginTool(plugin: LocalPlugin, args: JSONObject): JSONObject {
        if (!PluginRegistry.canAutomate(plugin.id)) throw mcpInputError("PLUGIN_PERMISSION_REQUIRED")
        val project = WorkspaceProject.open(workspace.root)
        if (project != null && !project.pluginAllowed(plugin.id)) throw mcpInputError("PLUGIN_NOT_ALLOWED_IN_WORKSPACE")
        val expected = setOf("action", "archive", "output", "source", "entries")
        if (args.keys().asSequence().any { it !in expected }) throw mcpInputError("Unexpected tool arguments")
        val action = args.optString("action")
        val capability = when (action) {
            "list" -> PluginCapability.LIST
            "extract" -> PluginCapability.EXTRACT
            "pack" -> PluginCapability.PACK
            else -> throw mcpInputError("Unsupported plugin action: $action")
        }
        PluginAccess.requirePlugin(plugin.id, capability)
        if (action == "list" && !plugin.canList) throw mcpInputError("Plugin does not support listing")
        if (action == "extract" && !plugin.canExtract) throw mcpInputError("Plugin does not support extraction")
        if (action == "pack" && !plugin.canPack) throw mcpInputError("Plugin does not support packing")
        val library = try { PluginStore.verifiedLibrary(plugin).absolutePath } catch (e: Exception) {
            throw mcpInputError("PLUGIN_INTEGRITY_FAILED: ${e.message ?: "verification failed"}")
        }
        fun stringArg(key: String): String = args.opt(key) as? String ?: throw mcpInputError("Expected string argument $key")
        fun within(path: String): File = workspace.resolve(path)
        val trace = AppDiagnostics.currentTrace()
        val chainId = trace?.id ?: "plugin-${plugin.id}-${System.nanoTime()}"
        val source = trace?.let { TaskKernel.get(it.id)?.source ?: TaskKernel.inferSource(it.feature) } ?: TaskSource.MCP
        if (trace == null) TaskKernel.startChain(chainId, "plugin_${plugin.id}", workspace.root, priority = 30)
        TaskKernel.setWorkspace(chainId, workspace.root)
        if (!TaskKernel.tryAcquireQuota(chainId, source)) throw mcpInputError("QUOTA_EXCEEDED")
        val syntheticAdmission = trace == null
        if (!TaskKernel.tryReserveResources(chainId, threads = 1, memoryBytes = 8L * 1024 * 1024)) {
            if (syntheticAdmission) TaskKernel.releaseQuota(chainId)
            throw mcpInputError("QUOTA_EXCEEDED")
        }
        val stepTrace = AppDiagnostics.begin("plugin_${plugin.id}_$action")
        val stepName = "plugin_${plugin.id}_$action"
        val request = JSONObject()
        var succeeded = false
        try {
            val response = when (action) {
                "list" -> {
                    val archive = within(stringArg("archive"))
                    if (!archive.isFile) throw mcpInputError("Archive input does not exist")
                    request.put("archive", archive.absolutePath)
                    val raw = nativePluginCall(plugin, library, chainId, stepName, "list", request)
                        ?: throw mcpInputError("Plugin returned no response")
                    val json = JSONObject(raw)
                    if (json.optString("error").isNotEmpty()) throw mcpInputError("PLUGIN_ERROR: ${json.optString("error")}")
                    json
                }
                "extract" -> {
                    val archive = within(stringArg("archive"))
                    if (!archive.isFile) throw mcpInputError("Archive input does not exist")
                    val output = within(stringArg("output"))
                    if (output.exists() && !output.isDirectory) throw mcpInputError("Output path must be a new or empty directory")
                    if (output.exists() && output.listFiles()?.isNotEmpty() == true) throw mcpInputError("Output directory is not empty")
                    request.put("archive", archive.absolutePath).put("output", output.absolutePath)
                    if (args.has("entries")) {
                        val entries = args.optJSONArray("entries") ?: throw mcpInputError("Archive entries must be an array")
                        if (entries.length() > 16) throw mcpInputError("At most 16 archive entries may be selected")
                        val list = JSONArray()
                        for (i in 0 until entries.length()) {
                            val entry = entries.opt(i) as? String ?: throw mcpInputError("Archive entries must be strings")
                            if (entry.any { it.isISOControl() }) throw mcpInputError("Invalid archive entry path")
                            sanitizeEntryPath(entry) ?: throw mcpInputError("Invalid archive entry path")
                            list.put(entry)
                        }
                        request.put("entries", list)
                    }
                    val raw = nativePluginCall(plugin, library, chainId, stepName, "extract", request)
                        ?: throw mcpInputError("Plugin returned no response")
                    val json = JSONObject(raw)
                    if (json.optString("error").isNotEmpty()) throw mcpInputError("PLUGIN_ERROR: ${json.optString("error")}")
                    if (json.optInt("extracted", 0) >= 0) {
                        AppDiagnostics.currentTrace()?.publishOutput(output)
                        WorkspaceProject.open(workspace.root)?.let { WorkspaceProject.recordChain(workspace.root, JSONObject()
                            .put("id", chainId)
                            .put("feature", "plugin_${plugin.id}_extract")
                            .put("state", if (json.optInt("errors", 0) == 0) "SUCCESS" else "PARTIAL_FAILURE")
                            .put("outputs", JSONArray().put(output.absolutePath))) }
                    }
                    json
                }
                "pack" -> {
                    val sourceFile = within(stringArg("source"))
                    if (!sourceFile.exists()) throw mcpInputError("Pack source does not exist")
                    val output = within(stringArg("output"))
                    if (output.exists()) throw mcpInputError("Output already exists")
                    val parent = output.parentFile ?: throw mcpInputError("Output has no parent directory")
                    if (!parent.isDirectory) throw mcpInputError("Create the output's parent directory first")
                    request.put("source", sourceFile.absolutePath).put("output", output.absolutePath)
                    val raw = nativePluginCall(plugin, library, chainId, stepName, "pack", request)
                        ?: throw mcpInputError("Plugin returned no response")
                    val json = JSONObject(raw)
                    if (json.optString("error").isNotEmpty()) throw mcpInputError("PLUGIN_ERROR: ${json.optString("error")}")
                    if (!output.isFile) throw mcpInputError("Plugin did not produce an output archive")
                    if (output.length() > TaskQuota().maxOutputBytes) throw mcpInputError("OUTPUT_QUOTA_EXCEEDED")
                    val outPath = output.absolutePath
                    AppDiagnostics.currentTrace()?.publishOutput(output)
                    json.put("output", outPath)
                }
                else -> throw mcpInputError("Unsupported plugin action: $action")
            }
            stepTrace.success()
            succeeded = true
            return response.put("plugin", plugin.id).put("action", action).put("taskId", chainId)
        } catch (e: java.util.concurrent.CancellationException) {
            stepTrace.cancelled()
            throw e
        } catch (e: McpInputException) {
            stepTrace.fail(e.errorCode, e.diagnosticDetail ?: e.message ?: "PLUGIN_CALL_FAILED", notifyUser = false)
            throw e
        } catch (e: Exception) {
            stepTrace.fail(FailureCode.IO, e.message ?: e.javaClass.simpleName, notifyUser = false)
            throw e
        } finally {
            TaskKernel.releaseResources(chainId)
            if (syntheticAdmission) {
                TaskKernel.finishChain(chainId, if (succeeded) "SUCCESS" else if (stepTrace.chain?.isCancelled() == true) "CANCELLED" else "FAILED")
                TaskKernel.releaseQuota(chainId)
            }
        }
    }

    private fun nativePluginCall(
        plugin: LocalPlugin,
        library: String,
        chainId: String,
        stepName: String,
        operation: String,
        request: JSONObject,
    ): String? {
        val cancelled = java.util.concurrent.atomic.AtomicBoolean(false)
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        if (AppDiagnostics.isCancellationRequested()) throw java.util.concurrent.CancellationException("Cancelled before plugin call")
        var control: AutoCloseable? = null
        var poller: Thread? = null
        try {
            control = TaskCenterControls.register(chainId, { if (cancelled.get()) "CANCELLING" else "RUNNING" }) {
                cancelled.set(true)
                try { PluginCore.pluginCancel() } catch (_: LinkageError) { } catch (_: Exception) { }
            }
            if (plugin.canProgress && PluginRegistry.can(plugin.id, PluginCapability.PROGRESS)) {
                poller = Thread({
                    while (!done.get()) {
                        try {
                            val count = PluginCore.pluginProgressCount()
                            val total = PluginCore.pluginProgressTotal()
                            val name = PluginCore.pluginProgressName().orEmpty().take(64)
                            TaskKernel.updateStep(chainId, stepName, "progress=$count/$total $name".trim())
                        } catch (_: Throwable) { }
                        try { Thread.sleep(200) } catch (_: InterruptedException) { break }
                    }
                }, "uu-plugin-progress").apply { isDaemon = true; start() }
            }
            val raw = PluginCore.pluginCall(library, operation, request.toString())
            if (cancelled.get()) throw java.util.concurrent.CancellationException("Plugin call cancelled")
            return raw
        } finally {
            done.set(true)
            try { poller?.join(400) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
            control?.close()
        }
    }

    override fun invokeSkill(name: String, input: JSONObject): AppSkillResult {
        val normalized = name.trim().uppercase(Locale.ROOT)
        val tool = Tool.entries.firstOrNull { it.skillId == normalized }
        if (tool != null) {
            val usesTasks = tool in setOf(Tool.COMPRESS, Tool.EXTRACT, Tool.RUN, Tool.SCRIPT,
                Tool.STATUS, Tool.TASK_LIST, Tool.TASK_RETRY, Tool.TASK_SKIP, Tool.TASK_RESOLVE, Tool.CANCEL)
            val result = executeSkill(tool, tool.wireName, input, usesTasks) {
                AgentToolPolicy.applyQuotaFor(workspace.root)
                WorkspaceProject.applyRuntimeSettings(workspace.root, prefs)
                call(tool, input)
            }
            return result.also { attachTaskRetrySpec(it, normalized, input, workspace.root) }
        }

        if (normalized.startsWith("PLUGIN_")) {
            val plugin = pluginFromSkill(normalized) ?: return invalidSkillCall("Unknown or unauthorized plugin skill")
            val result = executeSkill(null, "plugin_${plugin.id}", input, usesTasks = true) {
                AgentToolPolicy.applyQuotaFor(workspace.root)
                callPluginTool(plugin, input)
            }
            return result.also { attachTaskRetrySpec(it, normalized, input, workspace.root) }
        }
        if (normalized.startsWith("WORKFLOW_")) {
            val pkg = WorkflowRepository.list().firstOrNull { it.skillName() == normalized }
                ?: return invalidSkillCall("Unknown workflow skill")
            val result = executeSkill(null, "workflow_${pkg.id}", input, usesTasks = true) {
                if (input.keys().asSequence().any { it !in pkg.parameters.keys }) throw mcpInputError("Unexpected workflow arguments")
                val source = AppDiagnostics.currentTrace()?.let {
                    TaskKernel.get(it.id)?.source ?: TaskKernel.inferSource(it.feature)
                } ?: TaskSource.MCP
                val parameters = pkg.parameters.mapValues { (key, default) ->
                    if (!input.has(key)) default
                    else input.opt(key) as? String ?: throw mcpInputError("Workflow parameter $key must be a string")
                }
                WorkflowRunner.runPackage(pkg, workspace.root, source = source, variables = parameters)
            }
            return result.also { attachTaskRetrySpec(it, normalized, input, workspace.root) }
        }
        val command = normalized.removePrefix("UU_").lowercase(Locale.ROOT)
        if (!normalized.startsWith("UU_") || !UuCommands.isKnownCommand(command)) {
            return invalidSkillCall("Unknown skill name")
        }
        val result = executeSkill(null, normalized.lowercase(Locale.ROOT), input, usesTasks = true) {
            if (input.keys().asSequence().any { it !in setOf("args", "idempotencyKey", "waitMs") }) {
                throw mcpInputError("Unexpected skill arguments")
            }
            val args = input.optJSONArray("args") ?: throw mcpInputError("Expected skill args array")
            if (args.length() > 63) throw mcpInputError("Too many command arguments")
            val argv = listOf(command) + List(args.length()) { index ->
                args.opt(index) as? String ?: throw mcpInputError("Command arguments must be strings")
            }
            submitUu(argv, input)
        }
        return result.also { attachTaskRetrySpec(it, normalized, input, workspace.root) }
    }

    private fun workflowParameters(input: JSONObject, pkg: WorkflowPackage): Map<String, String> =
        pkg.parameters.mapValues { (key, default) -> (input.opt(key) as? String) ?: default }

    internal fun invalidSkillCall(detail: String, stage: String = "skill_call"): AppSkillResult =
        executeSkill(null, stage, JSONObject(), usesTasks = false) { throw mcpInputError(detail) }

    private fun submitUu(argv: List<String>, options: JSONObject): JSONObject {
        if (argv.isEmpty()) throw mcpInputError("Expected a uu command")
        if (argv.size > 64) throw mcpInputError("Too many command arguments")
        val command = McpCommand.parse(argv)
        validatePaths(listOf(command))
        return submitCommand(command, options)
    }

    private fun submitArchive(
        action: McpCommand.Action,
        source: String,
        output: String,
        options: JSONObject,
        entries: JSONArray? = null,
    ): JSONObject {
        workspace.resolve(source)
        val destination = workspace.resolve(output)
        fun optionalString(key: String): String = if (!options.has(key)) "" else options.opt(key) as? String
            ?: throw McpInputException("Expected string argument $key")
        val password = optionalString("password")
        if (password.length > 1024 || '\u0000' in password) throw mcpInputError("Invalid password")
        val format = if (action == McpCommand.Action.PACK) resolveMcpPackFormat(destination.name, optionalString("format")) else ""
        val encryption = normalizeXp3PackEnc(optionalString("encryption"))
            ?: throw mcpInputError("Unsupported XP3 encryption scheme")
        if (encryption.isNotEmpty() && format != "xp3") {
            throw mcpInputError("Encryption scheme is only supported for XP3")
        }
        val entryCount = entries?.length() ?: 0
        if (entryCount > 16) throw mcpInputError("At most 16 archive entries may be selected")
        val selection = List(entryCount) { index ->
            val entry = entries?.opt(index) as? String ?: throw mcpInputError("Archive entries must be strings")
            if (entry.any { it.isISOControl() }) throw mcpInputError("Invalid archive entry path")
            sanitizeEntryPath(entry) ?: throw mcpInputError("Invalid archive entry path")
        }
        return submitCommand(McpCommand(action, source, output, password, format = format, enc = encryption,
            entries = selection), options)
    }

    private fun submitCommand(command: McpCommand, options: JSONObject): JSONObject {
        val idempotencyKey = if (options.has("idempotencyKey")) {
            options.opt("idempotencyKey") as? String ?: throw mcpInputError("idempotencyKey must be a string")
        } else ""
        val waitMs = if (options.has("waitMs")) intArgument(options, "waitMs", 0, MCP_MAX_WAIT_MS) else 0
        return tasks.submit(listOf(command), script = false, idempotencyKey = idempotencyKey, waitMs = waitMs)
    }

    private fun binaryFile(path: String): File {
        val file = workspace.resolve(path)
        if (!Files.isRegularFile(file.toPath(), NOFOLLOW_LINKS)) {
            throw mcpInputError("Binary target must be an existing regular file")
        }
        return file
    }

    private fun longArgument(args: JSONObject, key: String, min: Long, max: Long): Long {
        val raw = args.opt(key)
        val value = when (raw) {
            is Int -> raw.toLong()
            is Long -> raw
            is Number -> {
                val d = raw.toDouble()
                if (d.isFinite() && d == Math.floor(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) d.toLong() else null
            }
            else -> null
        } ?: throw McpInputException("Expected integer argument $key")
        if (value !in min..max) throw McpInputException("Argument $key must be between $min and $max")
        return value
    }

    private fun intArgument(args: JSONObject, key: String, min: Int, max: Int): Int {
        val raw = args.opt(key)
        val value = when (raw) {
            is Int -> raw
            is Long -> raw.takeIf { it in Int.MIN_VALUE..Int.MAX_VALUE }?.toInt()
            is Number -> raw.toInt().takeIf { it.toDouble() == raw.toDouble() }
            else -> null
        } ?: throw McpInputException("Expected integer argument $key")
        if (value !in min..max) throw McpInputException("Argument $key must be between $min and $max")
        return value
    }

    private fun boolArgument(args: JSONObject, key: String): Boolean =
        args.opt(key) as? Boolean ?: throw McpInputException("Expected boolean argument $key")

    private fun listArchive(path: String, password: String, after: String): JSONObject {
        if (password.length > 1024 || '\u0000' in password) throw mcpInputError("Invalid password")
        val file = workspace.resolve(path)
        if (!file.isFile) throw mcpInputError("Archive input does not exist")
        Files.newDirectoryStream(file.parentFile!!.toPath()).use { entries ->
            for (entry in entries) {
                if (Files.isSymbolicLink(entry)) throw mcpInputError("Archive directory contains a symbolic link")
            }
        }
        val format = isVolumeFile(file) ?: detectFormat(file) ?: detectFormatByMagic(file)
            ?: throw mcpInputError("Unsupported archive format")
        PluginAccess.requireFormat(format, PluginCapability.LIST)
        val lister = archiveLister
        val (rawJson, xp3Enc) = if (lister != null) lister(format, file, password) else {
            val handle = tryStartOperation(format)
            try {
                if (!handle.await()) throw java.util.concurrent.CancellationException()
                var err = ""
                val json = listEntriesJson(format, file, password, nestedOnly = false, prefs = prefs) { err = it }
                    ?: throw McpInputException(err.ifEmpty { "Could not list archive entries" }, FailureCode.IO)
                json to if (format == "xp3") xp3SchemeToken(format, file) else ""
            } finally {
                handle.release()
            }
        }
        val allEntries = parseEntries(rawJson)
        val totalBytes = allEntries.sumOf { if (it.isDirectory) 0L else it.size }
        val page = TreeMap<String, ArchiveEntry>()
        val limit = 128
        var next = false
        for (entry in allEntries) {
            if (entry.path <= after) continue
            page[entry.path] = entry
            if (page.size > limit) {
                page.pollLastEntry()
                next = true
            }
        }
        return JSONObject()
            .put("format", format)
            .put("totalEntries", allEntries.size)
            .put("totalBytes", totalBytes)
            .put("entries", JSONArray(page.values.map { entry ->
                JSONObject()
                    .put("name", entry.path)
                    .put("size", entry.size)
                    .put("directory", entry.isDirectory)
                    .put("encrypted", entry.isEncrypted)
            }))
            .apply {
                if (xp3Enc.isNotEmpty()) put("encryption", xp3Enc)
                if (next) put("nextAfter", page.lastKey())
            }
    }

    private fun listDirectory(path: String, after: String): JSONObject {
        val folder = workspace.resolve(path, allowRoot = true)
        if (!folder.isDirectory) throw mcpInputError("Directory does not exist")
        val page = TreeMap<String, Boolean>()
        val limit = 128
        var next = false
        Files.newDirectoryStream(folder.toPath()).use { entries ->
            for (entry in entries) {
                val name = entry.fileName.toString()
                if (name <= after || name.startsWith(".uu-mcp-")) continue
                // Once there is another page, later names beyond this page need no file metadata.
                if (next && name > page.lastKey()) continue
                val directory = Files.isDirectory(entry, NOFOLLOW_LINKS)
                if (!directory && !Files.isRegularFile(entry, NOFOLLOW_LINKS)) continue
                page[name] = directory
                if (page.size > limit) {
                    page.pollLastEntry()
                    next = true
                }
            }
        }
        return JSONObject().put("entries", JSONArray(page.map { (name, directory) ->
            JSONObject().put("name", name).put("directory", directory)
        })).apply { if (next) put("nextAfter", page.lastKey()) }
    }

    private fun readBoundedBytes(file: File, maxBytes: Int, limitLabel: String): ByteArray {
        if (!file.isFile) throw mcpInputError("Text file does not exist")
        return file.inputStream().use { input ->
            val buffer = ByteArray(maxBytes + 1)
            var size = 0
            while (size < buffer.size) {
                val n = input.read(buffer, size, buffer.size - size)
                if (n < 0) break
                size += n
            }
            if (size > maxBytes) throw McpInputException("File exceeds $limitLabel")
            if (size == buffer.size) buffer else buffer.copyOf(size)
        }
    }

    private fun readUtf8Script(file: File): String {
        val bytes = readBoundedBytes(file, MCP_REQUEST_LIMIT, "64 KiB")
        return try { Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString() }
        catch (_: java.nio.charset.CharacterCodingException) { throw mcpInputError("File must be UTF-8") }
    }

    private fun readTextTool(path: String, encodingArg: String, offset: Int, limit: Int): JSONObject {
        val file = workspace.resolve(path)
        val bytes = readBoundedBytes(file, MCP_TEXT_FILE_LIMIT, "2 MiB")
        if (isTjsBytecode(bytes)) throw mcpInputError("File is compiled TJS2 bytecode, not text")
        val resolvedEncoding = if (encodingArg.trim().equals("auto", ignoreCase = true) || encodingArg.isBlank()) {
            if (bytes.isEmpty()) "UTF-8"
            else detectBomEncoding(bytes) ?: textEncodingOf(bytes)
                ?: throw mcpInputError("File does not appear to be text; specify encoding explicitly")
        } else {
            normalizeMcpEncoding(encodingArg)
        }
        val fullText = decodeTextStrict(bytes, resolvedEncoding)
        val start = offset.coerceAtMost(fullText.length)
        val end = (start + limit).coerceAtMost(fullText.length)
        val truncated = end < fullText.length
        return JSONObject()
            .put("text", fullText.substring(start, end))
            .put("encoding", resolvedEncoding)
            .put("bom", hasBom(bytes))
            .put("offset", start)
            .put("totalChars", fullText.length)
            .put("truncated", truncated)
            .apply { if (truncated) put("nextOffset", end) }
    }

    private fun writeText(
        path: String, text: String, encodingArg: String, bomArg: Boolean?, overwrite: Boolean,
    ): JSONObject {
        val output = workspace.resolve(path)
        val exists = output.exists()
        if (exists && (!overwrite || !output.isFile)) throw mcpInputError("The output already exists")
        val parent = output.parentFile ?: throw mcpInputError("Output has no parent directory")
        if (!parent.isDirectory) throw mcpInputError("Create the output's parent directory first")
        val existingSample = if (exists) readPrefix(output, 64 * 1024L) else null
        val targetEncoding = if (encodingArg.trim().equals("auto", ignoreCase = true) || encodingArg.isBlank()) {
            if (existingSample != null && existingSample.isNotEmpty()) {
                detectBomEncoding(existingSample) ?: textEncodingOf(existingSample) ?: "UTF-8"
            } else {
                val projectEncoding = WorkspaceProject.open(workspace.root)?.config?.encoding
                try { normalizeMcpEncoding(projectEncoding ?: "UTF-8") } catch (_: McpInputException) { "UTF-8" }
            }
        } else {
            normalizeMcpEncoding(encodingArg)
        }
        val targetBom = (bomArg ?: (existingSample != null && hasBom(existingSample))) &&
            targetEncoding in setOf("UTF-8", "UTF-16")
        val encodedBytes = try {
            LineEditEncoding.forSnapshot(targetEncoding, existingSample ?: ByteArray(0), targetBom).encode(text)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw mcpInputError("Text cannot be represented in the selected encoding")
        }
        val trace = checkNotNull(AppDiagnostics.currentTrace())
        val temp = Files.createTempFile(parent.toPath(), ".uu-mcp-", ".tmp").toFile()
        try {
            temp.writeBytes(encodedBytes)
            if (workspace.resolve(path) != output) throw mcpInputError("Output path changed")
            if (overwrite) Files.move(temp.toPath(), output.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
            else Files.move(temp.toPath(), output.toPath())
            trace.publishOutput(output)
            trace.success()
        } finally {
            deleteOutputChecked(temp)
        }
        return JSONObject()
            .put("chainId", trace.id)
            .put("output", path)
            .put("encoding", targetEncoding)
            .put("bom", targetBom)
            .put("cleanupFailed", trace.chain?.onlyCleanupFailed() == true)
    }

    private fun workspaceProjectTool(args: JSONObject): JSONObject {
        val action = args.optString("action")
        return when (action) {
            "status" -> WorkspaceProject.statusJson(workspace.root)
            "init" -> {
                val name = args.opt("name") as? String
                if (args.keys().asSequence().any { it !in setOf("action", "name") }) throw mcpInputError("Unexpected tool arguments")
                try { WorkspaceProject.initialize(workspace.root, name).statusJson() }
                catch (e: IllegalArgumentException) { throw mcpInputError("WORKSPACE_INIT_FAILED: ${e.message}") }
                catch (e: Exception) { throw mcpInputError("WORKSPACE_INIT_FAILED: ${e.message ?: e.javaClass.simpleName}") }
            }
            "set" -> {
                if (args.keys().asSequence().any { it !in setOf("action", "key", "value") }) throw mcpInputError("Unexpected tool arguments")
                val key = args.opt("key") as? String ?: throw mcpInputError("Expected string argument key")
                val value = args.opt("value") as? String ?: throw mcpInputError("Expected string argument value")
                val project = WorkspaceProject.open(workspace.root) ?: throw mcpInputError("Workspace is not initialized")
                try { project.updateConfig(key, value); project.statusJson() }
                catch (e: IllegalArgumentException) { throw mcpInputError("WORKSPACE_CONFIG_INVALID: ${e.message}") }
                catch (e: Exception) { throw mcpInputError("WORKSPACE_CONFIG_FAILED: ${e.message ?: e.javaClass.simpleName}") }
            }
            "migrate" -> {
                if (args.keys().asSequence().any { it != "action" }) throw mcpInputError("Unexpected tool arguments")
                val project = WorkspaceProject.open(workspace.root) ?: throw mcpInputError("Workspace is not initialized")
                val migrated = project.migrate()
                project.statusJson().put("migrated", migrated)
            }
            "export" -> {
                if (args.keys().asSequence().any { it != "action" }) throw mcpInputError("Unexpected tool arguments")
                val project = WorkspaceProject.open(workspace.root) ?: throw mcpInputError("Workspace is not initialized")
                JSONObject().put("project", true).put("format", "uu-workspace-config")
                    .put("configText", project.exportConfig())
            }
            "import" -> {
                if (args.keys().asSequence().any { it !in setOf("action", "text") }) throw mcpInputError("Unexpected tool arguments")
                val text = args.opt("text") as? String ?: throw mcpInputError("Expected string argument text")
                if (text.toByteArray(Charsets.UTF_8).size > 8192) throw mcpInputError("Workspace config is too large")
                val project = WorkspaceProject.open(workspace.root) ?: throw mcpInputError("Workspace is not initialized")
                try { project.importConfig(text); project.statusJson() }
                catch (e: IllegalArgumentException) { throw mcpInputError("WORKSPACE_CONFIG_INVALID: ${e.message}") }
                catch (e: Exception) { throw mcpInputError("WORKSPACE_CONFIG_FAILED: ${e.message ?: e.javaClass.simpleName}") }
            }
            else -> throw mcpInputError("Unsupported workspace_project action: $action")
        }
    }

    private fun workflowTool(args: JSONObject): JSONObject {
        val action = args.optString("action")
        fun allowedFields(vararg names: String) {
            val expected = setOf("action") + names
            if (args.keys().asSequence().any { it !in expected }) throw mcpInputError("Unexpected tool arguments")
        }
        return when (action) {
            "list" -> {
                allowedFields()
                JSONObject().put("workflows", JSONArray(WorkflowRepository.list().map { it.toJson() }))
            }
            "show" -> {
                allowedFields("id")
                val id = args.opt("id") as? String ?: throw mcpInputError("Expected string argument id")
                val pkg = WorkflowRepository.get(id) ?: throw mcpInputError("Workflow not found: $id")
                pkg.toJson()
            }
            "install" -> {
                allowedFields("path", "text")
                val text = args.opt("text") as? String
                val path = args.opt("path") as? String
                if (text == null && path == null) throw mcpInputError("Provide path or text")
                if (text != null && path != null) throw mcpInputError("Provide either path or text, not both")
                val pkg = if (text != null) WorkflowRepository.install(text)
                else WorkflowRepository.installFile(workspace.resolve(path!!).also {
                    if (!it.isFile) throw mcpInputError("Workflow file does not exist")
                })
                pkg.toJson().put("installed", true)
            }
            "export" -> {
                allowedFields("id", "path")
                val id = args.opt("id") as? String ?: throw mcpInputError("Expected string argument id")
                val relative = args.opt("path") as? String ?: throw mcpInputError("Expected string argument path")
                val text = WorkflowRepository.exportText(id) ?: throw mcpInputError("Workflow not found: $id")
                val out = workspace.resolve(relative)
                val parent = out.parentFile ?: throw mcpInputError("Output has no parent directory")
                if (!parent.isDirectory) throw mcpInputError("Create the output's parent directory first")
                if (out.exists()) throw mcpInputError("Output already exists")
                out.writeText(text + "\n", Charsets.UTF_8)
                JSONObject().put("workflowId", id).put("output", relative).put("exported", true)
            }
            "run" -> {
                allowedFields("id", "parameters")
                val id = args.opt("id") as? String ?: throw mcpInputError("Expected string argument id")
                val pkg = WorkflowRepository.get(id) ?: throw mcpInputError("Workflow not found: $id")
                val vars = LinkedHashMap<String, String>()
                if (args.has("parameters")) {
                    val params = args.optJSONObject("parameters") ?: throw mcpInputError("Workflow parameters must be an object")
                    for (key in params.keys()) {
                        val value = params.opt(key) as? String ?: throw mcpInputError("Workflow parameter $key must be a string")
                        if (key !in pkg.parameters) throw mcpInputError("Unknown workflow parameter: $key")
                        vars[key] = value
                    }
                }
                WorkflowRunner.runPackage(pkg, workspace.root, source = TaskSource.MCP, variables = vars)
            }
            "remove" -> {
                allowedFields("id")
                val id = args.opt("id") as? String ?: throw mcpInputError("Expected string argument id")
                if (!WorkflowRepository.remove(id)) throw mcpInputError("Workflow not found: $id")
                JSONObject().put("removed", true).put("id", id)
            }
            "retry", "skip", "resolve" -> {
                allowedFields("taskId", "note")
                val id = args.opt("taskId") as? String ?: throw mcpInputError("Expected string argument taskId")
                val rec = TaskKernel.get(id) ?: throw mcpInputError("Task not found: $id")
                val ok = when (action) {
                    "retry" -> TaskKernel.retry(id)
                    "skip" -> TaskKernel.skip(id)
                    else -> TaskKernel.resolve(id, (args.opt("note") as? String).orEmpty().ifBlank { "manual" })
                }
                if (!ok) throw mcpInputError("No recovery action available for task $id")
                TaskKernel.get(rec.id)?.toJson() ?: throw mcpInputError("Task record changed")
            }
            else -> throw mcpInputError("Unsupported workflow action: $action")
        }
    }

    private fun pluginListTool(): JSONObject {
        val app = App.instanceOrNull()
        val installed = if (app != null) PluginStore.installed(app) else PluginRegistry.enabledPluginsSnapshot()
        val enabled = if (app != null) PluginStore.enabledIds(app) else installed.map { it.id }.toSet()
        val allowed = if (app != null) PluginStore.toolAllowedIds(app) else emptySet()
        val project = WorkspaceProject.open(workspace.root)
        val list = JSONArray()
        for (plugin in installed) {
            list.put(JSONObject()
                .put("id", plugin.id).put("name", plugin.name).put("version", plugin.version)
                .put("extensions", JSONArray(plugin.extensions))
                .put("capabilities", JSONObject()
                    .put("list", plugin.canList).put("extract", plugin.canExtract)
                    .put("pack", plugin.canPack).put("progress", plugin.canProgress))
                .put("enabled", plugin.id in enabled)
                .put("automationAllowed", plugin.id in allowed && plugin.id in enabled)
                .put("workspaceAllowed", project?.pluginAllowed(plugin.id) ?: true))
        }
        return JSONObject().put("plugins", list)
    }

    private fun validatePaths(commands: List<McpCommand>) {
        for (command in commands) {
            for (path in command.pathsToCheck) {
                workspace.resolveFrom(workspace.root, path)
            }
        }
    }

    private fun scanSignaturesTool(
        path: String,
        carveHitIndex: Int?,
        outputRel: String?,
        overwrite: Boolean,
    ): JSONObject {
        val file = workspace.resolve(path)
        if (!file.isFile) throw mcpInputError("Scan target does not exist")
        val hits = signatureScanner?.invoke(file) ?: run {
            val raw = ScanCore.scanFile(file.absolutePath)
                ?: throw mcpInputError("Signature scan did not return a result", FailureCode.IO)
            enrichScanHits(file, parseScanHits(raw))
        }
        val hitsJson = JSONArray()
        for ((idx, hit) in hits.withIndex()) {
            val fmt = ARCHIVE_LABELS[hit.label]
            val ext = ARCHIVE_EXT_FOR_LABEL[hit.label] ?: EXT_FOR_LABEL[hit.label] ?: "bin"
            val needsCarve = when {
                fmt == null -> true
                fmt in NEEDS_CARVE && hit.offset > 0L -> true
                fmt == "zip" && hit.offset > 0L -> true
                fmt == "rar" && hit.offset > RAR_SCAN_LIMIT -> true
                fmt == "iso" && hit.offset > 32768L -> true
                else -> false
            }
            hitsJson.put(
                JSONObject()
                    .put("index", idx)
                    .put("fd", "f$idx")
                    .put("offset", hit.offset)
                    .put("hexOffset", "0x%x".format(hit.offset))
                    .put("label", hit.label)
                    .put("isArchive", fmt != null)
                    .put("format", fmt.orEmpty())
                    .put("extension", ext)
                    .put("needsCarve", needsCarve)
                    .put("canExtract", fmt != null)
                    .apply {
                        if (hit.size != null) put("size", hit.size)
                        if (hit.fileCount != null) put("fileCount", hit.fileCount)
                        if (hit.note.isNotEmpty()) put("note", hit.note)
                    }
            )
        }
        val out = JSONObject()
            .put("path", path)
            .put("fileSize", file.length())
            .put("totalHits", hits.size)
            .put("hits", hitsJson)
        if (carveHitIndex != null) {
            if (carveHitIndex !in hits.indices) {
                throw McpInputException("carveHitIndex $carveHitIndex is out of range (0..${hits.size - 1})")
            }
            val hit = hits[carveHitIndex]
            val ext = ARCHIVE_EXT_FOR_LABEL[hit.label] ?: EXT_FOR_LABEL[hit.label] ?: "bin"
            val targetRel = outputRel?.takeIf { it.isNotBlank() }
                ?: "${path}_0x${"%x".format(hit.offset)}.$ext"
            val dest = workspace.resolve(targetRel)
            if (dest == file) throw mcpInputError("Carve output must be different from the source file")
            if (dest.exists() && (!overwrite || !dest.isFile)) throw mcpInputError("The output already exists")
            val parent = dest.parentFile ?: throw mcpInputError("Output has no parent directory")
            if (!parent.isDirectory) throw mcpInputError("Create the output's parent directory first")
            val temp = Files.createTempFile(parent.toPath(), ".uu-mcp-carve-", ".tmp").toFile()
            var carvedBytes = 0L
            try {
                carveToFile(file, hit.offset, hit.size, temp) { n -> carvedBytes += n }
                if (overwrite) Files.move(temp.toPath(), dest.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                else Files.move(temp.toPath(), dest.toPath())
            } finally {
                deleteOutputChecked(temp)
            }
            out.put(
                "carved",
                JSONObject()
                    .put("hitIndex", carveHitIndex)
                    .put("output", workspace.relativePath(dest))
                    .put("offset", hit.offset)
                    .put("bytes", carvedBytes)
                    .put("label", hit.label),
            )
        }
        return out
    }

    private fun inspectFileTool(path: String, hexBytes: Int): JSONObject {
        val file = workspace.resolve(path)
        if (!file.exists()) throw mcpInputError("File does not exist")
        if (file.isDirectory) {
            val childCount = file.list()?.count { !it.startsWith(".uu-mcp-") } ?: 0
            return JSONObject()
                .put("path", path)
                .put("name", file.name)
                .put("kind", "directory")
                .put("childCount", childCount)
                .put("lastModifiedMs", file.lastModified())
        }
        val sample = readPrefix(file, 64 * 1024L)
        val archiveFmt = isVolumeFile(file) ?: detectFormat(file) ?: detectFormatByMagic(file)
        val imageInfo = parseImageHeaderInfo(sample)
        val isRpgmv = sample.size >= 16 &&
            sample[0] == 0x52.toByte() && sample[1] == 0x50.toByte() &&
            sample[2] == 0x47.toByte() && sample[3] == 0x4D.toByte() &&
            sample[4] == 0x56.toByte() && sample[9] == 0x03.toByte() && sample[10] == 0x01.toByte()
        val tjs = isTjsBytecode(sample)
        val textEnc = if (!tjs && imageInfo == null && archiveFmt == null && sample.isNotEmpty()) {
            detectBomEncoding(sample) ?: textEncodingOf(sample)
        } else null
        val extLower = file.extension.lowercase(Locale.ROOT)
        val kind = when {
            isRpgmv || archiveFmt != null -> "archive"
            imageInfo != null -> "image"
            tjs -> "tjs2_bytecode"
            extLower in setOf("mp3", "ogg", "wav", "aac", "flac", "aif", "aiff", "m4a", "au") -> "audio"
            extLower in setOf("mp4", "mkv", "avi", "mov", "webm", "wmv", "asf", "flv", "mpg", "mpeg", "ts") -> "video"
            textEnc != null || (sample.isEmpty() && extLower in TEXT_SEARCH_EXTS) -> "text"
            else -> "binary"
        }
        val hexSlice = sample.copyOf(sample.size.coerceAtMost(hexBytes))
        val hexDump = buildString {
            var off = 0
            while (off < hexSlice.size) {
                val end = (off + 16).coerceAtMost(hexSlice.size)
                val hexPart = (off until end).joinToString(" ") { "%02X".format(hexSlice[it].toInt() and 0xFF) }
                val asciiPart = (off until end).map {
                    val b = hexSlice[it].toInt() and 0xFF
                    if (b in 32..126) b.toChar() else '.'
                }.joinToString("")
                if (isNotEmpty()) append('\n')
                append("%04X: %-47s  %s".format(off, hexPart, asciiPart))
                off += 16
            }
        }
        return JSONObject()
            .put("path", path)
            .put("name", file.name)
            .put("size", file.length())
            .put("lastModifiedMs", file.lastModified())
            .put("kind", kind)
            .put("hexPreview", hexDump)
            .apply {
                if (archiveFmt != null) {
                    put("archiveFormat", archiveFmt)
                    put("archiveLabel", FORMAT_LABELS[archiveFmt] ?: archiveFmt)
                    if (archiveFmt == "xp3") {
                        val enc = try { xp3SchemeToken("xp3", file) } catch (_: LinkageError) { "" }
                        if (enc.isNotEmpty()) put("xp3Encryption", enc)
                    }
                }
                if (isRpgmv) {
                    val targetExt = when (extLower) {
                        "rpgmvp", "png_" -> "png"
                        "rpgmvo", "ogg_" -> "ogg"
                        "rpgmvm", "m4a_" -> "m4a"
                        else -> "bin"
                    }
                    put("rpgmvInfo", JSONObject().put("obfuscated", true).put("targetExtension", targetExt))
                }
                if (imageInfo != null) put("imageInfo", imageInfo)
                if (textEnc != null) {
                    val previewText = try {
                        decodeTextStrict(sample, textEnc).lineSequence().take(5).joinToString("\n").take(400)
                    } catch (_: Exception) {
                        ""
                    }
                    put(
                        "textInfo",
                        JSONObject()
                            .put("encoding", textEnc)
                            .put("bom", hasBom(sample))
                            .put("editableScript", extLower in EDIT_SCRIPT_EXTS)
                            .put("preview", previewText),
                    )
                }
            }
    }

    private fun parseImageHeaderInfo(b: ByteArray): JSONObject? {
        fun u8(i: Int) = b[i].toInt() and 0xFF
        fun u16be(i: Int) = (u8(i) shl 8) or u8(i + 1)
        fun u16le(i: Int) = u8(i) or (u8(i + 1) shl 8)
        fun u32be(i: Int) = (u16be(i) shl 16) or u16be(i + 2)
        fun u32le(i: Int) = u16le(i) or (u16le(i + 2) shl 16)
        // PNG: 89 50 4E 47 0D 0A 1A 0A + IHDR at 16..24
        if (b.size >= 24 && u8(0) == 0x89 && u8(1) == 0x50 && u8(2) == 0x4E && u8(3) == 0x47) {
            return JSONObject().put("format", "png").put("width", u32be(16)).put("height", u32be(20))
        }
        // GIF87a / GIF89a
        if (b.size >= 10 && u8(0) == 0x47 && u8(1) == 0x49 && u8(2) == 0x46 && u8(3) == 0x38) {
            return JSONObject().put("format", "gif").put("width", u16le(6)).put("height", u16le(8))
        }
        // BMP: 'BM' + width/height at 18..26
        if (b.size >= 26 && u8(0) == 0x42 && u8(1) == 0x4D) {
            return JSONObject().put("format", "bmp").put("width", u32le(18)).put("height", kotlin.math.abs(u32le(22)))
        }
        // WebP: RIFF....WEBP
        if (b.size >= 30 && u8(0) == 0x52 && u8(1) == 0x49 && u8(2) == 0x46 && u8(3) == 0x46 &&
            u8(8) == 0x57 && u8(9) == 0x45 && u8(10) == 0x42 && u8(11) == 0x50
        ) {
            return JSONObject().put("format", "webp")
        }
        // JPEG: FF D8 FF
        if (b.size >= 4 && u8(0) == 0xFF && u8(1) == 0xD8 && u8(2) == 0xFF) {
            var i = 2
            while (i + 8 < b.size && u8(i) == 0xFF) {
                val marker = u8(i + 1)
                if (marker == 0xFF) { i++; continue }
                if (marker in listOf(0xC0, 0xC1, 0xC2, 0xC3)) {
                    return JSONObject().put("format", "jpeg").put("height", u16be(i + 5)).put("width", u16be(i + 7))
                }
                val segLen = u16be(i + 2)
                if (segLen < 2) break
                i += 2 + segLen
            }
            return JSONObject().put("format", "jpeg")
        }
        return null
    }

    private fun appSettingsTool(actionRaw: String, keyRaw: String, valueRaw: String?): JSONObject {
        val action = actionRaw.trim().lowercase(Locale.ROOT).ifEmpty { "get" }
        if (action !in setOf("get", "set")) throw mcpInputError("action must be 'get' or 'set'")
        val validKeys = setOf(
            "zip_encoding", "text_encoding", "zip_level", "sz_level", "generic_level",
            "compress_split_size", "parallel_threads", "sort_mode",
        )
        val key = keyRaw.trim()
        if (key.isNotEmpty() && key !in validKeys) {
            throw McpInputException("Unsupported setting key '$key' (allowed: ${validKeys.joinToString(", ")})")
        }
        fun getStr(k: String, def: String): String =
            prefs?.getString(k, def) ?: (memorySettings[k] as? String) ?: def
        fun getInt(k: String, def: Int): Int =
            prefs?.getInt(k, def) ?: (memorySettings[k] as? Int) ?: def
        fun getLong(k: String, def: Long): Long =
            prefs?.getLong(k, def) ?: (memorySettings[k] as? Long) ?: def
        fun putStr(k: String, v: String) {
            memorySettings[k] = v
            prefs?.edit()?.putString(k, v)?.apply()
        }
        fun putInt(k: String, v: Int) {
            memorySettings[k] = v
            prefs?.edit()?.putInt(k, v)?.apply()
        }
        fun putLong(k: String, v: Long) {
            memorySettings[k] = v
            prefs?.edit()?.putLong(k, v)?.apply()
        }

        if (action == "set") {
            if (key.isEmpty()) throw mcpInputError("key is required when action is 'set'")
            val rawVal = valueRaw ?: throw mcpInputError("value is required when action is 'set'")
            when (key) {
                "zip_encoding" -> {
                    val norm = normalizeMcpEncoding(rawVal)
                    if (norm !in setOf("UTF-8", "SHIFT-JIS", "GBK")) {
                        throw mcpInputError("zip_encoding supports UTF-8, SHIFT-JIS or GBK")
                    }
                    putStr("zip_encoding", norm)
                }
                "text_encoding" -> putStr("text_encoding", normalizeMcpEncoding(rawVal))
                "zip_level", "generic_level" -> {
                    val lv = rawVal.toIntOrNull()
                    if (lv == null || lv !in setOf(0, 3, 5, 7, 9)) {
                        throw McpInputException("$key must be one of 0, 3, 5, 7, 9")
                    }
                    putInt(key, lv)
                }
                "sz_level" -> {
                    val lv = rawVal.toIntOrNull()
                    if (lv == null || lv !in setOf(0, 3, 6, 9, 12)) {
                        throw mcpInputError("sz_level must be one of 0, 3, 6, 9, 12")
                    }
                    putInt(key, lv)
                }
                "compress_split_size" -> {
                    val bytes = rawVal.toLongOrNull()
                    if (bytes == null || bytes < 0L) throw mcpInputError("compress_split_size must be >= 0 bytes")
                    putLong(key, bytes)
                }
                "parallel_threads" -> {
                    val th = rawVal.toIntOrNull()
                    if (th == null || th !in setOf(0, 1, 2, 4, 8)) {
                        throw mcpInputError("parallel_threads must be one of 0 (auto), 1, 2, 4, 8")
                    }
                    putInt(key, th)
                    try {
                        RarCore.setParallelThreads(th)
                        ZipCore.setParallelThreads(th)
                    } catch (_: LinkageError) { /* Pure JVM test environment. */ }
                }
                "sort_mode" -> {
                    val allowedSorts = setOf("name_asc", "name_desc", "size_asc", "size_desc", "date_asc", "date_desc")
                    if (rawVal !in allowedSorts) {
                        throw McpInputException("sort_mode must be one of ${allowedSorts.joinToString(", ")}")
                    }
                    putStr(key, rawVal)
                }
            }
        }

        val all = JSONObject()
            .put("zip_encoding", getStr("zip_encoding", "UTF-8"))
            .put("text_encoding", getStr("text_encoding", "UTF-8"))
            .put("zip_level", getInt("zip_level", 5))
            .put("sz_level", getInt("sz_level", 6))
            .put("generic_level", getInt("generic_level", 6))
            .put("compress_split_size", getLong("compress_split_size", 0L))
            .put("parallel_threads", getInt("parallel_threads", 0))
            .put("sort_mode", getStr("sort_mode", "name_asc"))
        return if (key.isEmpty()) {
            JSONObject().put("settings", all)
        } else {
            JSONObject().put("key", key).put("value", all.get(key)).put("settings", all)
        }
    }

    private fun buildInputErrorPayload(tool: Tool?, msg: String): JSONObject {
        val out = JSONObject().put("error", msg)
        if (tool == Tool.VALIDATE || tool == Tool.SCRIPT) {
            out.put("valid", false)
        }
        Regex("^Line (\\d+):\\s*(.*)$").find(msg)?.let { m ->
            m.groupValues[1].toIntOrNull()?.let { out.put("line", it) }
            out.put("reason", m.groupValues[2])
        }
        Regex("usage:\\s*([^)]+)").find(msg)?.let { m ->
            out.put("expectedUsage", m.groupValues[1].trim())
        }
        when {
            "must be a uu subcommand" in msg || "is a uu subcommand" in msg ->
                out.put("fixHint", "Prefix UsefulUnpack commands with 'uu ' (e.g. 'uu grep', 'uu sed', 'uu cat').")
            "Use 'end' instead" in msg ->
                out.put("fixHint", "Close all UUT if, for, and while blocks with 'end'.")
            "not supported in UUT; use 'set" in msg ->
                out.put("fixHint", "Assign variables in UUT using 'set <name> = <value>'.")
            "Unknown flag" in msg || "Too few arguments" in msg ->
                out.put("fixHint", "Check expectedUsage or call command_help for valid flags and positional arguments.")
        }
        return out
    }

}
