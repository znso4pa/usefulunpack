package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.charset.Charset

class Platform74Test {
    @get:Rule val tmp = TemporaryFolder()

    @After fun cleanup() {
        TaskKernel.resetQuotaForTests()
        MediaPipeline.resetForTests()
    }

    @Test fun taskStoreMigratesLegacyArrayAndPersistsRetrySpecFiltersAndClearHistory() {
        val dir = tmp.newFolder("task-store")
        val legacy = JSONArray().put(JSONObject()
            .put("id", "legacy-1").put("feature", "extract").put("source", "CLI")
            .put("state", "RUNNING").put("priority", 80).put("workspace", JSONObject.NULL)
            .put("plan", JSONArray()).put("steps", JSONArray()).put("outputs", JSONArray())
            .put("errorCode", JSONObject.NULL).put("errorDetail", JSONObject.NULL)
            .put("recovery", JSONObject().put("type", "workflow").put("workflowId", "demo"))
            .put("createdAt", 10L).put("updatedAt", 10L).put("finishedAt", JSONObject.NULL)
            .put("retryOf", JSONObject.NULL).put("manualResolution", JSONObject.NULL))
        File(dir, "task-kernel.json").writeText(legacy.toString())
        TaskKernel.resetForTests(dir)
        val loaded = TaskKernel.get("legacy-1")!!
        assertEquals(TaskState.INTERRUPTED, loaded.state)
        assertEquals("workflow", loaded.recovery!!.getString("type"))
        TaskKernel.startChain("cli-ok", "uu_hash")
        TaskKernel.finishChain("cli-ok", "SUCCESS")
        TaskKernel.flushForTests()

        val persisted = JSONObject(File(dir, "task-kernel.json").readText())
        assertEquals(TASK_STORE_SCHEMA, persisted.getInt("schema"))
        val tasks = persisted.getJSONArray("tasks")
        val legacyJson = (0 until tasks.length()).map(tasks::getJSONObject).first { it.getString("id") == "legacy-1" }
        assertEquals("workflow", legacyJson.getJSONObject("retrySpec").getString("type"))

        val workspace = tmp.newFolder("task-ws")
        TaskKernel.withSource(TaskSource.MCP) { TaskKernel.startChain("mcp-ok", "mcp_uu", workspace) }
        TaskKernel.finishChain("mcp-ok", "SUCCESS")
        TaskKernel.withSource(TaskSource.MCP) { TaskKernel.startChain("mcp-run", "mcp_uu", workspace) }
        val filtered = TaskKernel.listJson(15, stateFilter = "SUCCESS", sourceFilter = "MCP", workspaceFilter = workspace.canonicalFile.absolutePath)
        val matched = filtered.getJSONArray("tasks")
        assertEquals(1, matched.length())
        assertEquals("mcp-ok", matched.getJSONObject(0).getString("id"))
        assertEquals(TASK_STORE_SCHEMA, filtered.getInt("schemaVersion"))

        val removed = TaskKernel.clearFinished()
        assertTrue(removed >= 3)
        assertNull(TaskKernel.get("legacy-1"))
        assertNotNull(TaskKernel.get("mcp-run"))
    }

    @Test fun taskKernelEnforcesThreadMemoryDiskAndOutputQuotas() {
        val dir = tmp.newFolder("quota-tasks")
        TaskKernel.resetForTests(dir, TaskQuota(maxThreads = 2, maxMemoryBytes = 100, maxDiskBytes = 20))
        TaskKernel.startChain("c1", "uu_l")
        TaskKernel.startChain("c2", "uu_l")
        assertTrue(TaskKernel.tryReserveResources("c1", threads = 2, memoryBytes = 50))
        assertFalse(TaskKernel.tryReserveResources("c2", threads = 1, memoryBytes = 10))
        assertFalse(TaskKernel.tryReserveResources("c2", threads = 0, memoryBytes = 51))
        assertTrue(TaskKernel.tryReserveResources("c2", threads = 0, memoryBytes = 50, diskBytes = 15))
        assertFalse(TaskKernel.tryReserveResources("c2", threads = 0, diskBytes = 6))
        TaskKernel.finishChain("c1", "SUCCESS")
        val usage = TaskKernel.resourceUsage()
        assertEquals(0, usage.first)
        assertEquals(50L, usage.second)
        assertEquals(15L, usage.third)

        val big = File(dir, "big.bin").apply { writeBytes(ByteArray(25)) }
        val small = File(dir, "small.bin").apply { writeBytes(ByteArray(5)) }
        TaskKernel.startChain("out", "uu_c")
        TaskKernel.addOutput("out", big.absolutePath)
        assertTrue(TaskKernel.get("out")!!.outputs.isEmpty())
        TaskKernel.addOutput("out", small.absolutePath)
        assertEquals(listOf(small.absolutePath), TaskKernel.get("out")!!.outputs)
    }

    @Test fun workspaceManifestMigrationConfigRoundTripDictionaryAndDefaults() {
        val root = tmp.newFolder("legacy-ws")
        File(root, "tools").mkdirs()
        File(root, "tools/terms.txt").writeText("hello=こんにちは\n# note\nfoo=bar\n")
        val legacy = JSONObject()
            .put("schema", 1).put("id", "ws-legacy-1234").put("name", "Legacy").put("createdAt", 123L)
            .put("config", JSONObject()
                .put("encoding", "SHIFT-JIS").put("dictionary", "tools/terms.txt")
                .put("parallel", 2).put("pluginWhitelist", JSONArray(listOf("sample-uupk"))))
        File(root, WorkspaceProject.MANIFEST_NAME).writeText(legacy.toString())
        val project = WorkspaceProject.open(root) ?: error("legacy workspace must open")
        assertEquals(WorkspaceProject.SCHEMA, project.schema)
        assertEquals(2, JSONObject(File(root, WorkspaceProject.MANIFEST_NAME).readText()).getInt("schema"))
        assertEquals("SHIFT-JIS", project.config.encoding)
        assertEquals(listOf("hello" to "こんにちは", "foo" to "bar"), project.dictionaryTerms())
        assertEquals("hello => こんにちは\nfoo => bar", WorkspaceProject.dictionaryContext(root))
        assertEquals(project.artifactsDir, UuCommands.defaultOut(UuCommands.Ctx(null, root)))

        val exported = project.exportConfig()
        val other = tmp.newFolder("other-ws")
        val target = WorkspaceProject.initialize(other, "Other")
        val imported = target.importConfig(exported)
        assertEquals("SHIFT-JIS", imported.encoding)
        assertEquals(2, imported.parallel)
        assertEquals(listOf("sample-uupk"), imported.pluginWhitelist)
        try {
            target.importConfig("""{"schema":1,"config":{"parallel":99}}""")
            error("invalid config must be rejected")
        } catch (_: IllegalArgumentException) { }
        assertEquals("SHIFT-JIS", target.config.encoding)
        assertEquals("SHIFT-JIS", WorkspaceProject.effectiveEncodingFor(File(root, "a.txt"), null))
    }

    @Test fun workspaceEncodingAndDictionaryAreConsumedByRuntimeTools() {
        TaskKernel.resetForTests(tmp.newFolder("tasks-runtime"))
        val root = tmp.newFolder("runtime-ws")
        val project = WorkspaceProject.initialize(root, "Runtime")
        project.updateConfig("encoding", "SHIFT-JIS")
        val workspace = McpWorkspace(root)
        val tasks = McpTasks { _, _ -> error("No archive tasks expected") }
        try {
            val runtime = WorkspaceSkillRuntime(workspace, tasks)
            val write = runtime.invokeSkill("WRITE_TEXT", JSONObject().put("path", "source.txt").put("text", "テスト"))
            assertFalse(write.isError)
            assertTrue(File(root, "source.txt").readBytes().contentEquals("テスト".toByteArray(Charset.forName("Shift-JIS"))))
            File(root, "translated.txt").writeText("テスト", Charsets.UTF_8)
            val check = runtime.invokeSkill("LOCALIZATION_CHECK",
                JSONObject().put("source", "source.txt").put("translation", "translated.txt").put("profile", "encoding"))
            assertFalse(check.isError)
            assertEquals(0, check.data.optInt("errors", -1))
            val rawProject = workspace.resolve("source.txt")
            assertEquals("テスト", decodeTextStrict(rawProject.readBytes(), "SHIFT-JIS"))
        } finally {
            tasks.close()
        }
    }

    @Test fun workflowParametersConditionsRetriesAndVersionValidation() {
        TaskKernel.resetForTests(tmp.newFolder("wf-tasks"))
        WorkflowRepository.resetForTests(tmp.newFolder("wf-repo"))
        val workspace = tmp.newFolder("wf-ws")
        File(workspace, "in.txt").writeText("payload")
        val pkg = WorkflowRepository.install(JSONObject()
            .put("schema", 1).put("id", "param-flow").put("name", "Param flow").put("version", "1.2.3")
            .put("parameters", JSONObject().put("source", "").put("target", ""))
            .put("steps", JSONArray()
                .put(JSONObject().put("name", "init").put("command", "uu workspace init"))
                .put(JSONObject().put("name", "copy").put("command", "uu cp ${'$'}{source} artifacts/${'$'}{target}")
                    .put("condition", "source&&target"))
                .put(JSONObject().put("name", "never").put("command", "uu mkdir never")
                    .put("condition", "source=never").put("retries", 0)))
            .toString())
        assertEquals("1.2.3", pkg.version)
        assertTrue(WorkflowRepository.skills().first { it.name == "WORKFLOW_PARAM_FLOW" }
            .inputSchema.getJSONObject("properties").has("source"))

        val withParams = WorkflowRunner.runPackage(pkg, workspace,
            variables = mapOf("source" to "in.txt", "target" to "copied.txt"))
        assertEquals("SUCCESS", withParams.getString("state"))
        assertEquals("payload", File(workspace, "artifacts/copied.txt").readText())
        val record = TaskKernel.get(withParams.getString("taskId"))!!
        assertTrue(record.steps.any { it.name.startsWith("step_3_") && it.state == "SKIPPED" })

        val skippedWs = tmp.newFolder("wf-skip-ws")
        val skipped = WorkflowRunner.runPackage(pkg, skippedWs, variables = emptyMap())
        assertEquals("SUCCESS", skipped.getString("state"))
        assertFalse(File(skippedWs, "never").exists())
        assertFalse(File(skippedWs, "artifacts/copied.txt").exists())
        val skippedRecord = TaskKernel.get(skipped.getString("taskId"))!!
        assertTrue(skippedRecord.steps.any { it.name.startsWith("step_2_") && it.state == "SKIPPED" })

        val cliCtx = UuCommands.Ctx(null, workspace)
        val runCli = UuCommands.dispatch(listOf("workflow", "run", "param-flow", "source=in.txt", "target=cli.txt", "-j"), cliCtx)
        assertEquals(runCli.text, 0, runCli.exitCode)
        assertEquals("payload", File(workspace, "artifacts/cli.txt").readText())

        fun rejects(json: JSONObject) {
            try {
                WorkflowRepository.parse(json.toString())
                error("workflow must reject: $json")
            } catch (_: McpInputException) { }
        }
        rejects(JSONObject().put("schema", 1).put("id", "bad-ver").put("name", "Bad").put("version", "v1")
            .put("steps", JSONArray().put(JSONObject().put("command", "uu workspace status"))))
        rejects(JSONObject().put("schema", 1).put("id", "bad-placeholder").put("name", "Bad")
            .put("steps", JSONArray().put(JSONObject().put("command", "uu cp ${'$'}{missing} out.txt"))))
        rejects(JSONObject().put("schema", 1).put("id", "bad-condition").put("name", "Bad")
            .put("steps", JSONArray().put(JSONObject().put("command", "uu workspace status").put("condition", "missing"))))
        rejects(JSONObject().put("schema", 1).put("id", "bad-retries").put("name", "Bad")
            .put("steps", JSONArray().put(JSONObject().put("command", "uu workspace status").put("retries", 4))))
        rejects(JSONObject().put("schema", 2).put("id", "bad-schema").put("name", "Bad")
            .put("steps", JSONArray().put(JSONObject().put("command", "uu workspace status"))))
    }

    @Test fun workflowRecoveryPreservesParametersAcrossSkipAndContinue() {
        TaskKernel.resetForTests(tmp.newFolder("wf-recover-tasks"))
        WorkflowRepository.resetForTests(tmp.newFolder("wf-recover-repo"))
        val workspace = tmp.newFolder("wf-recover-ws")
        val pkg = WorkflowRepository.install(JSONObject()
            .put("schema", 1).put("id", "var-recover").put("name", "Var recover")
            .put("parameters", JSONObject().put("name", "default"))
            .put("steps", JSONArray()
                .put(JSONObject().put("name", "missing").put("command", "uu cat missing-${'$'}{name}.txt"))
                .put(JSONObject().put("name", "after").put("command", "uu mkdir after-${'$'}{name}")))
            .toString())
        val failed = WorkflowRunner.runPackage(pkg, workspace, variables = mapOf("name" to "x"))
        assertEquals("FAILED", failed.getString("state"))
        val oldId = failed.getString("taskId")
        assertTrue(TaskKernel.skip(oldId))
        val continuation = TaskKernel.list().first { it.retryOf == oldId }
        assertEquals(TaskState.SUCCESS, continuation.state)
        assertTrue(File(workspace, "after-x").isDirectory)
    }

    @Test fun mcpToolsListIsDynamicAndTaskRecoveryToolsWork() {
        TaskKernel.resetForTests(tmp.newFolder("mcp-tools-tasks"))
        WorkflowRepository.resetForTests(tmp.newFolder("mcp-tools-wf"))
        val root = tmp.newFolder("mcp-tools-root")
        val tasks = McpTasks { _, _ -> error("No archive task expected") }
        try {
            val runtime = WorkspaceSkillRuntime(McpWorkspace(root), tasks)
            val protocol = McpProtocol(runtime, "7.4.0-test")
            val list = protocol.handle("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""".toByteArray())
            val tools = list.body!!.getJSONObject("result").getJSONArray("tools")
            val names = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }.toSet()
            assertTrue(names.containsAll(setOf("skill_list", "skill_call", "scan_signatures",
                "WORKFLOW_WORKSPACE_OVERVIEW", "WORKFLOW_LOCALIZATION_AUDIT",
                "task_retry", "task_skip", "task_resolve")))
            TaskKernel.startChain("failed-mcp", "mcp_uu")
            TaskKernel.finishChain("failed-mcp", "FAILED")
            val resolve = protocol.handle(JSONObject().put("jsonrpc", "2.0").put("id", 2)
                .put("method", "tools/call").put("params", JSONObject().put("name", "task_resolve")
                    .put("arguments", JSONObject().put("taskId", "failed-mcp").put("note", "checked")))
                .toString().toByteArray())
            val structured = resolve.body!!.getJSONObject("result").getJSONObject("structuredContent")
            assertEquals("RESOLVED", structured.getString("state"))
            assertEquals("checked", structured.getString("manualResolution"))
        } finally {
            tasks.close()
        }
    }

    @Test fun persistentMcpToolRetrySurvivesAndReplaysRunUu() {
        TaskKernel.resetForTests(tmp.newFolder("mcp-recover-tasks"))
        McpTaskRecovery.ensureRegistered()
        val root = tmp.newFolder("mcp-recover-root")
        val workspace = McpWorkspace(root)
        val worker = McpArchiveWorker(workspace)
        val tasks = McpTasks(execute = worker::execute)
        try {
            val runtime = WorkspaceSkillRuntime(workspace, tasks)
            val first = runtime.invokeSkill("RUN_UU",
                JSONObject().put("argv", JSONArray(listOf("cp", "in.txt", "out.txt"))).put("waitMs", 15000))
            val taskId = first.data.getString("taskId")
            assertEquals(TaskState.FAILED, TaskKernel.get(taskId)!!.state)
            val spec = TaskKernel.get(taskId)!!.recovery!!
            assertEquals("mcp_tool", spec.getString("type"))
            assertEquals("RUN_UU", spec.getString("skill"))
            assertTrue(TaskKernel.canRetry(taskId))
            root.resolve("in.txt").writeText("data")
            assertTrue(TaskKernel.retry(taskId))
            assertEquals("data", root.resolve("out.txt").readText())
            assertEquals(TaskState.RESOLVED, TaskKernel.get(taskId)!!.state)
            assertTrue(TaskKernel.list().any { it.retryOf == taskId && it.state == TaskState.SUCCESS })
        } finally {
            tasks.close()
        }
    }

    @Test fun pluginCapabilityMigrationAndMediaProviderGating() {
        val supported = mapOf(
            "p1" to setOf(PluginCapability.LIST, PluginCapability.EXTRACT, PluginCapability.PACK),
            "p2" to setOf(PluginCapability.LIST, PluginCapability.PROGRESS, PluginCapability.MEDIA_PREVIEW),
        )
        val migrated = migratePluginCapabilityMap(setOf("p1", "p2", "off"), setOf("p1", "p2"), supported, emptyMap())
        assertEquals(setOf(PluginCapability.LIST, PluginCapability.EXTRACT, PluginCapability.PACK), migrated["p1"])
        assertEquals(setOf(PluginCapability.LIST, PluginCapability.PROGRESS), migrated["p2"])
        assertFalse(migrated.containsKey("off"))
        val cleaned = migratePluginCapabilityMap(emptySet(), setOf("p1"), supported,
            mapOf("p1" to setOf(PluginCapability.EXTRACT, PluginCapability.TRANSCODE)))
        assertEquals(setOf(PluginCapability.EXTRACT), cleaned["p1"])

        MediaPipeline.resetForTests()
        val provider = object : MediaPreviewProvider {
            override val id = "plugin-preview"; override val kind = "preview"
            override val extensions: Set<String> = setOf("xyz")
            override fun supports(file: File) = file.extension.lowercase() in extensions
            override fun preview(activity: androidx.appcompat.app.AppCompatActivity, file: File) = Unit
        }
        MediaPipeline.registerPluginPreviewProvider("p1", provider)
        MediaPipeline.setCapabilityOracleForTests { pluginId, capability ->
            pluginId == "p1" && capability == PluginCapability.MEDIA_PREVIEW
        }
        assertEquals("plugin-preview", MediaPipeline.previewProviderFor(File("sample.xyz"))!!.id)
        MediaPipeline.setCapabilityOracleForTests { _, _ -> false }
        assertEquals("builtin-text", MediaPipeline.previewProviderFor(File("sample.xyz"))!!.id)
    }

    @Test fun agentPolicyFileTightensForbidApprovalAndQuotasAndDocumentReflectsIt() {
        val root = tmp.newFolder("policy-root")
        File(root, AgentToolPolicy.POLICY_FILE_NAME).writeText(JSONObject()
            .put("schema", 1)
            .put("forbid", JSONArray(listOf("SCAN")))
            .put("approvalTiers", JSONObject().put("DESTRUCTIVE", JSONArray(listOf("SCAN", "WRITE_TEXT"))))
            .put("quotas", JSONObject().put("maxActive", 2).put("maxThreads", 4)
                .put("maxOutputBytes", 1024).put("maxDiskBytes", 2048))
            .toString())
        assertFalse(AgentToolPolicy.allows(AgentPermission.READ_ONLY, AgentTaskMode.GENERAL, "SCAN", root))
        assertEquals(AgentApprovalTier.DESTRUCTIVE, agentApprovalTier("WRITE_TEXT", JSONObject(), root))
        val quota = AgentToolPolicy.effectiveQuota(root)
        assertEquals(2, quota.maxActive)
        assertEquals(4, quota.maxThreads)
        assertEquals(1024L, quota.maxOutputBytes)
        assertEquals(2048L, quota.maxDiskBytes)
        val doc = AgentToolPolicy.document(root)
        assertTrue(doc.getBoolean("overridesApplied"))
        assertEquals("tighten-only", doc.getString("overridePolicy"))
        assertTrue((0 until doc.getJSONArray("forbid").length()).any { doc.getJSONArray("forbid").getString(it) == "SCAN" })
        assertEquals(2, doc.getJSONObject("quotas").getInt("maxActive"))
        assertTrue(AgentToolPolicy.isForbidden("RUN_SHELL", root))

        TaskKernel.resetForTests(tmp.newFolder("policy-tasks"))
        AgentToolPolicy.applyQuotaFor(root)
        assertEquals(2, TaskKernel.quotaSnapshot().maxActive)
        AgentToolPolicy.invalidate(root)

        val badRoot = tmp.newFolder("bad-policy-root")
        File(badRoot, AgentToolPolicy.POLICY_FILE_NAME).writeText("{not-json")
        val bad = AgentToolPolicy.document(badRoot)
        assertEquals("INVALID_JSON", bad.getString("policyError"))
        assertFalse(bad.getBoolean("overridesApplied"))
        assertFalse(AgentToolPolicy.allows(AgentPermission.FULL_LOCAL, AgentTaskMode.GENERAL, "RUN_SHELL", badRoot))
    }

    @Test fun uiReplayRecoveryRunsHeadlesslyAndSecretsAreNeverPersisted() {
        TaskKernel.resetForTests(tmp.newFolder("ui-recover-tasks"))
        McpTaskRecovery.ensureRegistered()
        val root = tmp.newFolder("ui-recover-root")
        File(root, "in.txt").writeText("payload")
        val scope = AppDiagnostics.enterIntent("extract_all", newChain = true)
        val id = scope.trace.id
        assertTrue(attachUiReplaySpec(scope.trace, root, listOf("cp", "in.txt", "out.txt")))
        scope.trace.fail(FailureCode.COMMAND, "simulated failure", notifyUser = false)
        AppDiagnostics.leaveIntent(scope)
        assertEquals(TaskState.FAILED, TaskKernel.get(id)!!.state)
        assertEquals("ui_command", TaskKernel.get(id)!!.recovery!!.getString("type"))
        assertTrue(TaskKernel.canRetry(id))
        assertTrue(TaskKernel.retry(id))
        assertEquals("payload", File(root, "out.txt").readText())
        assertEquals(TaskState.RESOLVED, TaskKernel.get(id)!!.state)
        assertTrue(TaskKernel.list().any { it.retryOf == id && it.state == TaskState.SUCCESS })

        assertNull(McpTaskRecovery.specFor("EXTRACT", JSONObject().put("archive", "a").put("password", "secret"), root))
        assertNotNull(McpTaskRecovery.specFor("WRITE_TEXT", JSONObject().put("path", "a").put("text", "b"), root))
        assertFalse(attachUiReplaySpec(scope.trace, root, listOf("x", "../outside")))
    }
}
