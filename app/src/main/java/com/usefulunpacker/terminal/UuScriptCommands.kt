package com.usefulunpacker

import com.usefulunpacker.UuCommands.Ctx
import com.usefulunpacker.UuCommands.Result
import com.usefulunpacker.scripttext.ScriptCompileReport
import com.usefulunpacker.scripttext.ScriptProfileStore
import com.usefulunpacker.scripttext.ScriptTemplateFormat
import com.usefulunpacker.scripttext.ScriptTextPipeline
import com.usefulunpacker.scripttext.ScriptTranslations
import com.usefulunpacker.scripttext.ScriptWorkspaceSupport
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * `uu script <profiles|export|compile> ...` — generic, profile-driven
 * script-text extraction and compile framework (the SExtractor-style generic
 * layer, without engine-specific adapters).
 */
internal fun UuCommands.script(args: List<String>, ctx: Ctx): Result {
    val valueFlags = listOf("--profile", "--format", "--translations", "-o")
    val boolFlags = listOf("-j", "--dry-run", "--changed-only")
    rejectUnknownFlags(ctx, args, valueFlags + boolFlags)?.let { return it }
    val pa = splitFlags(args, valueFlags, boolFlags)
    missingValueError(ctx, pa)?.let { return it }
    val action = pa.pos.firstOrNull()?.lowercase(Locale.ROOT) ?: return Result(usageFor("script"), 2)
    val pos = pa.pos.drop(1)
    fun flag(name: String): String? = pa.values[name]
    return try {
        when (action) {
            "profiles" -> {
                if (pos.isNotEmpty()) return Result(usageFor("script"), 2)
                val profiles = ScriptProfileStore.list(ctx.cwd)
                if ("-j" in pa.bools) {
                    val array = JSONArray()
                    for ((profile, builtin) in profiles) array.put(profile.summaryJson(builtin))
                    return Result(JSONObject().put("profiles", array).toString())
                }
                val sb = StringBuilder("profiles=${profiles.size}")
                for ((profile, builtin) in profiles) {
                    sb.append('\n').append(profile.id).append('\t')
                        .append(profile.driver.wire).append('\t')
                        .append(profile.adapter).append('\t')
                        .append(if (builtin) "builtin" else "workspace").append('\t')
                        .append(profile.name)
                }
                Result(sb.toString())
            }
            "export" -> {
                if (pos.size != 1) return Result(usageFor("script"), 2)
                val profileRef = flag("--profile") ?: return Result("Missing --profile for script export", 1)
                val root = UuText.resolve(ctx.cwd, pos[0])
                if (!root.exists()) return Result(UuText.notFound(ctx.str, pos[0]), 1)
                if (!root.isDirectory) return Result("Script source must be a directory: ${pos[0]}", 1)
                val project = ScriptWorkspaceSupport.projectFor(root, ctx.cwd)
                ScriptWorkspaceSupport.bindCurrentChain(project)
                val profile = ScriptWorkspaceSupport.loadProfile(ctx.cwd, root, profileRef)
                val format = ScriptTemplateFormat.of(flag("--format") ?: "dict")
                    ?: return Result("--format must be dict, items, csv or tsv", 2)
                val extraction = ScriptTextPipeline.extract(root, profile) { ctx.checkCancelled?.invoke(); false }
                fun summaryJson() = ScriptTextPipeline.summaryJson(extraction)
                val template = ScriptWorkspaceSupport.templateText(extraction, format, project)
                val outRef = flag("-o")
                if (outRef == null) return Result(template)
                val out = UuText.resolve(ctx.cwd, outRef)
                if (out.exists()) return Result("Output already exists: $outRef", 1)
                val parent = out.parentFile
                if (parent != null && !parent.isDirectory) return Result("Output directory does not exist: $outRef", 1)
                out.writeText(template + "\n", Charsets.UTF_8)
                ctx.onOutput?.invoke(out)
                AppDiagnostics.currentTrace()?.publishOutput(out.absoluteFile)
                val summary = summaryJson().put("format", format.wire).put("output", out.absolutePath)
                if ("-j" in pa.bools) Result(summary.toString())
                else Result("script export profile=${extraction.report.profileId} files=${extraction.report.filesScanned} " +
                    "pieces=${extraction.report.pieces.size} items=${extraction.report.items.size} output=${out.absolutePath}")
            }
            "compile" -> {
                if (pos.size != 1) return Result(usageFor("script"), 2)
                val profileRef = flag("--profile") ?: return Result("Missing --profile for script compile", 1)
                val translationsRef = flag("--translations") ?: return Result("Missing --translations for script compile", 1)
                val outRef = flag("-o") ?: return Result("Missing -o output directory for script compile", 1)
                val root = UuText.resolve(ctx.cwd, pos[0])
                if (!root.exists()) return Result(UuText.notFound(ctx.str, pos[0]), 1)
                if (!root.isDirectory) return Result("Script source must be a directory: ${pos[0]}", 1)
                val project = ScriptWorkspaceSupport.projectFor(root, ctx.cwd)
                ScriptWorkspaceSupport.bindCurrentChain(project)
                val profile = ScriptWorkspaceSupport.loadProfile(ctx.cwd, root, profileRef)
                val translationsFile = UuText.resolve(ctx.cwd, translationsRef)
                if (!translationsFile.isFile) return Result("Translations file not found: $translationsRef", 1)
                if (translationsFile.length() > ScriptTranslations.MAX_BYTES) return Result("Translations exceed 4 MiB", 1)
                val translations = ScriptTranslations.parse(translationsFile.readText(Charsets.UTF_8))
                val outDir = UuText.resolve(ctx.cwd, outRef)
                if (outDir.exists() && !outDir.isDirectory) return Result("Output must be a directory: $outRef", 1)
                val dryRun = "--dry-run" in pa.bools
                val copyUnchanged = "--changed-only" !in pa.bools
                val report = if (dryRun) {
                    ScriptTextPipeline.preflight(root, profile, translations, outDir, copyUnchanged = copyUnchanged, isCancelled = {
                        ctx.checkCancelled?.invoke()
                        false
                    })
                } else {
                    ScriptTextPipeline.compile(root, profile, translations, outDir, copyUnchanged = copyUnchanged, isCancelled = {
                        ctx.checkCancelled?.invoke()
                        false
                    })
                }
                if (!dryRun) {
                    for (relative in report.outputs) ctx.onOutput?.invoke(File(outDir, relative))
                    ScriptWorkspaceSupport.publishOutputs(AppDiagnostics.currentTrace(), outDir, report.outputs)
                }
                val exit = if (report.errors.isEmpty()) 0 else 1
                if ("-j" in pa.bools) return Result(ScriptTextPipeline.compileReportJson(report).toString(), exit)
                Result(formatCompileReport(report, outDir), exit)
            }
            else -> Result(usageFor("script"), 2)
        }
    } catch (e: CancellationException) {
        Result(ctx.text(R.string.cli_extract_cancelled), 1)
    } catch (e: McpInputException) {
        Result(e.message ?: "Invalid script command", 1)
    } catch (e: Exception) {
        Result(ctx.text(R.string.cli_failed, e.message ?: e.javaClass.simpleName), 1)
    }
}

private fun formatCompileReport(report: ScriptCompileReport, outDir: File): String = buildString {
    append("script compile profile=").append(report.profileId)
    if (report.dryRun) append(" dry-run=true")
    if (!report.copyUnchanged) append(" changed-only=true")
    append(" files=").append(report.filesScanned)
    append(" planned=").append(report.filesPlanned)
    append(" written=").append(report.filesWritten)
    append(" changedFiles=").append(report.changedFiles)
    append(" changed=").append(report.changedPieces)
    append(" unchanged=").append(report.unchangedPieces)
    append(" empty=").append(report.emptyTranslationPieces)
    append(" errors=").append(report.errors.size)
    append("\noutput=").append(outDir.absolutePath)
    for (diff in report.diffs.take(40)) {
        val where = diff.locator?.takeIf { it.isNotEmpty() }
            ?: if (diff.line > 0) "${diff.path}:${diff.line}" else diff.path
        append("\ndiff: ").append(where).append(": ")
            .append(previewDiff(diff.original)).append(" => ").append(previewDiff(diff.translated))
    }
    if (report.diffs.size > 40) append("\ndiff: … +").append(report.diffs.size - 40)
    for (error in report.errors) append("\nerror: ").append(error)
    for (note in report.notes) append("\nnote: ").append(note)
}

private fun previewDiff(value: String): String = value
    .replace("\r", "\\r").replace("\n", "\\n").replace("\t", "\\t")
    .take(120) + if (value.length > 120) "…" else ""
