package com.usefulunpacker.scripttext

import org.json.JSONObject

internal fun scriptJsonChildPath(path: String, key: String): String =
    if (key.matches(Regex("[A-Za-z0-9_.-]{1,40}"))) "$path.$key"
    else "$path[${JSONObject.quote(key.take(60))}]"

internal class ScriptJsonStringScanner(private val text: String) {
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
            parseValue(scriptJsonChildPath(path, key))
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
