package com.usefulunpacker.scripttext

import java.io.ByteArrayOutputStream

internal data class ScriptTextEdit(val start: Int, val end: Int, val replacement: String)

internal fun compileTextDocument(context: ScriptAdapterCompileContext): ScriptAdapterCompileResult {
    val doc = context.document
    val profile = context.profile
    val text = doc.originalText ?: throw ScriptFormatException("MISSING_SOURCE_TEXT")
    val edits = ArrayList<ScriptTextEdit>()
    for ((local, translated) in context.translations) {
        val piece = doc.pieces.getOrNull(local) ?: throw ScriptFormatException("UNKNOWN_PIECE")
        if (piece.start < 0 || piece.end > text.length || piece.end <= piece.start) {
            throw ScriptFormatException("INVALID_PIECE_RANGE")
        }
        if (text.substring(piece.start, piece.end) != piece.text) throw ScriptFormatException("STALE_DOCUMENT")
        edits += ScriptTextEdit(piece.start, piece.end, translated)
    }
    ensureNonOverlapping(edits.map { it.start to it.end })
    val targetEncoding = normalizeScriptEncoding(profile.targetEncoding)
    if (edits.isEmpty() && doc.encoding == targetEncoding) {
        return ScriptAdapterCompileResult(doc.sourceBytes.copyOf(), 0, doc.pieces.size)
    }
    val sb = StringBuilder(text)
    for (edit in edits.sortedByDescending { it.start }) {
        sb.replace(edit.start, edit.end, edit.replacement)
    }
    val bytes = ScriptTextCodec.encode(sb.toString(), targetEncoding, doc.bom)
    return ScriptAdapterCompileResult(bytes, edits.size, doc.pieces.size - edits.size)
}

internal fun compileJsonDocument(context: ScriptAdapterCompileContext): ScriptAdapterCompileResult {
    val doc = context.document
    val profile = context.profile
    val text = doc.originalText ?: throw ScriptFormatException("MISSING_SOURCE_TEXT")
    val rawEdits = ArrayList<ScriptTextEdit>()
    for ((local, translated) in context.translations) {
        val piece = doc.pieces.getOrNull(local) ?: throw ScriptFormatException("UNKNOWN_PIECE")
        val unit = doc.units.getOrNull(piece.unitIndex) ?: throw ScriptFormatException("UNKNOWN_UNIT")
        val decoded = unit.jsonDecoded ?: throw ScriptFormatException("NOT_A_JSON_VALUE")
        val boundaries = unit.jsonBoundaryToRaw ?: throw ScriptFormatException("MISSING_JSON_MAP")
        if (piece.start < 0 || piece.end > decoded.length || piece.end <= piece.start) {
            throw ScriptFormatException("INVALID_PIECE_RANGE")
        }
        if (decoded.substring(piece.start, piece.end) != piece.text) throw ScriptFormatException("STALE_DOCUMENT")
        if (piece.start >= boundaries.size || piece.end >= boundaries.size) throw ScriptFormatException("INVALID_JSON_MAP")
        val rawStart = boundaries[piece.start]
        val rawEnd = boundaries[piece.end]
        if (rawStart < unit.jsonRawContentStart || rawEnd > unit.jsonRawContentEnd || rawEnd <= rawStart) {
            throw ScriptFormatException("INVALID_JSON_MAP")
        }
        rawEdits += ScriptTextEdit(rawStart, rawEnd, scriptJsonEscape(translated))
    }
    ensureNonOverlapping(rawEdits.map { it.start to it.end })
    val targetEncoding = normalizeScriptEncoding(profile.targetEncoding)
    if (rawEdits.isEmpty() && doc.encoding == targetEncoding) {
        return ScriptAdapterCompileResult(doc.sourceBytes.copyOf(), 0, doc.pieces.size)
    }
    val sb = StringBuilder(text)
    for (edit in rawEdits.sortedByDescending { it.start }) {
        sb.replace(edit.start, edit.end, edit.replacement)
    }
    val bytes = ScriptTextCodec.encode(sb.toString(), targetEncoding, doc.bom)
    return ScriptAdapterCompileResult(bytes, rawEdits.size, doc.pieces.size - rawEdits.size)
}

private data class ByteEdit(val start: Int, val end: Int, val newBytes: ByteArray, val localIndex: Int) {
    val delta: Int get() = newBytes.size - (end - start)
}

private data class PrefixEdit(val pos: Int, val width: Int, val value: Long)

private data class AddressPointer(
    val pointerOffset: Int,
    val width: Int,
    val bigEndian: Boolean,
    val base: Long,
    val rawValue: Long,
    val targetOffset: Long,
)

internal fun compileBinDocument(context: ScriptAdapterCompileContext): ScriptAdapterCompileResult {
    val doc = context.document
    val profile = context.profile
    val bytes = doc.sourceBytes
    val targetCharset = scriptCharset(profile.targetEncoding)
    val edits = ArrayList<ByteEdit>()
    val prefixEdits = LinkedHashMap<Int, PrefixEdit>()
    val notes = ArrayList<String>()

    for ((local, translated) in context.translations) {
        val piece = doc.pieces.getOrNull(local) ?: throw ScriptFormatException("UNKNOWN_PIECE")
        if (piece.start < 0 || piece.end > bytes.size || piece.end <= piece.start) {
            throw ScriptFormatException("INVALID_PIECE_RANGE")
        }
        if (profile.keepBytes != null) {
            val originalTokens = collectPlaceholders(piece.text)
            val translatedTokens = collectPlaceholders(translated)
            if (originalTokens.sorted() != translatedTokens.sorted()) {
                throw ScriptFormatException("PLACEHOLDER_MISMATCH")
            }
        }
        val origLength = piece.end - piece.start
        var newBytes = encodeScriptTarget(translated, targetCharset, profile, origLength, local, notes)
        var delta = newBytes.size - origLength
        if (profile.lengthPrefix != null && piece.prefixPos >= 0) {
            val prefix = profile.lengthPrefix
            val width = piece.prefixWidth
            val pos = piece.prefixPos
            if (width <= 0 || pos < 0 || pos + width > bytes.size) throw ScriptFormatException("LENGTH_PREFIX_OUT_OF_RANGE")
            val oldRaw = readUnsigned(bytes, pos, width, bigEndian = false)
            var scale = piece.prefixScale.coerceAtLeast(1)
            if (profile.lengthPolicy == ScriptLengthPolicy.VARIABLE && scale > 1 && delta % scale != 0) {
                val padCount = scale - Math.floorMod(delta, scale)
                val padded = ByteArrayOutputStream()
                padded.write(newBytes)
                repeat(padCount) { padded.write(profile.padBytes[it % profile.padBytes.size].toInt()) }
                newBytes = padded.toByteArray()
                delta = newBytes.size - origLength
            }
            val newRaw = oldRaw + delta / scale
            validateUnsigned(newRaw, width)
            val existing = prefixEdits[pos]
            if (existing != null && existing.width == width && existing.value == newRaw) {
                // Same prefix shared by identical target; keep one edit.
            } else if (existing != null) {
                throw ScriptFormatException("CONFLICTING_LENGTH_PREFIX")
            } else {
                prefixEdits[pos] = PrefixEdit(pos, width, newRaw)
            }
        }
        edits += ByteEdit(piece.start, piece.end, newBytes, local)
    }

    val sortedEdits = edits.sortedBy { it.start }
    ensureNonOverlapping(sortedEdits.map { it.start to it.end })
    for ((pos, prefix) in prefixEdits) {
        if (pos < 0 || pos + prefix.width > bytes.size) throw ScriptFormatException("LENGTH_PREFIX_OUT_OF_RANGE")
        if (sortedEdits.any { prefix.pos < it.end && prefix.pos + prefix.width > it.start }) {
            throw ScriptFormatException("PREFIX_OVERLAPS_TEXT")
        }
    }
    if (sortedEdits.isEmpty() && prefixEdits.isEmpty()) {
        // Still scan pointers? With zero deltas pointer values cannot change.
        return ScriptAdapterCompileResult(bytes.copyOf(), 0, doc.pieces.size)
    }

    val pointers = scanAddressPointers(bytes, profile)
    for (pointer in pointers) {
        if (sortedEdits.any { pointer.pointerOffset >= it.start && pointer.pointerOffset < it.end } ||
            sortedEdits.any { pointer.pointerOffset >= it.start && pointer.pointerOffset + pointer.width <= it.end } ||
            prefixEdits.values.any { pointer.pointerOffset < it.pos + it.width && pointer.pointerOffset + pointer.width > it.pos }) {
            throw ScriptFormatException("ADDRESS_POINTER_OVERLAPS_EDIT")
        }
    }

    val base = bytes.copyOf()
    for ((_, prefix) in prefixEdits) {
        writeUnsigned(base, prefix.pos, prefix.value, prefix.width, bigEndian = false)
    }

    val deltaTotal = sortedEdits.sumOf { it.delta.toLong() }
    val newSizeLong = bytes.size.toLong() + deltaTotal
    if (newSizeLong < 1 || newSizeLong > Int.MAX_VALUE) throw ScriptFormatException("OUTPUT_TOO_LARGE")
    val output = ByteArray(newSizeLong.toInt())
    var cursor = 0
    var write = 0
    for (edit in sortedEdits) {
        val copy = edit.start - cursor
        if (copy > 0) {
            base.copyInto(output, write, cursor, edit.start)
            write += copy
        }
        if (edit.newBytes.isNotEmpty()) {
            edit.newBytes.copyInto(output, write)
            write += edit.newBytes.size
        }
        cursor = edit.end
    }
    if (cursor < base.size) {
        base.copyInto(output, write, cursor, base.size)
        write += base.size - cursor
    }
    if (write != output.size) throw ScriptFormatException("OUTPUT_SIZE_MISMATCH")

    fun deltaBefore(position: Long): Long {
        var total = 0L
        for (edit in sortedEdits) {
            if (position > edit.start.toLong()) total += edit.delta.toLong()
        }
        return total
    }

    for (pointer in pointers) {
        val pointerShift = deltaBefore(pointer.pointerOffset.toLong())
        val pointerPosLong = pointer.pointerOffset.toLong() + pointerShift
        if (pointerPosLong < 0 || pointerPosLong + pointer.width > output.size.toLong()) {
            throw ScriptFormatException("ADDRESS_POINTER_OVERLAPS_EDIT")
        }
        val targetShift = deltaBefore(pointer.targetOffset)
        val newRaw = pointer.rawValue + targetShift
        validateUnsigned(newRaw, pointer.width)
        writeUnsigned(output, pointerPosLong.toInt(), newRaw, pointer.width, pointer.bigEndian)
    }
    return ScriptAdapterCompileResult(output, sortedEdits.size, doc.pieces.size - sortedEdits.size, notes.distinct())
}

private fun encodeScriptTarget(
    text: String,
    charset: java.nio.charset.Charset,
    profile: ScriptProfile,
    originalLength: Int,
    localIndex: Int,
    notes: MutableList<String>,
): ByteArray {
    val chunks = ArrayList<ByteArray>()
    var i = 0
    while (i < text.length) {
        if (profile.keepBytes != null && text[i] == '<') {
            val close = text.indexOf('>', i + 1)
            if (close > i + 1) {
                val inner = text.substring(i + 1, close)
                if (inner.isNotEmpty() && inner.length % 2 == 0 && inner.all { it in "0123456789abcdefABCDEF" } && inner.length <= 512) {
                    chunks += ByteArray(inner.length / 2) { k -> inner.substring(k * 2, k * 2 + 2).toInt(16).toByte() }
                    i = close + 1
                    continue
                }
            }
        }
        val cp = text.codePointAt(i)
        val count = Character.charCount(cp)
        val chunk = try {
            ScriptTextCodec.encodeStrict(String(Character.toChars(cp)), charset)
        } catch (_: java.nio.charset.CharacterCodingException) {
            throw ScriptFormatException("TARGET_ENCODING_UNREPRESENTABLE: ${profile.targetEncoding}")
        }
        chunks += chunk
        i += count
    }
    if (profile.lengthPolicy == ScriptLengthPolicy.VARIABLE) {
        val out = ByteArrayOutputStream()
        for (chunk in chunks) out.write(chunk)
        return out.toByteArray()
    }
    val out = ByteArrayOutputStream()
    var truncated = false
    for (chunk in chunks) {
        if (out.size() + chunk.size <= originalLength) {
            out.write(chunk)
        } else if (!profile.truncate) {
            throw ScriptFormatException("TRANSLATION_TOO_LONG")
        } else {
            truncated = true
            break
        }
    }
    if (out.size() < originalLength) {
        val pad = ByteArray(originalLength - out.size())
        for (k in pad.indices) pad[k] = profile.padBytes[k % profile.padBytes.size]
        out.write(pad)
    }
    if (truncated) notes += "TRUNCATED_PIECE:$localIndex"
    return out.toByteArray()
}

private fun collectPlaceholders(text: String): List<String> {
    val tokens = ArrayList<String>()
    var i = 0
    while (i < text.length) {
        if (text[i] != '<') { i++; continue }
        val close = text.indexOf('>', i + 1)
        if (close <= i + 1) { i++; continue }
        val inner = text.substring(i + 1, close)
        if (inner.length <= 512 && inner.length % 2 == 0 && inner.all { it in "0123456789abcdefABCDEF" }) {
            tokens += "<${inner.uppercase()}>"
            i = close + 1
        } else i++
    }
    return tokens
}

private fun scanAddressPointers(bytes: ByteArray, profile: ScriptProfile): List<AddressPointer> {
    if (profile.compiledAddressFix.isEmpty()) return emptyList()
    val byteString = String(bytes, Charsets.ISO_8859_1)
    val pointers = ArrayList<AddressPointer>()
    for (compiled in profile.compiledAddressFix) {
        for (match in compiled.regex.findAll(byteString)) {
            val group = match.groups[compiled.group] ?: continue
            val range = group.range
            if (range.isEmpty()) continue
            val width = compiled.rule.width
            if (range.last - range.first + 1 != width) throw ScriptFormatException("ADDRESS_FIX_WIDTH_MISMATCH")
            val offset = range.first
            if (pointers.any { it.pointerOffset == offset }) continue
            val raw = readUnsigned(bytes, offset, width, compiled.rule.bigEndian)
            val target = try {
                Math.addExact(compiled.rule.base, raw)
            } catch (_: ArithmeticException) { continue }
            if (target < 0 || target > bytes.size.toLong()) continue
            pointers += AddressPointer(offset, width, compiled.rule.bigEndian, compiled.rule.base, raw, target)
        }
    }
    return pointers
}

private fun ensureNonOverlapping(ranges: List<Pair<Int, Int>>) {
    val sorted = ranges.sortedBy { it.first }
    for (i in 1 until sorted.size) {
        if (sorted[i].first < sorted[i - 1].second) throw ScriptFormatException("OVERLAPPING_EDITS")
    }
}

private fun readUnsigned(bytes: ByteArray, pos: Int, width: Int, bigEndian: Boolean): Long {
    var value = 0L
    if (bigEndian) {
        for (i in 0 until width) {
            value = (value shl 8) or (bytes[pos + i].toLong() and 0xFF)
        }
    } else {
        for (i in 0 until width) {
            value = value or ((bytes[pos + i].toLong() and 0xFF) shl (8 * i))
        }
    }
    return value
}

private fun writeUnsigned(bytes: ByteArray, pos: Int, value: Long, width: Int, bigEndian: Boolean) {
    if (bigEndian) {
        for (i in 0 until width) {
            val shift = 8 * (width - 1 - i)
            bytes[pos + i] = ((value ushr shift) and 0xFF).toByte()
        }
    } else {
        for (i in 0 until width) {
            bytes[pos + i] = ((value ushr (8 * i)) and 0xFF).toByte()
        }
    }
}

private fun validateUnsigned(value: Long, width: Int) {
    if (value < 0) throw ScriptFormatException("UNSIGNED_OVERFLOW")
    if (width < 8) {
        val max = (1L shl (8 * width)) - 1L
        if (value > max) throw ScriptFormatException("UNSIGNED_OVERFLOW")
    }
}
