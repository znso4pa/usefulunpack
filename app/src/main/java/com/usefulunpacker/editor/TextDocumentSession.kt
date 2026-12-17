package com.usefulunpacker

import java.io.File
import java.nio.charset.CharacterCodingException

internal class IdeDocumentException(val reason: String) : Exception(reason)

/**
 * One file being edited in the IDE workspace. The model owns the original bytes
 * (used for stale-source detection), the selected save encoding, undo history
 * and dirty state so the view can be rebuilt without losing edits.
 */
internal class TextDocumentSession private constructor(
    val file: File,
    originalBytes: ByteArray,
    val sourceEncoding: String,
    var outputEncoding: String,
    val bom: Boolean,
    originalText: String,
) {
    private var baselineBytes: ByteArray = originalBytes
    private var baselineText: String = originalText
    val history = EditHistory(maxSteps = 30)

    var text: String = originalText
        private set

    val isDirty: Boolean get() = text != baselineText

    init { history.pushState(originalText) }

    fun update(newText: String) {
        if (newText == text) return
        history.pushState(newText)
        text = newText
    }

    fun undo(): Boolean {
        val previous = history.undo() ?: return false
        text = previous
        return true
    }

    fun redo(): Boolean {
        val next = history.redo() ?: return false
        text = next
        return true
    }

    fun lineStarts(): List<Int> {
        val starts = ArrayList<Int>()
        starts.add(0)
        var index = 0
        while (index < text.length) {
            if (text[index] == '\n') starts.add(index + 1)
            index++
        }
        return starts
    }

    fun lineColumn(offset: Int): Pair<Int, Int> {
        val safe = offset.coerceIn(0, text.length)
        var line = 1
        var lineStart = 0
        var index = 0
        while (index < safe) {
            if (text[index] == '\n') { line++; lineStart = index + 1 }
            index++
        }
        return line to (safe - lineStart + 1)
    }

    fun lineStartOffset(line: Int): Int {
        val starts = lineStarts()
        val target = line.coerceIn(1, starts.size) - 1
        return starts[target]
    }

    fun lineCount(): Int = lineStarts().size

    fun replaceAll(query: String, replacement: String): Int {
        if (query.isEmpty()) return 0
        var count = 0
        var from = 0
        val out = StringBuilder(text.length)
        while (true) {
            val at = text.indexOf(query, from)
            if (at < 0) break
            out.append(text, from, at).append(replacement)
            from = at + query.length
            count++
        }
        if (count > 0) {
            out.append(text, from, text.length)
            update(out.toString())
        }
        return count
    }

    @Throws(CharacterCodingException::class)
    fun encode(): ByteArray = LineEditEncoding.forSnapshot(
        outputEncoding, baselineBytes, bom && detectBomEncoding(baselineBytes) == outputEncoding).encode(text)

    fun sourceUnchanged(): Boolean = try {
        file.isFile && file.readBytes().contentEquals(baselineBytes)
    } catch (_: Exception) { false }

    fun markSaved(bytes: ByteArray) {
        baselineBytes = bytes
        baselineText = text
    }

    companion object {
        const val MAX_BYTES = 2L * 1024 * 1024

        fun load(file: File, defaultEncoding: String): TextDocumentSession {
            if (!file.isFile) throw IdeDocumentException("NOT_FILE")
            if (file.length() > MAX_BYTES) throw IdeDocumentException("FILE_LIMIT")
            val data = file.readBytes()
            if (data.size > MAX_BYTES) throw IdeDocumentException("FILE_LIMIT")
            if (isTjsBytecode(data)) throw IdeDocumentException("NOT_TEXT")
            val encoding = detectBestEncoding(data)
                ?: defaultEncoding.takeIf { it in TEXT_ENCODINGS }
                ?: "UTF-8"
            val bom = hasBom(data)
            val text = decodeTextStrict(data, encoding)
            if (text.any { it == '\u0000' }) throw IdeDocumentException("NOT_TEXT")
            return TextDocumentSession(file.absoluteFile, data, encoding, encoding, bom, text)
        }
    }
}
