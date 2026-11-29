package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject

internal enum class TranslationContextMode { ISOLATED, BOUNDED_V1 }

/** Original text only, from this document. Whole rows are omitted rather than cut mid-sentence. */
internal object TranslationContext {
    const val MAX_BYTES=2304
    const val MAX_ROW_BYTES=768
    fun build(document:LineEditDocument, selected:List<Int>):String {
        if(selected.isEmpty() || selected.size>8 || selected!=selected.distinct().sorted() ||
            selected.any {it !in 0 until document.size} || selected.last()-selected.first()+1!=selected.size) throw TranslationProblem("INVALID_RANGE")
        val rows=JSONArray();var omitted=0
        fun json()=JSONObject().put("kind","bounded_source_reference").put("version",1)
            .put("rows",JSONArray((0 until rows.length()).map(rows::getJSONObject).sortedBy {it.getInt("line")})).put("omittedRows",omitted)
        val candidates=linkedMapOf<Int,String>()
        (0 until minOf(2,document.size)).forEach {candidates[it]="opening"}
        (selected.first()-1 downTo maxOf(0,selected.first()-4)).forEach {candidates.putIfAbsent(it,"before")}
        if(selected.last()+1<document.size) candidates.putIfAbsent(selected.last()+1,"after")
        for((row,scope) in candidates) {
            if(row in selected) continue
            val text=document.original(row)
            if(text.toByteArray(Charsets.UTF_8).size>MAX_ROW_BYTES) {omitted++;continue}
            rows.put(JSONObject().put("line",row+1).put("scope",scope).put("original",text))
            // Leave room for the omitted counter even at its largest possible value.
            if(json().put("omittedRows",7).toString().toByteArray(Charsets.UTF_8).size>MAX_BYTES) {rows.remove(rows.length()-1);omitted++}
        }
        return json().toString()
    }
}
