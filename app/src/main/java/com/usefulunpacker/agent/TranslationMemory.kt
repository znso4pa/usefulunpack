package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject

internal data class TranslationMemoryEntry(val original: String, val translated: String)
internal data class TranslationMemoryHit(val row: Int, val version: Long, val entry: TranslationMemoryEntry)

/** Explicitly collected human confirmations. This is not model context and never performs networking. */
internal data class TranslationMemory(val entries: List<TranslationMemoryEntry> = emptyList()) {
    init {
        if(entries.groupingBy {it.original}.eachCount().values.any {it>8}) throw TranslationProblem("MEMORY_VARIANTS_LIMIT")
        if(entries.size>4000 || entries.distinct().size!=entries.size || entries.any {
            it.original.isBlank() || it.original.length>8192 || it.translated.length>8192 ||
                !validAgentUnicode(it.original) || !validAgentUnicode(it.translated) ||
                '\u0000' in it.original || '\u0000' in it.translated || it.original.any {c->c=='\r'||c=='\n'} || it.translated.any {c->c=='\r'||c=='\n'}
        }) throw TranslationProblem("INVALID_TRANSLATION_MEMORY")
        if(json().toString().toByteArray(Charsets.UTF_8).size>2*1024*1024) throw TranslationProblem("TRANSLATION_MEMORY_LIMIT")
    }
    fun json()=JSONArray(entries.map {JSONArray(listOf(it.original,it.translated))})
    fun collect(draft: TranslationDraft): TranslationMemory {
        val snapshot=draft.snapshot(); val document=draft.document
        val approved=snapshot.rowStates.filterValues {it==TranslationRowState.CONFIRMED}.keys.sorted().map {row ->
            TranslationMemoryEntry(document.original(row),snapshot.edits[row] ?: document.original(row))
        }.filter {it.original.isNotBlank()}
        return TranslationMemory((entries+approved).distinct())
    }
    fun lookup(original: String): List<TranslationMemoryEntry> = entries.filter {it.original==original}
    fun hits(draft: TranslationDraft, start: Int, count: Int): List<TranslationMemoryHit> {
        if(start<0 || count !in 1..8 || start+count>draft.document.size) throw TranslationProblem("INVALID_RANGE")
        return (start until start+count).flatMap {row -> lookup(draft.document.original(row)).map {
            TranslationMemoryHit(row,draft.rowVersion(row),it)
        }}
    }
    companion object {
        fun read(data: JSONArray): TranslationMemory {
            if(data.length()>4000) throw TranslationProblem("TRANSLATION_MEMORY_LIMIT")
            return TranslationMemory(List(data.length()) {i-> data.getJSONArray(i).let {
                if(it.length()!=2) throw TranslationProblem("INVALID_TRANSLATION_MEMORY")
                TranslationMemoryEntry(it.getString(0),it.getString(1))
            }})
        }
    }
}

/** Revalidate at the click, not at preview time. Existing confirmation is deliberately removed. */
internal fun TranslationDraft.applyMemory(hit: TranslationMemoryHit) {
    synchronized(this) {
        if(hit.row !in 0 until document.size || rowVersion(hit.row)!=hit.version || document.original(hit.row)!=hit.entry.original)
            throw TranslationProblem("STALE_DRAFT")
        document.validateRow(hit.row,hit.entry.translated,LineEditEncoding.forSnapshot(outputEncoding,snapshot().bytes).charset.newEncoder())
            ?.let {throw TranslationProblem(it.problem.name)}
        edit(hit.row,hit.entry.translated)
        if(state(hit.row)!=TranslationRowState.DRAFT) confirm(hit.row,false,rowVersion(hit.row))
    }
}
