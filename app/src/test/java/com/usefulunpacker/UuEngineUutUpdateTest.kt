package com.usefulunpacker

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** 7.3 CLI/UUT wave: engine extraction command, assert/modulo and extra pipe filters. */
class UuEngineUutUpdateTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun str(): StrFn = { id, args -> "!str:$id" + args.joinToString("") { "[$it]" } }

    @Test fun engineCommandReturnsBoundedTextAndJson() {
        val root = tmp.newFolder()
        val game = File(root, "game").apply { mkdirs() }
        File(game, "scenario").mkdirs()
        File(game, "scenario/start.ks").writeText("[name text=\"Alice\"]\nHello [r]\n")
        val ctx = UuCommands.Ctx(null, root, str = str())
        val text = UuCommands.dispatch(listOf("engine", "game"), ctx)
        assertEquals(0, text.exitCode)
        assertTrue(text.text, text.text.contains("start.ks:2"))
        assertTrue(text.text, text.text.contains("Alice"))
        assertTrue(text.text, text.text.contains("Hello"))
        val json = UuCommands.dispatch(listOf("engine", "game", "-j", "--limit", "1"), ctx)
        assertEquals(0, json.exitCode)
        val report = JSONObject(json.text)
        assertEquals(2, report.getInt("total"))
        assertTrue(report.getBoolean("truncated"))
        val lines = report.getJSONArray("lines")
        assertEquals(1, lines.length())
        assertEquals("scenario/start.ks", lines.getJSONObject(0).getString("path"))
        assertEquals("Alice", lines.getJSONObject(0).getString("text"))
        assertEquals("name", lines.getJSONObject(0).getString("kind"))
        assertEquals(1, UuCommands.dispatch(listOf("engine", "game", "--unknown"), ctx).exitCode)
        assertEquals(2, UuCommands.dispatch(listOf("engine", "game", "--limit", "0"), ctx).exitCode)
        val file = File(root, "not-folder").apply { writeText("x") }
        val bad = UuCommands.dispatch(listOf("engine", file.name), ctx)
        assertEquals(1, bad.exitCode)
        assertTrue(bad.text, bad.text.contains("!str:${R.string.cli_engine_need_dir}[not-folder]"))
        val parsed = McpCommand.parse(listOf("uu", "engine", "game", "-j", "--limit", "5"))
        assertEquals(listOf("game"), parsed.pathsToCheck)
    }

    @Test fun pipeFiltersSupportNumericUniqueSortAndUniq() {
        val numbers = "10\n2\n2\n3"
        assertEquals("2\n2\n3\n10", UuCommands.pipeFilter(listOf("sort", "-n"), numbers)?.first)
        assertEquals("2\n3\n10", UuCommands.pipeFilter(listOf("sort", "-n", "-u"), numbers)?.first)
        assertEquals("10\n3\n2", UuCommands.pipeFilter(listOf("sort", "-n", "-r", "-u"), numbers)?.first)
        val repeated = "a\na\nb\na"
        assertEquals("a\nb\na", UuCommands.pipeFilter(listOf("uniq"), repeated)?.first)
        assertEquals("2 a\n1 b\n1 a", UuCommands.pipeFilter(listOf("uniq", "-c"), repeated)?.first)
    }

    @Test fun uutParsesAssertAndEvaluatesModulo() {
        val ast = UutParser.parse("assert answer = xp3\nassert not exist missing.txt\nassert n >= 2")
        assertEquals(3, ast.size)
        val first = ast[0] as UutStmt.Assert
        assertEquals("answer", (first.cond as UutCond.VarCmp).name)
        assertTrue((ast[1] as UutStmt.Assert).cond.let { it is UutCond.Exists && it.negate })
        assertEquals(">=", ((ast[2] as UutStmt.Assert).cond as UutCond.VarCmp).op)
        assertEquals("1", UutParser.evalArith("10 % 3"))
        assertThrows(ArithmeticException::class.java) { UutParser.evalArith("5 % 0") }
    }

    @Test fun mcpUutRunsAssertPassAndStopsOnFailure() {
        val root = tmp.newFolder().canonicalFile
        File(root, "ok.txt").writeText("present")
        val workspace = McpWorkspace(root)
        val worker = McpArchiveWorker(workspace)
        McpTasks(execute = worker::execute).use { tasks ->
            val runtime = WorkspaceSkillRuntime(workspace, tasks)
            val passScript = "set n = 10 % 3\nassert n = 1\nassert exist ok.txt\necho result-\$n"
            val pass = runtime.invokeSkill("RUN_UUT", JSONObject().put("script", passScript).put("waitMs", 15000))
            assertFalse(pass.isError)
            assertEquals("SUCCESS", pass.data.getString("state"))
            assertTrue(pass.data.getString("stdout"), pass.data.getString("stdout").contains("result-1"))
            val fail = runtime.invokeSkill("RUN_UUT", JSONObject().put("script", "assert 1 = 2\necho after")
                .put("waitMs", 15000))
            assertFalse(fail.isError)
            assertEquals("FAILED", fail.data.getString("state"))
            assertEquals(1, fail.data.getInt("exitCode"))
            assertFalse(fail.data.getString("stdout").contains("after"))
            val dry = runtime.invokeSkill("RUN_UUT", JSONObject().put("script", "assert exist ok.txt")
                .put("dryRun", true))
            assertFalse(dry.isError)
            assertTrue(dry.data.getBoolean("dryRun"))
        }
    }
}
