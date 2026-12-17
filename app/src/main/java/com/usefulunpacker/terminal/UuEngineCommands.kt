package com.usefulunpacker

import com.usefulunpacker.UuCommands.Ctx
import com.usefulunpacker.UuCommands.Result
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * `uu engine <folder> [-j] [--limit N]` — read-only engine text extraction.
 * Exposes the same bounded scanner used by the in-app dialog to CLI/UU/UUT/MCP;
 * it never edits sources or calls a model.
 */
internal fun UuCommands.engine(args: List<String>, ctx: Ctx): Result {
    rejectUnknownFlags(ctx, args, listOf("-j", "--limit"))?.let { return it }
    val pa = splitFlags(args, listOf("--limit"), listOf("-j"))
    missingValueError(ctx, pa)?.let { return it }
    if (pa.pos.isEmpty() || pa.pos.size > 1) return Result(usageFor("engine"), 2)
    val limit = pa.values["--limit"]?.let { raw ->
        parseNum(raw)?.takeIf { it in 1..5000 }
            ?: return Result(ctx.text(R.string.cli_bad_num, raw), 2)
    }?.toInt() ?: 200
    val root = UuText.resolve(ctx.cwd, pa.pos[0])
    if (!root.exists()) return Result(UuText.notFound(ctx.str, pa.pos[0]), 1)
    if (!root.isDirectory) return Result(ctx.text(R.string.cli_engine_need_dir, pa.pos[0]), 1)
    val report = try {
        EngineTextExtractor.extract(root) { ctx.checkCancelled?.invoke(); false }
    } catch (_: CancellationException) {
        return Result(ctx.text(R.string.cli_extract_cancelled), 1)
    } catch (e: Exception) {
        return Result(ctx.text(R.string.cli_failed, e.message ?: root.name), 1)
    }
    val total = report.lines.size
    val shown = report.lines.take(limit)
    val truncated = report.truncated || shown.size < total
    if ("-j" in pa.bools) {
        val lines = JSONArray()
        for (line in shown) {
            lines.put(JSONObject()
                .put("path", line.path)
                .put("line", line.line)
                .put("locator", line.locator ?: JSONObject.NULL)
                .put("speaker", line.speaker ?: JSONObject.NULL)
                .put("text", line.text)
                .put("kind", line.kind.name.lowercase(Locale.ROOT))
                .put("encoding", line.encoding ?: JSONObject.NULL)
                .put("spanStart", line.spanStart)
                .put("spanEnd", line.spanEnd))
        }
        return Result(JSONObject()
            .put("engine", report.engine)
            .put("filesScanned", report.filesScanned)
            .put("skipped", report.skipped)
            .put("truncated", truncated)
            .put("notes", JSONArray(report.notes))
            .put("total", total)
            .put("limit", limit)
            .put("lines", lines)
            .toString())
    }
    val sb = StringBuilder()
    sb.append(ctx.text(R.string.cli_engine_header, report.engine, report.filesScanned, total, shown.size))
    if (truncated) sb.append(ctx.text(R.string.cli_engine_truncated))
    for (line in shown) {
        sb.append('\n').append(line.path).append(':').append(line.line)
        if (!line.locator.isNullOrBlank()) sb.append(" @").append(line.locator)
        sb.append(" [").append(ctx.text(when (line.kind) {
            EngineTextKind.DIALOGUE -> R.string.engine_text_kind_dialogue
            EngineTextKind.NAME -> R.string.engine_text_kind_name
            EngineTextKind.CHOICE -> R.string.engine_text_kind_choice
            EngineTextKind.EXISTING_TRANSLATION -> R.string.engine_text_kind_translation
        })).append(']')
        if (!line.speaker.isNullOrBlank()) sb.append(' ').append(line.speaker).append(':')
        sb.append(' ').append(line.text)
    }
    for (note in report.notes) sb.append("\n! ").append(note)
    return Result(sb.toString())
}
