package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener

/** A deliberately small JSON path selector for UUT loops: keys and [indexes], no filters or expressions. */
internal sealed class JsonPathResult {
    class Value(val text: String) : JsonPathResult()
    class Missing(val path: String) : JsonPathResult()
    class Invalid(val reason: String) : JsonPathResult()
}

internal object JsonPath {
    fun extract(input: String, path: String): JsonPathResult {
        val root = try {
            val tokener = JSONTokener(input)
            val value = tokener.nextValue()
            if (tokener.nextClean() != '\u0000') return JsonPathResult.Invalid("trailing text")
            value
        } catch (e: JSONException) {
            return JsonPathResult.Invalid(e.message ?: "invalid JSON")
        } catch (_: Exception) {
            return JsonPathResult.Invalid("invalid JSON")
        }
        val tokens = try { parsePath(path) } catch (e: IllegalArgumentException) {
            return JsonPathResult.Invalid(e.message ?: "invalid path")
        }
        var current: Any? = root
        for (token in tokens) {
            current = when (token) {
                is Int -> {
                    if (current !is JSONArray || token !in 0 until current.length()) {
                        return JsonPathResult.Missing(path)
                    }
                    current.opt(token)
                }
                is String -> {
                    if (current is JSONObject) {
                        if (!current.has(token)) return JsonPathResult.Missing(path)
                        current.opt(token)
                    } else if (current is JSONArray && token.toIntOrNull() != null) {
                        val index = token.toInt()
                        if (index !in 0 until current.length()) return JsonPathResult.Missing(path)
                        current.opt(index)
                    } else return JsonPathResult.Missing(path)
                }
                else -> return JsonPathResult.Missing(path)
            }
        }
        return JsonPathResult.Value(render(current))
    }

    private fun parsePath(raw: String): List<Any> {
        var p = raw.trim()
        if (p.startsWith("$")) p = p.substring(1)
        if (p.startsWith(".")) p = p.substring(1)
        if (p.isEmpty()) return emptyList()
        val out = ArrayList<Any>()
        var i = 0
        while (i < p.length) {
            when (p[i]) {
                '.' -> {
                    i++
                    if (i >= p.length || p[i] == '.' || p[i] == '[') throw IllegalArgumentException("empty path segment")
                }
                '[' -> {
                    val close = p.indexOf(']', i + 1)
                    if (close < 0) throw IllegalArgumentException("missing ]")
                    val index = p.substring(i + 1, close).toIntOrNull()
                        ?: throw IllegalArgumentException("array index must be an integer")
                    if (index < 0) throw IllegalArgumentException("negative array index")
                    out.add(index)
                    i = close + 1
                    if (i < p.length && p[i] != '.' && p[i] != '[') throw IllegalArgumentException("expected . or [")
                }
                else -> {
                    val start = i
                    while (i < p.length && p[i] != '.' && p[i] != '[') {
                        if (p[i].isISOControl()) throw IllegalArgumentException("control character in path")
                        i++
                    }
                    val key = p.substring(start, i)
                    if (key.isEmpty()) throw IllegalArgumentException("empty path segment")
                    out.add(key)
                }
            }
        }
        if (p.endsWith('.') || p.endsWith("[")) throw IllegalArgumentException("incomplete path")
        return out
    }

    private fun render(value: Any?): String = when (value) {
        null, JSONObject.NULL -> "null"
        is String -> value
        is JSONObject, is JSONArray -> value.toString()
        else -> value.toString()
    }
}
