package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PlatformCommandsTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun workspaceCommandsInitializeReportAndConfigure() {
        val root = tmp.newFolder("ws")
        val ctx = UuCommands.Ctx(null, root)
        assertEquals(0, UuCommands.dispatch(listOf("workspace", "status", "-j"), ctx).exitCode)
        val statusBefore = JSONObject(UuCommands.dispatch(listOf("workspace", "status", "-j"), ctx).text)
        assertFalse(statusBefore.getBoolean("project"))
        val init = UuCommands.dispatch(listOf("workspace", "init", "Demo"), ctx)
        assertEquals(0, init.exitCode)
        assertTrue(init.text.contains("initialized"))
        val initJson = JSONObject(UuCommands.dispatch(listOf("workspace", "status", "-j"), ctx).text)
        assertTrue(initJson.getBoolean("project"))
        assertEquals("Demo", initJson.getString("name"))
        assertEquals(0, UuCommands.dispatch(listOf("workspace", "set", "parallel", "4"), ctx).exitCode)
        assertEquals(0, UuCommands.dispatch(listOf("workspace", "set", "plugin-whitelist", "sample-uupk,other"), ctx).exitCode)
        val after = WorkspaceProject.open(root)!!
        assertEquals(4, after.config.parallel)
        assertEquals(listOf("sample-uupk", "other"), after.config.pluginWhitelist)
        assertTrue(UuCommands.dispatch(listOf("workspace", "set", "encoding", "BOGUS"), ctx).exitCode != 0)
        assertTrue(UuCommands.dispatch(listOf("workspace", "bogus"), ctx).exitCode == 2)
    }

    @Test fun workflowCommandsListInstallRunExportAndTaskRecovery() {
        TaskKernel.resetForTests(tmp.newFolder("tasks"))
        WorkflowRepository.resetForTests(tmp.newFolder("workflows"))
        val root = tmp.newFolder("ws")
        val ctx = UuCommands.Ctx(null, root)
        val list = UuCommands.dispatch(listOf("workflow", "list", "-j"), ctx)
        assertEquals(0, list.exitCode)
        assertTrue(list.text.contains("workspace-overview"))
        val pkgJson = JSONObject().put("schema", 1).put("id", "copy-check").put("name", "Copy check")
            .put("steps", JSONArray()
                .put(JSONObject().put("name", "init").put("command", "uu workspace init"))
                .put(JSONObject().put("name", "copy").put("command", "uu cp input.txt artifacts/copied.txt")))
            .toString()
        root.resolve("copy-check.json").writeText(pkgJson)
        root.resolve("input.txt").writeText("payload")
        val install = UuCommands.dispatch(listOf("workflow", "install", "copy-check.json"), ctx)
        assertEquals(install.text, 0, install.exitCode)
        assertTrue(WorkflowRepository.get("copy-check") != null)
        val run = UuCommands.dispatch(listOf("workflow", "run", "copy-check", "-j"), ctx)
        assertEquals(run.text, 0, run.exitCode)
        val result = JSONObject(run.text)
        assertEquals("SUCCESS", result.getString("state"))
        assertEquals("payload", root.resolve("artifacts/copied.txt").readText())
        val export = UuCommands.dispatch(listOf("workflow", "export", "copy-check", "exported.uuwf"), ctx)
        assertEquals(export.text, 0, export.exitCode)
        assertTrue(root.resolve("exported.uuwf").readText().contains("copy-check"))
        val taskId = result.getString("taskId")
        val status = UuCommands.dispatch(listOf("task", "status", taskId, "-j"), ctx)
        assertEquals(0, status.exitCode)
        assertEquals("SUCCESS", JSONObject(status.text).getString("state"))
        val tasks = UuCommands.dispatch(listOf("task", "list", "-j"), ctx)
        assertEquals(0, tasks.exitCode)
        assertTrue(tasks.text.contains(taskId))
        // Waiting task without recovery handler cannot be retried, but manual resolve works.
        TaskKernel.startChain("chain-test","extract")
        TaskKernel.finishChain("chain-test","FAILED")
        assertTrue(UuCommands.dispatch(listOf("task", "retry", "chain-test"), ctx).exitCode != 0)
        assertEquals(0, UuCommands.dispatch(listOf("task", "resolve", "chain-test", "manual"), ctx).exitCode)
        assertEquals(TaskState.RESOLVED, TaskKernel.get("chain-test")!!.state)
        assertTrue(WorkflowRepository.remove("copy-check"))
    }

    @Test fun mcpCommandParsingAcceptsPlatformCommandsAndValidatesPaths() {
        val parsedTask = McpCommand.parse(listOf("uu", "task", "status", "abc-1", "-j"))
        assertTrue(parsedTask.pathsToCheck.isEmpty())
        val parsedWorkflow = McpCommand.parse(listOf("uu", "workflow", "install", "tools/demo.json"))
        assertEquals(listOf("tools/demo.json"), parsedWorkflow.pathsToCheck)
        val parsedPlugin = McpCommand.parse(listOf("uu", "plugin", "call", "sample-uupk", "extract", "a.uupk", "out"))
        assertEquals(listOf("a.uupk", "out"), parsedPlugin.pathsToCheck)
        val parsedWorkspace = McpCommand.parse(listOf("uu", "workspace", "set", "parallel", "2"))
        assertTrue(parsedWorkspace.pathsToCheck.isEmpty())
        val pluginList = UuCommands.Ctx(null, tmp.newFolder("empty"))
        val result = UuCommands.dispatch(listOf("plugin", "list"), pluginList)
        assertEquals(0, result.exitCode)
    }
}
