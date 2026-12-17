package com.usefulunpacker

import com.usefulunpacker.UuCommands.Ctx
import com.usefulunpacker.UuCommands.Result
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** `uu draft <action> ...` — bounded headless translation draft management (JSON). */
internal fun UuCommands.draft(args: List<String>, ctx: Ctx): Result {
    val valueFlags = listOf("--rev", "--source", "--target", "--first", "--count", "--row", "--profile")
    val boolFlags = listOf("--unconfirm")
    rejectUnknownFlags(ctx, args, valueFlags + boolFlags)?.let { return it }
    val pa = splitFlags(args, valueFlags, boolFlags)
    missingValueError(ctx, pa)?.let { return it }
    val action = pa.pos.firstOrNull()?.lowercase() ?: return Result(usageFor("draft"), 2)
    val pos = pa.pos.drop(1)
    val request = JSONObject().put("action", action)
    try {
        when (action) {
            "open" -> {
                if (pos.isEmpty()) return Result(usageFor("draft"), 2)
                request.put("path", pos[0])
                pa.values["--source"]?.let { request.put("sourceEncoding", it) }
                pa.values["--target"]?.let { request.put("outputEncoding", it) }
            }
            "status", "undo", "preview", "export", "delete" -> {
                if (pos.size !in 1..1) return Result(usageFor("draft"), 2)
                request.put("id", pos[0])
            }
            "read" -> {
                if (pos.isEmpty() || pos.size > 3) return Result(usageFor("draft"), 2)
                request.put("id", pos[0])
                pos.getOrNull(1)?.let { request.put("first", parseNum(it) ?: return Result(ctx.text(R.string.cli_bad_num, it), 2)) }
                pos.getOrNull(2)?.let { request.put("count", parseNum(it) ?: return Result(ctx.text(R.string.cli_bad_num, it), 2)) }
            }
            "edit" -> {
                if (pos.size != 3) return Result(usageFor("draft"), 2)
                request.put("id", pos[0]).put("row", parseNum(pos[1]) ?: return Result(ctx.text(R.string.cli_bad_num, pos[1]), 2)).put("text", pos[2])
                putRevision(ctx, request, pa.values, action)?.let { return it }
            }
            "propose" -> {
                if (pos.size < 4) return Result(usageFor("draft"), 2)
                val first = parseNum(pos[1]) ?: return Result(ctx.text(R.string.cli_bad_num, pos[1]), 2)
                val count = parseNum(pos[2]) ?: return Result(ctx.text(R.string.cli_bad_num, pos[2]), 2)
                val translations = pos.drop(3)
                if (translations.size.toLong() != count) return Result(ctx.text(R.string.cli_bad_num, pos[2]), 2)
                request.put("id", pos[0]).put("first", first).put("count", count).put("translations", JSONArray(translations))
                putRevision(ctx, request, pa.values, action)?.let { return it }
            }
            "confirm" -> {
                if (pos.size != 2) return Result(usageFor("draft"), 2)
                request.put("id", pos[0]).put("row", parseNum(pos[1]) ?: return Result(ctx.text(R.string.cli_bad_num, pos[1]), 2))
                    .put("confirmed", "--unconfirm" !in pa.bools)
                putRevision(ctx, request, pa.values, action)?.let { return it }
            }
            "reset" -> {
                if (pos.isEmpty() || pos.size > 2) return Result(usageFor("draft"), 2)
                request.put("id", pos[0])
                pos.getOrNull(1)?.let { request.put("row", parseNum(it) ?: return Result(ctx.text(R.string.cli_bad_num, it), 2)) }
            }
            "profile" -> {
                if (pos.size != 2) return Result(usageFor("draft"), 2)
                request.put("id", pos[0]).put("profile", pos[1])
            }
            "check" -> {
                if (pos.isEmpty() || pos.size > 3) return Result(usageFor("draft"), 2)
                request.put("id", pos[0])
                pos.getOrNull(1)?.let { request.put("after", parseNum(it) ?: return Result(ctx.text(R.string.cli_bad_num, it), 2)) }
                pos.getOrNull(2)?.let { request.put("limit", parseNum(it) ?: return Result(ctx.text(R.string.cli_bad_num, it), 2)) }
            }
            "list" -> Unit
            else -> return Result(usageFor("draft"), 2)
        }
        pa.values["--first"]?.let { request.put("first", parseNum(it) ?: return Result(ctx.text(R.string.cli_bad_num, it), 2)) }
        pa.values["--count"]?.let { request.put("count", parseNum(it) ?: return Result(ctx.text(R.string.cli_bad_num, it), 2)) }
        pa.values["--row"]?.let { request.put("row", parseNum(it) ?: return Result(ctx.text(R.string.cli_bad_num, it), 2)) }
        pa.values["--profile"]?.let { request.put("profile", it) }
        val dir = ctx.draftDir ?: File(ctx.cacheDir ?: ctx.cwd, "translation-drafts")
        val tools = TranslationDraftTools(dir, ctx.draftRoot)
        return Result(tools.execute(request, ctx.cwd).toString())
    } catch (e: IllegalArgumentException) {
        return Result(e.message ?: "draft failed", 1)
    } catch (e: Exception) {
        return Result(e.message ?: e.javaClass.simpleName, 1)
    }
}

private fun UuCommands.putRevision(ctx: Ctx, request: JSONObject, values: Map<String, String>, action: String): Result? {
    val raw = values["--rev"] ?: return Result(ctx.text(R.string.cli_bad_num, "--rev is required for draft $action"), 2)
    val rev = parseNum(raw) ?: return Result(ctx.text(R.string.cli_bad_num, raw), 2)
    request.put("expectedRevision", rev)
    return null
}
