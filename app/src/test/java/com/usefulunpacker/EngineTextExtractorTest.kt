package com.usefulunpacker

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CancellationException

class EngineTextExtractorTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun file(path: String, text: String): File =
        tmp.newFolder().also { root ->
            File(root, path).apply { parentFile.mkdirs(); writeText(text) }
        }

    private fun extract(root: File) = EngineTextExtractor.extract(root)

    @Test fun kagKeepsPhysicalLinesAndSpeakerContext() {
        val root = file("scenario/start.ks", """
            ; comment
            *start
            [name text="Alice"]
            Hello [r]
            [p]
            [text text="Inline"]World
        """.trimIndent())
        val report = extract(root)
        val lines = report.lines
        assertEquals(4, lines.size)
        assertEquals(EngineTextKind.NAME, lines[0].kind)
        assertEquals(3, lines[0].line)
        assertEquals("Alice", lines[0].text)
        assertEquals(EngineTextKind.DIALOGUE, lines[1].kind)
        assertEquals(4, lines[1].line)
        assertEquals("Alice", lines[1].speaker)
        assertEquals("Hello", lines[1].text)
        assertEquals(listOf(6, 6), lines.drop(2).map { it.line })
        assertEquals(listOf("Inline", "World"), lines.drop(2).map { it.text })
    }

    @Test fun renpySeparatesDialogueAndTranslationRecords() {
        val root = file("game/script.rpy", """
            label start:
                e "Hello"
                "Narration"
                old "Original"
                new "Translated"
                voice "voice.ogg"
                scene bg room
        """.trimIndent())
        val report = extract(root)
        val lines = report.lines
        assertEquals(4, lines.size)
        assertEquals(listOf("Hello", "Narration", "Original", "Translated"), lines.map { it.text })
        assertEquals("e", lines[0].speaker)
        assertNull(lines[1].speaker)
        assertEquals(EngineTextKind.DIALOGUE, lines[2].kind)
        assertEquals("translate old", lines[2].locator)
        assertEquals(EngineTextKind.EXISTING_TRANSLATION, lines[3].kind)
        assertEquals("translate new", lines[3].locator)
    }

    @Test fun rmmvExtractsDialogueAndChoicesWithStableLocators() {
        val root = tmp.newFolder()
        File(root, "www/js").mkdirs()
        File(root, "www/js/rmmz_core.js").writeText("// marker")
        File(root, "data").mkdirs()
        File(root, "data/Map001.json").writeText(
            """{"events":{"1":{"pages":[{"list":[
                {"code":401,"parameters":["Hello"]},
                {"code":102,"parameters":[["Yes","No"]]}
            ]}]}}}""",
        )
        val report = extract(root)
        assertTrue(report.engine.contains("RPG Maker MZ"))
        assertEquals(listOf("Hello", "Yes", "No"), report.lines.map { it.text })
        assertTrue(report.lines.all { it.line == 0 && it.locator != null })
        assertTrue(report.lines[0].locator!!.contains("event 1 / page 1"))
        assertEquals(EngineTextKind.CHOICE, report.lines[1].kind)
    }

    @Test fun oversizedTextAndMalformedJsonAreSkippedWithoutDuplicates() {
        val root = tmp.newFolder()
        File(root, "www/js").mkdirs()
        File(root, "www/js/rmmz_core.js").writeText("// marker")
        File(root, "data").mkdirs()
        File(root, "data/System.json").writeText("{not json")
        File(root, "scenario").mkdirs()
        File(root, "scenario/long.ks").writeText("[name text=\"A\"]\n" + "x".repeat(2500))
        val report = extract(root)
        assertEquals(listOf("A"), report.lines.map { it.text })
        assertTrue(report.notes.isNotEmpty())
    }

    @Test fun rmmvJsonIsExtractedEvenWhenEngineMarkersAreMissing() {
        val root = tmp.newFolder()
        File(root, "data").mkdirs()
        File(root, "data/Map001.json").writeText(
            """{"events":{"1":{"pages":[{"list":[{"code":401,"parameters":["Unmarked"]}]}]}}}""",
        )
        val report = extract(root)
        assertEquals("Unknown", report.engine)
        assertEquals(listOf("Unmarked"), report.lines.map { it.text })
    }

    @Test fun cancellationIsPropagated() {
        val root = file("scenario/start.ks", "Hello")
        assertThrows(CancellationException::class.java) { EngineTextExtractor.extract(root) { true } }
    }

    @Test fun rmmvSpeakerAndCommandOrderStayStoryOrdered() {
        val root = tmp.newFolder()
        File(root, "data").mkdirs()
        val commands = (1..11).joinToString(",") { i -> """{"code":401,"parameters":["Line $i"]}""" }
        File(root, "data/Map001.json").writeText(
            """{"events":{"2":{"pages":[{"list":[{"code":101,"parameters":[0,0,0,2,"Alice"]},$commands]}]},"10":{"pages":[{"list":[{"code":401,"parameters":["Later event"]}]}]}}}""",
        )
        val report = extract(root)
        assertEquals((1..11).map { "Line $it" } + "Later event", report.lines.map { it.text })
        assertTrue(report.lines.take(11).all { it.speaker == "Alice" })
        assertNull(report.lines.last().speaker)
    }

    @Test fun dataFolderCanBeSelectedDirectlyAndTroopsAreScanned() {
        val root = tmp.newFolder()
        File(root, "Map001.json").writeText(
            """{"events":{"1":{"pages":[{"list":[{"code":401,"parameters":["Direct"]}]}]}}}""",
        )
        File(root, "Troops.json").writeText(
            """[{"pages":[{"list":[{"code":401,"parameters":["Battle"]}]}]}]""",
        )
        val report = extract(root)
        assertEquals(setOf("Direct", "Battle"), report.lines.map { it.text }.toSet())
        assertTrue(report.lines.any { it.locator?.contains("troop 1") == true })
    }

    @Test fun replaceCopyWritesAnEditedCopyAndKeepsOriginal() {
        val root = tmp.newFolder()
        val source = File(root, "scenario/start.ks").apply {
            parentFile.mkdirs(); writeText("[name text=\"Alice\"]\nHello\n[p]\n")
        }
        val original = source.readText()
        val report = extract(root)
        val hello = report.lines.first { it.text == "Hello" }
        val output = EngineTextExtractor.replaceCopy(root, hello, "Bonjour")
        assertEquals("${source.nameWithoutExtension}.edited.${source.extension}", output.name)
        assertEquals("[name text=\"Alice\"]\nBonjour\n[p]\n", output.readText())
        assertEquals(original, source.readText())
        assertThrows(IllegalStateException::class.java) {
            source.writeText("[name text=\"Alice\"]\nChanged\n[p]\n")
            EngineTextExtractor.replaceCopy(root, hello, "Again")
        }
    }

    @Test fun writeBackKeepsBackupPreservesEncodingAndRejectsStaleSource() {
        val root = tmp.newFolder()
        val source = File(root, "scenario/start.ks").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "[name text=\"Alice\"]\nHello\n[p]\n".toByteArray(Charsets.UTF_16BE))
        }
        val original = source.readBytes()
        val hello = extract(root).lines.first { it.text == "Hello" }
        val first = EngineTextExtractor.writeBack(root, hello, "Bonjour")
        assertEquals(source.canonicalFile, first.source.canonicalFile)
        assertTrue(first.backup.isFile)
        assertArrayEquals(original, first.backup.readBytes())
        val expected = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) +
            "[name text=\"Alice\"]\nBonjour\n[p]\n".toByteArray(Charsets.UTF_16BE)
        assertArrayEquals(expected, source.readBytes())

        val stale = extract(root).lines.first { it.text == "Bonjour" }
        source.writeBytes(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "changed externally\n".toByteArray(Charsets.UTF_16BE))
        val backupCount = root.walkTopDown().count { it.isFile && it.name.endsWith(".bak") }
        assertThrows(IllegalStateException::class.java) {
            EngineTextExtractor.writeBack(root, stale, "Again")
        }
        assertEquals(backupCount, root.walkTopDown().count { it.isFile && it.name.endsWith(".bak") })
        val structuredRoot = tmp.newFolder()
        File(structuredRoot, "data").mkdirs()
        File(structuredRoot, "data/Map001.json").writeText(
            """{"events":{"1":{"pages":[{"list":[{"code":401,"parameters":["Structured"]}]}]}}}""",
        )
        val structured = extract(structuredRoot).lines.single()
        assertThrows(IllegalArgumentException::class.java) {
            EngineTextExtractor.writeBack(structuredRoot, structured, "X")
        }
    }

    @Test fun structuredLinesDoNotPretendToBeEditable() {
        val root = tmp.newFolder()
        File(root, "data").mkdirs()
        File(root, "data/Map001.json").writeText(
            """{"events":{"1":{"pages":[{"list":[{"code":401,"parameters":["Structured"]}]}]}}}""",
        )
        val line = extract(root).lines.single()
        assertTrue(line.spanStart < 0)
        assertThrows(IllegalArgumentException::class.java) { EngineTextExtractor.replaceCopy(root, line, "X") }
    }

    @Test fun replaceCopyPreservesUtf16BigEndianAndRejectsNonEditableStructures() {
        val root = tmp.newFolder()
        val source = File(root, "scenario/be.ks").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "Hello\n".toByteArray(Charsets.UTF_16BE))
        }
        val line = extract(root).lines.first { it.text == "Hello" }
        val output = EngineTextExtractor.replaceCopy(root, line, "Bonjour")
        val bytes = output.readBytes()
        assertArrayEquals(byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + "Bonjour\n".toByteArray(Charsets.UTF_16BE), bytes)
    }

    @Test fun renpyAttributesWithAndBomJsonAreHandled() {
        val root = tmp.newFolder()
        File(root, "game").mkdirs()
        File(root, "game/script.rpy").writeText("label start:\n    e happy \"Hello\" with dissolve\n    \"Narration\" with vpunch\n")
        val rpy = extract(root)
        assertEquals(listOf("Hello", "Narration"), rpy.lines.map { it.text })
        assertEquals("e", rpy.lines[0].speaker)

        val jsonRoot = tmp.newFolder()
        File(jsonRoot, "data").mkdirs()
        File(jsonRoot, "data/Map001.json").writeBytes(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) +
            """{"events":{"1":{"pages":[{"list":[{"code":401,"parameters":["BOM text"]}]}]}}}""".toByteArray(Charsets.UTF_8))
        assertEquals(listOf("BOM text"), extract(jsonRoot).lines.map { it.text })
    }

    @Test fun kagInlineTagTextCanBeSavedAsEditedCopy() {
        val root = tmp.newFolder()
        val source = File(root, "scenario/inline.ks").apply {
            parentFile.mkdirs(); writeText("Hello [r]\n[p]World\n")
        }
        val lines = extract(root).lines
        assertEquals(listOf("Hello", "World"), lines.map { it.text })
        val hello = lines.first { it.text == "Hello" }
        val output = EngineTextExtractor.replaceCopy(root, hello, "Bonjour")
        assertEquals("Bonjour [r]\n[p]World\n", output.readText())
    }
}
