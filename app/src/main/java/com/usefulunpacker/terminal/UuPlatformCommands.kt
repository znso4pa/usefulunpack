package com.usefulunpacker

import com.usefulunpacker.UuCommands.Ctx
import com.usefulunpacker.UuCommands.Result
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** `uu task <list|status|retry|skip|resolve> ...` — unified TaskKernel access. */
internal fun UuCommands.task(args: List<String>, ctx: Ctx): Result {
    val valueFlags = listOf("--state", "--limit", "--source", "--workspace")
    val boolFlags = listOf("-j")
    rejectUnknownFlags(ctx, args, valueFlags + boolFlags)?.let { return it }
    val pa = splitFlags(args, valueFlags, boolFlags)
    missingValueError(ctx, pa)?.let { return it }
    val action = pa.pos.firstOrNull()?.lowercase(Locale.ROOT) ?: return Result(usageFor("task"), 2)
    val pos = pa.pos.drop(1)
    return when (action) {
        "list" -> {
            val limit = pa.values["--limit"]?.let { raw ->
                parseNum(raw)?.takeIf { it in 1..200 }?.toInt() ?: return Result(ctx.text(R.string.cli_bad_num, raw), 2)
            } ?: 50
            val state = pa.values["--state"].orEmpty()
            val sourceFilter = pa.values["--source"].orEmpty()
            val workspaceFilter = pa.values["--workspace"].orEmpty()
            val json = TaskKernel.listJson(limit = limit, stateFilter = state,
                sourceFilter = sourceFilter, workspaceFilter = workspaceFilter)
            if ("-j" in pa.bools) return Result(json.toString())
            val tasks = json.optJSONArray("tasks") ?: JSONArray()
            val sb = StringBuilder("tasks=${json.optInt("totalTracked")} matched=${tasks.length()} active=${json.optInt("activeCount")}")
            for (i in 0 until tasks.length()) {
                val t = tasks.optJSONObject(i) ?: continue
                sb.append('\n').append(t.optString("id")).append(' ')
                    .append(t.optString("state")).append(' ')
                    .append(t.optString("source")).append(' ')
                    .append(t.optString("feature"))
                if (t.optString("errorCode").isNotEmpty()) sb.append(" error=").append(t.optString("errorCode"))
                if (t.has("etaMs")) sb.append(" etaMs=").append(t.optLong("etaMs"))
                if (t.optString("retrySpec").isNotEmpty() && t.optString("retrySpec") != "null") sb.append(" retrySpec=yes")
                if (t.optString("workspace").isNotEmpty() && t.optString("workspace") != "null") sb.append(" workspace=").append(t.optString("workspace"))
            }
            Result(sb.toString())
        }
        "status" -> {
            val id = pos.firstOrNull() ?: return Result(usageFor("task"), 2)
            val rec = TaskKernel.get(id) ?: return Result("Task not found: $id", 1)
            if ("-j" in pa.bools) Result(rec.toJson().toString())
            else Result(buildString {
                append(rec.id).append(' ').append(rec.state.name).append(' ').append(rec.source.name).append(' ').append(rec.feature)
                if (rec.workspace != null) append("\nworkspace=").append(rec.workspace)
                if (rec.errorCode != null) append("\nerror=").append(rec.errorCode).append(' ').append(rec.errorDetail.orEmpty())
                for (step in rec.steps) append("\nstep ").append(step.state).append(' ').append(step.name)
                for (out in rec.outputs) append("\noutput ").append(out)
                if (rec.recovery != null) append("\nretrySpec=").append(rec.recovery.optString("type"))
                if (rec.manualResolution != null) append("\nmanualResolution=").append(rec.manualResolution)
            })
        }
        "retry" -> {
            val id = pos.firstOrNull() ?: return Result(usageFor("task"), 2)
            if (!TaskKernel.retry(id)) Result("No retry handler available for task $id", 1) else Result("Retry scheduled for $id")
        }
        "skip" -> {
            val id = pos.firstOrNull() ?: return Result(usageFor("task"), 2)
            if (!TaskKernel.skip(id)) Result("Task cannot be skipped: $id", 1) else Result("Skipped $id")
        }
        "resolve" -> {
            val id = pos.firstOrNull() ?: return Result(usageFor("task"), 2)
            val note = pos.drop(1).joinToString(" ").ifBlank { "manual" }
            if (!TaskKernel.resolve(id, note)) Result("Task not found: $id", 1) else Result("Resolved $id")
        }
        else -> Result(usageFor("task"), 2)
    }
}

/** `uu workspace <status|init|set> ...` — workspace project layout and config. */
internal fun UuCommands.workspace(args: List<String>, ctx: Ctx): Result {
    val boolFlags = listOf("-j")
    rejectUnknownFlags(ctx, args, boolFlags)?.let { return it }
    val pa = splitFlags(args, emptyList(), boolFlags)
    val action = pa.pos.firstOrNull()?.lowercase(Locale.ROOT) ?: return Result(usageFor("workspace"), 2)
    val pos = pa.pos.drop(1)
    val root = ctx.cwd
    return try {
        when (action) {
            "status" -> {
                val json = WorkspaceProject.statusJson(root)
                if ("-j" in pa.bools) Result(json.toString())
                else {
                    val project = WorkspaceProject.open(root)
                    if (project != null) Result(buildString {
                        append("project=true id=").append(project.id).append(" name=").append(project.name)
                        append("\nsources=").append(project.sourcesDir.absolutePath)
                        append("\nedits=").append(project.editsDir.absolutePath)
                        append("\ntools=").append(project.toolsDir.absolutePath)
                        append("\nartifacts=").append(project.artifactsDir.absolutePath)
                        append("\nchains=").append(project.chainsDir.absolutePath)
                        append("\nencoding=").append(project.config.encoding)
                        append("\nparallel=").append(project.config.parallel)
                        append("\ndictionary=").append(project.config.dictionary)
                        append("\npluginWhitelist=").append(project.config.pluginWhitelist.joinToString(","))
                        append("\nschema=").append(project.schema)
                        append("\nartifacts=").append(project.artifactsDir.absolutePath)
                        append("\nchainCount=").append(project.chainRecords().size)
                    }) else Result("project=false root=${root.absolutePath} state=${json.optString("reason")}")
                }
            }
            "init" -> {
                val name = pos.joinToString(" ").trim().takeIf { it.isNotEmpty() }
                val project = WorkspaceProject.initialize(root, name)
                if ("-j" in pa.bools) Result(project.statusJson().toString())
                else Result("workspace initialized: ${project.id}\n${project.root.absolutePath}\nsources/ edits/ tools/ artifacts/ chains/")
            }
            "set" -> {
                if (pos.size < 2) return Result(usageFor("workspace"), 2)
                val key = pos[0]
                val value = pos.drop(1).joinToString(" ")
                val project = WorkspaceProject.open(root) ?: return Result("Workspace is not initialized; run uu workspace init", 1)
                val config = project.updateConfig(key, value)
                if ("-j" in pa.bools) Result(JSONObject().put("project", true).put("id", project.id).put("config", config.toJson()).toString())
                else Result("workspace config updated: ${key.lowercase()}=${value}")
            }
            "migrate" -> {
                val project = WorkspaceProject.open(root) ?: return Result("Workspace is not initialized; run uu workspace init", 1)
                val migrated = project.migrate()
                if ("-j" in pa.bools) Result(project.statusJson().put("migrated", migrated).toString())
                else Result(if (migrated) "workspace manifest migrated to schema ${WorkspaceProject.SCHEMA}" else "workspace manifest already uses schema ${WorkspaceProject.SCHEMA}")
            }
            "export" -> {
                if (pos.size != 1) return Result(usageFor("workspace"), 2)
                val project = WorkspaceProject.open(root) ?: return Result("Workspace is not initialized; run uu workspace init", 1)
                val out = UuText.resolve(ctx.cwd, pos[0])
                if (out.exists()) return Result("Output already exists: ${pos[0]}", 1)
                val parent = out.parentFile
                if (parent != null && !parent.isDirectory) return Result("Output directory does not exist: ${pos[0]}", 1)
                out.writeText(project.exportConfig() + "\n", Charsets.UTF_8)
                Result("workspace config exported: ${pos[0]}")
            }
            "import" -> {
                if (pos.size != 1) return Result(usageFor("workspace"), 2)
                val project = WorkspaceProject.open(root) ?: return Result("Workspace is not initialized; run uu workspace init", 1)
                val input = UuText.resolve(ctx.cwd, pos[0])
                if (!input.isFile) return Result("Config file not found: ${pos[0]}", 1)
                if (input.length() > 8192) return Result("Workspace config is too large", 1)
                val config = project.importConfig(input.readText(Charsets.UTF_8))
                if ("-j" in pa.bools) Result(JSONObject().put("project", true).put("id", project.id).put("config", config.toJson()).toString())
                else Result("workspace config imported: encoding=${config.encoding} parallel=${config.parallel}")
            }
            else -> Result(usageFor("workspace"), 2)
        }
    } catch (e: Exception) {
        Result("workspace failed: ${e.message ?: e.javaClass.simpleName}", 1)
    }
}

/** `uu workflow <list|show|install|export|run|remove|retry|skip|resolve> ...`. */
internal fun UuCommands.workflow(args: List<String>, ctx: Ctx): Result {
    val boolFlags = listOf("-j")
    rejectUnknownFlags(ctx, args, boolFlags)?.let { return it }
    val pa = splitFlags(args, emptyList(), boolFlags)
    val action = pa.pos.firstOrNull()?.lowercase(Locale.ROOT) ?: return Result(usageFor("workflow"), 2)
    val pos = pa.pos.drop(1)
    return try {
        when (action) {
            "list" -> {
                val packages = WorkflowRepository.list()
                if ("-j" in pa.bools) Result(JSONArray(packages.map { it.toJson() }).toString())
                else Result(if (packages.isEmpty()) "no workflows" else packages.joinToString("\n") {
                    val params = if (it.parameters.isEmpty()) "" else " params=${it.parameters.keys.joinToString(",")}"
                    "${it.id} v${it.version} (${it.steps.size} steps)$params — ${it.name}"
                })
            }
            "show" -> {
                val id = pos.firstOrNull() ?: return Result(usageFor("workflow"), 2)
                val pkg = WorkflowRepository.get(id) ?: return Result("Workflow not found: $id", 1)
                if ("-j" in pa.bools) Result(pkg.toJson().toString())
                else Result(buildString {
                    append(pkg.name).append(" [").append(pkg.id).append(" v").append(pkg.version).append("]\n")
                    if (pkg.description.isNotBlank()) append(pkg.description).append('\n')
                    if (pkg.parameters.isNotEmpty()) append("parameters: ").append(pkg.parameters.entries.joinToString(", ") { (k, v) -> "$k=${v.ifEmpty { "<empty>" }}" }).append('\n')
                    pkg.steps.forEachIndexed { i, step ->
                        append("${i + 1}. ${step.name}: ${step.command}")
                        if (step.condition.isNotEmpty()) append(" [if ").append(step.condition).append(']')
                        if (step.retries > 0) append(" [retries=").append(step.retries).append(']')
                        append('\n')
                    }
                }.trimEnd())
            }
            "install" -> {
                val path = pos.firstOrNull() ?: return Result(usageFor("workflow"), 2)
                val file = UuText.resolve(ctx.cwd, path)
                if (!file.isFile) return Result(UuText.notFound(ctx.str, path), 1)
                val pkg = WorkflowRepository.installFile(file)
                if ("-j" in pa.bools) Result(pkg.toJson().toString()) else Result("workflow installed: ${pkg.id} (${pkg.steps.size} steps)")
            }
            "export" -> {
                if (pos.size != 2) return Result(usageFor("workflow"), 2)
                val text = WorkflowRepository.exportText(pos[0]) ?: return Result("Workflow not found: ${pos[0]}", 1)
                val out = UuText.resolve(ctx.cwd, pos[1])
                val parent = out.parentFile
                if (parent != null && !parent.isDirectory) return Result("Output directory does not exist: ${pos[1]}", 1)
                out.writeText(text + "\n", Charsets.UTF_8)
                Result("workflow exported: ${pos[0]} -> ${pos[1]}")
            }
            "remove" -> {
                val id = pos.firstOrNull() ?: return Result(usageFor("workflow"), 2)
                if (WorkflowRepository.remove(id)) Result("workflow removed: $id") else Result("Workflow not found: $id", 1)
            }
            "run" -> {
                val id = pos.firstOrNull() ?: return Result(usageFor("workflow"), 2)
                val pkg = WorkflowRepository.get(id) ?: return Result("Workflow not found: $id", 1)
                val variables = WorkflowRepository.parseVariableAssignments(pos.drop(1), pkg)
                val workspace = ctx.cwd
                val result = WorkflowRunner.runPackage(pkg, workspace, source = TaskSource.CLI, variables = variables)
                val json = JSONObject(result.toString())
                if ("-j" in pa.bools) Result(json.toString(), if (json.optString("state") == "SUCCESS") 0 else 1)
                else {
                    val state = json.optString("state")
                    val text = buildString {
                        append("workflow ").append(id).append(": ").append(state)
                        if (json.has("taskId")) append(" task=").append(json.optString("taskId"))
                        if (json.has("failedStep")) append(" failedStep=").append(json.optInt("failedStep"))
                        if (json.optString("stdout").isNotBlank()) append('\n').append(json.optString("stdout").trimEnd())
                        if (json.optString("errorCode").isNotBlank()) append("\nerror=").append(json.optString("errorCode"))
                    }
                    Result(text, if (state == "SUCCESS") 0 else 1)
                }
            }
            "retry", "skip", "resolve" -> {
                val id = pos.firstOrNull() ?: return Result(usageFor("workflow"), 2)
                val ok = when (action) {
                    "retry" -> TaskKernel.retry(id)
                    "skip" -> TaskKernel.skip(id)
                    else -> TaskKernel.resolve(id, pos.drop(1).joinToString(" ").ifBlank { "manual" })
                }
                if (ok) Result("${action} $id") else Result("No recovery handler for task $id", 1)
            }
            else -> Result(usageFor("workflow"), 2)
        }
    } catch (e: McpInputException) {
        Result(e.message ?: "Workflow failed", 1)
    } catch (e: Exception) {
        Result("workflow failed: ${e.message ?: e.javaClass.simpleName}", 1)
    }
}

/** `uu plugin <list|status> [id] [-j]` — read-only plugin capability/authorization view. */
internal fun UuCommands.plugin(args: List<String>, ctx: Ctx): Result {
    val boolFlags = listOf("-j")
    rejectUnknownFlags(ctx, args, boolFlags)?.let { return it }
    val pa = splitFlags(args, emptyList(), boolFlags)
    val action = pa.pos.firstOrNull()?.lowercase(Locale.ROOT) ?: "list"
    if (action !in setOf("list", "status", "call")) return Result(usageFor("plugin"), 2)
    val pos = pa.pos.drop(1)
    val app = App.instanceOrNull()
    val installed = if (app != null) PluginStore.installed(app) else emptyList()
    val enabled = if (app != null) PluginStore.enabledIds(app) else emptySet()
    val allowed = if (app != null) PluginStore.toolAllowedIds(app) else emptySet()
    val project = WorkspaceContext.current()?.let { WorkspaceProject.open(it) } ?: WorkspaceProject.open(ctx.cwd)
    if (action == "call") {
        val id = pos.getOrNull(0) ?: return Result(usageFor("plugin"), 2)
        val op = pos.getOrNull(1)?.lowercase(Locale.ROOT) ?: return Result(usageFor("plugin"), 2)
        val plugin = installed.firstOrNull { it.id == id } ?: return Result("Plugin not installed: $id", 1)
        if (id !in enabled) return Result("Plugin is disabled: $id", 1)
        val capability = when (op) {
            "list" -> PluginCapability.LIST
            "extract" -> PluginCapability.EXTRACT
            "pack" -> PluginCapability.PACK
            else -> return Result(usageFor("plugin"), 2)
        }
        val supported = when (capability) {
            PluginCapability.LIST -> plugin.canList
            PluginCapability.EXTRACT -> plugin.canExtract
            PluginCapability.PACK -> plugin.canPack
            else -> false
        }
        if (!supported) return Result("Plugin does not support ${capability.key}", 1)
        return try {
            PluginAccess.requirePlugin(id, capability)
            if (project != null && !project.pluginAllowed(id)) return Result("PLUGIN_NOT_ALLOWED_IN_WORKSPACE", 1)
            val quotaTrace = AppDiagnostics.currentTrace()
            if (quotaTrace != null) {
                val source = TaskKernel.get(quotaTrace.id)?.source ?: TaskKernel.inferSource(quotaTrace.feature)
                if (!TaskKernel.tryAcquireQuota(quotaTrace.id, source)) return Result("QUOTA_EXCEEDED", 1)
                if (!TaskKernel.tryReserveResources(quotaTrace.id, threads = 1, memoryBytes = 8L * 1024 * 1024)) return Result("QUOTA_EXCEEDED", 1)
            }
            val library = PluginStore.verifiedLibrary(plugin).absolutePath
            val request = JSONObject()
            val archivePath = pos.getOrNull(2)?.let { UuText.resolve(ctx.cwd, it) }
            val outputPath = pos.getOrNull(3)?.let { UuText.resolve(ctx.cwd, it) }
            val raw = when (op) {
                "list" -> {
                    if (!plugin.canList) return Result("Plugin does not support listing", 1)
                    if (archivePath == null || !archivePath.isFile) return Result("Archive input does not exist", 1)
                    request.put("archive", archivePath.absolutePath)
                    PluginCore.pluginCall(library, "list", request.toString())
                }
                "extract" -> {
                    if (!plugin.canExtract) return Result("Plugin does not support extraction", 1)
                    if (archivePath == null || !archivePath.isFile) return Result("Archive input does not exist", 1)
                    if (outputPath == null) return Result(usageFor("plugin"), 2)
                    if (outputPath.exists() && (!outputPath.isDirectory || outputPath.listFiles()?.isNotEmpty() == true)) {
                        return Result("Output directory must be new or empty", 1)
                    }
                    request.put("archive", archivePath.absolutePath).put("output", outputPath.absolutePath)
                    PluginCore.pluginCall(library, "extract", request.toString())?.also {
                        if (JSONObject(it).optString("error").isEmpty()) ctx.onOutput?.invoke(outputPath)
                    }
                }
                "pack" -> {
                    if (!plugin.canPack) return Result("Plugin does not support packing", 1)
                    val sourcePath = pos.getOrNull(2)?.let { UuText.resolve(ctx.cwd, it) }
                    val destPath = pos.getOrNull(3)?.let { UuText.resolve(ctx.cwd, it) }
                    if (sourcePath == null || !sourcePath.exists() || destPath == null) return Result(usageFor("plugin"), 2)
                    if (destPath.exists()) return Result("Output already exists", 1)
                    destPath.parentFile?.let { if (!it.isDirectory) return Result("Output directory does not exist", 1) }
                    request.put("source", sourcePath.absolutePath).put("output", destPath.absolutePath)
                    PluginCore.pluginCall(library, "pack", request.toString())?.also {
                        if (JSONObject(it).optString("error").isEmpty() && destPath.isFile) ctx.onOutput?.invoke(destPath)
                    }
                }
                else -> return Result(usageFor("plugin"), 2)
            } ?: return Result("Plugin returned no response", 1)
            val response = JSONObject(raw)
            val error = response.optString("error")
            if (error.isNotEmpty()) return Result("PLUGIN_ERROR: $error", 1)
            if ("-j" in pa.bools) Result(response.put("plugin", id).put("action", op).toString())
            else Result(when (op) {
                "list" -> "entries=${response.optJSONArray("entries")?.length() ?: 0}"
                "extract" -> "extracted=${response.optInt("extracted")} errors=${response.optInt("errors")}"
                else -> "packed=${response.optInt("packed")}"
            })
        } catch (e: McpInputException) {
            Result(e.message ?: "PLUGIN_PERMISSION_REQUIRED", 1)
        } catch (e: LinkageError) {
            Result("Plugin host is unavailable", 1)
        } catch (e: Exception) {
            Result("Plugin call failed: ${e.message ?: e.javaClass.simpleName}", 1)
        } finally {
            val quotaTrace = AppDiagnostics.currentTrace()
            if (quotaTrace != null) TaskKernel.releaseResources(quotaTrace.id)
        }
    }
    val capsMap = if (app != null) PluginStore.allowedCapabilitiesMap(app) else emptyMap()
    fun describe(p: LocalPlugin): JSONObject {
        val caps = capsMap[p.id].orEmpty()
        return JSONObject()
            .put("id", p.id).put("name", p.name).put("version", p.version)
            .put("extensions", JSONArray(p.extensions))
            .put("capabilities", JSONObject()
                .put("list", p.canList).put("extract", p.canExtract).put("pack", p.canPack).put("progress", p.canProgress))
            .put("enabled", p.id in enabled)
            .put("automationAllowed", caps.isNotEmpty() && p.id in enabled)
            .put("allowedCapabilities", JSONArray(PluginCapability.entries.filter { it in caps }.map { it.key }))
            .put("workspaceAllowed", project?.pluginAllowed(p.id) ?: true)
            .put("abi", p.abi).put("sha256", p.sha256)
    }
    if (action == "status") {
        val id = pos.firstOrNull() ?: return Result(usageFor("plugin"), 2)
        val plugin = installed.firstOrNull { it.id == id } ?: return Result("Plugin not installed: $id", 1)
        val json = describe(plugin)
        return if ("-j" in pa.bools) Result(json.toString()) else Result(buildString {
            append(plugin.id).append(' ').append(plugin.name).append(' ').append(plugin.version)
            append("\nenabled=").append(json.optBoolean("enabled"))
            append(" automationAllowed=").append(json.optBoolean("automationAllowed"))
            append(" workspaceAllowed=").append(json.optBoolean("workspaceAllowed"))
            append("\nallowedCapabilities=").append(json.optJSONArray("allowedCapabilities")?.let { arr ->
                (0 until arr.length()).joinToString(",") { arr.optString(it) }
            }.orEmpty())
            append("\nextensions=").append(plugin.extensions.joinToString(","))
            append("\ncapabilities list=").append(plugin.canList).append(" extract=").append(plugin.canExtract)
                .append(" pack=").append(plugin.canPack).append(" progress=").append(plugin.canProgress)
        })
    }
    val json = JSONObject().put("plugins", JSONArray(installed.map(::describe)))
    if ("-j" in pa.bools) return Result(json.toString())
    if (installed.isEmpty()) return Result("no local plugins installed")
    return Result(installed.joinToString("\n") { p ->
        val d = describe(p)
        "${p.id} v${p.version} enabled=${d.optBoolean("enabled")} automation=${d.optBoolean("automationAllowed")} ext=${p.extensions.joinToString(",")}"
    })
}
