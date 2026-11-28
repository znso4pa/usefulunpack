package com.usefulunpacker

/** Public task metadata only. Payloads, model settings and paths are deliberately absent. */
internal data class TranslationBatchTotals(val status: TranslationBatchStatus, val reason: TranslationBatchReason,
    val rows: Int, val batches: Int, val attempts: Int, val input: Long, val output: Long,
    val estimated: Long, val reserved: Long, val budget: Long) {
    val spent get() = input+output+estimated
    fun record() = "TRANSLATION_RECEIPT state=${status.name} reason=${reason.name} rows=$rows batches=$batches attempts=$attempts input=$input output=$output estimated=$estimated reserved=$reserved budget=$budget"
}
internal fun TranslationBatchCheckpoint.totals() = TranslationBatchTotals(status,reason,rows,batches,attempts,input,output,estimated,reserved,plan.budget)

internal fun translationTaskReceipt(text: String, id: String): TranslationBatchTotals? {
    val prefix = "^\\d+ \\[chain=${Regex.escape(id)} seq=\\d+ span=[a-f0-9]+ parent=(?:root|[a-f0-9]+) step=translation_receipt\\] "
    val pattern = Regex(prefix + "TRANSLATION_RECEIPT state=([A-Z_]+) reason=([A-Z_]+) rows=(\\d+) batches=(\\d+) attempts=(\\d+) input=(\\d+) output=(\\d+) estimated=(\\d+) reserved=(\\d+) budget=(\\d+)$", RegexOption.MULTILINE)
    val g = pattern.findAll(text).lastOrNull()?.groupValues ?: return null
    val state = TranslationBatchStatus.entries.firstOrNull { it.name==g[1] } ?: return null
    val reason = TranslationBatchReason.entries.firstOrNull { it.name==g[2] } ?: return null
    val n = (3..10).map { g[it].toLongOrNull() ?: return null }
    if (n.any { it > 1_000_000_000_000L } || n[0]>20_000 || n[1]>50 || n[2]>50 || n[1]>n[2] || n[7] !in 1_000..1_000_000) return null
    return TranslationBatchTotals(state,reason,n[0].toInt(),n[1].toInt(),n[2].toInt(),n[3],n[4],n[5],n[6],n[7])
}
