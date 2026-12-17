package com.usefulunpacker.scripttext

import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.util.concurrent.CancellationException

private enum class UnitOutcome { MATCHED, SKIPPED, NONE }

private data class GroupKeys(
    val skip: Boolean = false,
    val names: Boolean = false,
    val unfinish: Boolean = false,
    val type: String? = null,
    val preFlags: List<String> = emptyList(),
    val predelFlags: List<String> = emptyList(),
    val notFlags: List<String> = emptyList(),
    val intervalStart: String? = null,
    val intervalEnd: Boolean = false,
    val extra: List<String> = emptyList(),
)

private data class PieceCandidate(
    val unitIndex: Int,
    val text: String,
    val flags: MutableSet<String>,
    val keys: GroupKeys,
    val start: Int,
    val end: Int,
    val prefixPos: Int = -1,
    val prefixWidth: Int = 0,
    val prefixScale: Int = 1,
    val prefixAdd: Long = 0L,
    val prefixStrict: Boolean = true,
)

private class PieceBuilder(
    val unitIndex: Int,
    val text: String,
    val flags: MutableSet<String>,
    val start: Int,
    val end: Int,
    val prefixPos: Int = -1,
    val prefixWidth: Int = 0,
    val prefixScale: Int = 1,
    val prefixAdd: Long = 0L,
    val prefixStrict: Boolean = true,
) {
    fun toDocumentPiece(localIndex: Int): ScriptDocumentPiece = ScriptDocumentPiece(
        localIndex = localIndex,
        unitIndex = unitIndex,
        text = text,
        flags = flags.toSet(),
        start = start,
        end = end,
        prefixPos = prefixPos,
        prefixWidth = prefixWidth,
        prefixScale = prefixScale,
        prefixAdd = prefixAdd,
        prefixStrict = prefixStrict,
    )
}

private class RuleState(
    val profile: ScriptProfile,
    val limits: ScriptExtractLimits,
    remainingPieces: Int,
) {
    val pieces = ArrayList<PieceBuilder>()
    var lastPieceIndex: Int? = null
    var activeInterval: String? = null
    var remainingPieces: Int = remainingPieces
    var truncated: Boolean = false
    val notes = LinkedHashSet<String>()

    fun note(value: String) {
        if (notes.size < 16) notes += value
    }

    fun applyCandidate(candidate: PieceCandidate) {
        val oldLast = lastPieceIndex
        if (oldLast != null && oldLast in pieces.indices) {
            val previous = pieces[oldLast]
            for (flag in candidate.keys.preFlags) {
                if ("not_$flag" !in previous.flags) previous.flags += flag
            }
            for (flag in candidate.keys.predelFlags) {
                previous.flags -= flag
            }
            if (candidate.keys.names) previous.flags -= "unfinish"
        }
        pieces += PieceBuilder(
            unitIndex = candidate.unitIndex,
            text = candidate.text,
            flags = candidate.flags,
            start = candidate.start,
            end = candidate.end,
            prefixPos = candidate.prefixPos,
            prefixWidth = candidate.prefixWidth,
            prefixScale = candidate.prefixScale,
            prefixAdd = candidate.prefixAdd,
            prefixStrict = candidate.prefixStrict,
        )
        remainingPieces = (remainingPieces - 1).coerceAtLeast(0)
        if (remainingPieces <= 0) truncated = true
    }

    fun finishUnitPieces(lastCandidate: PieceCandidate) {
        lastPieceIndex = if ("name" in lastCandidate.flags) null else pieces.lastIndex
    }

    fun applySkip() {
        if (!profile.skipIgnoreUnfinish) {
            activeInterval = null
            lastPieceIndex?.let { index -> if (index in pieces.indices) pieces[index].flags -= "unfinish" }
        }
        if (!profile.skipIgnoreCtrl) lastPieceIndex = null
    }
}

private interface UnitPieceFactory {
    fun create(
        unitIndex: Int,
        unitText: String,
        groupStart: Int,
        groupEnd: Int,
        matchStart: Int,
        keys: GroupKeys,
        flags: MutableSet<String>,
    ): PieceCandidate?
}

internal class ScriptRegexAdapter : ScriptTextAdapter {
    override val id: String = "regex"

    override fun extract(context: ScriptAdapterExtractContext): ScriptDocument = when (context.profile.driver) {
        ScriptFileDriver.TEXT -> extractText(context)
        ScriptFileDriver.BIN -> extractBin(context)
        ScriptFileDriver.JSON -> extractJson(context)
    }

    override fun compile(context: ScriptAdapterCompileContext): ScriptAdapterCompileResult = when (context.profile.driver) {
        ScriptFileDriver.TEXT -> compileTextDocument(context)
        ScriptFileDriver.BIN -> compileBinDocument(context)
        ScriptFileDriver.JSON -> compileJsonDocument(context)
    }

    private fun extractText(context: ScriptAdapterExtractContext): ScriptDocument {
        val profile = context.profile
        val decoded = ScriptTextCodec.decode(context.bytes, profile.sourceEncoding)
        val text = decoded.text
        val ranges = splitTextRanges(text, profile)
        val state = RuleState(profile, context.limits, context.maxPieces)
        var unitIndex = 0
        for (range in ranges) {
            checkCancelled(context)
            if (unitIndex < profile.startLine) { unitIndex++; continue }
            if (state.remainingPieces <= 0) { state.truncated = true; break }
            val unitLine = unitIndex + 1
            val unitText = text.substring(range.first, range.second)
            val factory = object : UnitPieceFactory {
                override fun create(
                    unitIndex: Int,
                    unitText: String,
                    groupStart: Int,
                    groupEnd: Int,
                    matchStart: Int,
                    keys: GroupKeys,
                    flags: MutableSet<String>,
                ): PieceCandidate? {
                    if (groupEnd <= groupStart) return null
                    val pieceText = unitText.substring(groupStart, groupEnd)
                    if (pieceText.length > context.limits.maxTextLength) {
                        state.note("TEXT_LIMIT")
                        return null
                    }
                    return PieceCandidate(
                        unitIndex = unitIndex,
                        text = pieceText,
                        flags = flags,
                        keys = keys,
                        start = range.first + groupStart,
                        end = range.first + groupEnd,
                    )
                }
            }
            runRules(state, context, unitIndex, unitText, factory)
            if (state.truncated) break
            unitIndex++
        }
        val units = ranges.mapIndexed { index, range ->
            ScriptDocumentUnit(index = index, line = index + 1, locator = null, charStart = range.first, charEnd = range.second)
        }
        return buildDocument(context, decoded, text, units, state)
    }

    private fun extractBin(context: ScriptAdapterExtractContext): ScriptDocument {
        val profile = context.profile
        val sourceCharset = scriptCharset(profile.sourceEncoding)
        val bytes = context.bytes
        val ranges = splitBinRanges(bytes, profile)
        val state = RuleState(profile, context.limits, context.maxPieces)
        var unitIndex = 0
        for (range in ranges) {
            checkCancelled(context)
            if (unitIndex < profile.startLine) { unitIndex++; continue }
            if (state.remainingPieces <= 0) { state.truncated = true; break }
            val unitStart = range.first
            val unitEnd = range.second
            val pureUnit: ScriptDecodedUnit? = if (profile.pureText) {
                val unitBytes = bytes.copyOfRange(unitStart, unitEnd)
                val decoded = try {
                    ScriptTextCodec.decodeStrict(unitBytes, sourceCharset)
                } catch (_: java.nio.charset.CharacterCodingException) {
                    if (profile.ignoreDecodeError) {
                        state.note("DECODE_ERROR")
                        unitIndex++
                        continue
                    }
                    throw ScriptFormatException("INVALID_SOURCE_ENCODING: ${profile.sourceEncoding}")
                }
                ScriptDecodedUnit(decoded, charToByteBoundaries(decoded, sourceCharset, unitBytes.size))
            } else null
            val unitText = pureUnit?.text ?: String(bytes, unitStart, unitEnd - unitStart, Charsets.ISO_8859_1)
            val boundaries = pureUnit?.boundaries
            val factory = object : UnitPieceFactory {
                override fun create(
                    unitIndex: Int,
                    unitText: String,
                    groupStart: Int,
                    groupEnd: Int,
                    matchStart: Int,
                    keys: GroupKeys,
                    flags: MutableSet<String>,
                ): PieceCandidate? {
                    if (groupEnd <= groupStart) return null
                    val rawStart = unitStart + if (boundaries != null) boundaries[groupStart] else groupStart
                    var rawEnd = unitStart + if (boundaries != null) boundaries[groupEnd] else groupEnd
                    val matchByteStart = unitStart + if (boundaries != null) boundaries[matchStart] else matchStart
                    var prefixPos = -1
                    var prefixWidth = 0
                    var prefixScale = 1
                    var prefixAdd = 0L
                    var prefixStrict = true
                    val prefix = profile.lengthPrefix
                    if (prefix != null) {
                        val anchor = if (prefix.relativeToMatch) matchByteStart else rawStart
                        val pos = anchor + prefix.offset
                        if (pos < 0 || pos + prefix.width > bytes.size) {
                            throw ScriptFormatException("LENGTH_PREFIX_OUT_OF_RANGE")
                        }
                        val old = readUnsignedLE(bytes, pos, prefix.width)
                        val effective = old * prefix.scale + prefix.add
                        if (prefix.strict) {
                            if (effective < 0 || effective > Int.MAX_VALUE || rawStart + effective > unitEnd) {
                                throw ScriptFormatException("LENGTH_PREFIX_OUT_OF_RANGE")
                            }
                            rawEnd = rawStart + effective.toInt()
                        }
                        prefixPos = pos
                        prefixWidth = prefix.width
                        prefixScale = prefix.scale
                        prefixAdd = prefix.add
                        prefixStrict = prefix.strict
                    }
                    if (rawEnd <= rawStart || rawEnd > bytes.size) return null
                    var raw = bytes.copyOfRange(rawStart, rawEnd)
                    profile.compiledKeepBytes?.let { raw = applyKeepBytes(raw, it) }
                    val checkJis = profile.compiledCheckJisSingle
                    if (checkJis != null && !isValidShiftJis(raw, checkJis)) return null
                    val pieceText = try {
                        ScriptTextCodec.decodeStrict(raw, sourceCharset)
                    } catch (_: java.nio.charset.CharacterCodingException) {
                        if (profile.ignoreDecodeError) {
                            state.note("DECODE_ERROR")
                            return null
                        }
                        throw ScriptFormatException("INVALID_SOURCE_ENCODING: ${profile.sourceEncoding}")
                    }
                    if (pieceText.length > context.limits.maxTextLength) {
                        state.note("TEXT_LIMIT")
                        return null
                    }
                    return PieceCandidate(
                        unitIndex = unitIndex,
                        text = pieceText,
                        flags = flags,
                        keys = keys,
                        start = rawStart,
                        end = rawEnd,
                        prefixPos = prefixPos,
                        prefixWidth = prefixWidth,
                        prefixScale = prefixScale,
                        prefixAdd = prefixAdd,
                        prefixStrict = prefixStrict,
                    )
                }
            }
            runRules(state, context, unitIndex, unitText, factory)
            if (state.truncated) break
            unitIndex++
        }
        val units = ranges.mapIndexed { index, range ->
            ScriptDocumentUnit(index = index, line = index + 1, locator = null, byteStart = range.first, byteEnd = range.second)
        }
        val doc = buildDocument(context, ScriptDecodedText("", profile.sourceEncoding, ByteArray(0)), null, units, state)
        return doc
    }

    private data class ScriptDecodedUnit(val text: String, val boundaries: IntArray?)

    private fun extractJson(context: ScriptAdapterExtractContext): ScriptDocument {
        val profile = context.profile
        val decoded = ScriptTextCodec.decode(context.bytes, profile.sourceEncoding)
        val text = decoded.text
        val units = try {
            JsonStringScanner(text).scan()
        } catch (e: ScriptFormatException) {
            throw e
        } catch (_: Exception) {
            throw ScriptFormatException("MALFORMED_JSON")
        }
        val state = RuleState(profile, context.limits, context.maxPieces)
        var unitIndex = 0
        for (unit in units) {
            checkCancelled(context)
            if (unitIndex < profile.startLine) { unitIndex++; continue }
            if (state.remainingPieces <= 0) { state.truncated = true; break }
            val unitText = unit.jsonDecoded ?: ""
            val factory = object : UnitPieceFactory {
                override fun create(
                    unitIndex: Int,
                    unitText: String,
                    groupStart: Int,
                    groupEnd: Int,
                    matchStart: Int,
                    keys: GroupKeys,
                    flags: MutableSet<String>,
                ): PieceCandidate? {
                    if (groupEnd <= groupStart) return null
                    val pieceText = unitText.substring(groupStart, groupEnd)
                    if (pieceText.length > context.limits.maxTextLength) {
                        state.note("TEXT_LIMIT")
                        return null
                    }
                    return PieceCandidate(
                        unitIndex = unitIndex,
                        text = pieceText,
                        flags = flags,
                        keys = keys,
                        start = groupStart,
                        end = groupEnd,
                    )
                }
            }
            runRules(state, context, unitIndex, unitText, factory)
            if (state.truncated) break
            unitIndex++
        }
        return buildDocument(context, decoded, text, units, state)
    }

    private fun buildDocument(
        context: ScriptAdapterExtractContext,
        decoded: ScriptDecodedText,
        originalText: String?,
        units: List<ScriptDocumentUnit>,
        state: RuleState,
    ): ScriptDocument {
        val pieces = state.pieces.mapIndexed { index, builder -> builder.toDocumentPiece(index) }
        val items = assembleItems(pieces, context.profile.paragraphSeparator)
        val notes = state.notes.take(16)
        return ScriptDocument(
            relativePath = context.relativePath,
            sourceBytes = context.bytes,
            encoding = decoded.encoding,
            bom = decoded.bom,
            originalText = originalText,
            units = units,
            pieces = pieces,
            items = items,
            notes = notes,
            truncated = state.truncated,
        )
    }

    private fun runRules(
        state: RuleState,
        context: ScriptAdapterExtractContext,
        unitIndex: Int,
        unitText: String,
        factory: UnitPieceFactory,
    ) {
        val profile = context.profile
        for (compiled in profile.compiledRules) {
            if (context.isCancelled()) throw CancellationException("cancelled")
            val rule = compiled.rule
            if (rule.kind == ScriptRuleKind.SKIP) {
                if (compiled.regex.containsMatchIn(unitText)) {
                    state.applySkip()
                    return
                }
                continue
            }
            val candidates = ArrayList<PieceCandidate>()
            val matches = compiled.regex.findAll(unitText)
            for (match in matches) {
                if (context.isCancelled()) throw CancellationException("cancelled")
                if (state.remainingPieces <= 0) { state.truncated = true; break }
                val matchStart = match.range.first
                val groupCount = match.groupValues.size - 1
                for (groupIndex in 1..groupCount) {
                    val group = match.groups[groupIndex] ?: continue
                    val range = group.range
                    if (range.isEmpty()) continue
                    val groupName = compiled.groupNames.getOrNull(groupIndex)
                    val keys = parseGroupKeys(groupName)
                    if (keys.skip) continue
                    if (keys.intervalStart != null) state.activeInterval = keys.intervalStart
                    if (keys.intervalEnd) state.activeInterval = null
                    val flags = linkedSetOf<String>()
                    if (keys.names) flags += "name"
                    if (keys.unfinish) flags += "unfinish"
                    keys.type?.let { flags += "type_$it" }
                    for (not in keys.notFlags) flags += "not_$not"
                    for (extra in keys.extra) flags += extra
                    state.activeInterval?.let { flags += it }
                    val candidate = factory.create(
                        unitIndex, unitText, range.first, range.last + 1, matchStart, keys, flags,
                    ) ?: continue
                    if (profile.compiledPostSkip?.containsMatchIn(candidate.text) == true) continue
                    candidates += candidate
                }
            }
            if (state.truncated) return
            if (candidates.isEmpty()) continue
            candidates.sortBy { it.start }
            for (candidate in candidates) {
                if (state.remainingPieces <= 0) { state.truncated = true; return }
                state.applyCandidate(candidate)
            }
            val last = candidates.last()
            state.lastPieceIndex = if ("name" in last.flags) null else state.pieces.lastIndex
            return
        }
    }

    private fun parseGroupKeys(raw: String?): GroupKeys {
        if (raw == null) return GroupKeys()
        var key = raw.trim()
        if (key.isEmpty()) return GroupKeys()
        if (key.startsWith("skip", ignoreCase = true)) return GroupKeys(skip = true)
        key = key.trimEnd { it.isDigit() }
        val keys = if ("AND" in key) key.split("AND") else listOf(key)
        var names = false
        var unfinish = false
        var type: String? = null
        val pre = ArrayList<String>()
        val predel = ArrayList<String>()
        val not = ArrayList<String>()
        var intervalStart: String? = null
        var intervalEnd = false
        val extra = ArrayList<String>()
        for (part in keys) {
            val k = part.trim()
            if (k.isEmpty()) continue
            when {
                k == "name" -> names = true
                k == "un" || k == "unfinish" -> unfinish = true
                k.startsWith("pre_") -> pre += k.removePrefix("pre_")
                k.startsWith("predel_") -> predel += k.removePrefix("predel_")
                k.startsWith("type_") -> type = k.removePrefix("type_").ifEmpty { null }
                k.startsWith("start_") -> intervalStart = k.removePrefix("start_").ifEmpty { null }
                k.startsWith("end_") -> intervalEnd = true
                k.startsWith("not_") -> not += k.removePrefix("not_")
                k == "ignore" -> extra += "ignore"
                else -> extra += k
            }
        }
        return GroupKeys(false, names, unfinish, type, pre, predel, not, intervalStart, intervalEnd, extra)
    }

    private fun assembleItems(pieces: List<ScriptDocumentPiece>, separator: String): List<ScriptDocumentItem> {
        val items = ArrayList<ScriptDocumentItem>()
        var name: String? = null
        var nameIndex: Int? = null
        var type: String? = null
        val message = ArrayList<Int>()

        fun flush() {
            if (name == null && message.isEmpty()) return
            val messageText = message.joinToString(separator) { pieces[it].text }
            items += ScriptDocumentItem(name, nameIndex, messageText, message.toList(), type)
            name = null
            nameIndex = null
            type = null
            message.clear()
        }

        for (index in pieces.indices) {
            val piece = pieces[index]
            if (piece.isName) {
                flush()
                name = piece.text
                nameIndex = index
                type = piece.type
                continue
            }
            message += index
            if (type == null) piece.type?.let { type = it }
            if (!piece.isUnfinish) flush()
        }
        flush()
        return items
    }

    private fun checkCancelled(context: ScriptAdapterExtractContext) {
        if (context.isCancelled()) throw CancellationException("cancelled")
    }

    private fun splitTextRanges(text: String, profile: ScriptProfile): List<Pair<Int, Int>> {
        return when (profile.separatorMode) {
            ScriptSeparatorMode.LINES -> splitLineRanges(text)
            ScriptSeparatorMode.LITERAL -> {
                val sep = decodeScriptSeparator(profile.separator)
                if (sep.isEmpty()) listOf(0 to text.length)
                else findTextRanges(text, sep)
            }
            ScriptSeparatorMode.REGEX -> {
                val regex = compileScriptPattern(profile.separator).regex
                val ranges = ArrayList<Pair<Int, Int>>()
                var cursor = 0
                for (match in regex.findAll(text)) {
                    val range = match.range
                    if (range.first >= cursor) ranges += cursor to range.first
                    cursor = maxOf(cursor, range.last + 1)
                }
                if (cursor <= text.length) ranges += cursor to text.length
                ranges
            }
        }
    }

    private fun splitLineRanges(text: String): List<Pair<Int, Int>> {
        val ranges = ArrayList<Pair<Int, Int>>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\r' || c == '\n') {
                ranges += start to i
                if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                start = i + 1
            }
            i++
        }
        ranges += start to text.length
        return ranges
    }

    private fun findTextRanges(text: String, sep: String): List<Pair<Int, Int>> {
        val ranges = ArrayList<Pair<Int, Int>>()
        var cursor = 0
        while (cursor <= text.length) {
            val at = text.indexOf(sep, cursor)
            if (at < 0) { ranges += cursor to text.length; break }
            ranges += cursor to at
            cursor = at + sep.length
        }
        return ranges
    }

    private fun splitBinRanges(bytes: ByteArray, profile: ScriptProfile): List<Pair<Int, Int>> {
        return when (profile.separatorMode) {
            ScriptSeparatorMode.LINES -> {
                val ranges = ArrayList<Pair<Int, Int>>()
                var start = 0
                var i = 0
                while (i < bytes.size) {
                    val b = bytes[i].toInt() and 0xFF
                    if (b == 0x0D || b == 0x0A) {
                        ranges += start to i
                        if (b == 0x0D && i + 1 < bytes.size && (bytes[i + 1].toInt() and 0xFF) == 0x0A) i++
                        start = i + 1
                    }
                    i++
                }
                ranges += start to bytes.size
                ranges
            }
            ScriptSeparatorMode.LITERAL -> {
                val sep = decodeScriptSeparatorBytes(profile.separator)
                if (sep.isEmpty()) listOf(0 to bytes.size)
                else {
                    val ranges = ArrayList<Pair<Int, Int>>()
                    var cursor = 0
                    while (cursor <= bytes.size) {
                        val at = indexOfBytes(bytes, sep, cursor)
                        if (at < 0) { ranges += cursor to bytes.size; break }
                        ranges += cursor to at
                        cursor = at + sep.size
                    }
                    ranges
                }
            }
            ScriptSeparatorMode.REGEX -> {
                val regex = compileScriptPattern(profile.separator).regex
                val byteString = String(bytes, Charsets.ISO_8859_1)
                val ranges = ArrayList<Pair<Int, Int>>()
                var cursor = 0
                for (match in regex.findAll(byteString)) {
                    val range = match.range
                    if (range.first >= cursor) ranges += cursor to range.first
                    cursor = maxOf(cursor, range.last + 1)
                }
                if (cursor <= bytes.size) ranges += cursor to bytes.size
                ranges
            }
        }
    }

    private fun charToByteBoundaries(text: String, charset: Charset, byteLength: Int): IntArray {
        val boundaries = IntArray(text.length + 1)
        var charPos = 0
        var bytePos = 0
        boundaries[0] = 0
        while (charPos < text.length) {
            val cp = text.codePointAt(charPos)
            val count = Character.charCount(cp)
            val bytes = try {
                ScriptTextCodec.encodeStrict(String(Character.toChars(cp)), charset)
            } catch (_: java.nio.charset.CharacterCodingException) {
                throw ScriptFormatException("INVALID_SOURCE_ENCODING")
            }
            bytePos += bytes.size
            for (k in 1..count) if (charPos + k <= text.length) boundaries[charPos + k] = bytePos.coerceAtMost(byteLength)
            charPos += count
        }
        boundaries[text.length] = byteLength
        return boundaries
    }

    private fun applyKeepBytes(raw: ByteArray, regex: Regex): ByteArray {
        val text = String(raw, Charsets.ISO_8859_1)
        val out = ByteArrayOutputStream()
        var cursor = 0
        for (match in regex.findAll(text)) {
            val range = match.range
            if (range.first < cursor) continue
            if (range.first > cursor) out.write(raw, cursor, range.first - cursor)
            val matched = text.substring(range.first, range.last + 1).toByteArray(Charsets.ISO_8859_1)
            out.write(("<" + matched.joinToString("") { "%02X".format(it.toInt() and 0xFF) } + ">").toByteArray(Charsets.US_ASCII))
            cursor = range.last + 1
        }
        if (cursor < raw.size) out.write(raw, cursor, raw.size - cursor)
        return out.toByteArray()
    }

    private fun isValidShiftJis(data: ByteArray, allowSingle: Regex): Boolean {
        var pos = 0
        while (pos < data.size) {
            val b = data[pos].toInt() and 0xFF
            if (allowSingle.matches(b.toChar().toString())) { pos++; continue }
            if (pos + 1 >= data.size) return false
            val b2 = data[pos + 1].toInt() and 0xFF
            val lead = b in 0x81..0x9F || b in 0xE0..0xEF || b in 0xFA..0xFB
            val second = b2 in 0x40..0x7E || b2 in 0x80..0xFC
            if (lead && second) { pos += 2; continue }
            if (b == 0xFC && b2 in 0x40..0x4B) { pos += 2; continue }
            return false
        }
        return true
    }

    private fun readUnsignedLE(bytes: ByteArray, pos: Int, width: Int): Long {
        var value = 0L
        for (i in 0 until width) {
            value = value or ((bytes[pos + i].toLong() and 0xFF) shl (8 * i))
        }
        return value
    }

    private class JsonStringScanner(private val text: String) {
        private var pos = 0
        private val units = ArrayList<ScriptDocumentUnit>()
        private var depth = 0

        fun scan(): List<ScriptDocumentUnit> {
            skipWs()
            if (pos >= text.length) throw ScriptFormatException("MALFORMED_JSON")
            parseValue("$")
            skipWs()
            if (pos != text.length) throw ScriptFormatException("MALFORMED_JSON")
            return units
        }

        private fun parseValue(path: String) {
            skipWs()
            if (pos >= text.length) throw ScriptFormatException("MALFORMED_JSON")
            when (text[pos]) {
                '{' -> parseObject(path)
                '[' -> parseArray(path)
                '"' -> {
                    val token = parseString()
                    val safePath = shortScriptLocator(path)
                    units += ScriptDocumentUnit(
                        index = units.size,
                        line = 0,
                        locator = safePath,
                        jsonRawContentStart = token.rawContentStart,
                        jsonRawContentEnd = token.rawContentEnd,
                        jsonDecoded = token.decoded,
                        jsonBoundaryToRaw = token.boundaries,
                    )
                }
                't' -> expectLiteral("true")
                'f' -> expectLiteral("false")
                'n' -> expectLiteral("null")
                '-', in '0'..'9' -> skipNumber()
                else -> throw ScriptFormatException("MALFORMED_JSON")
            }
        }

        private fun parseObject(path: String) {
            if (++depth > 64) throw ScriptFormatException("JSON_NESTING_TOO_DEEP")
            pos++ // {
            skipWs()
            if (peek('}')) { pos++; depth--; return }
            while (true) {
                skipWs()
                if (!peek('"')) throw ScriptFormatException("MALFORMED_JSON")
                val keyToken = parseString()
                val key = keyToken.decoded
                skipWs()
                expect(':')
                val childPath = if (key.matches(Regex("[A-Za-z0-9_.-]{1,40}"))) "$path.$key"
                else "$path[${org.json.JSONObject.quote(key.take(60))}]"
                parseValue(childPath)
                skipWs()
                if (peek(',')) { pos++; continue }
                expect('}')
                depth--
                return
            }
        }

        private fun parseArray(path: String) {
            if (++depth > 64) throw ScriptFormatException("JSON_NESTING_TOO_DEEP")
            pos++ // [
            skipWs()
            if (peek(']')) { pos++; depth--; return }
            var index = 0
            while (true) {
                parseValue("$path[$index]")
                index++
                skipWs()
                if (peek(',')) { pos++; continue }
                expect(']')
                depth--
                return
            }
        }

        private data class ParsedString(val decoded: String, val rawContentStart: Int, val rawContentEnd: Int, val boundaries: IntArray)

        private fun parseString(): ParsedString {
            expect('"')
            val rawStart = pos
            val sb = StringBuilder()
            val boundaryList = ArrayList<Int>()
            boundaryList.add(pos)
            while (pos < text.length) {
                val c = text[pos++]
                when (c) {
                    '"' -> {
                        val end = pos - 1
                        val arr = IntArray(boundaryList.size) { boundaryList[it] }
                        return ParsedString(sb.toString(), rawStart, end, arr)
                    }
                    '\\' -> {
                        if (pos >= text.length) throw ScriptFormatException("MALFORMED_JSON")
                        when (val e = text[pos++]) {
                            '"' -> { sb.append('"'); boundaryList.add(pos) }
                            '\\' -> { sb.append('\\'); boundaryList.add(pos) }
                            '/' -> { sb.append('/'); boundaryList.add(pos) }
                            'b' -> { sb.append('\b'); boundaryList.add(pos) }
                            'f' -> { sb.append('\u000C'); boundaryList.add(pos) }
                            'n' -> { sb.append('\n'); boundaryList.add(pos) }
                            'r' -> { sb.append('\r'); boundaryList.add(pos) }
                            't' -> { sb.append('\t'); boundaryList.add(pos) }
                            'u' -> {
                                if (pos + 4 > text.length) throw ScriptFormatException("MALFORMED_JSON")
                                val hex = text.substring(pos, pos + 4)
                                val code = hex.toIntOrNull(16) ?: throw ScriptFormatException("MALFORMED_JSON")
                                pos += 4
                                sb.append(code.toChar())
                                boundaryList.add(pos)
                            }
                            else -> throw ScriptFormatException("MALFORMED_JSON")
                        }
                    }
                    else -> {
                        if (c.code < 0x20) throw ScriptFormatException("MALFORMED_JSON")
                        sb.append(c)
                        boundaryList.add(pos)
                    }
                }
            }
            throw ScriptFormatException("MALFORMED_JSON")
        }

        private fun skipWs() {
            while (pos < text.length && text[pos].let { it == ' ' || it == '\t' || it == '\r' || it == '\n' }) pos++
        }

        private fun peek(c: Char): Boolean = pos < text.length && text[pos] == c

        private fun expect(c: Char) {
            if (!peek(c)) throw ScriptFormatException("MALFORMED_JSON")
            pos++
        }

        private fun expectLiteral(literal: String) {
            if (!text.startsWith(literal, pos)) throw ScriptFormatException("MALFORMED_JSON")
            pos += literal.length
        }

        private fun skipNumber() {
            if (peek('-')) pos++
            if (pos >= text.length || text[pos] !in '0'..'9') throw ScriptFormatException("MALFORMED_JSON")
            if (text[pos] == '0') pos++ else while (pos < text.length && text[pos] in '0'..'9') pos++
            if (pos < text.length && text[pos] == '.') {
                pos++
                if (pos >= text.length || text[pos] !in '0'..'9') throw ScriptFormatException("MALFORMED_JSON")
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
            if (pos < text.length && (text[pos] == 'e' || text[pos] == 'E')) {
                pos++
                if (pos < text.length && (text[pos] == '+' || text[pos] == '-')) pos++
                if (pos >= text.length || text[pos] !in '0'..'9') throw ScriptFormatException("MALFORMED_JSON")
                while (pos < text.length && text[pos] in '0'..'9') pos++
            }
        }
    }
}
