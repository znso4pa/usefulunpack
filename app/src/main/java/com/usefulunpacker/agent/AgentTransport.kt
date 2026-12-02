package com.usefulunpacker

import org.json.JSONObject
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

internal data class AgentTransportTimeouts(val connectMs: Int = 10_000, val firstMs: Int = 30_000,
    val idleMs: Int = 30_000, val totalMs: Int = 180_000) {
    init { require(listOf(connectMs, firstMs, idleMs, totalMs).all { it > 0 }) }
}

/** No retries/redirects. Watchdog also bounds uploads and streams containing only heartbeats. */
internal object AgentTransport {
    private val clock = Executors.newSingleThreadScheduledExecutor { task -> Thread(task, "uu-model-deadlines").apply { isDaemon = true } }
    fun receive(endpoint: URL, key: String, data: ByteArray, request: AgentRequest, streaming: Boolean,
        secrets: List<String>, onText: (AgentStreamText) -> Unit, timeouts: AgentTransportTimeouts): JSONObject {
        val connection = request.connect(endpoint)
        val phase = AtomicReference("model_connect")
        val progressAt = AtomicLong(System.nanoTime())
        val started = System.nanoTime()
        val expired = AtomicReference<String?>(null)
        val trace = AppDiagnostics.currentTrace()
        fun settled(value: JSONObject): JSONObject {
            request.checkActive()
            expired.get()?.let { throw AgentClientException(it, FailureCode.IO, it.removePrefix("model_").uppercase() + "_TIMEOUT") }
            return value
        }
        fun stage(value: String) { progressAt.set(System.nanoTime()); phase.set(value) }
        fun progress() {
            expired.get()?.let { throw AgentClientException(it,FailureCode.IO,it.removePrefix("model_").uppercase()+"_TIMEOUT") }
            stage("model_receive")
        }
        val tick = minOf(100, maxOf(1, minOf(timeouts.connectMs, timeouts.firstMs, timeouts.idleMs, timeouts.totalMs) / 4)).toLong()
        val deadline = clock.scheduleWithFixedDelay({
            val now = System.nanoTime(); val current = phase.get()
            val timeout = when (current) { "model_connect" -> timeouts.connectMs; "model_receive" -> timeouts.idleMs; else -> timeouts.firstMs }
            val total = TimeUnit.NANOSECONDS.toMillis(now - started) >= timeouts.totalMs
            if ((total || TimeUnit.NANOSECONDS.toMillis(now - progressAt.get()) >= timeout) && expired.compareAndSet(null, if (total) "model_deadline" else current)) {
                featureThread(trace = trace) { request.close(connection) }
            }
        }, tick, tick, TimeUnit.MILLISECONDS)
        try {
            request.checkActive()
            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = timeouts.connectMs
            connection.readTimeout = maxOf(timeouts.firstMs, timeouts.idleMs)
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", if (streaming) "text/event-stream" else "application/json")
            connection.setRequestProperty("Cache-Control", "no-store")
            if (key.isNotEmpty()) connection.setRequestProperty("Authorization", "Bearer $key")
            connection.setFixedLengthStreamingMode(data.size)
            connection.connect()
            stage("model_send")
            request.checkActive()
            connection.outputStream.use { it.write(data) }
            stage("model_first_response")
            val status = connection.responseCode
            if (status !in 200..299) throw AgentClientException("model_http", FailureCode.IO, "Model endpoint returned HTTP $status", status)
            if (streaming) {
                if (!connection.contentType.orEmpty().substringBefore(';').trim().equals("text/event-stream", true))
                    throw AgentClientException("model_stream_format", FailureCode.INVALID_RESULT, "STREAM_NOT_SUPPORTED")
                return settled(connection.inputStream.use { AgentChatStream(request, secrets, onText, ::progress).read(it) })
            }
            val body = connection.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                val buffer = CharArray(4096)
                buildString {
                    while (true) {
                        request.checkActive()
                        val count = reader.read(buffer)
                        if (count < 0) break
                        progress()
                        if (length + count > 512 * 1024) throw AgentClientException("model_response", FailureCode.INVALID_RESULT, "RESPONSE_LIMIT")
                        append(buffer, 0, count)
                    }
                }
            }
            return settled(try { JSONObject(body) } catch (_: org.json.JSONException) {
                throw AgentClientException("model_response", FailureCode.INVALID_RESULT, "INVALID_RESPONSE")
            } catch (_: StackOverflowError) {
                throw AgentClientException("model_response", FailureCode.INVALID_RESULT, "INVALID_RESPONSE")
            })
        } catch (e: IOException) {
            request.checkActive()
            if (expired.get() != null || e is SocketTimeoutException) {
                val at = expired.get() ?: phase.get()
                throw AgentClientException(at, FailureCode.IO, at.removePrefix("model_").uppercase() + "_TIMEOUT")
            }
            if (e is AgentClientException) throw e
            throw AgentClientException(phase.get(), FailureCode.IO, phase.get().removePrefix("model_").uppercase() + "_IO")
        } finally {
            deadline.cancel(false)
            request.close(connection)
        }
    }
}
