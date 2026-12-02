package com.usefulunpacker

import org.json.JSONObject
import java.security.MessageDigest
import java.util.UUID

internal enum class TranslationBatchStatus { QUEUED, RUNNING, PAUSING, PAUSED, COMPLETE, CANCELLED }
internal enum class TranslationBatchReason { NONE, USER, BUDGET, BATCH_LIMIT, REVIEW, NO_PROPOSAL, INTERRUPTED, USAGE_UNKNOWN, ERROR }
internal data class TranslationBatchPlan(val start: Int, val end: Int, val size: Int = 4,
    val maxBatches: Int = 3, val budget: Long = 32_000, val instructions: String,
    val contextMode: TranslationContextMode = TranslationContextMode.ISOLATED) {
    init {
        if (start < 0 || end <= start || end > 20_000 || size !in 1..8 || maxBatches !in 1..50 ||
            budget !in 1_000..1_000_000 || instructions.isBlank() || instructions.length > 4096) throw TranslationProblem("INVALID_BATCH_PLAN")
    }
    fun json() = JSONObject().put("s", start).put("e", end).put("z", size).put("n", maxBatches).put("b", budget).put("i", instructions).put("c",contextMode.name)
    companion object {
        fun read(j: JSONObject) = TranslationBatchPlan(j.getInt("s"), j.getInt("e"), j.getInt("z"), j.getInt("n"), j.getLong("b"), j.getString("i"),
            if(j.has("c")) TranslationContextMode.valueOf(j.getString("c")) else TranslationContextMode.ISOLATED)
    }
}
internal data class TranslationBatchCheckpoint(val plan: TranslationBatchPlan, val id: String = UUID.randomUUID().toString().replace("-", ""),
    val signature: String, val cursor: Int = plan.start, val status: TranslationBatchStatus = TranslationBatchStatus.PAUSED,
    val reason: TranslationBatchReason = TranslationBatchReason.NONE, val attempts: Int = 0, val batches: Int = 0,
    val rows: Int = 0, val skipped: Int = 0, val input: Long = 0, val output: Long = 0, val estimated: Long = 0,
    val reserved: Long = 0, val requests: Int = 0, val lastStart: Int = plan.start, val lastCount: Int = 0, val logId: String = "") {
    val spent: Long get() = input + output + estimated
    init {
        if (!id.matches(Regex("[a-f0-9]{32}")) || !signature.matches(Regex("[a-f0-9]{64}")) || cursor !in plan.start..plan.end ||
            attempts !in 0..50 || batches !in 0..attempts || rows < 0 || skipped < 0 || rows + skipped > plan.end - plan.start ||
            rows + skipped != cursor - plan.start || listOf(input, output, estimated, reserved).any { it !in 0..1_000_000_000_000L } ||
            requests !in 0..300 || lastStart !in plan.start..plan.end || lastCount !in 0..8 || lastStart + lastCount > plan.end ||
            !logId.matches(Regex("[A-Za-z0-9_-]{0,80}"))) throw TranslationProblem("INVALID_BATCH_CHECKPOINT")
    }
    fun json() = JSONObject().put("p", plan.json()).put("id", id).put("f", signature).put("c", cursor)
        .put("s", status.name).put("r", reason.name).put("a", attempts).put("b", batches).put("n", rows).put("k", skipped)
        .put("i", input).put("o", output).put("u", estimated).put("v", reserved).put("q", requests)
        .put("l", lastStart).put("z", lastCount).put("g", logId)
    fun recovered() = copy(status = TranslationBatchStatus.PAUSED, reason = TranslationBatchReason.INTERRUPTED,
        estimated = estimated + reserved, reserved = 0)
    companion object {
        fun read(j: JSONObject) = TranslationBatchCheckpoint(TranslationBatchPlan.read(j.getJSONObject("p")), j.getString("id"),
            j.getString("f"), j.getInt("c"), TranslationBatchStatus.valueOf(j.getString("s")), TranslationBatchReason.valueOf(j.getString("r")),
            j.getInt("a"), j.getInt("b"), j.getInt("n"), j.getInt("k"), j.getLong("i"), j.getLong("o"), j.getLong("u"),
            j.getLong("v"), j.getInt("q"), j.getInt("l"), j.getInt("z"), j.getString("g"))
    }
}
internal data class TranslationBatchCommand(val plan: TranslationBatchPlan, val resume: Boolean, val acknowledgeInterrupted: Boolean = false)
internal class TranslationBatchStop(val reason: TranslationBatchReason) : RuntimeException(reason.name)

/** No endpoint, key, path or user context is stored in the batch receipt. */
internal fun translationBatchSignature(session: AgentSession, draft: TranslationDraft): String {
    val data = org.json.JSONArray(listOf(agentEndpoint(session.baseUrl)?.toExternalForm().orEmpty(), session.model,
        session.context, session.maxOutputTokens.toString(), draft.profile, draft.outputEncoding)).apply { if(session.streaming) put("stream-v1"); draft.rules.signature().takeIf { it.isNotEmpty() }?.let { put("rules-v1:$it") } }.toString()
    return MessageDigest.getInstance("SHA-256").digest(data.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }
}
