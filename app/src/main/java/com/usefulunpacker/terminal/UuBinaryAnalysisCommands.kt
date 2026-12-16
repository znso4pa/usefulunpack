package com.usefulunpacker

import com.usefulunpacker.UuCommands.Ctx
import com.usefulunpacker.UuCommands.Result
import com.usefulunpacker.UuCommands.SrcSpec
import org.json.JSONObject
import java.io.File

/** `uu entropy <file> [offset] [len]` — bounded Shannon block map (JSON). */
internal fun progressBuckets(block: (Long, Long) -> Unit): (Long, Long) -> Unit {
    var last = -1
    return { done, total ->
        val bucket = if (total <= 0) 20 else ((done * 20 / total).coerceIn(0, 20)).toInt()
        if (bucket != last) {
            last = bucket
            block(done, total)
        }
    }
}

internal fun UuCommands.entropy(args: List<String>, ctx: Ctx): Result {
    rejectUnknownFlags(ctx, args)?.let { return it }
    if (args.isEmpty()) return needFile()
    if (args.size > 3) return Result(usageFor("entropy"), 2)
    val offset = args.getOrNull(1)?.let { raw ->
        parseNum(raw)?.takeIf { it >= 0 } ?: return Result(ctx.text(R.string.cli_bad_num, raw), 2)
    } ?: 0L
    val length = args.getOrNull(2)?.let { raw ->
        parseNum(raw)?.takeIf { it in 1..BinaryAnalysis.MAX_ENTROPY_SCAN.toLong() }
            ?: return Result(ctx.text(R.string.cli_bad_num, raw), 2)
    }?.toInt()
    var temp: File? = null
    try {
        val src = when (val r = resolveSource(args[0], ctx)) {
            is SrcSpec.Fail -> return r.result
            is SrcSpec.Path -> r.f.takeIf { it.isFile }
                ?: return Result(UuText.notFound(ctx.str, args[0]), 1)
            is SrcSpec.Fd -> { temp = r.temp; r.f }
        }
        ctx.registerCancel?.invoke { }
        return try {
            val report = BinaryAnalysis.entropy(src, offset, length, 4096,
                onProgress = progressBuckets { done, total ->
                    ctx.progress?.invoke(ctx.text(R.string.cli_entropy_progress, fmt(done), fmt(total)))
                },
                checkCancelled = { ctx.checkCancelled?.invoke() })
            Result(report.toString())
        } catch (_: java.util.concurrent.CancellationException) {
            Result(ctx.text(R.string.cli_extract_cancelled), 1)
        } catch (e: IllegalArgumentException) {
            Result(ctx.text(R.string.cli_failed, e.message ?: src.name), 1)
        }
    } finally {
        temp?.let { com.usefulunpacker.deleteOutputChecked(it, recursive = true) }
    }
}

/** `uu json <file.json> <path>` — extract one key/index chain from a JSON file. */
internal fun UuCommands.json(args: List<String>, ctx: Ctx): Result {
    rejectUnknownFlags(ctx, args)?.let { return it }
    if (args.size != 2) return Result(usageFor("json"), 2)
    val f = UuText.resolve(ctx.cwd, args[0])
    if (!f.isFile) return Result(UuText.notFound(ctx.str, args[0]), 1)
    if (f.length() > 4L * 1024 * 1024) return Result(ctx.text(R.string.cli_failed, f.name), 1)
    val text = try { f.readText(Charsets.UTF_8) } catch (_: Exception) {
        return Result(ctx.text(R.string.cli_failed, f.name), 1)
    }
    return when (val r = JsonPath.extract(text, args[1])) {
        is JsonPathResult.Value -> Result(r.text)
        is JsonPathResult.Missing -> Result(UuText.notFound(ctx.str, args[1]), 1)
        is JsonPathResult.Invalid -> Result(ctx.text(R.string.cli_failed, r.reason), 1)
    }
}

/** `uu disasm <file> [offset] [len] [--arch x86|x64] [--max N] [--text]` — PE info and bounded disassembly (JSON/text). */
internal fun UuCommands.disasm(args: List<String>, ctx: Ctx): Result {
    rejectUnknownFlags(ctx, args, listOf("--arch", "--max", "--text"))?.let { return it }
    val pa = splitFlags(args, listOf("--arch", "--max"), listOf("--text"))
    missingValueError(ctx, pa)?.let { return it }
    if (pa.pos.isEmpty()) return needFile()
    if (pa.pos.size > 3) return Result(usageFor("disasm"), 2)
    val offset = pa.pos.getOrNull(1)?.let { raw ->
        parseNum(raw)?.takeIf { it >= 0 } ?: return Result(ctx.text(R.string.cli_bad_num, raw), 2)
    }
    val length = pa.pos.getOrNull(2)?.let { raw ->
        parseNum(raw)?.takeIf { it in 1..BinaryDisassembly.MAX_DISASM_BYTES.toLong() }
            ?: return Result(ctx.text(R.string.cli_bad_num, raw), 2)
    }?.toInt()
    val arch = pa.values["--arch"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
    if (arch != null && arch !in setOf("auto", "x86", "i386", "ia32", "x64", "x86_64", "amd64")) {
        return Result(ctx.text(R.string.cli_bad_num, arch), 2)
    }
    val maxInstructions = pa.values["--max"]?.let { raw ->
        parseNum(raw)?.takeIf { it in 1..BinaryDisassembly.MAX_INSTRUCTIONS.toLong() }
            ?: return Result(ctx.text(R.string.cli_bad_num, raw), 2)
    }?.toInt() ?: 64
    var temp: File? = null
    try {
        val src = when (val r = resolveSource(pa.pos[0], ctx)) {
            is SrcSpec.Fail -> return r.result
            is SrcSpec.Path -> r.f.takeIf { it.isFile }
                ?: return Result(UuText.notFound(ctx.str, pa.pos[0]), 1)
            is SrcSpec.Fd -> { temp = r.temp; r.f }
        }
        return try {
            val report = BinaryDisassembly.disassemble(src, offset, length, arch, maxInstructions)
            Result(if ("--text" in pa.bools) BinaryDisassembly.formatText(report) else report.toString())
        } catch (e: IllegalArgumentException) {
            Result(ctx.text(R.string.cli_failed, e.message ?: src.name), 1)
        }
    } finally {
        temp?.let { com.usefulunpacker.deleteOutputChecked(it, recursive = true) }
    }
}

/** `uu inspect <file>` — bounded head/tail overview and Apate candidate (JSON). */
internal fun UuCommands.inspectBinary(args: List<String>, ctx: Ctx): Result {
    rejectUnknownFlags(ctx, args)?.let { return it }
    if (args.isEmpty()) return needFile()
    if (args.size > 1) return Result(usageFor("inspect"), 2)
    var temp: File? = null
    try {
        val src = when (val r = resolveSource(args[0], ctx)) {
            is SrcSpec.Fail -> return r.result
            is SrcSpec.Path -> r.f.takeIf { it.isFile }
                ?: return Result(UuText.notFound(ctx.str, args[0]), 1)
            is SrcSpec.Fd -> { temp = r.temp; r.f }
        }
        return Result(BinaryAnalysis.inspect(src).toString())
    } finally {
        temp?.let { com.usefulunpacker.deleteOutputChecked(it, recursive = true) }
    }
}

/** `uu struct <file> <schema.json> [offset]` — declarative schema parse (JSON report). */
internal fun UuCommands.struct(args: List<String>, ctx: Ctx): Result {
    rejectUnknownFlags(ctx, args)?.let { return it }
    if (args.size !in 2..3) return Result(usageFor("struct"), 2)
    val offset = args.getOrNull(2)?.let { raw ->
        parseNum(raw)?.takeIf { it >= 0 } ?: return Result(ctx.text(R.string.cli_bad_num, raw), 2)
    } ?: 0L
    val schemaFile = UuText.resolve(ctx.cwd, args[1])
    if (!schemaFile.isFile) return Result(UuText.notFound(ctx.str, args[1]), 1)
    if (schemaFile.length() > 16 * 1024) return Result(ctx.text(R.string.cli_failed, schemaFile.name), 1)
    val schema = try {
        JSONObject(schemaFile.readText(Charsets.UTF_8))
    } catch (_: Exception) {
        return Result(ctx.text(R.string.cli_failed, schemaFile.name), 1)
    }
    var temp: File? = null
    try {
        val src = when (val r = resolveSource(args[0], ctx)) {
            is SrcSpec.Fail -> return r.result
            is SrcSpec.Path -> r.f.takeIf { it.isFile }
                ?: return Result(UuText.notFound(ctx.str, args[0]), 1)
            is SrcSpec.Fd -> { temp = r.temp; r.f }
        }
        val report = try {
            BinaryAnalysis.struct(src, offset, schema, BinaryAnalysis.DEFAULT_STRUCT_BYTES)
        } catch (e: IllegalArgumentException) {
            return Result(ctx.text(R.string.cli_failed, e.message ?: src.name), 1)
        }
        return Result(report.toString(), if (report.optBoolean("ok")) 0 else 1)
    } finally {
        temp?.let { com.usefulunpacker.deleteOutputChecked(it, recursive = true) }
    }
}
