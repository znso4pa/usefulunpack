package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject

/**
 * Explicit, user-triggered import/export for project terms, character cards
 * and confirmed translation memory. Never performs automatic loading or
 * networking; all input is validated through the model constructors.
 */
internal object TranslationExchange {
    fun rulesToJson(rules: TranslationRules): String = rules.json().toString(2)

    fun rulesFromJson(text: String): TranslationRules {
        if (text.length > 65536) throw TranslationProblem("PROJECT_RULES_LIMIT")
        val json = try { JSONObject(text.removePrefix("\uFEFF").trim()) } catch (_: Exception) {
            throw TranslationProblem("INVALID_PROJECT_RULES")
        }
        return TranslationRules.read(json)
    }

    fun rulesToCsv(rules: TranslationRules): String {
        val rows = ArrayList<List<String>>()
        rows += listOf("kind", "source", "target")
        for (term in rules.terms) rows += listOf("term", term.source, term.target)
        for (character in rules.characters) rows += listOf("character", character.name, character.notes)
        return CsvTable.encode(rows)
    }

    fun rulesFromCsv(text: String, enabled: Boolean = true): TranslationRules {
        if (text.length > 65536) throw TranslationProblem("PROJECT_RULES_LIMIT")
        val delimiter = CsvTable.detectDelimiter(text)
        val rows = try { CsvTable.parse(text.removePrefix("\uFEFF"), delimiter) } catch (_: Exception) {
            throw TranslationProblem("INVALID_PROJECT_RULES")
        }
        val terms = ArrayList<TranslationTerm>()
        val characters = ArrayList<TranslationCharacter>()
        var start = 0
        if (rows.firstOrNull()?.let { row ->
                row.size == 3 && row[0].trim().equals("kind", true) &&
                    row[1].trim().equals("source", true) && row[2].trim().equals("target", true)
            } == true) start = 1
        for (index in start until rows.size) {
            val row = rows[index]
            if (row.all { it.isBlank() }) continue
            if (row.size != 3) throw TranslationProblem("INVALID_PROJECT_RULES")
            val kind = row[0].trim().lowercase()
            when (kind) {
                "term" -> terms += TranslationTerm(row[1], row[2])
                "character" -> characters += TranslationCharacter(row[1], row[2])
                else -> throw TranslationProblem("INVALID_PROJECT_RULES")
            }
        }
        return try {
            TranslationRules(enabled, terms, characters)
        } catch (e: TranslationProblem) {
            throw e
        } catch (_: Exception) {
            throw TranslationProblem("INVALID_PROJECT_RULES")
        }
    }

    fun importRules(text: String): TranslationRules {
        val trimmed = text.removePrefix("\uFEFF").trim()
        if (trimmed.startsWith("{")) return rulesFromJson(trimmed)
        if (trimmed.isEmpty()) throw TranslationProblem("INVALID_PROJECT_RULES")
        return rulesFromCsv(trimmed)
    }

    fun memoryToJson(memory: TranslationMemory): String = memory.json().toString(2)

    fun memoryFromJson(text: String): TranslationMemory {
        if (text.length > 2 * 1024 * 1024) throw TranslationProblem("TRANSLATION_MEMORY_LIMIT")
        val array = try { JSONArray(text.removePrefix("\uFEFF").trim()) } catch (_: Exception) {
            throw TranslationProblem("INVALID_TRANSLATION_MEMORY")
        }
        return try { TranslationMemory.read(array) } catch (e: TranslationProblem) { throw e }
            catch (_: Exception) { throw TranslationProblem("INVALID_TRANSLATION_MEMORY") }
    }

    fun memoryToCsv(memory: TranslationMemory): String {
        val rows = ArrayList<List<String>>()
        rows += listOf("source", "translation")
        for (entry in memory.entries) rows += listOf(entry.original, entry.translated)
        return CsvTable.encode(rows)
    }

    fun memoryFromCsv(text: String): TranslationMemory {
        if (text.length > 2 * 1024 * 1024) throw TranslationProblem("TRANSLATION_MEMORY_LIMIT")
        val delimiter = CsvTable.detectDelimiter(text)
        val rows = try { CsvTable.parse(text.removePrefix("\uFEFF"), delimiter) } catch (_: Exception) {
            throw TranslationProblem("INVALID_TRANSLATION_MEMORY")
        }
        val entries = ArrayList<TranslationMemoryEntry>()
        var start = 0
        if (rows.firstOrNull()?.let { row ->
                row.size == 2 && row[0].trim().equals("source", true) &&
                    row[1].trim().let { it.equals("translation", true) || it.equals("target", true) }
            } == true) start = 1
        for (index in start until rows.size) {
            val row = rows[index]
            if (row.all { it.isBlank() }) continue
            if (row.size != 2) throw TranslationProblem("INVALID_TRANSLATION_MEMORY")
            entries += TranslationMemoryEntry(row[0], row[1])
        }
        return try {
            TranslationMemory(entries)
        } catch (e: TranslationProblem) {
            throw e
        } catch (_: Exception) {
            throw TranslationProblem("INVALID_TRANSLATION_MEMORY")
        }
    }

    fun importMemory(text: String): TranslationMemory {
        val trimmed = text.removePrefix("\uFEFF").trim()
        if (trimmed.startsWith("[")) return memoryFromJson(trimmed)
        if (trimmed.isEmpty()) throw TranslationProblem("INVALID_TRANSLATION_MEMORY")
        return memoryFromCsv(trimmed)
    }
}
