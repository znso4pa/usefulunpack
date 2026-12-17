package com.usefulunpacker

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkflowTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun cleanup() {
        TaskKernel.resetQuotaForTests()
    }

    @Test fun installExportRemoveAndRejectUnsafeCommands() {
        WorkflowRepository.resetForTests(tmp.newFolder("workflows"))
        val text = JSONObject()
            .put("schema", 1).put("id", "demo-copy").put("name", "Demo copy").put("version", "1.0")
            .put("description", "test")
            .put("steps", org.json.JSONArray().put(JSONObject().put("name", "status").put("command", "uu workspace status")))
            .toString()
        val pkg = WorkflowRepository.install(text)
        assertEquals("demo-copy", pkg.id)
        assertNotNull(WorkflowRepository.get("demo-copy"))
        assertTrue(WorkflowRepository.exportText("demo-copy")!!.contains("uu workspace status"))
        assertTrue(WorkflowRepository.skills().any { it.name == "WORKFLOW_DEMO_COPY" })
        assertTrue(WorkflowRepository.remove("demo-copy"))
        assertFalse(WorkflowRepository.remove("demo-copy"))

        fun rejects(id: String, command: String) {
            val json = JSONObject().put("schema", 1).put("id", id).put("name", "bad")
                .put("steps", org.json.JSONArray().put(JSONObject().put("name", "s").put("command", command))).toString()
            try {
                WorkflowRepository.parse(json)
                error("must reject: $command")
            } catch (_: McpInputException) { }
        }
        rejects("bad1", "sh -c echo hi")
        rejects("bad2", "uu workspace status ; uu rm .")
        rejects("bad3", "uu workspace status | grep x")
        rejects("bad4", "uu workspace status > out.txt")
        rejects("bad5", "uu no-such-command")
        rejects("bad6", "uu cat \"../outside.txt\"")
    }

    @Test fun runsWorkflowInWorkspaceAndBindsProjectChain() {
        TaskKernel.resetForTests(tmp.newFolder("tasks"))
        WorkflowRepository.resetForTests(tmp.newFolder("workflows"))
        val workspace = tmp.newFolder("game")
        val pkg = WorkflowRepository.install(JSONObject()
            .put("schema", 1).put("id", "init-and-tree").put("name", "Init and tree")
            .put("steps", org.json.JSONArray()
                .put(JSONObject().put("name", "init").put("command", "uu workspace init"))
                .put(JSONObject().put("name", "status").put("command", "uu workspace status -j"))
                .put(JSONObject().put("name", "tree").put("command", "uu tree sources 1")))
            .toString())
        val result = WorkflowRunner.runPackage(pkg, workspace)
        assertEquals("SUCCESS", result.getString("state"))
        val taskId = result.getString("taskId")
        val record = TaskKernel.get(taskId)!!
        assertEquals(TaskState.SUCCESS, record.state)
        assertEquals(TaskSource.UUT, record.source)
        assertEquals(3, record.plan.size)
        assertTrue(record.steps.any { it.name.startsWith("step_2_") && it.state == "SUCCESS" })
        val project = WorkspaceProject.open(workspace) ?: error("project should be initialized")
        assertTrue(project.sourcesDir.isDirectory)
        assertTrue(File(project.chainsDir, "$taskId.json").isFile)
        TaskKernel.flushForTests()
    }

    @Test fun failedStepCanBeSkippedAndContinuedThroughRecoveryHandler() {
        val tasksDir = tmp.newFolder("tasks")
        TaskKernel.resetForTests(tasksDir)
        WorkflowRepository.resetForTests(tmp.newFolder("workflows"))
        val workspace = tmp.newFolder("recover")
        val pkg = WorkflowRepository.install(JSONObject()
            .put("schema", 1).put("id", "recover-demo").put("name", "Recovery")
            .put("steps", org.json.JSONArray()
                .put(JSONObject().put("name", "init").put("command", "uu workspace init"))
                .put(JSONObject().put("name", "missing").put("command", "uu cat missing.txt"))
                .put(JSONObject().put("name", "after").put("command", "uu mkdir after")))
            .toString())
        val failed = WorkflowRunner.runPackage(pkg, workspace)
        assertEquals("FAILED", failed.getString("state"))
        assertEquals(2, failed.getInt("failedStep"))
        val oldId = failed.getString("taskId")
        val old = TaskKernel.get(oldId)!!
        assertEquals(TaskState.FAILED, old.state)
        assertNotNull(old.recovery)
        assertTrue(TaskKernel.canRetry(oldId))
        assertTrue(TaskKernel.retry(oldId))
        assertEquals(TaskState.RESOLVED, TaskKernel.get(oldId)!!.state)
        val retries = TaskKernel.list().filter { it.retryOf == oldId }
        assertEquals(1, retries.size)
        assertEquals(TaskState.FAILED, retries.single().state) // missing.txt still fails on retry

        // Skip the failing step and continue with the remaining step.
        val secondId = retries.single().id
        assertTrue(TaskKernel.skip(secondId))
        assertEquals(TaskState.RESOLVED, TaskKernel.get(secondId)!!.state)
        val third = TaskKernel.list().last { it.retryOf == secondId }
        assertEquals(TaskState.SUCCESS, third.state)
        assertTrue(File(workspace, "after").isDirectory)
        TaskKernel.flushForTests()
    }

    @Test fun workspaceStepsShareOneChainAndRecordArtifacts() {
        TaskKernel.resetForTests(tmp.newFolder("tasks"))
        WorkflowRepository.resetForTests(tmp.newFolder("workflows"))
        val workspace = tmp.newFolder("project-flow")
        File(workspace, "source.txt").writeText("line one\nline two\n")
        val pkg = WorkflowRepository.install(JSONObject()
            .put("schema", 1).put("id", "copy-and-check").put("name", "Copy and check")
            .put("steps", org.json.JSONArray()
                .put(JSONObject().put("name", "init").put("command", "uu workspace init"))
                .put(JSONObject().put("name", "copy").put("command", "uu cp source.txt artifacts/copied.txt"))
                .put(JSONObject().put("name", "check").put("command", "uu check source.txt artifacts/copied.txt"))
                .put(JSONObject().put("name", "hash").put("command", "uu hash artifacts/copied.txt")))
            .toString())
        val result = WorkflowRunner.runPackage(pkg, workspace)
        assertEquals("SUCCESS", result.getString("state"))
        assertEquals("line one\nline two\n", File(workspace, "artifacts/copied.txt").readText())
        val task = TaskKernel.get(result.getString("taskId"))!!
        assertEquals(TaskState.SUCCESS, task.state)
        for (i in 1..4) assertTrue(task.steps.any { it.name.startsWith("step_${i}_") && it.state == "SUCCESS" })
        val project = WorkspaceProject.open(workspace) ?: error("project initialized")
        assertTrue(File(project.chainsDir, "${task.id}.json").isFile)
        TaskKernel.flushForTests()
    }
}
