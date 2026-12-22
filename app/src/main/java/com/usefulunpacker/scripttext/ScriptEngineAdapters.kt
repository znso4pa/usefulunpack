package com.usefulunpacker.scripttext

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.CancellationException

/**
 * First-party engine adapters over the generic script framework. These are
 * intentionally text/syntax-preserving adapters (no VM or bytecode work):
 * Ren'Py .rpy, KAG/Tyrano .ks/.scn and RPG Maker MV/MZ data JSON.
 */

private data class EngineLineRange(val line: Int, val start: Int, val end: Int)

private fun enginePhysicalLineRanges(text: String): List<EngineLineRange> {
    val out = ArrayList<EngineLineRange>()
    var start = 0
    var line = 1
    var i = 0
    while (i < text.length) {
        val c = text[i]
        if (c == '\r' || c == '\n') {
            out += EngineLineRange(line, start, i)
            if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
            start = i + 1
            line++
        }
        i++
    }
    out += EngineLineRange(line, start, text.length)
    return out
}

private class EngineCollector(private val context: ScriptAdapterExtractContext) {
    val pieces = ArrayList<ScriptDocumentPiece>()
    val items = ArrayList<ScriptDocumentItem>()
    val notes = LinkedHashSet<String>()
    var truncated: Boolean = false
    private var added = 0

    fun note(text: String) {
        if (notes.size < 16) notes += text
    }

    fun add(
        unitIndex: Int,
        text: String,
        start: Int,
        end: Int,
        flags: Set<String> = emptySet(),
    ): Int? {
        if (text.isEmpty()) return null
        if (text.length > context.limits.maxTextLength) {
            note("TEXT_LIMIT")
            return null
        }
        if (added >= context.maxPieces) {
            truncated = true
            return null
        }
        val index = pieces.size
        pieces += ScriptDocumentPiece(
            localIndex = index,
            unitIndex = unitIndex,
            text = text,
            flags = flags,
            start = start,
            end = end,
        )
        added++
        if (added >= context.maxPieces) truncated = true
        return index
    }
}

private fun finishEngineDocument(
    context: ScriptAdapterExtractContext,
    decoded: ScriptDecodedText,
    originalText: String?,
    units: List<ScriptDocumentUnit>,
    collector: EngineCollector,
): ScriptDocument = ScriptDocument(
    relativePath = context.relativePath,
    sourceBytes = context.bytes,
    encoding = decoded.encoding,
    bom = decoded.bom,
    originalText = originalText,
    units = units,
    pieces = collector.pieces,
    items = collector.items,
    notes = collector.notes.toList(),
    truncated = collector.truncated,
)

private fun checkEngineCancelled(context: ScriptAdapterExtractContext) {
    if (context.isCancelled()) throw CancellationException("cancelled")
}

private fun ensureEngineEditsDoNotOverlap(edits: List<ScriptTextEdit>) {
    val sorted = edits.sortedBy { it.start }
    for (i in 1 until sorted.size) {
        if (sorted[i].start < sorted[i - 1].end) throw ScriptFormatException("OVERLAPPING_EDITS")
    }
}

private fun applyEngineTextEdits(
    context: ScriptAdapterCompileContext,
    replacement: (ScriptDocumentPiece, String) -> String,
): ScriptAdapterCompileResult {
    val doc = context.document
    val text = doc.originalText ?: throw ScriptFormatException("MISSING_SOURCE_TEXT")
    val edits = ArrayList<ScriptTextEdit>()
    for ((local, translated) in context.translations) {
        val piece = doc.pieces.getOrNull(local) ?: throw ScriptFormatException("UNKNOWN_PIECE")
        if (piece.start < 0 || piece.end > text.length || piece.end <= piece.start) {
            throw ScriptFormatException("INVALID_PIECE_RANGE")
        }
        if (text.substring(piece.start, piece.end) != piece.text) throw ScriptFormatException("STALE_DOCUMENT")
        edits += ScriptTextEdit(piece.start, piece.end, replacement(piece, translated))
    }
    ensureEngineEditsDoNotOverlap(edits)
    val target = normalizeScriptEncoding(context.profile.targetEncoding)
    if (edits.isEmpty() && doc.encoding == target) {
        return ScriptAdapterCompileResult(doc.sourceBytes.copyOf(), 0, doc.pieces.size)
    }
    val sb = StringBuilder(text)
    for (edit in edits.sortedByDescending { it.start }) sb.replace(edit.start, edit.end, edit.replacement)
    val bytes = ScriptTextCodec.encode(sb.toString(), target, doc.bom)
    return ScriptAdapterCompileResult(bytes, edits.size, doc.pieces.size - edits.size)
}

// ─── Ren'Py .rpy ─────────────────────────────────────────────────────

internal class RenPyScriptAdapter : ScriptTextAdapter {
    override val id: String = "renpy"

    private val skipPrefixes = setOf(
        "voice", "play", "stop", "queue", "image", "define", "default", "scene", "show",
        "hide", "with", "transform", "style", "screen", "init", "python", "label", "jump",
        "call", "return", "menu", "if", "elif", "else", "while", "for", "renpy", "config",
        "gui", "translate", "window", "pause", "old", "new", "$",
    )
    private val noSpeaker = setOf("extend")
    private val oldLine = Regex("""^\s*old\s+("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')\s*(?:#.*)?$""")
    private val newLine = Regex("""^\s*new\s+("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')\s*(?:#.*)?$""")
    private val sayLine = Regex("""^\s*(?:([A-Za-z_][\w.]*)(?:\s+[A-Za-z_][\w.]*)*\s+)?("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')(?:\s+with\s+[A-Za-z_][\w.]*)?\s*(?:#.*)?$""")
    private val choiceLine = Regex("""^\s*("(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*')\s*(?:if\s+.+?)?\s*:\s*(?:#.*)?$""")

    override fun extract(context: ScriptAdapterExtractContext): ScriptDocument {
        val decoded = ScriptTextCodec.decode(context.bytes, context.profile.sourceEncoding)
        val text = decoded.text
        val ranges = enginePhysicalLineRanges(text)
        val units = ranges.mapIndexed { index, range ->
            ScriptDocumentUnit(index = index, line = range.line, locator = null, charStart = range.start, charEnd = range.end)
        }
        val collector = EngineCollector(context)
        for (range in ranges) {
            checkEngineCancelled(context)
            if (collector.truncated) break
            val raw = text.substring(range.start, range.end)
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            if (newLine.matches(raw)) continue
            val old = oldLine.matchEntire(raw)
            if (old != null) {
                val quote = old.groups[1]!!.range
                addRenpyPiece(collector, text, range, range.start + quote.first + 1, range.start + quote.last, null, false, null)
                continue
            }
            val choice = choiceLine.matchEntire(raw)
            if (choice != null) {
                val quote = choice.groups[1]!!.range
                addRenpyPiece(collector, text, range, range.start + quote.first + 1, range.start + quote.last, null, true, "choice")
                continue
            }
            val say = sayLine.matchEntire(raw) ?: continue
            val whoRaw = say.groupValues[1]
            val whoLower = whoRaw.lowercase(Locale.ROOT)
            if (whoLower in skipPrefixes) continue
            val quote = say.groups[2]!!.range
            val speaker = whoRaw.takeIf { it.isNotEmpty() && whoLower !in noSpeaker }
            addRenpyPiece(collector, text, range, range.start + quote.first + 1, range.start + quote.last, speaker, false, null)
        }
        return finishEngineDocument(context, decoded, text, units, collector)
    }

    private fun addRenpyPiece(
        collector: EngineCollector,
        text: String,
        range: EngineLineRange,
        start: Int,
        end: Int,
        speaker: String?,
        choice: Boolean,
        type: String?,
    ) {
        if (end <= start || start < 0 || end > text.length) return
        val value = text.substring(start, end)
        val flags = LinkedHashSet<String>()
        flags += "quoted"
        if (choice) flags += "type_choice"
        val pieceIndex = collector.add(range.line - 1, value, start, end, flags) ?: return
        collector.items += ScriptDocumentItem(
            name = speaker,
            namePieceIndex = null,
            message = value,
            messagePieceIndices = listOf(pieceIndex),
            type = type,
        )
    }

    override fun compile(context: ScriptAdapterCompileContext): ScriptAdapterCompileResult =
        applyEngineTextEdits(context) { piece, translated ->
            val original = context.document.originalText ?: ""
            val quote = if (piece.start > 0 && original[piece.start - 1].let { it == '"' || it == '\'' }) {
                original[piece.start - 1]
            } else {
                '"'
            }
            escapeRenpyString(translated, quote)
        }
}

private fun escapeRenpyString(text: String, quote: Char): String = buildString {
    for (c in text) {
        when (c) {
            '\\' -> append("\\\\")
            quote -> append('\\').append(c)
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> append(c)
        }
    }
}

// ─── KAG / Tyrano .ks / .scn ─────────────────────────────────────────

private data class KagAttr(val name: String, val value: String, val start: Int, val end: Int)

private data class KagTag(val name: String, val attrs: List<KagAttr>, val start: Int, val end: Int)

private val kagTagName = Regex("^([A-Za-z_][\\w]*)")
private val kagAttrPattern = Regex("""([A-Za-z_][\w]*)\s*=\s*(?:"((?:\\.|[^"\\])*)"|'((?:\\.|[^'\\])*)')""")
private val kagTextTags = setOf("text", "link", "button", "glink", "sel", "select")
private val kagChoiceTags = setOf("button", "link", "glink", "sel", "select")

private fun scanKagTags(raw: String): List<KagTag> {
    val tags = ArrayList<KagTag>()
    var i = 0
    while (i < raw.length) {
        if (raw[i] != '[') {
            i++
            continue
        }
        var j = i + 1
        var quote: Char? = null
        while (j < raw.length) {
            val c = raw[j]
            if (quote != null) {
                if (c == '\\') {
                    j += 2
                    continue
                }
                if (c == quote) quote = null
                j++
                continue
            }
            if (c == '"' || c == '\'') {
                quote = c
                j++
                continue
            }
            if (c == ']') break
            j++
        }
        if (j >= raw.length || raw[j] != ']') {
            i++
            continue
        }
        val body = raw.substring(i + 1, j)
        val match = kagTagName.find(body)
        if (match == null) {
            i++
            continue
        }
        val tagName = match.groupValues[1]
        val restStart = match.range.last + 1
        val rest = body.substring(restStart)
        val attrs = ArrayList<KagAttr>()
        for (attrMatch in kagAttrPattern.findAll(rest)) {
            val attrName = attrMatch.groupValues[1]
            val dq = attrMatch.groups[2]
            val sq = attrMatch.groups[3]
            val valueGroup = dq ?: sq ?: continue
            val valueStart = i + 1 + restStart + valueGroup.range.first
            val valueEnd = i + 1 + restStart + valueGroup.range.last + 1
            attrs += KagAttr(attrName, raw.substring(valueStart, valueEnd), valueStart, valueEnd)
        }
        tags += KagTag(tagName, attrs, i, j + 1)
        i = j + 1
    }
    return tags
}

internal class KagScriptAdapter : ScriptTextAdapter {
    override val id: String = "kag"

    override fun extract(context: ScriptAdapterExtractContext): ScriptDocument {
        val decoded = ScriptTextCodec.decode(context.bytes, context.profile.sourceEncoding)
        val text = decoded.text
        val ranges = enginePhysicalLineRanges(text)
        val units = ranges.mapIndexed { index, range ->
            ScriptDocumentUnit(index = index, line = range.line, locator = null, charStart = range.start, charEnd = range.end)
        }
        val collector = EngineCollector(context)
        var currentName: String? = null
        var pendingNameIndex: Int? = null

        for (range in ranges) {
            checkEngineCancelled(context)
            if (collector.truncated) break
            val raw = text.substring(range.start, range.end)
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) continue
            if (trimmed.startsWith(";") || trimmed.startsWith("*") || trimmed.startsWith("@") ||
                trimmed.startsWith("#") || trimmed.startsWith("//")) continue

            val tags = scanKagTags(raw)
            for (tag in tags) {
                val tagLower = tag.name.lowercase(Locale.ROOT)
                if (tagLower == "name") {
                    val attr = tag.attrs.firstOrNull { it.name.equals("text", true) }
                        ?: tag.attrs.firstOrNull { it.name.equals("name", true) }
                        ?: tag.attrs.firstOrNull { it.name.equals("label", true) }
                        ?: continue
                    if (attr.value.isEmpty()) continue
                    val flags = linkedSetOf("quoted", "name")
                    val idx = collector.add(range.line - 1, attr.value, range.start + attr.start, range.start + attr.end, flags)
                        ?: continue
                    currentName = attr.value
                    pendingNameIndex = idx
                } else if (tagLower in kagTextTags) {
                    val attr = tag.attrs.firstOrNull { it.name.equals("text", true) }
                        ?: tag.attrs.firstOrNull { it.name.equals("label", true) }
                        ?: continue
                    if (attr.value.isEmpty()) continue
                    val isChoice = tagLower in kagChoiceTags
                    val flags = linkedSetOf("quoted")
                    if (isChoice) flags += "type_choice"
                    val idx = collector.add(range.line - 1, attr.value, range.start + attr.start, range.start + attr.end, flags)
                        ?: continue
                    collector.items += ScriptDocumentItem(
                        name = currentName,
                        namePieceIndex = pendingNameIndex,
                        message = attr.value,
                        messagePieceIndices = listOf(idx),
                        type = if (isChoice) "choice" else null,
                    )
                    pendingNameIndex = null
                }
            }
            if (collector.truncated) break

            val plainRanges = ArrayList<Pair<Int, Int>>()
            var cursor = 0
            for (tag in tags) {
                if (tag.start > cursor) plainRanges += cursor to tag.start
                cursor = maxOf(cursor, tag.end)
            }
            if (cursor < raw.length) plainRanges += cursor to raw.length
            for ((rawStart, rawEnd) in plainRanges) {
                var start = rawStart
                var end = rawEnd
                while (start < end && raw[start].isWhitespace()) start++
                while (end > start && raw[end - 1].isWhitespace()) end--
                if (end <= start) continue
                val segment = raw.substring(start, end)
                if (segment.none { it.isLetterOrDigit() }) continue
                val idx = collector.add(range.line - 1, segment, range.start + start, range.start + end)
                    ?: break
                collector.items += ScriptDocumentItem(
                    name = currentName,
                    namePieceIndex = pendingNameIndex,
                    message = segment,
                    messagePieceIndices = listOf(idx),
                    type = null,
                )
                pendingNameIndex = null
            }
        }
        return finishEngineDocument(context, decoded, text, units, collector)
    }

    override fun compile(context: ScriptAdapterCompileContext): ScriptAdapterCompileResult =
        applyEngineTextEdits(context) { piece, translated ->
            if (translated.contains('\n') || translated.contains('\r')) {
                throw ScriptFormatException("NEWLINE_NOT_ALLOWED")
            }
            val original = context.document.originalText ?: ""
            if ("quoted" in piece.flags) {
                val quote = if (piece.start > 0 && original[piece.start - 1].let { it == '"' || it == '\'' }) {
                    original[piece.start - 1]
                } else {
                    '"'
                }
                escapeKagAttribute(translated, quote)
            } else {
                translated
            }
        }
}

private fun escapeKagAttribute(text: String, quote: Char): String = buildString {
    for (c in text) {
        when (c) {
            '\\' -> append("\\\\")
            quote -> append('\\').append(c)
            else -> append(c)
        }
    }
}

// ─── RPG Maker MV/MZ data JSON ───────────────────────────────────────

internal class RpgMakerJsonScriptAdapter : ScriptTextAdapter {
    override val id: String = "rpgmaker-json"

    private fun isSupported(relativePath: String): Boolean {
        val normalized = relativePath.replace('\\', '/').lowercase(Locale.ROOT)
        val base = normalized.substringAfterLast('/')
        val known = base == "system.json" || base == "commonevents.json" || base == "troops.json" ||
            Regex("map\\d+\\.json").matches(base)
        if (!known) return false
        val dir = normalized.substringBeforeLast('/', "")
        return dir.isEmpty() || dir == "data" || dir.endsWith("/data")
    }

    override fun extract(context: ScriptAdapterExtractContext): ScriptDocument {
        val decoded = ScriptTextCodec.decode(context.bytes, context.profile.sourceEncoding)
        val text = decoded.text
        if (!isSupported(context.relativePath)) {
            return finishEngineDocument(context, decoded, null, emptyList(), EngineCollector(context).also { it.note("UNSUPPORTED_JSON_FILE") })
        }
        val units = try {
            ScriptJsonStringScanner(text).scan()
        } catch (e: ScriptFormatException) {
            throw e
        } catch (_: Exception) {
            throw ScriptFormatException("MALFORMED_JSON")
        }
        val byLocator = HashMap<String, ScriptDocumentUnit>(units.size * 2 + 1)
        for (unit in units) {
            val locator = unit.locator ?: continue
            byLocator[locator] = unit
        }
        val collector = EngineCollector(context)
        val root: Any = try {
            if (text.trimStart().startsWith("[")) JSONArray(text) else JSONObject(text)
        } catch (_: Exception) {
            throw ScriptFormatException("MALFORMED_JSON")
        }
        val base = context.relativePath.replace('\\', '/').substringAfterLast('/').lowercase(Locale.ROOT)
        when {
            root is JSONObject && base == "system.json" -> {
                val terms = root.optJSONObject("terms")
                if (terms != null) {
                    for (key in listOf("messages", "commands", "params")) {
                        if (collector.truncated) break
                        val value = terms.opt(key) ?: continue
                        walkTerms(value, scriptJsonChildPath("$.terms", key), byLocator, collector, context)
                    }
                }
            }
            root is JSONObject -> {
                val events = root.optJSONObject("events")
                if (events != null) processEvents(events, byLocator, collector, context)
            }
            root is JSONArray && base == "troops.json" -> processTroops(root, byLocator, collector, context)
            root is JSONArray && base == "commonevents.json" -> processCommonEvents(root, byLocator, collector, context)
        }
        return finishEngineDocument(context, decoded, text, units, collector)
    }

    private fun addAt(
        path: String,
        flags: Set<String>,
        byLocator: Map<String, ScriptDocumentUnit>,
        collector: EngineCollector,
    ): Pair<Int, String>? {
        val unit = byLocator[path] ?: return null
        val value = unit.jsonDecoded ?: return null
        if (value.isEmpty()) return null
        val index = collector.add(unit.index, value, 0, value.length, flags) ?: return null
        return index to value
    }

    private fun walkTerms(
        value: Any?,
        path: String,
        byLocator: Map<String, ScriptDocumentUnit>,
        collector: EngineCollector,
        context: ScriptAdapterExtractContext,
    ) {
        if (collector.truncated) return
        checkEngineCancelled(context)
        when (value) {
            is String -> {
                val added = addAt(path, emptySet(), byLocator, collector) ?: return
                collector.items += ScriptDocumentItem(null, null, added.second, listOf(added.first), null)
            }
            is JSONObject -> {
                for (key in value.keys().asSequence().toList().sorted()) {
                    if (collector.truncated) return
                    walkTerms(value.opt(key), scriptJsonChildPath(path, key), byLocator, collector, context)
                }
            }
            is JSONArray -> {
                for (index in 0 until value.length()) {
                    if (collector.truncated) return
                    walkTerms(value.opt(index), "$path[$index]", byLocator, collector, context)
                }
            }
        }
    }

    private fun processEvents(
        events: JSONObject,
        byLocator: Map<String, ScriptDocumentUnit>,
        collector: EngineCollector,
        context: ScriptAdapterExtractContext,
    ) {
        val ids = events.keys().asSequence().toList()
            .sortedWith(compareBy({ it.toIntOrNull() ?: Int.MAX_VALUE }, { it }))
        for (id in ids) {
            if (collector.truncated) return
            val event = events.optJSONObject(id) ?: continue
            val pages = event.optJSONArray("pages") ?: continue
            val eventPath = scriptJsonChildPath("$.events", id)
            val pagesPath = scriptJsonChildPath(eventPath, "pages")
            for (pageIndex in 0 until pages.length()) {
                if (collector.truncated) return
                val page = pages.optJSONObject(pageIndex) ?: continue
                val list = page.optJSONArray("list") ?: continue
                val listPath = scriptJsonChildPath("$pagesPath[$pageIndex]", "list")
                processCommands(list, listPath, byLocator, collector, context)
            }
        }
    }

    private fun processTroops(
        root: JSONArray,
        byLocator: Map<String, ScriptDocumentUnit>,
        collector: EngineCollector,
        context: ScriptAdapterExtractContext,
    ) {
        for (index in 0 until root.length()) {
            if (collector.truncated) return
            val troop = root.optJSONObject(index) ?: continue
            val pages = troop.optJSONArray("pages") ?: continue
            for (pageIndex in 0 until pages.length()) {
                if (collector.truncated) return
                val page = pages.optJSONObject(pageIndex) ?: continue
                val list = page.optJSONArray("list") ?: continue
                processCommands(list, "$[$index].pages[$pageIndex].list", byLocator, collector, context)
            }
        }
    }

    private fun processCommonEvents(
        root: JSONArray,
        byLocator: Map<String, ScriptDocumentUnit>,
        collector: EngineCollector,
        context: ScriptAdapterExtractContext,
    ) {
        for (index in 0 until root.length()) {
            if (collector.truncated) return
            val event = root.optJSONObject(index) ?: continue
            val list = event.optJSONArray("list") ?: continue
            processCommands(list, "$[$index].list", byLocator, collector, context)
        }
    }

    private fun processCommands(
        list: JSONArray,
        listPath: String,
        byLocator: Map<String, ScriptDocumentUnit>,
        collector: EngineCollector,
        context: ScriptAdapterExtractContext,
    ) {
        var currentName: String? = null
        var pendingNameIndex: Int? = null
        for (index in 0 until list.length()) {
            if (collector.truncated) return
            checkEngineCancelled(context)
            val command = list.optJSONObject(index) ?: continue
            val code = command.optInt("code", -1)
            val params = command.optJSONArray("parameters") ?: continue
            val paramsPath = "$listPath[$index].parameters"
            when (code) {
                101 -> {
                    val value = (params.opt(4) as? String)?.trim().orEmpty()
                    currentName = value.takeIf { it.isNotEmpty() }
                    pendingNameIndex = null
                    if (value.isNotEmpty()) {
                        val added = addAt("$paramsPath[4]", setOf("name"), byLocator, collector) ?: continue
                        pendingNameIndex = added.first
                    }
                }
                401 -> {
                    val added = addAt("$paramsPath[0]", emptySet(), byLocator, collector) ?: continue
                    collector.items += ScriptDocumentItem(
                        name = currentName,
                        namePieceIndex = pendingNameIndex,
                        message = added.second,
                        messagePieceIndices = listOf(added.first),
                        type = null,
                    )
                    pendingNameIndex = null
                }
                405 -> {
                    val added = addAt("$paramsPath[0]", emptySet(), byLocator, collector) ?: continue
                    currentName = null
                    pendingNameIndex = null
                    collector.items += ScriptDocumentItem(null, null, added.second, listOf(added.first), null)
                }
                102 -> {
                    val choices = params.optJSONArray(0) ?: continue
                    currentName = null
                    pendingNameIndex = null
                    for (choiceIndex in 0 until choices.length()) {
                        if (collector.truncated) return
                        val added = addAt("$paramsPath[0][$choiceIndex]", setOf("type_choice"), byLocator, collector) ?: continue
                        collector.items += ScriptDocumentItem(
                            name = null,
                            namePieceIndex = null,
                            message = added.second,
                            messagePieceIndices = listOf(added.first),
                            type = "choice",
                        )
                    }
                }
            }
        }
    }

    override fun compile(context: ScriptAdapterCompileContext): ScriptAdapterCompileResult {
        val doc = context.document
        val text = doc.originalText
        if (text == null) {
            // Unsupported JSON scanned by a broad profile is copied through untouched.
            return ScriptAdapterCompileResult(doc.sourceBytes.copyOf(), 0, doc.pieces.size)
        }
        val edits = ArrayList<ScriptTextEdit>()
        for ((local, translated) in context.translations) {
            val piece = doc.pieces.getOrNull(local) ?: throw ScriptFormatException("UNKNOWN_PIECE")
            val unit = doc.units.getOrNull(piece.unitIndex) ?: throw ScriptFormatException("UNKNOWN_UNIT")
            val decoded = unit.jsonDecoded ?: throw ScriptFormatException("NOT_A_JSON_VALUE")
            if (decoded != piece.text) throw ScriptFormatException("STALE_DOCUMENT")
            val start = unit.jsonRawContentStart
            val end = unit.jsonRawContentEnd
            if (start < 0 || end < start || end > text.length) throw ScriptFormatException("INVALID_JSON_MAP")
            edits += ScriptTextEdit(start, end, scriptJsonEscape(translated))
        }
        ensureEngineEditsDoNotOverlap(edits)
        val target = normalizeScriptEncoding(context.profile.targetEncoding)
        if (edits.isEmpty() && doc.encoding == target) {
            return ScriptAdapterCompileResult(doc.sourceBytes.copyOf(), 0, doc.pieces.size)
        }
        val sb = StringBuilder(text)
        for (edit in edits.sortedByDescending { it.start }) sb.replace(edit.start, edit.end, edit.replacement)
        val bytes = ScriptTextCodec.encode(sb.toString(), target, doc.bom)
        return ScriptAdapterCompileResult(bytes, edits.size, doc.pieces.size - edits.size)
    }
}
