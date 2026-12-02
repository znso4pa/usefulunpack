package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

internal data class TranslationTerm(val source: String, val target: String)
internal data class TranslationCharacter(val name: String, val notes: String)

/** User-confirmed reference data. Never inferred from an unreviewed model response. */
internal data class TranslationRules(val enabled: Boolean = false, val terms: List<TranslationTerm> = emptyList(),
    val characters: List<TranslationCharacter> = emptyList()) {
    init {
        fun valid(s: String, max: Int) = s.isNotBlank() && s.length <= max && validAgentUnicode(s) &&
            s.none { it.isISOControl() }
        if (terms.size > 128 || characters.size > 32 || terms.any { !valid(it.source, 80) || !valid(it.target, 120) } ||
            characters.any { !valid(it.name, 80) || !valid(it.notes, 480) } ||
            terms.map { it.source }.distinct().size != terms.size || characters.map { it.name }.distinct().size != characters.size)
            throw TranslationProblem("INVALID_PROJECT_RULES")
        if (json().toString().toByteArray(Charsets.UTF_8).size > 32768) throw TranslationProblem("PROJECT_RULES_LIMIT")
    }
    fun json() = JSONObject().put("enabled", enabled).put("terms", JSONArray(terms.map { JSONArray(listOf(it.source, it.target)) }))
        .put("characters", JSONArray(characters.map { JSONArray(listOf(it.name, it.notes)) }))
    fun signature(): String = if (!enabled || terms.isEmpty() && characters.isEmpty()) "" else
        MessageDigest.getInstance("SHA-256").digest(json().toString().toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun occurrences(text: String, word: String): Sequence<Int> = sequence {
        var from = 0
        fun latin(c: Char) = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c == '_'
        while (from <= text.length - word.length) {
            val i = text.indexOf(word, from); if (i < 0) break
            val end = i + word.length
            if ((!latin(word.first()) || i == 0 || !latin(text[i-1])) &&
                (!latin(word.last()) || end == text.length || !latin(text[end]))) yield(i)
            from = i + 1
        }
    }
    /** Exact, case-sensitive matching. Latin word boundaries avoid Ann matching Anne. */
    fun matches(text: String, word: String): Boolean = occurrences(text, word).any()
    private fun selectedTerms(originals: List<String>): List<TranslationTerm> {
        val found=mutableSetOf<TranslationTerm>()
        for(text in originals) {
            val occupied=BooleanArray(text.length)
            for(term in terms.sortedByDescending {it.source.length}) for(i in occurrences(text,term.source)) {
                if((i until i+term.source.length).any {occupied[it]}) continue
                found+=term
                for(k in i until i+term.source.length) occupied[k]=true
            }
        }
        return terms.filter {it in found}
    }
    fun reference(originals: List<String>): JSONObject? {
        if (!enabled) return null
        val selected = selectedTerms(originals)
        val people = characters.filter { c -> originals.any { matches(it, c.name) } }
        if (selected.isEmpty() && people.isEmpty()) return null
        val t = JSONArray(); val c = JSONArray(); var omitted = 0
        fun data() = JSONObject().put("kind", "user_confirmed_project_reference").put("terms", t).put("characters", c).put("omitted", omitted)
        fun append(array: JSONArray, item: JSONArray) {
            array.put(item)
            if (data().put("omitted", 160).toString().toByteArray(Charsets.UTF_8).size > MAX_REFERENCE_BYTES) {
                array.remove(array.length()-1); omitted++
            }
        }
        selected.forEach { append(t, JSONArray(listOf(it.source, it.target))) }
        people.forEach { append(c, JSONArray(listOf(it.name, it.notes))) }
        return data()
    }
    fun hints(original: String, translated: String): List<TranslationTerm> = if (!enabled) emptyList() else
        selectedTerms(listOf(original)).filter { !matches(translated, it.target) }
    companion object {
        const val MAX_REFERENCE_BYTES = 1536
        fun read(j: JSONObject): TranslationRules {
            val t=j.getJSONArray("terms");val c=j.getJSONArray("characters")
            if(t.length()>128 || c.length()>32 || j.opt("enabled") !is Boolean) throw TranslationProblem("INVALID_PROJECT_RULES")
            return TranslationRules(j.getBoolean("enabled"), List(t.length()) { i -> t.getJSONArray(i).let {
                if(it.length()!=2) throw TranslationProblem("INVALID_PROJECT_RULES"); TranslationTerm(it.getString(0),it.getString(1)) } },
                List(c.length()) { i -> c.getJSONArray(i).let {
                    if(it.length()!=2) throw TranslationProblem("INVALID_PROJECT_RULES"); TranslationCharacter(it.getString(0),it.getString(1)) } })
        }
    }
}
