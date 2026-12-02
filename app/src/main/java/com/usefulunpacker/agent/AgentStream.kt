package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.CodingErrorAction
import java.util.UUID

/** Local presentation only: never enters the model's message history. */
internal data class AgentStreamText(val id: String, val reasoning: Boolean, val text: String,
    val incomplete: Boolean = true, val truncated: Boolean = false) {
    fun json() = JSONArray().put(id).put(reasoning).put(text.take(8192)).put(incomplete).put(truncated)
    companion object {
        fun read(j: JSONArray): AgentStreamText {
            val id=j.getString(0);require(id.length in 1..64)
            return AgentStreamText(id,j.getBoolean(1),j.getString(2).take(8192).dropLastWhile(Char::isHighSurrogate),j.getBoolean(3),j.optBoolean(4))
        }
    }
}

/** One HTTP reply. No reconnect, tool execution, file access or provider-specific reasoning switches. */
internal class AgentChatStream(private val request: AgentRequest, private val secrets: List<String> = emptyList(),
    private val onText: (AgentStreamText) -> Unit = {}, private val progress: () -> Unit = {}) {
    private data class Segment(val id: String, val reasoning: Boolean, val raw: StringBuilder = StringBuilder())
    private val segments = mutableListOf<Segment>()
    private val scope = UUID.randomUUID().toString().replace("-", "")
    private val calls = sortedMapOf<Int, JSONObject>()
    private var usage: Any? = null
    private var finish: String? = null
    private var lastEmit = 0L
    private var payloadChars = 0
    private var completed = false

    private fun invalid(code: String): Nothing = throw AgentClientException("model_stream_format", FailureCode.INVALID_RESULT, code)

    fun read(input: InputStream): JSONObject {
        val decoder = Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        val reader = InputStreamReader(input, decoder)
        val line = StringBuilder(); val event = StringBuilder()
        var skipLf = false; var first = true; var wireChars = 0; var events = 0
        fun dispatch(): Boolean {
            if (event.isEmpty()) return false
            if (++events > 65536) invalid("STREAM_EVENT_LIMIT")
            val data = event.toString().removeSuffix("\n"); event.setLength(0)
            if (data == "[DONE]") {
                if (finish == null) invalid("STREAM_MISSING_FINISH")
                for(kind in listOf(false,true)) if(!validAgentUnicode(segments.filter {it.reasoning==kind}.joinToString("") {it.raw.toString()})) invalid("STREAM_INVALID_UTF16")
                completed = true; emit(finish in listOf("stop", "tool_calls"), force = true)
                return true
            }
            val chunk = try { JSONObject(data) } catch (_: org.json.JSONException) { invalid("STREAM_INVALID_JSON") }
            if (!chunk.isNull("error")) invalid("STREAM_PROVIDER_ERROR")
            val choices = chunk.optJSONArray("choices") ?: invalid("STREAM_INVALID_CHOICES")
            if (choices.length() > 1) invalid("STREAM_MULTIPLE_CHOICES")
            val value = chunk.opt("usage")
            fun acceptUsage() { if (value != null && value !== JSONObject.NULL) {
                if (finish == null || usage != null || value !is JSONObject) invalid("STREAM_INVALID_USAGE")
                usage = value
            } }
            if (choices.length() == 0) { if (value == null || value === JSONObject.NULL) invalid("STREAM_EMPTY_EVENT"); acceptUsage(); progress(); return false }
            if (finish != null) invalid("STREAM_AFTER_FINISH")
            val choice = choices.getJSONObject(0)
            if (choice.optInt("index", -1) != 0) invalid("STREAM_INVALID_INDEX")
            val delta = choice.optJSONObject("delta") ?: invalid("STREAM_INVALID_DELTA")
            if (delta.has("function_call") || (!delta.isNull("refusal") && delta.has("refusal"))) invalid("STREAM_UNSUPPORTED_DELTA")
            for (key in listOf("reasoning_content", "content")) {
                val text = delta.opt(key)
                if (text != null && text !== JSONObject.NULL) {
                    if (text !is String) invalid("STREAM_INVALID_TEXT")
                    if (text.isNotEmpty()) append(key == "reasoning_content", text)
                }
            }
            delta.opt("tool_calls")?.takeUnless { it === JSONObject.NULL }?.let { raw ->
                val list = raw as? JSONArray ?: invalid("STREAM_INVALID_TOOLS")
                for (i in 0 until list.length()) {
                    val part = list.getJSONObject(i); val index = part.optInt("index", -1)
                    if (index !in 0..3) invalid("STREAM_TOOL_LIMIT")
                    val target = calls.getOrPut(index) { JSONObject().put("function", JSONObject()) }
                    for (key in listOf("id", "type")) part.opt(key)?.takeUnless { it === JSONObject.NULL }?.let {
                        if (it !is String || target.has(key) && target.getString(key) != it) invalid("STREAM_TOOL_ID_CHANGED")
                        target.put(key, it)
                    }
                    part.opt("function")?.takeUnless { it === JSONObject.NULL }?.let {
                        val function = it as? JSONObject ?: invalid("STREAM_INVALID_FUNCTION")
                        for (key in listOf("name", "arguments")) function.opt(key)?.takeUnless { it === JSONObject.NULL }?.let { fragment ->
                            if (fragment !is String) invalid("STREAM_INVALID_ARGUMENTS")
                            payloadChars += fragment.length
                            if (payloadChars > 512 * 1024) invalid("STREAM_RESPONSE_LIMIT")
                            val f = target.getJSONObject("function"); val joined = f.optString(key) + fragment
                            if (joined.length > if (key == "name") 64 else 16384) invalid("STREAM_ARGUMENT_LIMIT")
                            f.put(key, joined)
                        }
                    }
                }
            }
            val end = choice.opt("finish_reason")
            if (end != null && end !== JSONObject.NULL) {
                if (end !in listOf("stop", "tool_calls", "length", "content_filter")) invalid("STREAM_INVALID_FINISH")
                finish = end as String
                if (end in listOf("stop", "tool_calls") && (end == "tool_calls") != calls.isNotEmpty()) invalid("STREAM_FINISH_MISMATCH")
                if (calls.keys.toList() != calls.keys.indices.toList()) invalid("STREAM_TOOL_GAP")
            }
            acceptUsage()
            progress(); emit(false)
            return false
        }
        fun acceptLine(): Boolean {
            val text = line.toString(); line.setLength(0)
            if (text.isEmpty()) return dispatch()
            if (text.startsWith(':')) return false
            val field = text.substringBefore(':')
            var value = if (':' in text) text.substringAfter(':') else ""
            if (value.startsWith(' ')) value = value.drop(1)
            if (field == "data") {
                if (event.length + value.length > 65536) invalid("STREAM_EVENT_LIMIT")
                event.append(value).append('\n')
            }
            return false
        }
        try {
            while (true) {
                request.checkActive()
                val ch = reader.read()
                request.checkActive()
                if (ch == -1) throw AgentClientException("model_stream_incomplete", FailureCode.IO, "STREAM_EOF_BEFORE_DONE")
                if (++wireChars > 8 * 1024 * 1024) invalid("STREAM_WIRE_LIMIT")
                val c = ch.toChar()
                if (first) { first = false; if (c == '\uFEFF') continue }
                if (skipLf) { skipLf = false; if (c == '\n') continue }
                if (c == '\r' || c == '\n') {
                    skipLf = c == '\r'
                    if (acceptLine()) break
                } else { if (line.length >= 65536) invalid("STREAM_LINE_LIMIT"); line.append(c) }
            }
            request.checkActive()
            val parts = safeParts(true)
            val message = JSONObject().put("role", "assistant")
                .put("content", parts.filterIndexed { i, _ -> !segments[i].reasoning }.joinToString(""))
                .put("reasoning_content", parts.filterIndexed { i, _ -> segments[i].reasoning }.joinToString(""))
            if (calls.isNotEmpty()) message.put("tool_calls", JSONArray(calls.values.toList()))
            return JSONObject().put("choices", JSONArray().put(JSONObject().put("message", message).put("finish_reason", finish)))
                .apply { usage?.let { put("usage", it) } }
        } catch (_: java.nio.charset.CharacterCodingException) { invalid("STREAM_INVALID_UTF8") }
        catch (_: org.json.JSONException) { invalid("STREAM_INVALID_SCHEMA") }
        catch (_: StackOverflowError) { invalid("STREAM_NESTING_LIMIT") }
        finally { if (!completed) emit(false, force = true) }
    }

    private fun append(reasoning: Boolean, text: String) {
        payloadChars += text.length
        if (payloadChars > 512 * 1024) invalid("STREAM_RESPONSE_LIMIT")
        if (segments.lastOrNull()?.reasoning != reasoning) {
            if (segments.size >= 8) invalid("STREAM_SEGMENT_LIMIT")
            segments += Segment("$scope:${segments.size}", reasoning)
        }
        segments.last().raw.append(text)
    }

    /** Length-preserving masking also covers a secret split between reasoning and content fields. */
    private fun safeParts(complete: Boolean): List<String> {
        val raw = segments.joinToString("") { it.raw.toString() }; val safe = raw.toCharArray()
        var hold=0
        for (secret in secrets.filter(String::isNotEmpty)) {
            var at = raw.indexOf(secret)
            while (at >= 0) { for (i in at until at + secret.length) safe[i] = '•'; at = raw.indexOf(secret, at + 1) }
            // A truncated response must not publish a trailing credential prefix either.
            for (n in minOf(secret.length-1,raw.length) downTo 1) if(raw.endsWith(secret.take(n))) {
                hold=maxOf(hold,n)
                if(complete) for(i in raw.length-n until raw.length) safe[i]='•'
                break
            }
        }
        val visible = if (complete) safe.size else safe.size-hold
        var offset = 0
        return segments.map { segment ->
            val end = minOf(offset + segment.raw.length, visible).coerceAtLeast(offset)
            String(safe, offset, end - offset).also { offset += segment.raw.length }
        }
    }

    private fun emit(complete: Boolean, force: Boolean = false) {
        val now = System.nanoTime()
        if (!complete && !force && now - lastEmit < 64_000_000) return
        lastEmit = now
        val parts = safeParts(complete)
        segments.forEachIndexed { i, segment ->
            val text = parts[i].take(8192).dropLastWhile(Char::isHighSurrogate)
            if (text.isNotEmpty()) onText(AgentStreamText(segment.id, segment.reasoning, text, !complete, parts[i].length > text.length))
        }
    }
}

/** JSON permits escaped surrogate halves; tools must never receive malformed decoded paths/text. */
internal fun validAgentUnicode(value: Any?, depth: Int = 0): Boolean {
    if(depth>64) return false
    return when(value) {
        is String -> {
            var i=0
            while(i<value.length) {
                val c=value[i++]
                if(c.isHighSurrogate()) {if(i>=value.length || !value[i++].isLowSurrogate()) return false}
                else if(c.isLowSurrogate()) return false
            }
            true
        }
        is JSONObject -> value.keys().asSequence().all {validAgentUnicode(it,depth+1) && validAgentUnicode(value.opt(it),depth+1)}
        is JSONArray -> (0 until value.length()).all {validAgentUnicode(value.opt(it),depth+1)}
        else -> true
    }
}
