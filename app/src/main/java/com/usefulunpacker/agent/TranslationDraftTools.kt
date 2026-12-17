package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/**
 * Bounded headless draft management for local MCP and `uu draft`.
 *
 * Drafts live in an app-private (or caller-supplied private) directory; source
 * files stay in the workspace and are only written by an explicit export.
 * Every action validates the draft id, revision, workspace boundary and text
 * limits. No model calls happen here.
 */
internal class TranslationDraftTools(
    private val directory: File,
    private val workspaceRoot: File? = null,
) {
    private val lock = Any()
    private val idPattern = Regex("[a-f0-9]{32}")

    private fun draftFile(id: String): File {
        require(idPattern.matches(id)) { "INVALID_DRAFT_ID" }
        return File(directory, "$id.gz")
    }

    private fun workspaceRelative(file: File): String {
        val root = workspaceRoot?.canonicalFile
        return if (root != null && file.canonicalFile.toPath().startsWith(root.toPath())) {
            root.toPath().relativize(file.canonicalFile.toPath()).toString().replace(File.separatorChar, '/')
        } else file.canonicalPath
    }

    private fun checkSource(file: File): File {
        val canonical = file.canonicalFile
        if (workspaceRoot != null) {
            val root = workspaceRoot.canonicalFile.toPath()
            require(canonical.toPath().startsWith(root)) { "OUTSIDE_WORKSPACE" }
        }
        require(!Files.isSymbolicLink(file.toPath())) { "SYMLINK" }
        require(canonical.isFile) { "SOURCE_MISSING" }
        return canonical
    }

    private fun load(id: String): TranslationDraft {
        val file = draftFile(id)
        require(file.isFile && file.length() <= MAX_DRAFT_FILE) { "DRAFT_NOT_FOUND" }
        val bytes = file.inputStream().use { input ->
            val out = ByteArrayOutputStream()
            GZIPInputStream(input).use { gz ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = gz.read(buf)
                    if (n < 0) break
                    if (out.size() + n > MAX_DRAFT_FILE) throw IOException("DRAFT_LIMIT")
                    out.write(buf, 0, n)
                }
            }
            out.toByteArray()
        }
        val wrapper = JSONObject(String(bytes, Charsets.UTF_8))
        val snapshot = TranslationSnapshot.read(wrapper.getJSONObject("snapshot"))
        if (workspaceRoot != null) {
            val root = workspaceRoot.canonicalFile.toPath()
            require(File(snapshot.source).canonicalFile.toPath().startsWith(root)) { "OUTSIDE_WORKSPACE" }
        }
        checkSource(File(snapshot.source))
        return TranslationDraft(snapshot)
    }

    private fun save(id: String, draft: TranslationDraft) {
        require(idPattern.matches(id)) { "INVALID_DRAFT_ID" }
        if (!directory.isDirectory && !directory.mkdirs()) throw IOException("DRAFT_STORE")
        val wrapper = JSONObject().put("snapshot", draft.snapshot().json())
        val data = wrapper.toString().toByteArray(Charsets.UTF_8)
        if (data.size > MAX_DRAFT_FILE) throw IOException("DRAFT_LIMIT")
        val target = draftFile(id)
        val temp = File(directory, ".$id.tmp")
        try {
            GZIPOutputStream(temp.outputStream()).use { gz -> gz.write(data) }
            Files.move(temp.toPath(), target.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
        } finally {
            if (temp.exists()) deleteOutputChecked(temp)
        }
    }

    private fun requireRevision(draft: TranslationDraft, args: JSONObject): Long {
        require(args.has("expectedRevision")) { "MISSING_REVISION" }
        val expected = args.opt("expectedRevision")
        val value = when (expected) {
            is Number -> expected.toLong()
            is String -> expected.toLongOrNull() ?: throw IllegalArgumentException("INVALID_REVISION")
            else -> throw IllegalArgumentException("INVALID_REVISION")
        }
        require(value == draft.revision) { "STALE_DRAFT" }
        return value
    }

    private fun intArg(args: JSONObject, key: String, default: Int, min: Int, max: Int): Int {
        if (!args.has(key)) return default
        val raw = args.opt(key)
        val value = when (raw) {
            is Number -> raw.toInt().takeIf { raw.toDouble() == raw.toInt().toDouble() }
            is String -> raw.toIntOrNull()
            else -> null
        } ?: throw IllegalArgumentException("INVALID_$key")
        require(value in min..max) { "INVALID_$key" }
        return value
    }

    private fun stringArg(args: JSONObject, key: String, default: String? = null): String? {
        if (!args.has(key)) return default
        val value = args.opt(key) as? String ?: throw IllegalArgumentException("INVALID_$key")
        return value
    }

    private fun rowJson(draft: TranslationDraft, row: Int): JSONObject = JSONObject()
        .put("row", row)
        .put("line", row + 1)
        .put("original", draft.document.original(row))
        .put("current", draft.value(row))
        .put("state", draft.state(row).name)
        .put("version", draft.rowVersion(row))

    fun execute(args: JSONObject, cwd: File? = null): JSONObject = synchronized(lock) {
        val action = stringArg(args, "action")?.trim()?.lowercase().orEmpty()
        require(action.isNotEmpty()) { "MISSING_ACTION" }
        when (action) {
            "open" -> {
                val path = stringArg(args, "path")?.trim().orEmpty()
                require(path.isNotEmpty()) { "MISSING_PATH" }
                val source = if (workspaceRoot != null) {
                    McpWorkspace(workspaceRoot).resolve(path)
                } else {
                    val base = cwd?.canonicalFile ?: File(".").absoluteFile.canonicalFile
                    val candidate = File(path)
                    val resolved = if (candidate.isAbsolute) candidate else File(base, path)
                    resolved.canonicalFile
                }
                checkSource(source)
                val sourceEncoding = normalizeDraftEncoding(stringArg(args, "sourceEncoding") ?: "UTF-8")
                val outputEncoding = normalizeDraftEncoding(stringArg(args, "outputEncoding") ?: sourceEncoding)
                val draft = try {
                    TranslationDraft.open(source, sourceEncoding, outputEncoding)
                } catch (e: TranslationProblem) {
                    throw IllegalArgumentException(e.reason)
                }
                val id = java.util.UUID.randomUUID().toString().replace("-", "")
                save(id, draft)
                JSONObject()
                    .put("id", id)
                    .put("source", workspaceRelative(source))
                    .put("sourceEncoding", draft.sourceEncoding)
                    .put("outputEncoding", draft.outputEncoding)
                    .put("rows", draft.document.size)
                    .put("revision", draft.revision)
                    .put("profile", draft.profile)
            }
            "list" -> {
                val files = if (directory.isDirectory) directory.listFiles { f -> f.isFile && idPattern.matches(f.nameWithoutExtension) }
                    ?.sortedByDescending { it.lastModified() }?.take(64).orEmpty() else emptyList()
                val items = JSONArray()
                for (f in files) {
                    val id = f.nameWithoutExtension
                    val draft = try { load(id) } catch (_: Exception) { null } ?: continue
                    val progress = draft.progress()
                    items.put(JSONObject()
                        .put("id", id)
                        .put("source", workspaceRelative(draft.source))
                        .put("rows", draft.document.size)
                        .put("changed", draft.changedCount())
                        .put("revision", draft.revision)
                        .put("progress", JSONObject()
                            .put("unprocessed", progress.unprocessed)
                            .put("ai", progress.ai)
                            .put("draft", progress.draft)
                            .put("confirmed", progress.confirmed)))
                }
                JSONObject().put("drafts", items).put("truncated", files.size >= 64)
            }
            "status" -> {
                val id = stringArg(args, "id") ?: throw IllegalArgumentException("MISSING_ID")
                val draft = load(id)
                val progress = draft.progress()
                JSONObject()
                    .put("id", id)
                    .put("source", workspaceRelative(draft.source))
                    .put("sourceEncoding", draft.sourceEncoding)
                    .put("outputEncoding", draft.outputEncoding)
                    .put("rows", draft.document.size)
                    .put("changed", draft.changedCount())
                    .put("revision", draft.revision)
                    .put("profile", draft.profile)
                    .put("canUndo", draft.canUndo())
                    .put("canResetAll", draft.canResetAll())
                    .put("selection", draft.selection()?.let { JSONObject().put("first", it.first).put("count", it.count).put("revision", it.revision) } ?: JSONObject.NULL)
                    .put("progress", JSONObject()
                        .put("unprocessed", progress.unprocessed)
                        .put("ai", progress.ai)
                        .put("draft", progress.draft)
                        .put("confirmed", progress.confirmed))
            }
            "read" -> {
                val id = stringArg(args, "id") ?: throw IllegalArgumentException("MISSING_ID")
                val draft = load(id)
                val first = intArg(args, "first", 0, 0, maxOf(0, draft.document.size - 1))
                val count = intArg(args, "count", minOf(8, draft.document.size - first), 1, 8)
                require(first + count <= draft.document.size) { "INVALID_RANGE" }
                val rows = JSONArray()
                var bytes = 0
                for (row in first until first + count) {
                    val item = rowJson(draft, row)
                    bytes += item.optString("original").toByteArray(Charsets.UTF_8).size
                    bytes += item.optString("current").toByteArray(Charsets.UTF_8).size
                    rows.put(item)
                }
                require(bytes <= 16 * 1024) { "BATCH_TOO_LARGE" }
                JSONObject().put("id", id).put("revision", draft.revision).put("rows", rows)
            }
            "edit" -> {
                val id = stringArg(args, "id") ?: throw IllegalArgumentException("MISSING_ID")
                val draft = load(id)
                requireRevision(draft, args)
                val row = intArg(args, "row", -1, 0, maxOf(0, draft.document.size - 1))
                val text = stringArg(args, "text") ?: throw IllegalArgumentException("MISSING_text")
                try { draft.edit(row, text) } catch (e: TranslationProblem) { throw IllegalArgumentException(e.reason) }
                save(id, draft)
                JSONObject().put("id", id).put("revision", draft.revision).put("row", row).put("version", draft.rowVersion(row))
                    .put("state", draft.state(row).name).put("value", draft.value(row))
            }
            "propose" -> {
                val id = stringArg(args, "id") ?: throw IllegalArgumentException("MISSING_ID")
                val draft = load(id)
                requireRevision(draft, args)
                val first = intArg(args, "first", -1, 0, maxOf(0, draft.document.size - 1))
                val count = intArg(args, "count", -1, 1, 8)
                val array = args.optJSONArray("translations") ?: throw IllegalArgumentException("MISSING_translations")
                require(array.length() == count) { "ROW_COUNT_MISMATCH" }
                val values = List(count) { index ->
                    array.opt(index) as? String ?: throw IllegalArgumentException("INVALID_translations")
                }
                try {
                    val turn = draft.begin(first, count)
                    val read = turn.invoke(TranslationTurn.READ, JSONObject())
                    val token = read.getString("revision")
                    val result = turn.invoke(TranslationTurn.PROPOSE, JSONObject()
                        .put("revision", token)
                        .put("translations", JSONArray(values)))
                    save(id, draft)
                    result.put("id", id).put("revision", draft.revision)
                } catch (e: TranslationProblem) {
                    throw IllegalArgumentException(e.reason)
                }
            }
            "confirm" -> {
                val id = stringArg(args, "id") ?: throw IllegalArgumentException("MISSING_ID")
                val draft = load(id)
                requireRevision(draft, args)
                val row = intArg(args, "row", -1, 0, maxOf(0, draft.document.size - 1))
                val confirmed = args.opt("confirmed") as? Boolean ?: throw IllegalArgumentException("INVALID_confirmed")
                try { draft.confirm(row, confirmed, draft.rowVersion(row)) } catch (e: TranslationProblem) { throw IllegalArgumentException(e.reason) }
                save(id, draft)
                JSONObject().put("id", id).put("revision", draft.revision).put("row", row).put("state", draft.state(row).name)
            }
            "undo" -> {
                val id = stringArg(args, "id") ?: throw IllegalArgumentException("MISSING_ID")
                val draft = load(id)
                draft.undo()
                save(id, draft)
                JSONObject().put("id", id).put("revision", draft.revision).put("changed", draft.changedCount())
            }
            "reset" -> {
                val id = stringArg(args, "id") ?: throw IllegalArgumentException("MISSING_ID")
                val draft = load(id)
                val hasRow = args.has("row")
                val row = if (hasRow) intArg(args, "row", -1, 0, maxOf(0, draft.document.size - 1)) else null
                try { draft.reset(row) } catch (e: TranslationProblem) { throw IllegalArgumentException(e.reason) }
                save(id, draft)
                JSONObject().put("id", id).put("revision", draft.revision).put("changed", draft.changedCount())
            }
            "profile" -> {
                val id = stringArg(args, "id") ?: throw IllegalArgumentException("MISSING_ID")
                val draft = load(id)
                val profile = stringArg(args, "profile") ?: throw IllegalArgumentException("MISSING_profile")
                try { draft.setProfile(profile) } catch (e: TranslationProblem) { throw IllegalArgumentException(e.reason) }
                save(id, draft)
                JSONObject().put("id", id).put("revision", draft.revision).put("profile", draft.profile)
            }
            "preview" -> {
                val id = stringArg(args, "id") ?: throw IllegalArgumentException("MISSING_ID")
                val draft = load(id)
                val text = try { draft.preview() } catch (e: TranslationProblem) { throw IllegalArgumentException(e.reason) }
                val offset = intArg(args, "offset", 0, 0, maxOf(0, text.length))
                val maxLength = intArg(args, "maxLength", 256 * 1024, 1, 1024 * 1024)
                val end = minOf(text.length, offset + maxLength)
                JSONObject()
                    .put("id", id)
                    .put("revision", draft.revision)
                    .put("offset", offset)
                    .put("text", text.substring(offset, end))
                    .put("nextOffset", if (end < text.length) end else JSONObject.NULL)
                    .put("eof", end >= text.length)
            }
            "check" -> {
                val id = stringArg(args, "id") ?: throw IllegalArgumentException("MISSING_ID")
                val draft = load(id)
                val offset = intArg(args, "after", 0, 0, 1000)
                val limit = intArg(args, "limit", 20, 1, 50)
                val report = try { draft.inspect() } catch (e: TranslationProblem) { throw IllegalArgumentException(e.reason) }
                val findings = JSONArray()
                for (finding in report.findings.drop(offset).take(limit)) {
                    findings.put(JSONObject().put("row", finding.row).put("line", finding.row + 1).put("code", finding.code.name))
                }
                JSONObject()
                    .put("id", id)
                    .put("revision", report.revision)
                    .put("profile", report.profile)
                    .put("findings", findings)
                    .put("nextAfter", if (report.findings.size > offset + limit) offset + limit else JSONObject.NULL)
                    .put("complete", !report.limited && offset + limit >= report.findings.size)
                    .put("total", report.total)
                    .put("errors", report.errors)
                    .put("skipped", report.skipped)
            }
            "export" -> {
                val id = stringArg(args, "id") ?: throw IllegalArgumentException("MISSING_ID")
                val draft = load(id)
                val output = try { draft.export() } catch (e: TranslationProblem) { throw IllegalArgumentException(e.reason) }
                if (workspaceRoot != null) {
                    val root = workspaceRoot.canonicalFile.toPath()
                    require(output.canonicalFile.toPath().startsWith(root)) { "OUTSIDE_WORKSPACE" }
                }
                JSONObject().put("id", id).put("revision", draft.revision).put("path", workspaceRelative(output)).put("name", output.name)
            }
            "delete" -> {
                val id = stringArg(args, "id") ?: throw IllegalArgumentException("MISSING_ID")
                val file = draftFile(id)
                require(file.isFile) { "DRAFT_NOT_FOUND" }
                if (!deleteOutputChecked(file, cleanup = false) && file.exists()) throw IOException("DELETE_FAILED")
                JSONObject().put("deleted", id)
            }
            else -> throw IllegalArgumentException("UNKNOWN_ACTION")
        }
    }

    private fun normalizeDraftEncoding(raw: String): String {
        val value = raw.trim().uppercase()
        return when (value) {
            "UTF-8", "UTF8" -> "UTF-8"
            "SHIFT-JIS", "SHIFT_JIS", "SHIFTJIS", "SJIS", "CP932", "MS932" -> "SHIFT-JIS"
            "GBK", "GB2312", "GB18030", "CP936" -> "GBK"
            "UTF-16", "UTF16", "UTF-16LE", "UTF16LE", "UTF-16BE", "UTF16BE" -> "UTF-16"
            else -> throw IllegalArgumentException("UNSUPPORTED_ENCODING")
        }
    }

    companion object {
        private const val MAX_DRAFT_FILE = 8 * 1024 * 1024
    }
}
