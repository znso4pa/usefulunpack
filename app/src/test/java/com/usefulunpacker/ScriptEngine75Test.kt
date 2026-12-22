package com.usefulunpacker

import com.usefulunpacker.scripttext.ScriptProfileStore
import com.usefulunpacker.scripttext.ScriptTemplateFormat
import com.usefulunpacker.scripttext.ScriptTextKind
import com.usefulunpacker.scripttext.ScriptTextPipeline
import com.usefulunpacker.scripttext.ScriptTranslations
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScriptEngine75Test {
    @get:Rule val tmp = TemporaryFolder()

    @After fun cleanup() {
        TaskKernel.resetQuotaForTests()
    }

    private fun profile(root: File, id: String) = ScriptProfileStore.load(root, id)

    @Test fun renpyAdapterExtractsDialogueChoicesAndCompilesSafely() {
        val game = tmp.newFolder("renpy-game")
        val source = File(game, "script.rpy").apply {
            writeText(
                """
                label start:
                    e "Hello"
                    "Menu choice":
                        e "Second"
                    old "Legacy"
                    new "Existing translation"
                    e "Escape \"quote\" and \\ slash"
                    # e "Commented"
                """.trimIndent() + "\n",
            )
        }
        val original = source.readBytes()
        val profile = profile(game, "renpy-rpy")
        val extraction = ScriptTextPipeline.extract(game, profile)
        assertEquals(
            listOf("Hello", "Menu choice", "Second", "Legacy", "Escape \\\"quote\\\" and \\\\ slash"),
            extraction.report.pieces.map { it.text },
        )
        assertEquals("e", extraction.report.pieces[0].speaker)
        assertNull(extraction.report.pieces[1].speaker)
        assertTrue(extraction.report.items.any { it.message == "Menu choice" })
        assertFalse(extraction.report.pieces.any { it.text == "Existing translation" })

        val escapeRaw = extraction.report.pieces.last().text
        val out = tmp.newFolder("renpy-out")
        val translations = ScriptTranslations.Dictionary(mapOf(
            "Hello" to "你好",
            "Menu choice" to "菜单",
            "Second" to "第二句",
            "Legacy" to "旧文本",
            escapeRaw to "改写 \"引号\"\n新行",
        ))
        val report = ScriptTextPipeline.compile(game, profile, translations, out)
        assertEquals(report.errors.toString(), 0, report.errors.size)
        assertArrayEquals(original, source.readBytes())
        val rewritten = File(out, "script.rpy").readText()
        assertTrue(rewritten.contains("e \"你好\""))
        assertTrue(rewritten.contains("\"菜单\":"))
        assertTrue(rewritten.contains("e \"第二句\""))
        assertTrue(rewritten.contains("old \"旧文本\""))
        assertTrue(rewritten.contains("new \"Existing translation\""))
        assertTrue(rewritten.contains("e \"改写 \\\"引号\\\"\\n新行\""))
        assertFalse(extraction.report.pieces.any { it.text.contains("Commented") })
    }

    @Test fun kagAdapterRewritesNamesAttributesChoicesAndRejectsNewlines() {
        val game = tmp.newFolder("kag-game")
        val source = File(game, "scene.ks").apply {
            writeText(
                """
                *start
                [cm]
                [name text="Alice"]
                Hello there
                [text text="Line \"one\""]
                [button text="Choose"]
                [sel text='Choice A']
                ; ignored comment
                [p]
                """.trimIndent() + "\n",
            )
        }
        val original = source.readBytes()
        val profile = profile(game, "kag-script")
        val extraction = ScriptTextPipeline.extract(game, profile)
        assertEquals(
            listOf("Alice", "Hello there", "Line \\\"one\\\"", "Choose", "Choice A"),
            extraction.report.pieces.map { it.text },
        )
        assertEquals(ScriptTextKind.NAME, extraction.report.pieces[0].kind)
        assertEquals(ScriptTextKind.CHOICE, extraction.report.pieces[3].kind)
        assertEquals(ScriptTextKind.CHOICE, extraction.report.pieces[4].kind)
        assertEquals("Alice", extraction.report.pieces[1].speaker)

        val out = tmp.newFolder("kag-out")
        val translations = ScriptTranslations.Dictionary(mapOf(
            "Alice" to "アリス",
            "Hello there" to "こんにちは",
            "Line \\\"one\\\"" to "行 \"一\"",
            "Choose" to "選ぶ",
            "Choice A" to "選択 A",
        ))
        val report = ScriptTextPipeline.compile(game, profile, translations, out)
        assertEquals(report.errors.toString(), 0, report.errors.size)
        assertArrayEquals(original, source.readBytes())
        val rewritten = File(out, "scene.ks").readText()
        assertTrue(rewritten.contains("[name text=\"アリス\"]"))
        assertTrue(rewritten.contains("こんにちは"))
        assertTrue(rewritten.contains("[text text=\"行 \\\"一\\\"\"]"))
        assertTrue(rewritten.contains("[button text=\"選ぶ\"]"))
        assertTrue(rewritten.contains("[sel text='選択 A']"))
        assertTrue(rewritten.contains("[p]"))

        val badOut = tmp.newFolder("kag-bad")
        val bad = ScriptTextPipeline.compile(game, profile,
            ScriptTranslations.Dictionary(mapOf("Hello there" to "一行\n二行")), badOut)
        assertTrue(bad.errors.any { it.contains("NEWLINE_NOT_ALLOWED") })
        assertFalse(File(badOut, "scene.ks").exists())
    }

    @Test fun rpgMakerJsonAdapterRewritesEventsChoicesSystemTermsAndCopiesOtherJson() {
        val game = tmp.newFolder("rmmz-game")
        val dataDir = File(game, "data").apply { mkdirs() }
        val commandList = JSONArray()
            .put(JSONObject().put("code", 101).put("indent", 0)
                .put("parameters", JSONArray(listOf("", 0, 0, 2, "Bob"))))
            .put(JSONObject().put("code", 401).put("indent", 0)
                .put("parameters", JSONArray(listOf("Hello"))))
            .put(JSONObject().put("code", 401).put("indent", 0)
                .put("parameters", JSONArray(listOf("Continue"))))
            .put(JSONObject().put("code", 102).put("indent", 0)
                .put("parameters", JSONArray(listOf(JSONArray(listOf("Yes", "No")), 1, 1, 2, 0))))
            .put(JSONObject().put("code", 405).put("indent", 0)
                .put("parameters", JSONArray(listOf("Scroll"))))
            .put(JSONObject().put("code", 0).put("indent", 0)
                .put("parameters", JSONArray()))
        val map = JSONObject().put("events", JSONObject().put("1", JSONObject().put("pages",
            JSONArray().put(JSONObject().put("list", commandList)))))
        val mapFile = File(dataDir, "Map001.json").apply { writeText(map.toString(4) + "\n") }
        val systemFile = File(dataDir, "System.json").apply {
            writeText(JSONObject()
                .put("terms", JSONObject().put("messages", JSONObject()
                    .put("battle", JSONObject().put("basic", "Battle"))))
                .put("number", 42)
                .toString(4) + "\n")
        }
        val pluginsFile = File(dataDir, "Plugins.json").apply {
            writeText("[{\"name\":\"KeepMe\",\"status\":true}]\n")
        }
        val mapBytes = mapFile.readBytes()
        val systemBytes = systemFile.readBytes()
        val pluginBytes = pluginsFile.readBytes()
        val profile = profile(game, "rpgmaker-json")
        val extraction = ScriptTextPipeline.extract(game, profile)
        assertEquals(
            listOf("Bob", "Hello", "Continue", "Yes", "No", "Scroll", "Battle"),
            extraction.report.pieces.map { it.text },
        )
        val hello = extraction.report.pieces.first { it.text == "Hello" }
        assertEquals("Bob", hello.speaker)
        assertTrue(hello.locator!!.contains("events.1.pages[0].list[1].parameters[0]"))
        assertEquals("Bob", extraction.report.pieces.first { it.text == "Continue" }.speaker)
        assertNull(extraction.report.pieces.first { it.text == "Yes" }.speaker)
        assertContains(extraction.report.notes, "UNSUPPORTED_JSON_FILE")

        val out = tmp.newFolder("rmmz-out")
        val report = ScriptTextPipeline.compile(game, profile, ScriptTranslations.Dictionary(mapOf(
            "Battle" to "战斗",
            "Bob" to "鲍勃",
            "Hello" to "你好",
            "Continue" to "继续",
            "Yes" to "是",
            "No" to "否",
            "Scroll" to "滚动",
        )), out)
        assertEquals(report.errors.toString(), 0, report.errors.size)
        assertArrayEquals(mapBytes, mapFile.readBytes())
        assertArrayEquals(systemBytes, systemFile.readBytes())
        assertArrayEquals(pluginBytes, pluginsFile.readBytes())
        assertArrayEquals(pluginBytes, File(out, "data/Plugins.json").readBytes())
        val outMap = JSONObject(File(out, "data/Map001.json").readText())
        val commands = outMap.getJSONObject("events").getJSONObject("1")
            .getJSONArray("pages").getJSONObject(0).getJSONArray("list")
        assertEquals(101, commands.getJSONObject(0).getInt("code"))
        assertEquals("鲍勃", commands.getJSONObject(0).getJSONArray("parameters").getString(4))
        assertEquals(0, commands.getJSONObject(0).getJSONArray("parameters").getInt(1))
        assertEquals("你好", commands.getJSONObject(1).getJSONArray("parameters").getString(0))
        assertEquals("继续", commands.getJSONObject(2).getJSONArray("parameters").getString(0))
        assertEquals("是", commands.getJSONObject(3).getJSONArray("parameters").getJSONArray(0).getString(0))
        assertEquals("否", commands.getJSONObject(3).getJSONArray("parameters").getJSONArray(0).getString(1))
        assertEquals("滚动", commands.getJSONObject(4).getJSONArray("parameters").getString(0))
        val outSystem = JSONObject(File(out, "data/System.json").readText())
        assertEquals("战斗", outSystem.getJSONObject("terms").getJSONObject("messages")
            .getJSONObject("battle").getString("basic"))
        assertEquals(42, outSystem.getInt("number"))
    }

    private fun assertContains(list: List<String>, value: String) {
        assertTrue("$value not in $list", list.any { it.contains(value) })
    }

    @Test fun scriptPipelineChangedOnlyDiffAndCsvTsvRoundTrip() {
        val root = tmp.newFolder("script-options")
        File(root, "a.txt").writeText("Hello\n")
        File(root, "b.txt").writeText("Same\n")
        val profile = profile(root, "plain-text")
        val translations = ScriptTranslations.Dictionary(mapOf("Hello" to "你好"))
        val preflight = ScriptTextPipeline.preflight(root, profile, translations, File(root, "pre"), copyUnchanged = false)
        assertTrue(preflight.dryRun)
        assertFalse(preflight.copyUnchanged)
        assertEquals(1, preflight.filesPlanned)
        assertEquals(listOf("a.txt"), preflight.outputs)
        assertEquals(1, preflight.diffs.size)
        assertEquals("Hello", preflight.diffs.single().original)
        assertEquals("你好", preflight.diffs.single().translated)
        assertEquals(1, preflight.diffs.single().line)
        val json = ScriptTextPipeline.compileReportJson(preflight)
        assertFalse(json.getBoolean("copyUnchanged"))
        assertEquals("你好", json.getJSONArray("diffs").getJSONObject(0).getString("translated"))
        assertFalse(File(root, "pre").exists())

        val out = tmp.newFolder("script-changed-out")
        val report = ScriptTextPipeline.compile(root, profile, translations, out, copyUnchanged = false)
        assertEquals(report.errors.toString(), 0, report.errors.size)
        assertEquals(1, report.filesPlanned)
        assertEquals(listOf("a.txt"), report.outputs)
        assertTrue(File(out, "a.txt").isFile)
        assertFalse(File(out, "b.txt").exists())
        assertEquals("Same\n", File(root, "b.txt").readText())

        val unchangedOut = File(tmp.root, "never-created-unchanged")
        val none = ScriptTextPipeline.compile(root, profile, ScriptTranslations.Dictionary(mapOf("Other" to "X")),
            unchangedOut, copyUnchanged = false)
        assertEquals(0, none.filesPlanned)
        assertFalse(unchangedOut.exists())

        val extraction = ScriptTextPipeline.extract(root, profile)
        val csv = ScriptTextPipeline.templateText(extraction, ScriptTemplateFormat.CSV, mapOf("Hello" to "你好, \"世界\""))
        assertTrue(csv.startsWith("source,translation\n"))
        assertTrue(csv.contains("\"你好, \"\"世界\"\"\""))
        val parsedCsv = ScriptTranslations.parse(csv) as ScriptTranslations.Dictionary
        assertEquals("你好, \"世界\"", parsedCsv.map["Hello"])
        assertEquals("", parsedCsv.map["Same"])
        val tsv = ScriptTextPipeline.templateText(extraction, ScriptTemplateFormat.TSV)
        assertTrue(tsv.startsWith("source\ttranslation\n"))
        val parsedTsv = ScriptTranslations.parse("source\ttranslation\nHello\t你好\nSame\t一样\n")
        assertEquals("你好", (parsedTsv as ScriptTranslations.Dictionary).map["Hello"])
        assertEquals("一样", parsedTsv.map["Same"])
        val multiline = ScriptTranslations.Dictionary(mapOf("Hello" to "一行\n二行"))
        assertTrue(ScriptTranslations.parse("Hello,\"一行\n二行\"\n") is ScriptTranslations.Dictionary)
        val quoted = ScriptTranslations.parse("source,translation\n\"a,b\",\"c\"\"d\"\n") as ScriptTranslations.Dictionary
        assertEquals("c\"d", quoted.map["a,b"])
        try {
            ScriptTranslations.parse("source,translation\n\"unclosed,x\n")
            error("unclosed CSV must be rejected")
        } catch (_: McpInputException) { }
        assertTrue(multiline.map.isNotEmpty())

        val cliCtx = UuCommands.Ctx(null, root, str = { id, _ -> "!str:$id" })
        val cliCsvExport = UuCommands.dispatch(listOf("script", "export", ".", "--profile", "plain-text",
            "--format", "csv", "-o", "template.csv", "-j"), cliCtx)
        assertEquals(cliCsvExport.text, 0, cliCsvExport.exitCode)
        assertTrue(File(root, "template.csv").readText().startsWith("source,translation"))
        File(root, "translations.csv").writeText("source,translation\nHello,你好\n")
        val cliCompile = UuCommands.dispatch(listOf("script", "compile", ".", "--profile", "plain-text",
            "--translations", "translations.csv", "-o", "cli-out", "--changed-only", "--dry-run", "-j"), cliCtx)
        assertEquals(cliCompile.text, 0, cliCompile.exitCode)
        val cliJson = JSONObject(cliCompile.text)
        assertEquals(1, cliJson.getInt("filesPlanned"))
        assertEquals("你好", cliJson.getJSONArray("diffs").getJSONObject(0).getString("translated"))
        assertTrue(McpCommand.parse(listOf("uu", "script", "compile", ".", "--profile", "plain-text",
            "--translations", "translations.csv", "-o", "cli-out", "--changed-only", "--dry-run"))
            .pathsToCheck.containsAll(listOf("translations.csv", "cli-out")))
    }

    @Test fun batchRenamePlansConflictsExecutesCyclesAndRollsBack() {
        val dir = tmp.newFolder("rename")
        val a = File(dir, "a.txt").apply { writeText("A") }
        val b = File(dir, "b.txt").apply { writeText("B") }
        val c = File(dir, "c.txt").apply { writeText("C") }

        val literal = BatchRename.plan(listOf(a, b), BatchRenameRule(find = "a", replacement = "x"))
        assertTrue(literal.valid)
        assertEquals(listOf("x.txt", "b.txt"), literal.changes.map { it.target.name })
        assertEquals(BatchRenameResult(1, emptyList()), BatchRename.execute(literal))
        assertTrue(File(dir, "x.txt").isFile && b.isFile)
        assertFalse(a.exists())

        val numbered = BatchRename.plan(listOf(File(dir, "x.txt"), b),
            BatchRenameRule(template = "{name}_{n:2}", keepExtension = true))
        assertTrue(numbered.valid)
        assertEquals(listOf("x_01.txt", "b_02.txt"), numbered.changes.map { it.target.name })
        val numberedResult = BatchRename.execute(numbered)
        assertTrue(numberedResult.ok)
        assertTrue(File(dir, "x_01.txt").isFile && File(dir, "b_02.txt").isFile)

        val regex = BatchRename.plan(listOf(File(dir, "x_01.txt")), BatchRenameRule(find = "([a-z])_(\\d+)", replacement = "\$2-\$1", regex = true))
        assertTrue(regex.valid)
        assertEquals("01-x.txt", regex.changes.single().target.name)

        val invalidRegex = BatchRename.plan(listOf(c), BatchRenameRule(find = "(", regex = true))
        assertFalse(invalidRegex.valid)
        assertTrue(invalidRegex.errors.single().startsWith("INVALID_REGEX"))

        val conflictDir = tmp.newFolder("rename-conflict")
        val x = File(conflictDir, "x.txt").apply { writeText("X") }
        File(conflictDir, "y.txt").writeText("Y")
        val exists = BatchRename.plan(listOf(x), BatchRenameRule(find = "x", replacement = "y"))
        assertFalse(exists.valid)
        assertTrue(exists.errors.contains("TARGET_EXISTS:y.txt"))

        val dupDir = tmp.newFolder("rename-dup")
        val d1 = File(dupDir, "one.txt").apply { writeText("1") }
        val d2 = File(dupDir, "two.txt").apply { writeText("2") }
        val duplicate = BatchRename.plan(listOf(d1, d2), BatchRenameRule(template = "same"))
        assertFalse(duplicate.valid)
        assertTrue(duplicate.errors.any { it.startsWith("DUPLICATE_TARGET:same.txt") })

        val cycleDir = tmp.newFolder("rename-cycle")
        val first = File(cycleDir, "first.txt").apply { writeText("first") }
        val second = File(cycleDir, "second.txt").apply { writeText("second") }
        val cycle = BatchRenamePlan(listOf(
            BatchRenameChange(first, File(cycleDir, "second.txt")),
            BatchRenameChange(second, File(cycleDir, "first.txt")),
        ), emptyList())
        val cycleResult = BatchRename.execute(cycle)
        assertTrue(cycleResult.errors.toString(), cycleResult.ok)
        assertEquals("first", File(cycleDir, "second.txt").readText())
        assertEquals("second", File(cycleDir, "first.txt").readText())

        val missing = BatchRename.plan(listOf(File(dir, "missing.txt")), BatchRenameRule(find = "a", replacement = "b"))
        assertFalse(missing.valid)
        assertTrue(missing.errors.single().startsWith("MISSING_SOURCE"))
    }

    @Test fun archiveConverterPureRulesAndZipConversionCore() {
        assertEquals(listOf("zip", "7z", "tar"), ArchiveConverter.formats)
        assertEquals(listOf("7z", "tar"), ArchiveConverter.targetsFor("zip"))
        assertEquals("zip", ArchiveConverter.extensionFor("zip"))
        assertEquals("demo-converted", ArchiveConverter.defaultOutputBase(File("/tmp/demo.zip"), "7z"))
        assertEquals("demo", ArchiveConverter.sanitizeBaseName("demo.zip", "zip"))
        assertEquals("demo", ArchiveConverter.sanitizeBaseName(" demo ", "tar"))
        assertNull(ArchiveConverter.sanitizeBaseName("a/b", "zip"))
        assertNull(ArchiveConverter.sanitizeBaseName("..", "7z"))
        val dir = tmp.newFolder("archive-names")
        assertEquals("demo.tar", ArchiveConverter.outputFile(dir, "demo", "tar").name)
        val conflict = File(dir, "same.tar").apply { writeText("x") }
        assertEquals("same (1).tar", ArchiveConverter.outputFile(dir, "same", "tar").name)
        assertTrue(conflict.isFile)
    }

}
