package com.usefulunpacker.scripttext

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

internal enum class ScriptTextKind { DIALOGUE, NAME, CHOICE, UNFINISH }

internal data class ScriptTextPiece(
    val path: String,
    val line: Int,
    val locator: String?,
    val text: String,
    val kind: ScriptTextKind,
    val flags: Set<String>,
    val speaker: String?,
    val start: Int,
    val end: Int,
)

internal data class ScriptParagraphItem(
    val path: String? = null,
    val name: String? = null,
    val message: String,
    val type: String? = null,
)

internal data class ScriptExtractReport(
    val profileId: String,
    val profileName: String,
    val adapter: String,
    val driver: ScriptFileDriver,
    val filesScanned: Int,
    val skipped: Int,
    val truncated: Boolean,
    val pieces: List<ScriptTextPiece>,
    val items: List<ScriptParagraphItem>,
    val notes: List<String>,
)

internal data class ScriptExtractLimits(
    val maxFiles: Int = 400,
    val maxDirectories: Int = 800,
    val maxDepth: Int = 6,
    val maxDirectoryEntries: Int = 2000,
    val maxFileBytes: Long = 2L * 1024 * 1024,
    val maxPieces: Int = 5000,
    val maxTextLength: Int = 2000,
    val maxNotes: Int = 32,
)

internal class ScriptFormatException(message: String) : Exception(message)

internal data class ScriptDocumentUnit(
    val index: Int,
    val line: Int,
    val locator: String?,
    val charStart: Int = -1,
    val charEnd: Int = -1,
    val byteStart: Int = -1,
    val byteEnd: Int = -1,
    val jsonRawContentStart: Int = -1,
    val jsonRawContentEnd: Int = -1,
    val jsonDecoded: String? = null,
    val jsonBoundaryToRaw: IntArray? = null,
)

internal data class ScriptDocumentPiece(
    val localIndex: Int,
    val unitIndex: Int,
    val text: String,
    val flags: Set<String>,
    val start: Int,
    val end: Int,
    val prefixPos: Int = -1,
    val prefixWidth: Int = 0,
    val prefixScale: Int = 1,
    val prefixAdd: Long = 0L,
    val prefixStrict: Boolean = true,
) {
    val isName: Boolean get() = "name" in flags
    val isUnfinish: Boolean get() = "unfinish" in flags
    val type: String? get() = flags.firstOrNull { it.startsWith("type_") }?.removePrefix("type_")
}

internal data class ScriptDocumentItem(
    val name: String?,
    val namePieceIndex: Int?,
    val message: String,
    val messagePieceIndices: List<Int>,
    val type: String?,
)

internal class ScriptDocument(
    val relativePath: String,
    val sourceBytes: ByteArray,
    val encoding: String,
    val bom: ByteArray,
    val originalText: String?,
    val units: List<ScriptDocumentUnit>,
    val pieces: List<ScriptDocumentPiece>,
    val items: List<ScriptDocumentItem>,
    val notes: List<String>,
    val truncated: Boolean,
)

internal data class ScriptPieceRef(
    val docIndex: Int,
    val localIndex: Int,
    val publicPiece: ScriptTextPiece,
)

internal data class ScriptItemRef(
    val docIndex: Int,
    val name: String?,
    val namePieceIndex: Int?,
    val message: String,
    val messagePieceIndices: List<Int>,
    val type: String?,
    val path: String,
)

internal class ScriptExtraction(
    val root: File,
    val profile: ScriptProfile,
    val documents: List<ScriptDocument>,
    val pieces: List<ScriptPieceRef>,
    val items: List<ScriptItemRef>,
    val report: ScriptExtractReport,
)

internal class ScriptAdapterExtractContext(
    val profile: ScriptProfile,
    val relativePath: String,
    val bytes: ByteArray,
    val limits: ScriptExtractLimits,
    val maxPieces: Int,
    val isCancelled: () -> Boolean,
    val note: (String) -> Unit,
)

internal class ScriptAdapterCompileContext(
    val profile: ScriptProfile,
    val relativePath: String,
    val document: ScriptDocument,
    val translations: Map<Int, String>,
)

internal data class ScriptAdapterCompileResult(
    val bytes: ByteArray,
    val changedPieces: Int,
    val unchangedPieces: Int,
    val notes: List<String> = emptyList(),
)

internal interface ScriptTextAdapter {
    val id: String
    fun extract(context: ScriptAdapterExtractContext): ScriptDocument
    fun compile(context: ScriptAdapterCompileContext): ScriptAdapterCompileResult
}

internal object ScriptTextAdapters {
    private val adapters = ConcurrentHashMap<String, ScriptTextAdapter>()

    init {
        registerBuiltins()
    }

    private fun registerBuiltins() {
        register(ScriptRegexAdapter())
        register(RenPyScriptAdapter())
        register(KagScriptAdapter())
        register(RpgMakerJsonScriptAdapter())
    }

    fun register(adapter: ScriptTextAdapter) {
        adapters[adapter.id] = adapter
    }

    fun get(id: String): ScriptTextAdapter =
        adapters[id] ?: throw ScriptFormatException("Unknown script adapter: $id")

    internal fun resetForTests() {
        adapters.clear()
        registerBuiltins()
    }
}

internal data class ScriptDecodedText(
    val text: String,
    val encoding: String,
    val bom: ByteArray,
)

internal object ScriptTextCodec {
    fun decode(bytes: ByteArray, requestedEncoding: String): ScriptDecodedText {
        var encoding = normalizeEncodingForRead(requestedEncoding)
        if (encoding == "AUTO") encoding = detectBomEncodingName(bytes) ?: "UTF-8"
        var bom = ByteArray(0)
        var body = bytes
        when {
            bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() -> {
                if (encoding == "UTF-8" || encoding == "AUTO") {
                    bom = bytes.copyOfRange(0, 3)
                    body = bytes.copyOfRange(3, bytes.size)
                    if (encoding == "AUTO") encoding = "UTF-8"
                }
            }
            bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> {
                if (encoding in setOf("UTF-16LE", "UTF-16", "AUTO")) {
                    bom = bytes.copyOfRange(0, 2)
                    body = bytes.copyOfRange(2, bytes.size)
                    encoding = "UTF-16LE"
                }
            }
            bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> {
                if (encoding in setOf("UTF-16BE", "UTF-16", "AUTO")) {
                    bom = bytes.copyOfRange(0, 2)
                    body = bytes.copyOfRange(2, bytes.size)
                    encoding = "UTF-16BE"
                }
            }
        }
        val text = try {
            decodeStrict(body, scriptCharset(encoding))
        } catch (e: CharacterCodingException) {
            throw ScriptFormatException("INVALID_SOURCE_ENCODING: $encoding")
        }
        return ScriptDecodedText(text, normalizeScriptEncoding(encoding), bom)
    }

    private fun normalizeEncodingForRead(raw: String): String {
        val value = raw.trim()
        if (value.equals("auto", ignoreCase = true)) return "AUTO"
        return when (normalizeScriptEncoding(value)) {
            "UTF-16LE" -> {
                // Profile may request generic UTF-16; BOM dictates byte order.
                if (value.equals("UTF-16", ignoreCase = true) || value.equals("UTF16", ignoreCase = true)) "UTF-16" else "UTF-16LE"
            }
            "UTF-16BE" -> "UTF-16BE"
            else -> normalizeScriptEncoding(value)
        }
    }

    fun detectBomEncodingName(bytes: ByteArray): String? = when {
        bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte() -> "UTF-8"
        bytes.size >= 2 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xFE.toByte() -> "UTF-16LE"
        bytes.size >= 2 && bytes[0] == 0xFE.toByte() && bytes[1] == 0xFF.toByte() -> "UTF-16BE"
        else -> null
    }

    fun decodeStrict(bytes: ByteArray, charset: Charset): String {
        val decoder = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        return decoder.decode(ByteBuffer.wrap(bytes)).toString()
    }

    fun encodeStrict(text: String, charset: Charset): ByteArray {
        val encoder = charset.newEncoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val bb = encoder.encode(CharBuffer.wrap(text))
        return ByteArray(bb.remaining()).also { bb.get(it) }
    }

    fun encode(text: String, requestedEncoding: String, sourceBom: ByteArray): ByteArray {
        val encoding = normalizeScriptEncoding(requestedEncoding)
        val charset = when {
            encoding == "UTF-16" && sourceBom.size >= 2 && sourceBom[0] == 0xFE.toByte() && sourceBom[1] == 0xFF.toByte() -> Charsets.UTF_16BE
            else -> scriptCharset(encoding)
        }
        val body = try {
            encodeStrict(text, charset)
        } catch (_: CharacterCodingException) {
            throw ScriptFormatException("TARGET_ENCODING_UNREPRESENTABLE: $encoding")
        }
        val bom = when {
            sourceBom.size >= 3 && sourceBom[0] == 0xEF.toByte() && sourceBom[1] == 0xBB.toByte() && sourceBom[2] == 0xBF.toByte() &&
                charset == Charsets.UTF_8 -> sourceBom.copyOfRange(0, 3)
            sourceBom.size >= 2 && sourceBom[0] == 0xFF.toByte() && sourceBom[1] == 0xFE.toByte() &&
                charset == Charsets.UTF_16LE -> sourceBom.copyOfRange(0, 2)
            sourceBom.size >= 2 && sourceBom[0] == 0xFE.toByte() && sourceBom[1] == 0xFF.toByte() &&
                charset == Charsets.UTF_16BE -> sourceBom.copyOfRange(0, 2)
            sourceBom.size >= 2 && (sourceBom[0] == 0xFF.toByte() && sourceBom[1] == 0xFE.toByte() || sourceBom[0] == 0xFE.toByte() && sourceBom[1] == 0xFF.toByte()) &&
                encoding == "UTF-16" -> sourceBom.copyOfRange(0, 2)
            else -> ByteArray(0)
        }
        if (bom.isEmpty()) return body
        return ByteArray(bom.size + body.size).also {
            bom.copyInto(it)
            body.copyInto(it, bom.size)
        }
    }
}

internal fun decodeScriptSeparator(raw: String): String {
    val out = StringBuilder()
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c != '\\' || i + 1 >= raw.length) {
            out.append(c); i++; continue
        }
        i++
        when (val e = raw[i++]) {
            'r' -> out.append('\r')
            'n' -> out.append('\n')
            't' -> out.append('\t')
            '0' -> out.append('\u0000')
            '\\' -> out.append('\\')
            'x' -> {
                if (i + 1 >= raw.length) { out.append('\\').append(e); continue }
                val hex = raw.substring(i, i + 2)
                val value = hex.toIntOrNull(16)
                if (value == null) { out.append('\\').append(e); continue }
                out.append(value.toChar()); i += 2
            }
            else -> out.append('\\').append(e)
        }
    }
    return out.toString()
}

internal fun decodeScriptSeparatorBytes(raw: String): ByteArray {
    val out = ByteArrayOutputStream()
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c != '\\' || i + 1 >= raw.length) {
            val bytes = c.toString().toByteArray(Charsets.ISO_8859_1)
            out.write(bytes)
            i++
            continue
        }
        i++
        when (val e = raw[i++]) {
            'r' -> out.write('\r'.code)
            'n' -> out.write('\n'.code)
            't' -> out.write('\t'.code)
            '0' -> out.write(0)
            '\\' -> out.write('\\'.code)
            'x' -> {
                if (i + 1 >= raw.length) { out.write('\\'.code); out.write(e.code); continue }
                val value = raw.substring(i, i + 2).toIntOrNull(16)
                if (value == null) { out.write('\\'.code); out.write(e.code); continue }
                out.write(value)
                i += 2
            }
            else -> { out.write('\\'.code); out.write(e.code) }
        }
    }
    return out.toByteArray()
}

internal fun indexOfBytes(haystack: ByteArray, needle: ByteArray, from: Int): Int {
    if (needle.isEmpty()) return from
    val last = haystack.size - needle.size
    var i = from
    outer@ while (i <= last) {
        for (j in needle.indices) {
            if (haystack[i + j] != needle[j]) { i++; continue@outer }
        }
        return i
    }
    return -1
}

internal fun scriptJsonEscape(text: String): String = buildString {
    for (c in text) {
        when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\b' -> append("\\b")
            '\u000C' -> append("\\f")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 0x20) append("\\u").append(c.code.toString(16).padStart(4, '0')) else append(c)
        }
    }
}

internal fun shortScriptLocator(path: String): String =
    if (path.length <= 200) path else path.take(197) + "..."

@Suppress("unused")
internal fun String.escapeJsonForScript(): String = scriptJsonEscape(this)
