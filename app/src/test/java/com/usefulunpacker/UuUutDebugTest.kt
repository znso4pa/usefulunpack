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

/** 7.3 debug & UU/UUT polish wave: CLI validation, pipe filters, MCP flags and UUT engines. */
class UuUutDebugTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun ctx(cwd: File) = UuCommands.Ctx(null, cwd)

    @Test fun treePrintsOneLinePerEntryAndValidatesDepth() {
        val dir = tmp.newFolder("treefix")
        File(dir, "a.txt").writeText("x")
        File(dir, "sub").mkdirs()
        File(dir, "sub/b.txt").writeText("y")
        val r = UuCommands.dispatch(listOf("tree", "."), ctx(dir))
        assertEquals(r.text, 0, r.exitCode)
        val lines = r.text.lines()
        assertEquals(lines.joinToString("\n"), 4, lines.size)
        assertEquals("a.txt appears exactly once", 1, Regex("a\\.txt").findAll(r.text).count())
        assertEquals(2, UuCommands.dispatch(listOf("tree", ".", "nope"), ctx(dir)).exitCode)
        assertEquals(2, UuCommands.dispatch(listOf("tree", ".", "1", "extra"), ctx(dir)).exitCode)
    }

    @Test fun hexEncDuAndFindValidateNumericArguments() {
        val dir = tmp.newFolder("argcheck")
        File(dir, "a.bin").writeBytes(byteArrayOf(1, 2, 3, 4))
        File(dir, "a.txt").writeText("x")
        val c = ctx(dir)
        // uu hex: bad offset/len must not silently default to 0/512
        assertEquals(2, UuCommands.dispatch(listOf("hex", "a.bin", "nope"), c).exitCode)
        assertEquals(2, UuCommands.dispatch(listOf("hex", "a.bin", "-1"), c).exitCode)
        assertEquals(2, UuCommands.dispatch(listOf("hex", "a.bin", "0", "0"), c).exitCode)
        assertEquals(0, UuCommands.dispatch(listOf("hex", "a.bin", "1", "2", "-j"), c).exitCode)
        // uu enc takes 3 or 4 positionals, not more
        assertEquals(2, UuCommands.dispatch(listOf("enc", "a.txt", "auto", "utf-8", "out.txt", "extra"), c).exitCode)
        // uu du rejects bad -d / -n instead of coercing to zero
        assertEquals(2, UuCommands.dispatch(listOf("du", ".", "-d", "0"), c).exitCode)
        assertEquals(2, UuCommands.dispatch(listOf("du", ".", "-d", "nope"), c).exitCode)
        assertEquals(2, UuCommands.dispatch(listOf("du", ".", "-n", "51"), c).exitCode)
        assertEquals(0, UuCommands.dispatch(listOf("du", ".", "-d", "1", "-n", "1"), c).exitCode)
        // uu find validates depth and rejects extra positionals
        assertEquals(2, UuCommands.dispatch(listOf("find", ".", "*.txt", "nope"), c).exitCode)
        assertEquals(2, UuCommands.dispatch(listOf("find", ".", "*.txt", "1", "extra"), c).exitCode)
        assertEquals(0, UuCommands.dispatch(listOf("find", ".", "*.txt", "1"), c).exitCode)
    }

    @Test fun mcpCommandAcceptsHexDisasmAndDraftFlagsAndChecksOnlyRealPaths() {
        val hex = McpCommand.parse(listOf("uu", "hex", "a.bin", "0", "16", "-j"))
        assertEquals(listOf("a.bin"), hex.pathsToCheck)
        val disasm = McpCommand.parse(listOf("uu", "disasm", "a.bin", "0", "8", "--arch", "x64", "--max", "4", "--text"))
        assertEquals(listOf("a.bin", "0", "8"), disasm.pathsToCheck)
        val open = McpCommand.parse(listOf("uu", "draft", "open", "src.txt", "--source", "UTF-8", "--target", "UTF-8"))
        assertEquals(listOf("src.txt"), open.pathsToCheck)
        // Non-path positionals (action, id, row, translation text) must not enter path validation.
        val edit = McpCommand.parse(listOf("uu", "draft", "edit", "DRAFT", "0", "a/b..c", "--rev", "2"))
        assertEquals(emptyList<String>(), edit.pathsToCheck)
        val confirm = McpCommand.parse(listOf("uu", "draft", "confirm", "DRAFT", "0", "--rev", "2", "--unconfirm"))
        assertEquals(emptyList<String>(), confirm.pathsToCheck)
        assertEquals(3, McpCommand.script(
            "uu draft open src.txt --source UTF-8\nuu hex a.bin 0 4 -j\nuu disasm a.bin --arch x64 --max 4 --text"
        ).size)
        assertThrows(McpInputException::class.java) {
            McpCommand.parse(listOf("uu", "draft", "open", "src.txt", "--bogus", "1"))
        }
    }

    @Test fun pipeFiltersNormalizeLinesAndSupportNewOptions() {
        // empty input is zero lines; trailing newline does not add a phantom line
        assertEquals("0", UuCommands.pipeFilter(listOf("wc", "-l"), "")!!.first)
        assertEquals("2", UuCommands.pipeFilter(listOf("wc", "-l"), "a\nb\n")!!.first)
        assertEquals("2 3 14", UuCommands.pipeFilter(listOf("wc"), "one two\nthree\n")!!.first)
        assertEquals("3", UuCommands.pipeFilter(listOf("wc", "-w"), "one two\nthree\n")!!.first)
        assertEquals("14", UuCommands.pipeFilter(listOf("wc", "-c"), "one two\nthree\n")!!.first)
        assertEquals(2, UuCommands.pipeFilter(listOf("wc", "-x"), "a\nb")!!.second)
        // head / tail accept -n N, -N and invalid counts fail
        val five = "1\n2\n3\n4\n5"
        assertEquals("1\n2", UuCommands.pipeFilter(listOf("head", "-n", "2"), five)!!.first)
        assertEquals("1", UuCommands.pipeFilter(listOf("head", "-1"), five)!!.first)
        assertEquals("5", UuCommands.pipeFilter(listOf("tail", "-n", "1"), five)!!.first)
        assertEquals("4\n5", UuCommands.pipeFilter(listOf("tail", "-2"), five)!!.first)
        assertEquals(2, UuCommands.pipeFilter(listOf("head", "-n", "x"), five)!!.second)
        assertEquals(2, UuCommands.pipeFilter(listOf("tail", "1", "2"), five)!!.second)
        // grep flags: -v, -c, -n, combined -iv
        val words = "alpha\nBETA\ngamma"
        assertEquals("BETA\ngamma", UuCommands.pipeFilter(listOf("grep", "-v", "alpha"), words)!!.first)
        assertEquals("1", UuCommands.pipeFilter(listOf("grep", "-c", "BETA"), words)!!.first)
        assertEquals(1, UuCommands.pipeFilter(listOf("grep", "-c", "zzz"), words)!!.second)
        assertEquals("2:BETA", UuCommands.pipeFilter(listOf("grep", "-n", "-i", "beta"), words)!!.first)
        assertEquals("alpha\ngamma", UuCommands.pipeFilter(listOf("grep", "-iv", "beta"), words)!!.first)
    }

    @Test fun pipeSortAndUniqSupportCombinedFlags() {
        val numbers = "10\n2\n2\n3"
        assertEquals("2\n2\n3\n10", UuCommands.pipeFilter(listOf("sort", "-n"), numbers)!!.first)
        assertEquals("10\n3\n2\n2", UuCommands.pipeFilter(listOf("sort", "-nr"), numbers)!!.first)
        assertEquals("2\n3\n10", UuCommands.pipeFilter(listOf("sort", "-nu"), numbers)!!.first)
        assertEquals("-3\n2.5\n10", UuCommands.pipeFilter(listOf("sort", "-n"), "10\n2.5\n-3")!!.first)
        assertEquals(2, UuCommands.pipeFilter(listOf("sort", "-n", "extra"), numbers)!!.second)
        val repeated = "a\na\nb\na"
        assertEquals("2 a\n1 b\n1 a", UuCommands.pipeFilter(listOf("uniq", "-c"), repeated)!!.first)
        assertEquals("a", UuCommands.pipeFilter(listOf("uniq", "-d"), repeated)!!.first)
        assertEquals("b\na", UuCommands.pipeFilter(listOf("uniq", "-u"), repeated)!!.first)
        assertEquals("2 a", UuCommands.pipeFilter(listOf("uniq", "-cd"), repeated)!!.first)
        assertEquals("a\nb\na", UuCommands.pipeFilter(listOf("uniq"), "a\na\nb\na\n")!!.first)
        assertEquals(2, UuCommands.pipeFilter(listOf("uniq", "-x"), repeated)!!.second)
    }

    @Test fun uutInlineIfKeepsQuotedThenAndConditionsExpandVariables() {
        val parsed = UutParser.parse("if v = \"a then b\" then echo ok")[0] as UutStmt.IfInline
        assertEquals("a then b", (parsed.cond as UutCond.VarCmp).value)
        assertEquals("echo ok", parsed.rawCmd)
        val existVar = UutParser.parse("if exists_flag = 1 then echo x")[0] as UutStmt.IfInline
        assertEquals("exists_flag", (existVar.cond as UutCond.VarCmp).name)

        val root = tmp.newFolder().canonicalFile
        val workspace = McpWorkspace(root)
        val worker = McpArchiveWorker(workspace)
        McpTasks(execute = worker::execute).use { tasks ->
            val runtime = WorkspaceSkillRuntime(workspace, tasks)
            val script = """
                set a = 5
                set b = 5
                if a = ${'$'}b
                  echo same
                else
                  echo diff
                end
                assert a = ${'$'}b
                assert a >= ${'$'}b
            """.trimIndent()
            val result = runtime.invokeSkill("RUN_UUT", JSONObject().put("script", script).put("waitMs", 15000))
            assertFalse(result.isError)
            assertEquals(result.data.toString(), "SUCCESS", result.data.getString("state"))
            assertTrue(result.data.getString("stdout"), result.data.getString("stdout").contains("same"))
            assertFalse(result.data.getString("stdout").contains("diff"))
        }
    }

    @Test fun mcpPipelineContinuesAfterNonZeroAndRedirectKeepsExitCode() {
        val root = tmp.newFolder().canonicalFile
        File(root, "a.bin").writeBytes(byteArrayOf(0, 1, 2))
        File(root, "b.bin").writeBytes(byteArrayOf(0, 9, 2))
        val workspace = McpWorkspace(root)
        val worker = McpArchiveWorker(workspace)
        McpTasks(execute = worker::execute).use { tasks ->
            val runtime = WorkspaceSkillRuntime(workspace, tasks)
            // uu cmp -l exits 1 on differences, but its listing still flows into wc.
            val piped = runtime.invokeSkill("RUN_UUT", JSONObject()
                .put("script", "uu cmp -l a.bin b.bin | wc -l").put("waitMs", 15000))
            assertFalse(piped.isError)
            assertEquals(piped.data.toString(), "SUCCESS", piped.data.getString("state"))
            assertEquals("3", piped.data.getString("stdout").trim())

            // A redirect must still write on exit 1 and preserve that exit code.
            val redirect = runtime.invokeSkill("RUN_UUT", JSONObject()
                .put("script", "uu cmp -l a.bin b.bin > diff.txt").put("waitMs", 15000))
            assertFalse(redirect.isError)
            assertEquals(redirect.data.toString(), "FAILED", redirect.data.getString("state"))
            assertEquals(1, redirect.data.getInt("exitCode"))
            assertTrue(File(root, "diff.txt").isFile)
            assertEquals(3, File(root, "diff.txt").readLines().size)
            val outputs = redirect.data.getJSONArray("outputs")
            assertEquals(listOf("diff.txt"), List(outputs.length()) { outputs.getString(it) })
        }
    }
}
