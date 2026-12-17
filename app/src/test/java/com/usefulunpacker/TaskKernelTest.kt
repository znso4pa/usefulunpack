package com.usefulunpacker

import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class TaskKernelTest {
    @get:Rule val tmp = TemporaryFolder()

    @After fun cleanup() {
        TaskKernel.resetQuotaForTests()
    }

    @Test fun chainsPersistStepsOutputsWorkspaceAuditAndInterruptedState() {
        val tasksDir = tmp.newFolder("tasks")
        TaskKernel.resetForTests(tasksDir)
        val workspace = tmp.newFolder("workspace")
        val project = WorkspaceProject.initialize(workspace)
        WorkspaceContext.with(workspace) { TaskKernel.startChain("chain-1", "uu_l") }
        TaskKernel.noteStep("chain-1", "list_entries", "RUNNING")
        TaskKernel.noteStep("chain-1", "list_entries", "SUCCESS")
        val output = File(workspace, "artifacts/out.txt")
        TaskKernel.addOutput("chain-1", output.absolutePath)
        TaskKernel.finishChain("chain-1", "SUCCESS")
        TaskKernel.flushForTests()

        val done = TaskKernel.get("chain-1")!!
        assertEquals(TaskState.SUCCESS, done.state)
        assertEquals(TaskSource.CLI, done.source)
        assertEquals(listOf(output.absolutePath), done.outputs)
        assertEquals(1, done.steps.size)
        assertEquals("SUCCESS", done.steps.single().state)
        assertTrue(File(project.chainsDir, "chain-1.json").isFile)

        WorkspaceContext.with(workspace) { TaskKernel.startChain("chain-2", "agent_session_abc") }
        TaskKernel.flushForTests()
        TaskKernel.resetForTests(tasksDir)
        val interrupted = TaskKernel.get("chain-2")!!
        assertEquals(TaskState.INTERRUPTED, interrupted.state)
        assertEquals(TaskSource.AGENT, interrupted.source)
        assertEquals("INTERRUPTED", interrupted.errorCode)
        assertTrue(interrupted.workspace!!.endsWith("workspace"))
        assertTrue(TaskKernel.get("chain-1")!!.outputs.contains(output.absolutePath))
    }

    @Test fun recoveryHandlerRetrySkipAndManualResolve() {
        TaskKernel.resetForTests(tmp.newFolder("tasks"))
        var calls = 0
        val spec = JSONObject().put("type", "unit-recovery")
        TaskKernel.registerRecoveryHandler("unit-recovery") { action, record ->
            calls++
            if (action.optString("action") == "skip") TaskKernel.resolve(record.id, "skipped-step")
            else TaskKernel.resolve(record.id, "retried")
            true
        }
        TaskKernel.startChain("chain-r", "workflow_demo")
        TaskKernel.recordFailure("chain-r", "COMMAND", "step failed")
        TaskKernel.attachRecovery("chain-r", spec)
        TaskKernel.finishChain("chain-r", "FAILED")
        assertTrue(TaskKernel.canRetry("chain-r"))
        assertTrue(TaskKernel.skip("chain-r"))
        assertEquals(1, calls)
        assertEquals(TaskState.RESOLVED, TaskKernel.get("chain-r")!!.state)
        assertEquals("skipped-step", TaskKernel.get("chain-r")!!.manualResolution)

        TaskKernel.startChain("chain-m", "extract")
        TaskKernel.finishChain("chain-m", "FAILED")
        assertFalse(TaskKernel.canRetry("chain-m"))
        assertTrue(TaskKernel.resolve("chain-m", "manual-takeover"))
        assertEquals(TaskState.RESOLVED, TaskKernel.get("chain-m")!!.state)
        assertEquals("manual-takeover", TaskKernel.get("chain-m")!!.manualResolution)
    }

    @Test fun quotaAdmissionIsPerSourceReentrantAndReleases() {
        TaskKernel.resetForTests(tmp.newFolder("tasks"), TaskQuota(
            maxActive = 2,
            perSource = mapOf(
                TaskSource.UI to 2, TaskSource.CLI to 2, TaskSource.MCP to 1,
                TaskSource.AGENT to 1, TaskSource.UUT to 1, TaskSource.SYSTEM to 1,
            ),
        ))
        assertTrue(TaskKernel.tryAcquireQuota("u1", TaskSource.UUT))
        assertTrue(TaskKernel.tryAcquireQuota("u1", TaskSource.UUT))
        assertFalse(TaskKernel.tryAcquireQuota("u2", TaskSource.UUT))
        assertTrue(TaskKernel.tryAcquireQuota("m1", TaskSource.MCP))
        assertFalse(TaskKernel.tryAcquireQuota("m2", TaskSource.MCP))
        TaskKernel.releaseQuota("u1")
        assertTrue(TaskKernel.tryAcquireQuota("u2", TaskSource.UUT))
        assertFalse(TaskKernel.tryAcquireQuota("c1", TaskSource.CLI)) // maxActive reached
    }
}
