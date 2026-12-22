package com.usefulunpacker

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TranslationExchange75Test {
    @Test fun projectRulesRoundTripJsonAndCsv() {
        val rules = TranslationRules(
            enabled = true,
            terms = listOf(TranslationTerm("HP", "生命值"), TranslationTerm("a,b", "c\"d")),
            characters = listOf(TranslationCharacter("Alice", "Hero; note")),
        )
        val json = TranslationExchange.rulesToJson(rules)
        assertTrue(json.contains("\"enabled\": true"))
        val fromJson = TranslationExchange.importRules(json)
        assertEquals(rules, fromJson)

        val csv = TranslationExchange.rulesToCsv(rules)
        assertTrue(csv.startsWith("kind,source,target\n"))
        assertTrue(csv.contains("term,HP,生命值"))
        assertTrue(csv.contains("\"a,b\",\"c\"\"d\""))
        val fromCsv = TranslationExchange.importRules(csv)
        assertEquals(rules.terms, fromCsv.terms)
        assertEquals(rules.characters, fromCsv.characters)
        assertTrue(fromCsv.enabled)

        val disabled = TranslationRules(enabled = false)
        assertFalse(TranslationExchange.rulesFromJson(TranslationExchange.rulesToJson(disabled)).enabled)

        fun rejects(text: String) {
            try {
                TranslationExchange.importRules(text)
                error("must reject: $text")
            } catch (_: TranslationProblem) { }
        }
        rejects("not rules")
        rejects("kind,source,target\nterm,HP,生命值\nterm,HP,重复")
        rejects("kind,source,target\nother,a,b")
        rejects("{\"enabled\":true,\"terms\":[[\"HP\"]],\"characters\":[]}")
    }

    @Test fun translationMemoryRoundTripJsonAndCsv() {
        val memory = TranslationMemory(listOf(
            TranslationMemoryEntry("Hello", "你好"),
            TranslationMemoryEntry("a,b", "c\"d"),
            TranslationMemoryEntry("Hello", "您好"),
        ))
        val json = TranslationExchange.memoryToJson(memory)
        assertEquals(memory, TranslationExchange.importMemory(json))
        val csv = TranslationExchange.memoryToCsv(memory)
        assertTrue(csv.startsWith("source,translation\n"))
        assertTrue(csv.contains("\"a,b\",\"c\"\"d\""))
        assertEquals(memory, TranslationExchange.importMemory(csv))
        val tsv = "source\ttranslation\nHello\t你好\n"
        assertEquals(memory.entries.take(1), TranslationExchange.memoryFromCsv(tsv).entries)

        fun rejects(text: String) {
            try {
                TranslationExchange.importMemory(text)
                error("must reject: $text")
            } catch (_: TranslationProblem) { }
        }
        rejects("")
        rejects("source,translation\n\"unclosed,x\n")
        rejects("source,translation\nline1\nline2\tx\n")
        rejects("[[\"line\\nbreak\",\"x\"]]")
    }
}
