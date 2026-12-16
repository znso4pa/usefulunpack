package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import kotlin.math.log2
import kotlin.math.min

/**
 * Bounded, read-only binary probes shared by Agent, MCP and local commands.
 * Every call returns measured facts and offsets; callers decide what a pattern
 * might mean. No method writes to the target file.
 */
internal object BinaryAnalysis {
    const val MAX_READ_BYTES = 8 * 1024
    const val DEFAULT_READ_BYTES = 256
    const val MAX_ENTROPY_BLOCKS = 256
    const val MAX_ENTROPY_SCAN = 16 * 1024 * 1024
    const val MAX_STRINGS = 200
    const val MAX_STRING_SCAN = 4 * 1024 * 1024
    const val MAX_STRING_BYTES = 4096
    const val MAX_STRING_CHARS = 512
    const val MAX_STRUCT_FIELDS = 256
    const val MAX_STRUCT_DEPTH = 4
    const val MAX_STRUCT_SCHEMA_FIELDS = 128
    const val MAX_STRUCT_ARRAY_COUNT = 1024
    const val MAX_STRUCT_BYTES = 1024 * 1024
    const val DEFAULT_STRUCT_BYTES = 64 * 1024
    private const val MAX_APATE_HEADER = 4 * 1024 * 1024

    private val knownHeaders = listOf(
        byteArrayOf(0x50, 0x4B, 0x03, 0x04) to "zip",
        byteArrayOf(0x50, 0x4B, 0x05, 0x06) to "zip_empty",
        byteArrayOf(0x50, 0x4B, 0x07, 0x08) to "zip_spanned",
        byteArrayOf(0x37, 0x7A, 0xBC.toByte(), 0xAF.toByte(), 0x27, 0x1C) to "7z",
        byteArrayOf(0x52, 0x61, 0x72, 0x21, 0x1A, 0x07) to "rar",
        byteArrayOf(0x1F, 0x8B.toByte()) to "gzip",
        "BZh".toByteArray(Charsets.ISO_8859_1) to "bzip2",
        byteArrayOf(0xFD.toByte(), 0x37, 0x7A, 0x58, 0x5A, 0x00) to "xz",
        byteArrayOf(0x28, 0xB5.toByte(), 0x2F, 0xFD.toByte()) to "zstd",
        byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A) to "png",
        byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()) to "jpeg",
        "GIF87a".toByteArray(Charsets.ISO_8859_1) to "gif",
        "GIF89a".toByteArray(Charsets.ISO_8859_1) to "gif",
        "%PDF-".toByteArray(Charsets.ISO_8859_1) to "pdf",
        "OggS".toByteArray(Charsets.ISO_8859_1) to "ogg",
        "RIFF".toByteArray(Charsets.ISO_8859_1) to "riff",
        "ID3".toByteArray(Charsets.ISO_8859_1) to "mp3_id3",
        "fLaC".toByteArray(Charsets.ISO_8859_1) to "flac",
        "SQLite format 3\u0000".toByteArray(Charsets.ISO_8859_1) to "sqlite",
        byteArrayOf(0x7F, 0x45, 0x4C, 0x46) to "elf",
        "MZ".toByteArray(Charsets.ISO_8859_1) to "pe",
    )

    private fun readRange(file: File, offset: Long, length: Int): ByteArray {
        require(offset >= 0) { "offset must be non-negative" }
        require(length >= 0) { "length must be non-negative" }
        if (length == 0) return ByteArray(0)
        val out = ByteArray(length)
        RandomAccessFile(file, "r").use { raf ->
            val size = raf.length()
            if (offset > size) throw IllegalArgumentException("offset is beyond the end of the file")
            raf.seek(offset)
            var done = 0
            while (done < length) {
                val n = raf.read(out, done, length - done)
                if (n < 0) break
                done += n
            }
            if (done < length) return out.copyOf(done)
        }
        return out
    }

    private fun hex(bytes: ByteArray, limit: Int = bytes.size): String =
        bytes.copyOfRange(0, min(bytes.size, limit)).joinToString("") { "%02X".format(it.toInt() and 0xFF) }

    private fun ascii(bytes: ByteArray, limit: Int = bytes.size): String = buildString {
        for (i in 0 until min(bytes.size, limit)) {
            val b = bytes[i].toInt() and 0xFF
            append(if (b in 0x20..0x7E) b.toChar() else '.')
        }
    }

    private fun preview(bytes: ByteArray, maxHex: Int = 64): JSONObject =
        JSONObject().put("length", bytes.size).put("hex", hex(bytes, maxHex))
            .put("ascii", ascii(bytes, maxHex)).put("hexTruncated", bytes.size > maxHex)

    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean {
        if (bytes.size < prefix.size) return false
        for (i in prefix.indices) if (bytes[i] != prefix[i]) return false
        return true
    }

    private fun knownHeader(bytes: ByteArray): String? {
        if (bytes.size >= 8 && String(bytes, 4, 4, Charsets.ISO_8859_1) == "ftyp") return "mp4"
        return knownHeaders.firstOrNull { startsWith(bytes, it.first) }?.second
    }

    /** Apate-style header masking: reversed original header + 4-byte LE length at EOF. */
    private fun apateCandidate(file: File, size: Long): JSONObject? {
        if (size < 8) return null
        val lengthBytes = try { readRange(file, size - 4, 4) } catch (_: Exception) { return null }
        var maskLength = 0L
        for (i in 0 until 4) maskLength = maskLength or ((lengthBytes[i].toLong() and 0xFF) shl (8 * i))
        if (maskLength <= 0L || maskLength > size - 4L || maskLength > MAX_APATE_HEADER) return null
        val reversed = try { readRange(file, size - 4 - maskLength, maskLength.toInt()) } catch (_: Exception) { return null }
        val restored = reversed.reversedArray()
        val kind = knownHeader(restored) ?: return null
        return JSONObject()
            .put("kind", "apate_reversed_header")
            .put("status", "candidate")
            .put("maskLength", maskLength)
            .put("recognizedHeader", kind)
            .put("restoredHeaderHex", hex(restored, min(32, restored.size)))
            .put("restoredHeaderAscii", ascii(restored, min(32, restored.size)))
            .put("note", "Tail is a reversed header followed by its length; verify before restoring. This is a heuristic, not proof.")
    }

    fun inspect(file: File): JSONObject {
        val size = file.length()
        val head = readRange(file, 0, min(64, size).toInt())
        val tail = readRange(file, size - min(64, size), min(64, size).toInt())
        val out = JSONObject()
            .put("fileSize", size)
            .put("lastModifiedMs", file.lastModified())
            .put("head", preview(head, 64))
            .put("tail", preview(tail, 64))
        apateCandidate(file, size)?.let { out.put("apate", it) }
        BinaryDisassembly.inspect(file)?.let { out.put("pe", it) }
        BinaryElf.inspect(file)?.let { out.put("elf", it) }
        return out
    }

    fun read(file: File, offset: Long, length: Int): JSONObject {
        require(offset >= 0) { "offset must be non-negative" }
        require(length in 1..MAX_READ_BYTES) { "length must be 1..$MAX_READ_BYTES" }
        val size = file.length()
        require(offset <= size) { "offset is beyond the end of the file" }
        val bytes = readRange(file, offset, min(length.toLong(), size - offset).toInt())
        val next = offset + bytes.size
        return JSONObject()
            .put("offset", offset)
            .put("fileSize", size)
            .put("lastModifiedMs", file.lastModified())
            .put("length", bytes.size)
            .put("requestedLength", length)
            .put("hex", hex(bytes))
            .put("ascii", ascii(bytes))
            .put("nextOffset", next)
            .put("eof", next >= size)
    }

    fun entropy(
        file: File,
        offset: Long,
        length: Int?,
        blockSize: Int,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
        checkCancelled: () -> Unit = {},
    ): JSONObject {
        require(offset >= 0) { "offset must be non-negative" }
        require(blockSize in 64..1024 * 1024) { "blockSize must be 64..1048576" }
        val size = file.length()
        require(offset <= size) { "offset is beyond the end of the file" }
        val available = size - offset
        val requested = min((length?.toLong() ?: available).coerceAtLeast(0L), available)
        val scanBytes = min(
            requested,
            min(MAX_ENTROPY_SCAN.toLong(), blockSize.toLong() * MAX_ENTROPY_BLOCKS.toLong()),
        )
        val blocks = JSONArray()
        var scanned = 0L
        var minEntropy = Double.POSITIVE_INFINITY
        var maxEntropy = Double.NEGATIVE_INFINITY
        var sumEntropy = 0.0
        val highRanges = JSONArray()
        var openHighStart = -1L
        var openHighEnd = -1L
        var highBlocks = 0
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            val buffer = ByteArray(blockSize)
            while (scanned < scanBytes) {
                checkCancelled()
                val want = min(blockSize.toLong(), scanBytes - scanned).toInt()
                var got = 0
                while (got < want) {
                    val n = raf.read(buffer, got, want - got)
                    if (n < 0) break
                    got += n
                }
                if (got <= 0) break
                val counts = IntArray(256)
                for (i in 0 until got) counts[buffer[i].toInt() and 0xFF]++
                var unique = 0
                var entropy = 0.0
                for (count in counts) if (count > 0) {
                    unique++
                    val p = count.toDouble() / got
                    entropy -= p * log2(p)
                }
                val rounded = Math.round(entropy * 10000.0) / 10000.0
                val blockOffset = offset + scanned
                blocks.put(JSONObject()
                    .put("offset", blockOffset)
                    .put("length", got)
                    .put("entropy", rounded)
                    .put("uniqueBytes", unique))
                minEntropy = min(minEntropy, rounded)
                maxEntropy = maxOf(maxEntropy, rounded)
                sumEntropy += rounded
                if (rounded >= 7.0) {
                    highBlocks++
                    if (openHighStart < 0) openHighStart = blockOffset
                    openHighEnd = blockOffset + got
                } else if (openHighStart >= 0) {
                    highRanges.put(JSONObject().put("offset", openHighStart).put("length", openHighEnd - openHighStart))
                    openHighStart = -1
                }
                scanned += got
                onProgress(scanned, scanBytes)
            }
        }
        if (openHighStart >= 0) highRanges.put(JSONObject().put("offset", openHighStart).put("length", openHighEnd - openHighStart))
        val next = offset + scanned
        val summary = JSONObject().put("blockSize", blockSize).put("blocks", blocks.length())
        if (blocks.length() > 0) {
            summary.put("min", Math.round(minEntropy * 10000.0) / 10000.0)
                .put("max", Math.round(maxEntropy * 10000.0) / 10000.0)
                .put("mean", Math.round((sumEntropy / blocks.length()) * 10000.0) / 10000.0)
                .put("highEntropyThreshold", 7.0)
                .put("highEntropyBlocks", highBlocks)
        }
        return JSONObject()
            .put("offset", offset)
            .put("fileSize", size)
            .put("lastModifiedMs", file.lastModified())
            .put("requestedLength", requested)
            .put("scannedBytes", scanned)
            .put("nextOffset", next)
            .put("eof", next >= size)
            .put("limited", scanned < requested || next < size)
            .put("blocks", blocks)
            .put("summary", summary)
            .put("highRanges", highRanges)
            .put("note", "Entropy measures byte diversity, not encryption or compression by itself.")
    }

    fun normalizeStringEncoding(raw: String): String = when (raw.trim().lowercase()) {
        "ascii", "us-ascii" -> "ascii"
        "utf8", "utf-8" -> "utf8"
        "utf16", "utf16le", "utf-16le" -> "utf16le"
        "utf16be", "utf-16be" -> "utf16be"
        "shift_jis", "shift-jis", "sjis", "cp932", "windows-31j" -> "shift_jis"
        "gbk", "gb2312", "gb18030", "cp936" -> "gbk"
        else -> throw IllegalArgumentException("Unsupported string encoding: $raw")
    }

    private fun charsetFor(encoding: String): Charset = when (encoding) {
        "ascii" -> StandardCharsets.US_ASCII
        "utf8" -> StandardCharsets.UTF_8
        "utf16le" -> StandardCharsets.UTF_16LE
        "utf16be" -> StandardCharsets.UTF_16BE
        "shift_jis" -> Charset.forName("Shift_JIS")
        "gbk" -> Charset.forName("GBK")
        else -> error("unknown encoding")
    }

    private fun decodeStrict(data: ByteArray, start: Int, length: Int, charset: Charset): String? {
        if (length <= 0) return null
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return try {
            decoder.decode(ByteBuffer.wrap(data, start, length)).toString()
        } catch (_: CharacterCodingException) {
            null
        }
    }

    private fun isPrintable(cp: Int): Boolean = cp >= 0x20 && cp != 0x7F && !Character.isISOControl(cp) && cp != 0xFFFD

    private fun isAsciiPrintable(b: Int): Boolean = b in 0x20..0x7E

    private fun utf8Length(b: Int): Int = when {
        b and 0x80 == 0 -> 1
        b and 0xE0 == 0xC0 -> 2
        b and 0xF0 == 0xE0 -> 3
        b and 0xF8 == 0xF0 -> 4
        else -> 0
    }

    private fun utf8Step(data: ByteArray, i: Int): Int {
        val n = utf8Length(data[i].toInt() and 0xFF)
        if (n < 1 || i + n > data.size) return -1
        if (n > 1) {
            for (j in 1 until n) if (data[i + j].toInt() and 0xC0 != 0x80) return -1
        }
        val s = String(data, i, n, Charsets.UTF_8)
        if (s.isEmpty() || s.indexOf('\uFFFD') >= 0 || s.codePointCount(0, s.length) != 1) return -1
        return if (isPrintable(s.codePointAt(0))) n else -1
    }

    private fun utf16Step(data: ByteArray, i: Int, little: Boolean): Int {
        if (i + 2 > data.size) return -1
        val u = (if (little) (data[i].toInt() and 0xFF) or ((data[i + 1].toInt() and 0xFF) shl 8)
                 else ((data[i].toInt() and 0xFF) shl 8) or (data[i + 1].toInt() and 0xFF))
        if (u in 0xD800..0xDBFF) {
            if (i + 4 > data.size) return -1
            val u2 = (if (little) (data[i + 2].toInt() and 0xFF) or ((data[i + 3].toInt() and 0xFF) shl 8)
                      else ((data[i + 2].toInt() and 0xFF) shl 8) or (data[i + 3].toInt() and 0xFF))
            if (u2 !in 0xDC00..0xDFFF) return -1
            val cp = 0x10000 + ((u - 0xD800) shl 10) + (u2 - 0xDC00)
            return if (isPrintable(cp)) 4 else -1
        }
        if (u in 0xDC00..0xDFFF || u == 0xFFFE || u == 0xFFFF || !isPrintable(u)) return -1
        return 2
    }

    private fun doubleByteStep(data: ByteArray, i: Int, encoding: String): Int {
        val b = data[i].toInt() and 0xFF
        if (isAsciiPrintable(b)) return 1
        val cs = charsetFor(encoding)
        if (encoding == "shift_jis" && b in 0xA1..0xDF) {
            val s = String(data, i, 1, cs)
            return if (s.isNotEmpty() && isPrintable(s.codePointAt(0))) 1 else -1
        }
        if (i + 1 >= data.size) return -1
        val t = data[i + 1].toInt() and 0xFF
        val valid = when (encoding) {
            "shift_jis" -> (b in 0x81..0x9F || b in 0xE0..0xFC) && (t in 0x40..0xFC && t != 0x7F)
            "gbk" -> b in 0x81..0xFE && t in 0x40..0xFE && t != 0x7F
            else -> false
        }
        if (!valid) return -1
        val s = String(data, i, 2, cs)
        return if (s.length == 1 && s.indexOf('\uFFFD') < 0 && isPrintable(s.codePointAt(0))) 2 else -1
    }

    fun strings(
        file: File,
        offset: Long,
        length: Int?,
        minLength: Int,
        encodingRaw: String,
        limit: Int,
        onProgress: (done: Long, total: Long) -> Unit = { _, _ -> },
        checkCancelled: () -> Unit = {},
    ): JSONObject {
        require(offset >= 0) { "offset must be non-negative" }
        require(minLength in 1..256) { "minLength must be 1..256" }
        require(limit in 1..MAX_STRINGS) { "limit must be 1..$MAX_STRINGS" }
        val encoding = normalizeStringEncoding(encodingRaw)
        val size = file.length()
        require(offset <= size) { "offset is beyond the end of the file" }
        val available = size - offset
        val requested = min((length?.toLong() ?: available).coerceAtLeast(0L), available)
        val scanLen = min(requested, MAX_STRING_SCAN.toLong()).toInt()
        val data = readRange(file, offset, scanLen)
        val out = JSONArray()
        val cs = charsetFor(encoding)
        checkCancelled()
        var nextTick = 0
        fun tick(at: Int) {
            if (at >= nextTick) {
                checkCancelled()
                nextTick = at + 64 * 1024
                onProgress(at.toLong(), data.size.toLong())
            }
        }
        var stop = false
        var clipped = false
        var lastAcceptedEnd = offset
        var scannedEnd = offset + data.size

        fun emit(start: Int, end: Int) {
            if (stop || end <= start) return
            var useEnd = end
            if (useEnd - start > MAX_STRING_BYTES) {
                useEnd = start + MAX_STRING_BYTES
                clipped = true
                stop = true
            }
            val text = decodeStrict(data, start, useEnd - start, cs) ?: return
            if (text.codePointCount(0, text.length) < minLength) return
            if (out.length() >= limit) { stop = true; return }
            val shown = if (text.length > MAX_STRING_CHARS) {
                clipped = true
                text.substring(0, MAX_STRING_CHARS)
            } else text
            out.put(JSONObject()
                .put("offset", offset + start)
                .put("length", useEnd - start)
                .put("encoding", encoding)
                .put("text", shown))
            lastAcceptedEnd = offset + useEnd
            if (out.length() >= limit) stop = true
        }

        fun utf8ValidStep(at: Int): Int {
            val b = data[at].toInt() and 0xFF
            return if (isAsciiPrintable(b)) 1 else utf8Step(data, at)
        }
        var i = 0
        when (encoding) {
            "ascii" -> while (i < data.size && !stop) {
                tick(i)
                if (!isAsciiPrintable(data[i].toInt() and 0xFF)) { i++; continue }
                val start = i
                while (i < data.size && isAsciiPrintable(data[i].toInt() and 0xFF)) i++
                emit(start, i)
            }
            "utf8" -> while (i < data.size && !stop) {
                tick(i)
                val step = utf8ValidStep(i)
                if (step < 0) { i++; continue }
                val start = i
                while (i < data.size) {
                    tick(i)
                    val nextStep = utf8ValidStep(i)
                    if (nextStep < 0) break
                    i += nextStep
                }
                emit(start, i)
            }
            "utf16le", "utf16be" -> {
                val little = encoding == "utf16le"
                while (i < data.size && !stop) {
                    tick(i)
                    val step = utf16Step(data, i, little)
                    if (step < 0) { i += 2; continue }
                    val start = i
                    while (i < data.size) {
                        tick(i)
                        val nextStep = utf16Step(data, i, little)
                        if (nextStep < 0) break
                        i += nextStep
                    }
                    emit(start, i)
                }
            }
            "shift_jis", "gbk" -> while (i < data.size && !stop) {
                tick(i)
                val step = doubleByteStep(data, i, encoding)
                if (step < 0) { i++; continue }
                val start = i
                while (i < data.size) {
                    tick(i)
                    val nextStep = doubleByteStep(data, i, encoding)
                    if (nextStep < 0) break
                    i += nextStep
                }
                emit(start, i)
            }
        }
        onProgress(data.size.toLong(), data.size.toLong())
        val next = if (stop && out.length() > 0) lastAcceptedEnd else scannedEnd
        return JSONObject()
            .put("offset", offset)
            .put("fileSize", size)
            .put("lastModifiedMs", file.lastModified())
            .put("encoding", encoding)
            .put("requestedLength", requested)
            .put("scannedBytes", scannedEnd - offset)
            .put("nextOffset", next)
            .put("eof", next >= size)
            .put("limited", next < size)
            .put("truncated", clipped)
            .put("strings", out)
    }

    private fun intArg(value: Any?, label: String): Int? = when (value) {
        is Int -> value
        is Long -> if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else null
        is Number -> {
            val d = value.toDouble()
            if (d.isFinite() && d == Math.floor(d) && d >= Int.MIN_VALUE && d <= Int.MAX_VALUE) d.toInt() else null
        }
        else -> null
    }

    private fun longArg(value: Any?, label: String): Long? = when (value) {
        is Int -> value.toLong()
        is Long -> value
        is Number -> {
            val d = value.toDouble()
            if (d.isFinite() && d == Math.floor(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) d.toLong() else null
        }
        else -> null
    }

    fun struct(file: File, offset: Long, schema: JSONObject?, maxBytes: Int): JSONObject {
        require(offset >= 0) { "offset must be non-negative" }
        require(maxBytes in 1..MAX_STRUCT_BYTES) { "maxBytes must be 1..$MAX_STRUCT_BYTES" }
        val size = file.length()
        require(offset <= size) { "offset is beyond the end of the file" }
        val out = JSONObject().put("offset", offset).put("fileSize", size).put("lastModifiedMs", file.lastModified())
        val errors = JSONArray()
        val fields = JSONArray()
        fun addError(code: String, field: String, detail: String, at: Long? = null) {
            if (errors.length() < 32) errors.put(JSONObject().put("code", code).put("field", field)
                .put("detail", detail).apply { if (at != null) put("offset", at) })
        }
        if (schema == null) {
            addError("INVALID_SCHEMA", "", "schema object is required")
            return out.put("ok", false).put("errors", errors)
        }
        if (schema.toString().toByteArray(Charsets.UTF_8).size > 16 * 1024) {
            addError("SCHEMA_TOO_LARGE", "", "schema exceeds 16 KiB")
            return out.put("ok", false).put("errors", errors)
        }
        val schemaFields = schema.optJSONArray("fields")
        if (schemaFields == null || schemaFields.length() > MAX_STRUCT_SCHEMA_FIELDS) {
            addError("INVALID_SCHEMA", "fields", "fields must be an array of at most $MAX_STRUCT_SCHEMA_FIELDS items")
            return out.put("ok", false).put("errors", errors)
        }
        schema.optString("name").takeIf { it.isNotEmpty() }?.let { out.put("schemaName", it.take(128)) }
        val available = min(maxBytes.toLong(), size - offset).toInt()
        val data = readRange(file, offset, available)
        var cursor = 0L
        var failed = false
        var fieldCount = 0
        fun readAt(pos: Long, need: Int, fieldName: String): Boolean {
            if (need < 0) { addError("INVALID_LENGTH", fieldName, "negative length", offset + pos); failed = true; return false }
            if (pos < 0 || pos > available.toLong()) {
                addError("OUT_OF_RANGE", fieldName, "field offset is outside the requested range", offset + pos); failed = true; return false
            }
            if (pos + need > available.toLong()) {
                val code = if (offset + pos + need > size) "TRUNCATED" else "MAX_BYTES"
                addError(code, fieldName, "need $need bytes, have ${available - pos}", offset + pos)
                failed = true; return false
            }
            return true
        }
        fun addField(name: String, type: String, fieldOffset: Long, fieldSize: Long, value: JSONObject) {
            if (fields.length() >= MAX_STRUCT_FIELDS) { addError("LIMIT", name, "field output limit reached", offset + fieldOffset); failed = true; return }
            fields.put(JSONObject().put("name", name).put("type", type)
                .put("offset", offset + fieldOffset).put("size", fieldSize).apply {
                    value.keys().forEach { k -> put(k, value.get(k)) }
                })
        }
        fun parseField(field: JSONObject, prefix: String, depth: Int) {
            if (failed) return
            if (depth > MAX_STRUCT_DEPTH) { addError("LIMIT", prefix, "array nesting too deep"); failed = true; return }
            val name = prefix + field.optString("name", "field").takeIf { it.isNotEmpty() }?.take(64).orEmpty().ifEmpty { "field" }
            val type = field.optString("type").lowercase()
            if (field.has("offset")) {
                val off = longArg(field.opt("offset"), "$name.offset") ?: run { addError("INVALID_OFFSET", name, "invalid offset"); failed = true; return }
                if (off < 0 || off > available) { addError("OUT_OF_RANGE", name, "field offset is outside the requested range", offset); failed = true; return }
                cursor = off
            }
            when (type) {
                "skip" -> {
                    val len = intArg(field.opt("length"), "$name.length") ?: run { addError("INVALID_LENGTH", name, "invalid length"); failed = true; return }
                    if (len < 0 || !readAt(cursor, len, name)) return
                    val at = cursor
                    cursor += len
                    addField(name, type, at, len.toLong(), JSONObject().put("skipped", true))
                }
                "bytes" -> {
                    val len = intArg(field.opt("length"), "$name.length") ?: run { addError("INVALID_LENGTH", name, "invalid length"); failed = true; return }
                    if (len < 0 || !readAt(cursor, len, name)) return
                    val at = cursor
                    val bytes = data.copyOfRange(at.toInt(), at.toInt() + len)
                    cursor += len
                    addField(name, type, at, len.toLong(), preview(bytes, 64))
                }
                "u8", "i8", "u16le", "u16be", "i16le", "i16be", "u32le", "u32be", "i32le", "i32be",
                "u64le", "u64be", "i64le", "i64be", "f32le", "f32be", "f64le", "f64be" -> {
                    val width = when {
                        type.endsWith("8") -> 1
                        type.endsWith("16le") || type.endsWith("16be") -> 2
                        type.endsWith("32le") || type.endsWith("32be") -> 4
                        else -> 8
                    }
                    if (!readAt(cursor, width, name)) return
                    val at = cursor
                    val pos = at.toInt()
                    val little = type.endsWith("le")
                    val value = when {
                        type == "u8" -> (data[pos].toInt() and 0xFF).toLong()
                        type == "i8" -> data[pos].toLong()
                        type.startsWith("u16") -> (ByteBuffer.wrap(data, pos, 2).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).short.toLong() and 0xFFFFL)
                        type.startsWith("i16") -> ByteBuffer.wrap(data, pos, 2).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).short.toLong()
                        type.startsWith("u32") -> ByteBuffer.wrap(data, pos, 4).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).int.toLong() and 0xFFFFFFFFL
                        type.startsWith("i32") -> ByteBuffer.wrap(data, pos, 4).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).int.toLong()
                        type.startsWith("u64") -> {
                            val bits = ByteBuffer.wrap(data, pos, 8).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).long
                            if (bits >= 0) bits.toString() else BigInteger.valueOf(bits).add(BigInteger.ONE.shiftLeft(64)).toString()
                        }
                        type.startsWith("i64") -> ByteBuffer.wrap(data, pos, 8).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).long.toString()
                        type.startsWith("f32") -> {
                            val d = ByteBuffer.wrap(data, pos, 4).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).float.toDouble()
                            if (d.isFinite()) d.toString() else d.toString()
                        }
                        else -> ByteBuffer.wrap(data, pos, 8).order(if (little) ByteOrder.LITTLE_ENDIAN else ByteOrder.BIG_ENDIAN).double.toString()
                    }
                    cursor += width
                    val valueObject = JSONObject()
                    if (type.startsWith("f32") || type.startsWith("f64")) valueObject.put("value", value as String)
                    else if (type.startsWith("u64") || type.startsWith("i64")) valueObject.put("value", value as String)
                    else valueObject.put("value", value as Long)
                    addField(name, type, at, width.toLong(), valueObject)
                }
                "array" -> {
                    val count = intArg(field.opt("count"), "$name.count") ?: run { addError("INVALID_COUNT", name, "invalid count"); failed = true; return }
                    if (count !in 0..MAX_STRUCT_ARRAY_COUNT) { addError("INVALID_COUNT", name, "count must be 0..$MAX_STRUCT_ARRAY_COUNT"); failed = true; return }
                    val children = field.optJSONArray("fields") ?: run { addError("INVALID_SCHEMA", name, "array requires fields"); failed = true; return }
                    if (children.length() > 32) { addError("INVALID_SCHEMA", name, "array has too many fields"); failed = true; return }
                    val start = cursor
                    for (i in 0 until count) {
                        if (failed) break
                        for (j in 0 until children.length()) {
                            val child = children.optJSONObject(j)
                            if (child == null) {
                                addError("INVALID_SCHEMA", name, "array fields must be objects")
                                failed = true
                                break
                            }
                            parseField(child, "$name[$i].", depth + 1)
                            if (failed) break
                        }
                    }
                    if (!failed) {
                        addField(name, "array", start, cursor - start, JSONObject().put("count", count))
                    }
                }
                else -> { addError("UNKNOWN_TYPE", name, "unsupported type: $type", offset + cursor); failed = true }
            }
        }
        for (i in 0 until schemaFields.length()) {
            if (failed) break
            val field = schemaFields.optJSONObject(i)
            if (field == null) { addError("INVALID_SCHEMA", "fields[$i]", "field must be an object"); failed = true; break }
            parseField(field, "", 0)
        }
        val end = offset + cursor
        return out.put("ok", errors.length() == 0)
            .put("bytesConsumed", cursor)
            .put("nextOffset", end)
            .put("trailingBytes", maxOf(0L, size - end))
            .put("fields", fields)
            .put("errors", errors)
    }
}
