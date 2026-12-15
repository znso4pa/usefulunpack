package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.CancellationException

/** Read-only extraction kinds. Write-back needs an engine-specific locator and is not implemented yet. */
internal enum class EngineTextKind { DIALOGUE, NAME, CHOICE, EXISTING_TRANSLATION }

/**
 * One translatable-looking line. Text scripts keep the physical 1-based line;
 * structured formats (RPG Maker JSON) keep a stable locator instead because a
 * JSON pretty-print can move every physical line without changing the entry.
 */
internal data class EngineTextLine(
    val path: String,
    val line: Int,
    val locator: String?,
    val speaker: String?,
    val text: String,
    val kind: EngineTextKind,
    val encoding: String?,
)

internal data class EngineTextReport(
    val engine: String,
    val lines: List<EngineTextLine>,
    val filesScanned: Int,
    val skipped: Int,
    val truncated: Boolean,
    val notes: List<String>,
)

/**
 * Heuristic, bounded, read-only engine text discovery. It is deliberately not
 * a script parser: KAG/Ren'Py lines keep their physical numbers, MV/MZ JSON
 * keeps event/page/command locators, and every unsupported construct is left
 * out instead of being guessed.
 */
internal object EngineTextExtractor {
    private const val MAX_FILES = 400
    private const val MAX_DIRECTORIES = 800
    private const val MAX_DEPTH = 6
    private const val MAX_DIRECTORY_ENTRIES = 2000
    private const val MAX_FILE_BYTES = 2 * 1024 * 1024
    private const val MAX_LINES = 5000
    private const val MAX_TEXT = 2000
    private const val MAX_NOTES = 8

    private val textExtensions = setOf("ks", "scn", "rpy")
    private val skipDirectories = setOf(
        ".git", "node_modules", "__pycache__", "save", "saves", "cache", "temp", "tmp",
    )
    private val renpyNoSpeaker = setOf("extend")
    private val renpySkipPrefixes = setOf(
        "voice", "play", "stop", "queue", "image", "define", "default", "scene", "show",
        "hide", "with", "transform", "style", "screen", "init", "python", "label", "jump",
        "call", "return", "menu", "if", "elif", "else", "while", "for", "renpy", "config",
        "gui", "translate", "window", "pause", "$",
    )
    private val kagAttr = Regex("""([A-Za-z_][\w]*)\s*=\s*(?:"((?:\\.|[^"\\])*)"|'((?:\\.|[^'\\])*)')""")
    private val kagTag = Regex("""\[([A-Za-z_][\w]*)([^\]]*)]""")
    private val renpySay = Regex("""^\s*(?:([A-Za-z_][\w.]*)\s+)?("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')\s*(?:#.*)?$""")
    private val renpyOld = Regex("""^\s*old\s+("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')\s*(?:#.*)?$""")
    private val renpyNew = Regex("""^\s*new\s+("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')\s*(?:#.*)?$""")

    fun extract(root: File, isCancelled: () -> Boolean = { false }): EngineTextReport {
        if (!root.isDirectory) throw IllegalArgumentException("Choose an existing game directory")
        val engine = detectedEngine(root.toPath())
        val lines = mutableListOf<EngineTextLine>()
        val notes = linkedSetOf<String>()
        var files = 0
        var skipped = 0
        var truncated = false
        fun note(value: String) { if (notes.size < MAX_NOTES) notes += value }
        fun full() = lines.size >= MAX_LINES

        val queue = ArrayDeque<Pair<Path, Int>>()
        queue.add(root.toPath() to 0)
        val seen = mutableSetOf<Path>()
        while (queue.isNotEmpty() && files < MAX_FILES && !full()) {
            if (isCancelled() || Thread.currentThread().isInterrupted) throw CancellationException("cancelled")
            val (directory, depth) = queue.removeFirst()
            if (!seen.add(directory) || seen.size > MAX_DIRECTORIES) { truncated = true; continue }
            val entries = ArrayList<Path>()
            try {
                Files.newDirectoryStream(directory).use { stream ->
                    val iterator = stream.iterator()
                    while (iterator.hasNext() && entries.size < MAX_DIRECTORY_ENTRIES) entries.add(iterator.next())
                    if (iterator.hasNext()) truncated = true
                }
            } catch (_: Exception) { skipped++; continue }
            for (entry in entries.sortedBy { it.fileName.toString() }) {
                if (isCancelled() || Thread.currentThread().isInterrupted) throw CancellationException("cancelled")
                if (files >= MAX_FILES || full()) { truncated = true; break }
                val name = entry.fileName.toString()
                if (name.startsWith(".") || name.startsWith(".uu-mcp-")) continue
                if (Files.isSymbolicLink(entry)) { skipped++; continue }
                if (Files.isDirectory(entry, NOFOLLOW_LINKS)) {
                    if (depth < MAX_DEPTH && name.lowercase(Locale.ROOT) !in skipDirectories) {
                        queue.add(entry to depth + 1)
                    } else if (depth >= MAX_DEPTH) truncated = true
                    continue
                }
                if (!Files.isRegularFile(entry, NOFOLLOW_LINKS)) continue
                val extension = name.substringAfterLast('.', "").lowercase(Locale.ROOT)
                val relative = root.toPath().relativize(entry).toString()
                val jsonCandidate = isRmmvDataJson(relative)
                if (!jsonCandidate && extension !in textExtensions) continue
                val size = try { Files.size(entry) } catch (_: Exception) { skipped++; continue }
                if (size > MAX_FILE_BYTES) { skipped++; note("LARGE_FILE"); continue }
                val bytes = try { Files.readAllBytes(entry) } catch (_: Exception) { skipped++; continue }
                if (bytes.isEmpty()) continue
                files++
                if (jsonCandidate) {
                    extractRmmv(relative, bytes, lines, ::note) { full() }
                } else {
                    val encoding = textEncodingOf(bytes)
                    if (encoding == null) { skipped++; continue }
                    val text = try { decodeTextStrict(bytes, encoding) } catch (_: Exception) { skipped++; continue }
                    if (text.isNotEmpty() && text.count { it == '\uFFFD' } * 50 > text.length) { skipped++; continue }
                    when (extension) {
                        "rpy" -> extractRenpy(relative, text, encoding, lines) { full() }
                        "ks", "scn" -> extractKag(relative, text, encoding, lines) { full() }
                    }
                }
                if (full()) { truncated = true; break }
            }
        }
        if (queue.isNotEmpty()) truncated = true
        return EngineTextReport(
            engine = engine,
            lines = lines.sortedBy { it.path },
            filesScanned = files,
            skipped = skipped,
            truncated = truncated,
            notes = notes.toList(),
        )
    }

    private fun detectedEngine(root: Path): String = try {
        val result = detectGameEngine(root)
        val matches = result.optJSONArray("matches")
        if (matches == null || matches.length() == 0) "Unknown" else matches.getJSONObject(0).optString("engine", "Unknown")
    } catch (_: Exception) { "Unknown" }

    private fun isRmmvDataJson(relative: String): Boolean {
        val name = relative.replace('\\', '/').substringAfterLast('/').lowercase(Locale.ROOT)
        return name == "system.json" || name == "commonevents.json" || name == "troops.json" ||
            Regex("""map\d+\.json""").matches(name)
    }

    private fun add(
        lines: MutableList<EngineTextLine>,
        path: String,
        line: Int,
        locator: String?,
        speaker: String?,
        text: String,
        kind: EngineTextKind,
        encoding: String?,
    ): Boolean {
        val clean = text.trim()
        if (clean.isEmpty() || clean.length > MAX_TEXT) return false
        lines += EngineTextLine(path, line, locator, speaker?.trim()?.takeIf(String::isNotEmpty), clean, kind, encoding)
        return lines.size >= MAX_LINES
    }

    private fun extractKag(path: String, text: String, encoding: String, lines: MutableList<EngineTextLine>, full: () -> Boolean) {
        var speaker: String? = null
        for ((index, raw) in text.lineSequence().withIndex()) {
            if (full()) return
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith(";") || trimmed.startsWith("*") || trimmed.startsWith("@")) continue
            val tags = kagTag.findAll(raw).toList()
            for (tag in tags) {
                val name = tag.groupValues[1].lowercase(Locale.ROOT)
                val attrs = kagAttr.findAll(tag.groupValues[2]).associate {
                    it.groupValues[1].lowercase(Locale.ROOT) to (it.groupValues[2].ifEmpty { it.groupValues[3] })
                }
                val value = attrs["text"] ?: attrs["name"] ?: attrs["label"]
                if (value != null) {
                    when (name) {
                        "name" -> { speaker = value.trim().takeIf(String::isNotEmpty); add(lines, path, index + 1, null, null, value, EngineTextKind.NAME, encoding) }
                        "text", "link", "button", "glink", "sel", "select" ->
                            add(lines, path, index + 1, null, speaker, value, EngineTextKind.DIALOGUE, encoding)
                    }
                }
            }
            val stripped = kagTag.replace(raw, " ").trim()
            if (stripped.isNotEmpty() && stripped.any(Char::isLetterOrDigit)) {
                add(lines, path, index + 1, null, speaker, stripped, EngineTextKind.DIALOGUE, encoding)
            }
        }
    }

    private fun extractRenpy(path: String, text: String, encoding: String, lines: MutableList<EngineTextLine>, full: () -> Boolean) {
        for ((index, raw) in text.lineSequence().withIndex()) {
            if (full()) return
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val old = renpyOld.matchEntire(raw)
            if (old != null) {
                add(lines, path, index + 1, "translate old", null, unquote(old.groupValues[1]), EngineTextKind.DIALOGUE, encoding)
                continue
            }
            val new = renpyNew.matchEntire(raw)
            if (new != null) {
                add(lines, path, index + 1, "translate new", null, unquote(new.groupValues[1]), EngineTextKind.EXISTING_TRANSLATION, encoding)
                continue
            }
            val match = renpySay.matchEntire(raw) ?: continue
            val who = match.groupValues[1].lowercase(Locale.ROOT)
            if (who in renpySkipPrefixes) continue
            val value = unquote(match.groupValues[2])
            val speaker = match.groupValues[1].takeIf { it.isNotEmpty() && it.lowercase(Locale.ROOT) !in renpyNoSpeaker }
            add(lines, path, index + 1, null, speaker, value, EngineTextKind.DIALOGUE, encoding)
        }
    }

    private fun unquote(value: String): String =
        if (value.length >= 2 && (value.first() == '"' || value.first() == '\'') && value.last() == value.first())
            value.substring(1, value.length - 1) else value

    private fun extractRmmv(path: String, bytes: ByteArray, lines: MutableList<EngineTextLine>, note: (String) -> Unit, full: () -> Boolean) {
        val root = try { JSONObject(String(bytes, Charsets.UTF_8)) } catch (_: Exception) {
            try { JSONArray(String(bytes, Charsets.UTF_8)) } catch (_: Exception) { note("MALFORMED_JSON"); return }
        }
        val name = path.substringAfterLast('/').lowercase(Locale.ROOT)
        if (name == "system.json") {
            val terms = (root as? JSONObject)?.optJSONObject("terms") ?: return
            fun strings(value: Any?, locator: String) {
                if (full()) return
                when (value) {
                    is String -> add(lines, path, 0, locator, null, value, EngineTextKind.DIALOGUE, "UTF-8")
                    is JSONArray -> for (i in 0 until value.length()) strings(value.opt(i), "$locator[$i]")
                    is JSONObject -> for (key in value.keys()) strings(value.opt(key), "$locator.$key")
                }
            }
            for (key in listOf("messages", "commands", "params")) strings(terms.opt(key), "terms.$key")
            return
        }
        if (root is JSONObject) {
            val events = root.optJSONObject("events") ?: return
            val ids = events.keys().asSequence().sortedWith(compareBy({ it.toIntOrNull() ?: Int.MAX_VALUE }, { it }))
            for (id in ids) {
                val pages = events.optJSONObject(id)?.optJSONArray("pages") ?: continue
                for (page in 0 until pages.length()) {
                    val list = pages.optJSONObject(page)?.optJSONArray("list") ?: continue
                    extractCommands(path, list, "event $id / page ${page + 1}", lines, full)
                }
            }
        } else if (root is JSONArray) {
            for (id in 0 until root.length()) {
                val objectAt = root.optJSONObject(id) ?: continue
                if (name == "troops.json") {
                    val pages = objectAt.optJSONArray("pages") ?: continue
                    for (page in 0 until pages.length()) {
                        val list = pages.optJSONObject(page)?.optJSONArray("list") ?: continue
                        extractCommands(path, list, "troop ${id + 1} / page ${page + 1}", lines, full)
                    }
                } else {
                    val list = objectAt.optJSONArray("list") ?: continue
                    extractCommands(path, list, "common event ${id + 1}", lines, full)
                }
            }
        }
    }

    private fun extractCommands(path: String, list: JSONArray, base: String, lines: MutableList<EngineTextLine>, full: () -> Boolean) {
        var speaker: String? = null
        for (index in 0 until list.length()) {
            if (full()) return
            val command = list.optJSONObject(index) ?: continue
            val code = command.optInt("code", -1)
            val parameters = command.optJSONArray("parameters") ?: continue
            val locator = "$base / command ${index + 1}"
            when (code) {
                101 -> speaker = (parameters.opt(4) as? String)?.trim()?.takeIf(String::isNotEmpty)
                401, 405 -> (parameters.opt(0) as? String)?.let {
                    add(lines, path, 0, locator, speaker, it, EngineTextKind.DIALOGUE, "UTF-8")
                }
                105 -> (parameters.opt(0) as? String)?.let {
                    add(lines, path, 0, locator, speaker, it, EngineTextKind.DIALOGUE, "UTF-8")
                }
                102 -> (parameters.opt(0) as? JSONArray)?.let { choices ->
                    speaker = null
                    for (choice in 0 until choices.length()) {
                        if (full()) return
                        (choices.opt(choice) as? String)?.let {
                            add(lines, path, 0, "$locator / choice ${choice + 1}", null, it, EngineTextKind.CHOICE, "UTF-8")
                        }
                    }
                }
            }
        }
    }
}
