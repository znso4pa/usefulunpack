package com.usefulunpacker

import com.usefulunpacker.scripttext.ScriptProfileParser
import com.usefulunpacker.scripttext.ScriptProfileStore
import com.usefulunpacker.scripttext.ScriptTemplateFormat
import com.usefulunpacker.scripttext.ScriptTextPipeline
import com.usefulunpacker.scripttext.ScriptTranslations
import com.usefulunpacker.scripttext.ScriptWorkspaceSupport
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScriptLocalizationClosureTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun cleanup() {
        TaskKernel.resetQuotaForTests()
    }

    private fun textProfileJson(id: String, extra: JSONObject.() -> Unit = {}) = JSONObject()
        .put("schema", 1).put("id", id).put("driver", "text")
        .put("extensions", JSONArray(listOf("txt")))
        .put("rules", JSONArray().put(JSONObject().put("name", "10_search").put("pattern", "^(?P<msg>.+)$")))
        .apply(extra)

    @Test fun profileStoreRoundTripWorkspaceEncodingAndDelete() {
        val ws = tmp.newFolder("profile-ws")
        val project = WorkspaceProject.initialize(ws, "ProfileProject")
        project.updateConfig("encoding", "SHIFT-JIS")
        File(ws, "terms.txt").writeText("テスト=测试\nHello=你好\n", Charsets.UTF_8)
        project.updateConfig("dictionary", "terms.txt")

        val adapted = ScriptWorkspaceSupport.loadProfile(ws, ws, "plain-text")
        assertEquals("CP932", adapted.sourceEncoding)
        assertEquals("CP932", adapted.targetEncoding)
        assertEquals("CP932", adapted.toJson().getString("sourceEncoding"))
        assertEquals("CP932", adapted.toJson().getString("targetEncoding"))

        val explicit = ScriptProfileParser.parse(textProfileJson("explicit") {
            put("sourceEncoding", "UTF-8").put("targetEncoding", "GB18030")
        })
        val adaptedExplicit = ScriptWorkspaceSupport.adaptEncoding(explicit, project)
        assertEquals("UTF-8", adaptedExplicit.sourceEncoding)
        assertEquals("GB18030", adaptedExplicit.targetEncoding)

        val saved = ScriptProfileStore.save(ws, textProfileJson("custom").toString())
        assertEquals("custom", saved.id)
        val reloaded = ScriptProfileStore.load(ws, "custom")
        assertFalse(reloaded.sourceEncodingExplicit)
        assertEquals("CP932", ScriptWorkspaceSupport.adaptEncoding(reloaded, project).sourceEncoding)
        assertTrue(ScriptProfileStore.isWorkspaceProfile(ws, "custom"))
        assertTrue(ScriptProfileStore.rawJson(ws, "custom").contains("\"custom\""))
        assertTrue(ScriptProfileStore.rawJson(ws, "plain-text").contains("\"plain-text\""))

        try {
            ScriptProfileStore.save(ws, JSONObject().put("schema", 1).put("id", "plain-text")
                .put("driver", "text").put("extensions", JSONArray(listOf("txt")))
                .put("rules", JSONArray().put(JSONObject().put("name", "10_search").put("pattern", "^(?P<msg>.+)$")))
                .toString())
            error("builtin id overwrite must be rejected")
        } catch (_: McpInputException) { }

        assertTrue(ScriptProfileStore.deleteWorkspace(ws, "custom"))
        assertFalse(ScriptProfileStore.isWorkspaceProfile(ws, "custom"))
        assertFalse(ScriptProfileStore.deleteWorkspace(ws, "plain-text"))
    }

    @Test fun workspaceDictionarySeedsTemplatesAndCliRecordsWorkspaceChain() {
        TaskKernel.resetForTests(tmp.newFolder("tasks"))
        val ws = tmp.newFolder("export-ws")
        val project = WorkspaceProject.initialize(ws, "ExportProject")
        File(ws, "terms.txt").writeText("Hello=你好\n", Charsets.UTF_8)
        project.updateConfig("dictionary", "terms.txt")
        val game = File(ws, "sources/game").apply { mkdirs() }
        File(game, "a.txt").writeText("Hello\nWorld\n")

        val ctx = UuCommands.Ctx(null, ws, str = { id, _ -> "!str:$id" })
        val exported = UuCommands.dispatch(listOf("script", "export", "sources/game", "--profile", "plain-text",
            "-o", "artifacts/template.json", "-j"), ctx)
        assertEquals(exported.text, 0, exported.exitCode)
        val template = JSONObject(File(ws, "artifacts/template.json").readText(Charsets.UTF_8))
        assertEquals("你好", template.getString("Hello"))
        assertEquals("", template.getString("World"))

        val extraction = ScriptTextPipeline.extract(game, ScriptWorkspaceSupport.loadProfile(ws, game, "plain-text"))
        val items = JSONArray(ScriptWorkspaceSupport.templateText(extraction, ScriptTemplateFormat.ITEMS, project))
        assertEquals("你好", items.getJSONObject(0).getString("message"))
        assertEquals("World", items.getJSONObject(1).getString("message"))

        TaskKernel.flushForTests()
        val record = TaskKernel.list().firstOrNull { it.feature == "uu_script" }
            ?: error("script command chain missing")
        assertEquals(ws.canonicalPath, record.workspace)
        assertTrue(File(project.chainsDir, "${record.id}.json").isFile)
        assertTrue(record.outputs.any { it.endsWith("artifacts/template.json") })
    }

    @Test fun dryRunPreflightAndCliDryRunNeverCreateOutput() {
        val root = tmp.newFolder("dry")
        File(root, "a.txt").writeText("ABC\n")
        val profile = ScriptProfileParser.parse(textProfileJson("dry-profile").toString())
        val translations = ScriptTranslations.Dictionary(mapOf("ABC" to "XYZ"))
        val out = File(root, "out")
        val preview = ScriptTextPipeline.preflight(root, profile, translations, out)
        assertTrue(preview.dryRun)
        assertEquals(0, preview.filesWritten)
        assertEquals(1, preview.filesPlanned)
        assertEquals(1, preview.changedFiles)
        assertEquals(1, preview.changedPieces)
        assertTrue(preview.errors.isEmpty())
        assertFalse(out.exists())
        assertEquals("ABC\n", File(root, "a.txt").readText())
        assertTrue(ScriptTextPipeline.compileReportJson(preview).getBoolean("dryRun"))
        assertEquals(1, ScriptTextPipeline.compileReportJson(preview).getInt("filesPlanned"))

        File(root, "p.json").writeText(profile.toJson().toString())
        File(root, "t.json").writeText(JSONObject().put("ABC", "XYZ").toString())
        val ctx = UuCommands.Ctx(null, root, str = { id, _ -> "!str:$id" })
        val dry = UuCommands.dispatch(listOf("script", "compile", ".", "--profile", "p.json",
            "--translations", "t.json", "-o", "out", "--dry-run", "-j"), ctx)
        assertEquals(dry.text, 0, dry.exitCode)
        val dryJson = JSONObject(dry.text)
        assertTrue(dryJson.getBoolean("dryRun"))
        assertEquals(1, dryJson.getInt("filesPlanned"))
        assertEquals(0, dryJson.getInt("filesWritten"))
        assertFalse(out.exists())
        assertTrue(McpCommand.parse(listOf("uu", "script", "compile", ".", "--profile", "p.json",
            "--translations", "t.json", "-o", "out", "--dry-run", "-j")).pathsToCheck.containsAll(listOf("p.json", "t.json", "out")))

        val real = UuCommands.dispatch(listOf("script", "compile", ".", "--profile", "p.json",
            "--translations", "t.json", "-o", "out", "-j"), ctx)
        assertEquals(real.text, 0, real.exitCode)
        assertEquals("XYZ\n", File(out, "a.txt").readText())
        assertEquals("ABC\n", File(root, "a.txt").readText())

        val fixedRoot = tmp.newFolder("dry-error")
        File(fixedRoot, "f.dat").writeBytes("ABCD".toByteArray(Charsets.UTF_8))
        val fixed = ScriptProfileParser.parse(JSONObject()
            .put("schema", 1).put("id", "fixed").put("driver", "bin")
            .put("extensions", JSONArray(listOf("dat")))
            .put("separatorMode", "literal").put("separator", "")
            .put("rules", JSONArray().put(JSONObject().put("name", "10_search").put("pattern", "^(?P<msg>.+)$")))
            .put("options", JSONObject().put("lengthPolicy", "preserve").put("padHex", "20"))
            .toString())
        val errorPreview = ScriptTextPipeline.preflight(fixedRoot, fixed,
            ScriptTranslations.Dictionary(mapOf("ABCD" to "TOO_LONG")), File(fixedRoot, "out"))
        assertTrue(errorPreview.dryRun)
        assertTrue(errorPreview.errors.any { it.contains("TRANSLATION_TOO_LONG") })
        assertFalse(File(fixedRoot, "out").exists())
    }

    @Test fun builtinScriptWorkflowsRunExtractAndCompileWithinWorkspace() {
        TaskKernel.resetForTests(tmp.newFolder("tasks"))
        WorkflowRepository.resetForTests(tmp.newFolder("workflows"))
        val ws = tmp.newFolder("workflow-ws")
        val game = File(ws, "sources/game").apply { mkdirs() }
        File(game, "a.txt").writeText("Hello\n")

        val extract = WorkflowRepository.get("script-extract") ?: error("script-extract builtin missing")
        val extractRun = WorkflowRunner.runPackage(extract, ws, variables = mapOf(
            "source" to "sources/game", "profile" to "plain-text", "format" to "dict",
            "output" to "artifacts/template.json",
        ))
        assertEquals(extractRun.toString(), "SUCCESS", extractRun.optString("state"))
        val template = JSONObject(File(ws, "artifacts/template.json").readText(Charsets.UTF_8))
        assertTrue(template.has("Hello"))
        assertTrue(WorkflowRepository.list().any { it.id == "script-compile" })

        File(ws, "translations.json").writeText(JSONObject().put("Hello", "你好").toString())
        val compile = WorkflowRepository.get("script-compile") ?: error("script-compile builtin missing")
        val compileRun = WorkflowRunner.runPackage(compile, ws, variables = mapOf(
            "source" to "sources/game", "profile" to "plain-text",
            "translations" to "translations.json", "output" to "artifacts/compiled", "write" to "yes",
        ))
        assertEquals(compileRun.toString(), "SUCCESS", compileRun.optString("state"))
        assertEquals("你好\n", File(ws, "artifacts/compiled/a.txt").readText(Charsets.UTF_8))
        val record = TaskKernel.get(compileRun.getString("taskId")) ?: error("task missing")
        assertTrue(record.steps.any { it.name.startsWith("step_4_") && it.state == "SUCCESS" })
        assertTrue(record.steps.any { it.name.startsWith("step_5_") && it.state == "SUCCESS" })
        assertTrue(File(WorkspaceProject.open(ws)!!.chainsDir, "${record.id}.json").isFile)
        TaskKernel.flushForTests()
    }
}
