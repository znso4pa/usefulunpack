package com.usefulunpacker

import org.json.JSONArray

internal data class TranslationMemoryEntry(val original: String, val translated: String)
internal data class TranslationMemoryHit(val row: Int, val version: Long, val entry: TranslationMemoryEntry)

internal data class TranslationMemoryMatches(
    val all: List<TranslationMemoryHit>,
    val uniqueUnprocessed: List<TranslationMemoryHit>,
)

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
    fun matchSelection(draft: TranslationDraft, start: Int, count: Int): TranslationMemoryMatches = synchronized(draft) {
        if (start !in 0 until draft.document.size || count !in 1..8 || count > draft.document.size - start)
            throw TranslationProblem("INVALID_RANGE")
        val all = mutableListOf<TranslationMemoryHit>()
        val unique = mutableListOf<TranslationMemoryHit>()
        for (row in start until start + count) {
            val version = draft.rowVersion(row)
            val matches = lookup(draft.document.original(row)).map { TranslationMemoryHit(row, version, it) }
            all.addAll(matches)
            if (matches.size == 1 && draft.state(row) == TranslationRowState.UNPROCESSED) unique.add(matches.single())
        }
        TranslationMemoryMatches(all, unique)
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
