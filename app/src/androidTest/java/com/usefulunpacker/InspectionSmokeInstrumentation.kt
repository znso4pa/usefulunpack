package com.usefulunpacker

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import android.net.Uri
import android.content.Intent
import android.app.AlertDialog
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import com.usefulunpacker.scripttext.ScriptProfileStore
import com.usefulunpacker.scripttext.ScriptTextPipeline
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/** Offline smoke only. Uses private disposable fixtures and never reads provider credentials. */
class InspectionSmokeInstrumentation : Instrumentation() {
    private fun onMain(action: () -> Unit) {
        var failure: Throwable? = null
        runOnMainSync { try { action() } catch (e: Throwable) { failure = e } }
        failure?.let { throw it }
    }
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }
    override fun onStart() {
        val root = Files.createTempDirectory(targetContext.cacheDir.toPath(), "uu-inspection-smoke-").toFile().canonicalFile
        var checks = 0
        var stage = "setup"
        var activity: MainActivity? = null
        var dialog: AlertDialog? = null
        var smokeConvertZip: File? = null
        var smokeRenameUiFile: File? = null
        var code = Activity.RESULT_OK
        val outcome = Bundle()
        try {
            val a = File(root, "a").apply { mkdir() }
            val b = File(root, "b").apply { mkdir() }
            a.resolve("script.txt").writeText("Hello {name}\nKeep\nMore\n")
            b.resolve("script.txt").writeText("你好 {name}\nKeep\nMore\n")
            a.resolve("same.txt").writeText("same")
            b.resolve("same.txt").writeText("same")
            stage = "line-edit"
            val encoding = LineEditEncoding.forSnapshot("UTF-8", ByteArray(0))
            val document = LineEditDocument("Hello {name}\\n")
            check(document.validate(mapOf(0 to "你好 {name}\\n"), encoding) == null &&
                document.validate(mapOf(0 to "你好\\n"), encoding)?.problem == LineEditProblem.PLACEHOLDER_MISMATCH); checks++
            stage = "bytes"
            val comparison = DirectoryComparator.compare(a,b)
            check(comparison.complete && comparison.differences == 1 && comparison.unchanged == 1); checks++
            stage = "diff"
            val preview = directoryComparisonPreview(comparison, comparison.entries.single()) {}
            check(preview.lines.any { it.kind == 1 } && preview.lines.any { it.kind == -1 }); checks++
            stage = "cli"
            val ctx = UuCommands.Ctx(null,root,str = { id,args -> targetContext.getString(id,*args) })
            check(UuCommands.dispatch(listOf("dircmp","a","b","-j"),ctx).exitCode == 1); checks++
            check(UuCommands.dispatch(listOf("check","a/script.txt","b/script.txt","--profile","named","-j"),ctx).exitCode == 0); checks++
            stage = "charset"
            a.resolve("vendor.txt").writeBytes(byteArrayOf(0x87.toByte(),0x40))
            b.resolve("vendor.txt").writeText("①")
            check(LocalizationChecker.check(a.resolve("vendor.txt"),b.resolve("vendor.txt"),sourceEncoding="CP932",targetEncoding="CP932").errors == 0); checks++
            stage = "v7.3-enhancements"
            check(updateRecentWorkspaces(listOf("/a","/b"),"/b") == listOf("/b","/a")); checks++
            check(validIdeNewFileName(" notes.txt ")=="notes.txt" && validIdeNewFileName("../x")==null); checks++
            val previewFixture = listOf(
                ArchiveEntry("scenario/start.ks","start.ks",10,false,false,1),
                ArchiveEntry("readme.txt","readme.txt",5,false,false,0))
            check(previewEntryMatches(previewFixture[0],"SCENARIO")); checks++
            val previewAdapter = PreviewAdapter(targetContext,previewFixture,mutableSetOf(),mutableSetOf())
            previewAdapter.searchQuery = "ks"
            check(previewAdapter.count == 1); checks++
            val ideSearchRoot = root.resolve("ide-search").apply { mkdirs() }
            ideSearchRoot.resolve("script.ks").writeText("first\nNeedle line\nlast\n")
            val ideHits = searchIdeWorkspace(ideSearchRoot,"needle")
            check(ideHits.size == 1 && ideHits[0].line == 2); checks++
            stage = "v7.3-platform"
            val platformWs = root.resolve("platform-ws").apply { mkdirs() }
            val platformProject = WorkspaceProject.initialize(platformWs,"Smoke project")
            platformProject.updateConfig("encoding","SHIFT-JIS")
            platformProject.updateConfig("plugin-whitelist","sample-uupk")
            check(WorkspaceProject.open(platformWs)?.config?.pluginWhitelist == listOf("sample-uupk") &&
                platformProject.statusJson().getBoolean("project")); checks++
            WorkflowRepository.resetForTests(File(root,"workflows"))
            val okWorkflow = WorkflowRepository.install(JSONObject().put("schema",1).put("id","smoke-ok").put("name","Smoke ok")
                .put("steps",JSONArray()
                    .put(JSONObject().put("name","init").put("command","uu workspace init"))
                    .put(JSONObject().put("name","status").put("command","uu workspace status -j")))
                .toString())
            val okRun = WorkflowRunner.runPackage(okWorkflow, platformWs)
            val okTask = TaskKernel.get(okRun.optString("taskId"))
            check(okRun.optString("state") == "SUCCESS" && okTask?.state == TaskState.SUCCESS &&
                File(platformProject.chainsDir, "${okTask?.id}.json").isFile); checks++
            val failWorkflow = WorkflowRepository.install(JSONObject().put("schema",1).put("id","smoke-fail").put("name","Smoke fail")
                .put("steps",JSONArray()
                    .put(JSONObject().put("name","missing").put("command","uu cat missing-file.txt"))
                    .put(JSONObject().put("name","after").put("command","uu mkdir after")))
                .toString())
            val failRun = WorkflowRunner.runPackage(failWorkflow, platformWs)
            val failId = failRun.optString("taskId")
            check(failRun.optString("state") == "FAILED" && TaskKernel.canRetry(failId)); checks++
            val skipped = TaskKernel.skip(failId)
            val continuation = TaskKernel.list().firstOrNull { it.retryOf == failId }
            check(skipped && TaskKernel.get(failId)?.state == TaskState.RESOLVED &&
                continuation?.state == TaskState.SUCCESS && File(platformWs,"after").isDirectory); checks++
            MediaPipeline.resetForTests()
            check(MediaPipeline.previewProviderFor(File("probe.png"))?.id == "builtin-image" &&
                MediaPipeline.transcodeTargets(File("probe.mp3")).contains("ogg")); checks++
            val policyDoc = AgentToolPolicy.document()
            check(policyDoc.getInt("schemaVersion") == 1 &&
                !AgentToolPolicy.allows(AgentPermission.FULL_LOCAL,AgentTaskMode.GENERAL,"RUN_SHELL") &&
                agentApprovalTier("DELETE_FILE",JSONObject()) == AgentApprovalTier.DESTRUCTIVE); checks++
            stage = "v7.4-platform"
            File(platformWs, "flow-in.txt").writeText("flow payload")
            val paramWorkflow = WorkflowRepository.install(JSONObject()
                .put("schema", 1).put("id", "smoke-params").put("name", "Smoke params").put("version", "1.2.3")
                .put("parameters", JSONObject().put("source", "").put("target", ""))
                .put("steps", JSONArray()
                    .put(JSONObject().put("name", "init").put("command", "uu workspace init"))
                    .put(JSONObject().put("name", "copy").put("command", "uu cp ${'$'}{source} artifacts/${'$'}{target}")
                        .put("condition", "source&&target"))
                    .put(JSONObject().put("name", "skip").put("command", "uu mkdir never")
                        .put("condition", "source=never")))
                .toString())
            val paramRun = WorkflowRunner.runPackage(paramWorkflow, platformWs,
                variables = mapOf("source" to "flow-in.txt", "target" to "flow-out.txt"))
            val paramRecord = TaskKernel.get(paramRun.optString("taskId"))
            check(paramRun.optString("state") == "SUCCESS" &&
                File(platformWs, "artifacts/flow-out.txt").readText() == "flow payload" &&
                paramRecord?.steps?.any { it.name.startsWith("step_3_") && it.state == "SKIPPED" } == true); checks++
            stage = "v7.4-script"
            val scriptGame = File(platformWs, "sources/game").apply { mkdirs() }
            File(scriptGame, "line.txt").writeText("Hello script\n")
            val scriptContext = UuCommands.Ctx(null, platformWs, str = { id, args -> targetContext.getString(id, *args) })
            val scriptExport = UuCommands.dispatch(listOf("script", "export", "sources/game", "--profile", "plain-text",
                "-o", "artifacts/script-template.json", "-j"), scriptContext)
            check(scriptExport.exitCode == 0 &&
                JSONObject(File(platformWs, "artifacts/script-template.json").readText()).has("Hello script")); checks++
            File(platformWs, "artifacts/script-trans.json").writeText(
                JSONObject().put("Hello script", "Hello translated").toString())
            val scriptDry = UuCommands.dispatch(listOf("script", "compile", "sources/game", "--profile", "plain-text",
                "--translations", "artifacts/script-trans.json", "-o", "artifacts/script-out", "--dry-run", "-j"), scriptContext)
            check(scriptDry.exitCode == 0 && JSONObject(scriptDry.text).getBoolean("dryRun") &&
                !File(platformWs, "artifacts/script-out").exists()); checks++
            val scriptCompile = UuCommands.dispatch(listOf("script", "compile", "sources/game", "--profile", "plain-text",
                "--translations", "artifacts/script-trans.json", "-o", "artifacts/script-out", "-j"), scriptContext)
            check(scriptCompile.exitCode == 0 &&
                File(platformWs, "artifacts/script-out/line.txt").readText() == "Hello translated\n"); checks++
            check(WorkflowRepository.get("script-extract") != null &&
                WorkflowRepository.get("script-compile") != null); checks++
            stage = "v7.5-core"
            val v75 = File(root, "v75-core").apply { mkdirs() }
            val renpyDir = File(v75, "renpy").apply { mkdirs() }
            val renpySource = File(renpyDir, "script.rpy").apply {
                writeText("label start:\n    e \"Hello 75\"\n")
            }
            val renpyOriginal = renpySource.readBytes()
            val scriptCtx75 = UuCommands.Ctx(null, root, str = { id, args -> targetContext.getString(id, *args) })
            val profiles75 = UuCommands.dispatch(listOf("script", "profiles", "-j"), scriptCtx75)
            val profileIds = JSONObject(profiles75.text).getJSONArray("profiles").let { a ->
                (0 until a.length()).map { a.getJSONObject(it).getString("id") }.toSet()
            }
            check(profiles75.exitCode == 0 && profileIds.containsAll(setOf("renpy-rpy", "kag-script", "rpgmaker-json"))); checks++
            val kagDir = File(v75, "kag").apply { mkdirs() }
            File(kagDir, "scene.ks").writeText("[name text=\"Alice\"]\nHello KAG 75\n")
            val rpgDir = File(v75, "rmmz/data").apply { mkdirs() }
            File(rpgDir, "Map001.json").writeText(JSONObject()
                .put("events", JSONObject().put("1", JSONObject().put("pages", JSONArray().put(JSONObject()
                    .put("list", JSONArray().put(JSONObject().put("code", 401).put("parameters", JSONArray(listOf("RPG 75")))))))))
                .toString(2))
            val kagExtraction = ScriptTextPipeline.extract(kagDir, ScriptProfileStore.load(root, "kag-script"))
            val rpgExtraction = ScriptTextPipeline.extract(File(v75, "rmmz"), ScriptProfileStore.load(root, "rpgmaker-json"))
            check(kagExtraction.report.pieces.any { it.text == "Hello KAG 75" } &&
                rpgExtraction.report.pieces.any { it.text == "RPG 75" }); checks++
            val csvExport = UuCommands.dispatch(listOf("script", "export", "v75-core/renpy",
                "--profile", "renpy-rpy", "--format", "csv", "-o", "v75-core/template.csv", "-j"), scriptCtx75)
            val templateCsv = File(v75, "template.csv")
            check(csvExport.exitCode == 0 && templateCsv.isFile && templateCsv.readText().contains("Hello 75")); checks++
            val transCsv = File(v75, "translations.csv").apply { writeText("source,translation\nHello 75,Hello translated\n") }
            val changedDry = UuCommands.dispatch(listOf("script", "compile", "v75-core/renpy",
                "--profile", "renpy-rpy", "--translations", "v75-core/translations.csv",
                "-o", "v75-core/out", "--changed-only", "--dry-run", "-j"), scriptCtx75)
            val changedJson = JSONObject(changedDry.text)
            check(changedDry.exitCode == 0 && changedJson.getBoolean("dryRun") &&
                !changedJson.getBoolean("copyUnchanged") && changedJson.getInt("filesPlanned") == 1 &&
                changedJson.getJSONArray("diffs").getJSONObject(0).getString("translated") == "Hello translated" &&
                !File(v75, "out").exists()); checks++
            val changedCompile = UuCommands.dispatch(listOf("script", "compile", "v75-core/renpy",
                "--profile", "renpy-rpy", "--translations", "v75-core/translations.csv",
                "-o", "v75-core/out", "--changed-only", "-j"), scriptCtx75)
            check(changedCompile.exitCode == 0 &&
                File(v75, "out/script.rpy").readText().contains("e \"Hello translated\"") &&
                renpySource.readBytes().contentEquals(renpyOriginal) && transCsv.isFile); checks++
            val renameDir75 = File(v75, "rename").apply { mkdirs() }
            val renameA = File(renameDir75, "a.txt").apply { writeText("A") }
            val renameB = File(renameDir75, "b.txt").apply { writeText("B") }
            val renamePlan = BatchRename.plan(listOf(renameA, renameB), BatchRenameRule(template = "{name}_{n:2}"))
            val renameResult = BatchRename.execute(renamePlan)
            check(renameResult.ok && File(renameDir75, "a_01.txt").isFile && File(renameDir75, "b_02.txt").isFile); checks++
            val convertZip = File(v75, "sample.zip")
            ZipOutputStream(convertZip.outputStream()).use { zipOut ->
                for ((name, body) in listOf("hello.txt" to "hello", "dir/a.txt" to "A")) {
                    zipOut.putNextEntry(ZipEntry(name))
                    zipOut.write(body.toByteArray(Charsets.UTF_8))
                    zipOut.closeEntry()
                }
            }
            val bmPrefs = targetContext.getSharedPreferences("bm", 0)
            val convertedTar = File(v75, "sample.tar")
            val convertErr1 = ArchiveConverter.convert(v75, convertZip, "zip", "tar", convertedTar, bmPrefs, "", "", 5, { false })
            val backZip = File(v75, "back.zip")
            val convertErr2 = if (convertErr1 == null) {
                ArchiveConverter.convert(v75, convertedTar, "tar", "zip", backZip, bmPrefs, "", "", 5, { false })
            } else "SKIP"
            var convertedOk = false
            if (convertErr2 == null && backZip.isFile) {
                ZipFile(backZip).use { zf ->
                    val hello = zf.getEntry("hello.txt")?.let { zf.getInputStream(it).bufferedReader().use { r -> r.readText() } }
                    val nested = zf.getEntry("dir/a.txt")?.let { zf.getInputStream(it).bufferedReader().use { r -> r.readText() } }
                    convertedOk = hello == "hello" && nested == "A"
                }
            }
            check(convertErr1 == null && convertErr2 == null && convertedOk); checks++
            smokeConvertZip = convertZip
            smokeRenameUiFile = File(renameDir75, "a_01.txt")
            val legacyWs = File(root, "legacy-ws").apply { mkdirs() }
            File(legacyWs, "tools").mkdirs()
            File(legacyWs, "tools/terms.txt").writeText("hello=こんにちは\nfoo=bar\n")
            File(legacyWs, WorkspaceProject.MANIFEST_NAME).writeText(JSONObject()
                .put("schema", 1).put("id", "ws-smoke-legacy").put("name", "Legacy").put("createdAt", 1L)
                .put("config", JSONObject().put("encoding", "SHIFT-JIS").put("parallel", 2)
                    .put("dictionary", "tools/terms.txt").put("pluginWhitelist", JSONArray()))
                .toString())
            val migratedProject = WorkspaceProject.open(legacyWs)
            check(migratedProject != null && migratedProject.schema == WorkspaceProject.SCHEMA &&
                migratedProject.dictionaryTerms().size == 2 &&
                JSONObject(File(legacyWs, WorkspaceProject.MANIFEST_NAME).readText()).getInt("schema") == WorkspaceProject.SCHEMA); checks++
            val policyWs = File(root, "policy-ws").apply { mkdirs() }
            File(policyWs, AgentToolPolicy.POLICY_FILE_NAME).writeText(JSONObject()
                .put("schema", 1).put("forbid", JSONArray(listOf("SCAN")))
                .put("approvalTiers", JSONObject().put("DESTRUCTIVE", JSONArray(listOf("WRITE_TEXT"))))
                .put("quotas", JSONObject().put("maxActive", 2).put("maxThreads", 4))
                .toString())
            check(!AgentToolPolicy.allows(AgentPermission.READ_ONLY, AgentTaskMode.GENERAL, "SCAN", policyWs) &&
                agentApprovalTier("WRITE_TEXT", JSONObject(), policyWs) == AgentApprovalTier.DESTRUCTIVE &&
                AgentToolPolicy.effectiveQuota(policyWs).maxActive == 2 &&
                AgentToolPolicy.document(policyWs).getBoolean("overridesApplied")); checks++
            val migratedCaps = migratePluginCapabilityMap(setOf("plugin-x"), setOf("plugin-x"),
                mapOf("plugin-x" to setOf(PluginCapability.LIST, PluginCapability.EXTRACT)), emptyMap())
            check(migratedCaps["plugin-x"] == setOf(PluginCapability.LIST, PluginCapability.EXTRACT)); checks++
            MediaPipeline.resetForTests()
            val smokeMedia = object : MediaPreviewProvider {
                override val id = "smoke-plugin-preview"; override val kind = "preview"
                override val extensions: Set<String> = setOf("xyz")
                override fun supports(file: File) = file.extension.lowercase() in extensions
                override fun preview(activity: androidx.appcompat.app.AppCompatActivity, file: File) = Unit
            }
            MediaPipeline.registerPluginPreviewProvider("plugin-x", smokeMedia)
            MediaPipeline.setCapabilityOracleForTests { id, cap -> id == "plugin-x" && cap == PluginCapability.MEDIA_PREVIEW }
            val mediaAllowed = MediaPipeline.previewProviderFor(File("probe.xyz"))?.id
            MediaPipeline.setCapabilityOracleForTests { _, _ -> false }
            val mediaDenied = MediaPipeline.previewProviderFor(File("probe.xyz"))?.id
            check(mediaAllowed == "smoke-plugin-preview" && mediaDenied == "builtin-text"); checks++
            MediaPipeline.resetForTests()
            McpTasks { _, _ -> error("MCP tool listing should not queue uu work") }.use { listTasks ->
                val listRuntime = WorkspaceSkillRuntime(McpWorkspace(root), listTasks, draftDir = File(root, ".mcp-drafts"))
                val listProtocol = McpProtocol(listRuntime, "smoke")
                val listResponse = listProtocol.handle("{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}".toByteArray())
                val listedTools = (0 until listResponse.body!!.getJSONObject("result").getJSONArray("tools").length())
                    .map { listResponse.body!!.getJSONObject("result").getJSONArray("tools").getJSONObject(it).getString("name") }.toSet()
                check(listedTools.containsAll(setOf("task_retry", "task_skip", "task_resolve",
                    "WORKFLOW_WORKSPACE_OVERVIEW", "skill_list"))); checks++
            }
            stage = "engine-text"
            val engineGame = root.resolve("engine-game").apply { mkdirs() }
            engineGame.resolve("scenario").mkdirs()
            engineGame.resolve("scenario/start.ks").writeText("[name text=\"Alice\"]\nHello [r]\n[p]\n")
            engineGame.resolve("game").mkdirs()
            engineGame.resolve("game/script.rpy").writeText("label start:\n    e \"Hello\"\n    old \"Original\"\n    new \"Translated\"\n")
            engineGame.resolve("www/js").mkdirs()
            engineGame.resolve("www/js/rmmz_core.js").writeText("// marker")
            engineGame.resolve("data").mkdirs()
            engineGame.resolve("data/Map001.json").writeText("""{"events":{"1":{"pages":[{"list":[{"code":401,"parameters":["Choice text"]},{"code":102,"parameters":[["Yes","No"]]}]}]}}}""")
            val engineReport = EngineTextExtractor.extract(engineGame)
            check(engineReport.engine.contains("RPG Maker MZ")); checks++
            check(engineReport.lines.any { it.text == "Hello" && it.line == 2 && it.speaker == "Alice" }); checks++
            check(engineReport.lines.any { it.text == "Original" && it.locator == "translate old" }); checks++
            check(engineReport.lines.count { it.kind == EngineTextKind.CHOICE } == 2); checks++
            check(engineReport.lines.any { it.text == "Choice text" && it.locator?.contains("event 1") == true }); checks++
            val encodingSource=root.resolve("encoding-source.txt").apply { writeText("original") }
            val encodingDraft=TranslationDraft.open(encodingSource,"UTF-8","CP932")
            encodingDraft.edit(0,"①")
            check(encodingDraft.export().readBytes().contentEquals(byteArrayOf(0x87.toByte(),0x40)));checks++
            stage = "binary-analysis"
            val binary = root.resolve("binary.bin").apply {
                writeBytes(java.nio.ByteBuffer.allocate(24).order(java.nio.ByteOrder.LITTLE_ENDIAN)
                    .put("MAGI".toByteArray(Charsets.US_ASCII)).putInt(7).putLong(123L)
                    .put("Hello".toByteArray(Charsets.US_ASCII)).array())
            }
            File(root, "binary-schema.json").writeText("""{"name":"Sample","fields":[{"name":"magic","type":"bytes","length":4},{"name":"version","type":"u32le"}]}""")
            val binaryCtx = UuCommands.Ctx(null, root, str = { id, args -> targetContext.getString(id, *args) })
            stage = "signature-scan"
            val scanZip = File(root, "scan-sample.zip")
            java.util.zip.ZipOutputStream(scanZip.outputStream()).use { z ->
                z.putNextEntry(java.util.zip.ZipEntry("hello.txt")); z.write("hello scan".toByteArray()); z.closeEntry()
            }
            val scanGz = File(root, "scan-sample.txt.gz")
            java.util.zip.GZIPOutputStream(scanGz.outputStream()).use { it.write("gzip scan".toByteArray()) }
            val scanZipJson = ScanCore.scanFile(scanZip.absolutePath)
            val scanGzJson = ScanCore.scanFile(scanGz.absolutePath)
            check(scanZipJson != null && scanZipJson.contains("ZIP archive") &&
                scanGzJson != null && scanGzJson.contains("gzip compressed data")); checks++
            val entropy = UuCommands.dispatch(listOf("entropy", "binary.bin", "0", "24"), binaryCtx)
            check(entropy.exitCode == 0 && JSONObject(entropy.text).getLong("scannedBytes") == 24L); checks++
            val parsed = UuCommands.dispatch(listOf("struct", "binary.bin", "binary-schema.json"), binaryCtx)
            val parsedJson = JSONObject(parsed.text)
            check(parsed.exitCode == 0 && parsedJson.getBoolean("ok") &&
                parsedJson.getJSONArray("fields").getJSONObject(1).getLong("value") == 7L); checks++
            val hexJson = JSONObject(UuCommands.dispatch(listOf("hex", "binary.bin", "0", "8", "-j"), binaryCtx).text)
            check(hexJson.getString("hex") == "4D41474907000000" && hexJson.getLong("nextOffset") == 8L); checks++
            check(UuCommands.pipeFilter(listOf("json", "nextOffset"), hexJson.toString())?.first == "8"); checks++
            check(BinaryAnalysis.strings(binary, 0, null, 4, "ascii", 10, checkCancelled = {}).getJSONArray("strings").toString().contains("Hello")); checks++
            File(root, "code.bin").writeBytes(byteArrayOf(0x48, 0x89.toByte(), 0xE5.toByte(), 0xC3.toByte()))
            val dis = UuCommands.dispatch(listOf("disasm", "code.bin", "0", "4", "--arch", "x64"), binaryCtx)
            val disJson = JSONObject(dis.text)
            check(dis.exitCode == 0 && disJson.getJSONArray("instructions").length() == 2 &&
                disJson.getJSONArray("instructions").getJSONObject(0).getString("text") == "mov rbp, rsp"); checks++
            val disText = UuCommands.dispatch(listOf("disasm", "code.bin", "0", "4", "--arch", "x64", "--text"), binaryCtx)
            check(disText.exitCode == 0 && disText.text.contains("ADDRESS") && disText.text.contains("mov rbp, rsp")); checks++
            check(UuCommands.dispatch(listOf("disasm", "code.bin", "--arch", "arm"), binaryCtx).exitCode == 2); checks++
            File(root, "draft-src.txt").writeText("Hello {name}\nKeep\n")
            val draftCtx = UuCommands.Ctx(null, root, draftDir = File(root, ".uu-drafts"), draftRoot = root,
                str = { id, args -> targetContext.getString(id, *args) })
            val draftOpen = UuCommands.dispatch(listOf("draft", "open", "draft-src.txt"), draftCtx)
            val draftId = JSONObject(draftOpen.text).getString("id")
            val draftRev = JSONObject(draftOpen.text).getLong("revision")
            val draftPropose = UuCommands.dispatch(listOf("draft", "propose", draftId, "0", "1", "Bonjour {name}", "--rev", "$draftRev"), draftCtx)
            check(draftOpen.exitCode == 0 && draftPropose.exitCode == 0 && JSONObject(draftPropose.text).getInt("updatedRows") == 1); checks++
            val draftExport = UuCommands.dispatch(listOf("draft", "export", draftId), draftCtx)
            check(draftExport.exitCode == 0 && File(root, "draft-src.edited.txt").readText() == "Bonjour {name}\nKeep\n"); checks++
            stage = "uut"
            val workspace=McpWorkspace(root)
            val worker=McpArchiveWorker(workspace)
            McpTasks(execute=worker::execute).use { tasks ->
                val runtime=WorkspaceSkillRuntime(workspace,tasks,draftDir=File(root,".mcp-drafts"))
                val binaryParse = runtime.invokeSkill("BINARY_STRUCT", JSONObject().put("path", "binary.bin")
                    .put("schema", JSONObject(File(root, "binary-schema.json").readText())))
                check(!binaryParse.isError && binaryParse.data.getBoolean("ok") &&
                    binaryParse.data.getJSONArray("fields").getJSONObject(0).getString("hex") == "4D414749"); checks++
                val binaryDisasm = runtime.invokeSkill("BINARY_DISASM", JSONObject().put("path", "code.bin").put("arch", "x64"))
                check(!binaryDisasm.isError && binaryDisasm.data.getJSONArray("instructions").length() == 2 &&
                    binaryDisasm.data.getJSONArray("instructions").getJSONObject(1).getString("text") == "ret"); checks++
                val badDisasm = runtime.invokeSkill("BINARY_DISASM", JSONObject().put("path", "code.bin").put("arch", "arm"))
                check(badDisasm.isError && badDisasm.data.optString("error").contains("Unsupported disassembly architecture")); checks++
                val binaryInspect = runtime.invokeSkill("BINARY_INSPECT", JSONObject().put("path", "code.bin"))
                check(!binaryInspect.isError && binaryInspect.data.getLong("fileSize") == 4L); checks++
                val draftMcp = runtime.invokeSkill("TRANSLATION_DRAFT", JSONObject().put("action", "open").put("path", "draft-src.txt"))
                check(!draftMcp.isError && draftMcp.data.getInt("rows") == 2); checks++
                val run=runtime.invokeSkill("RUN_UUT",JSONObject().put("script",
                    "uu dircmp a a -j\nuu check a/script.txt b/script.txt --profile named -j").put("waitMs",15000))
                check(!run.isError && run.data.getString("state")=="SUCCESS"); checks++
                val engineCmd = UuCommands.dispatch(listOf("engine", "engine-game", "-j", "--limit", "2"), binaryCtx)
                val engineJson = JSONObject(engineCmd.text)
                check(engineCmd.exitCode == 0 && engineJson.getBoolean("truncated") &&
                    engineJson.getJSONArray("lines").length() == 2 && engineJson.getInt("total") >= 4 &&
                    runtime.skills().any { it.name == "UU_ENGINE" }); checks++
                val pipeCheck = listOf(
                    UuCommands.pipeFilter(listOf("sort", "-n"), "10\n2\n")?.first == "2\n10",
                    UuCommands.pipeFilter(listOf("uniq", "-c"), "a\na\nb\n")?.first == "2 a\n1 b",
                    UuCommands.pipeFilter(listOf("head", "-n", "1"), "x\ny")?.first == "x",
                    UuCommands.pipeFilter(listOf("wc", "-l"), "x\ny\n")?.first == "2",
                )
                check(pipeCheck.all { it }); checks++
                val parsedDraft = McpCommand.parse(listOf("uu", "draft", "open", "draft-src.txt", "--source", "UTF-8", "--target", "UTF-8"))
                val parsedHex = McpCommand.parse(listOf("uu", "hex", "binary.bin", "0", "4", "-j"))
                check(parsedDraft.pathsToCheck == listOf("draft-src.txt") && parsedHex.pathsToCheck == listOf("binary.bin")); checks++
                val uutUpdate = runtime.invokeSkill("RUN_UUT", JSONObject().put("script",
                    "set n = 10 % 3\nset one = 1\nif n = \$one then echo cond-ok\nassert n = \$one\nassert exist engine-game/scenario/start.ks\necho engine-uut-\$n")
                    .put("waitMs", 15000))
                check(!uutUpdate.isError && uutUpdate.data.getString("state") == "SUCCESS" &&
                    uutUpdate.data.getString("stdout").contains("engine-uut-1") &&
                    uutUpdate.data.getString("stdout").contains("cond-ok")); checks++
                val uutFail = runtime.invokeSkill("RUN_UUT", JSONObject().put("script",
                    "assert 1 = 2\necho after-fail").put("waitMs", 15000))
                check(!uutFail.isError && uutFail.data.getString("state") == "FAILED" &&
                    uutFail.data.getInt("exitCode") == 1 &&
                    !uutFail.data.getString("stdout").contains("after-fail")); checks++
                stage = "sandbox"
                var denied=false
                try { workspace.resolve("../outside") } catch (_: McpInputException) { denied=true }
                check(denied); checks++
                stage = "http"
                McpListener(McpProtocol(runtime,"smoke"),tasks,root).use { listener ->
                    val conn=URL(listener.url).openConnection(java.net.Proxy.NO_PROXY) as HttpURLConnection
                    try {
                        conn.requestMethod="POST";conn.doOutput=true;conn.connectTimeout=3000;conn.readTimeout=10000
                        conn.setRequestProperty("Content-Type","application/json")
                        conn.setRequestProperty("Authorization","Bearer ${listener.token}")
                        val request=JSONObject().put("jsonrpc","2.0").put("id",1).put("method","tools/call")
                            .put("params",JSONObject().put("name","skill_call").put("arguments",JSONObject()
                                .put("skill","COMPARE_DIRECTORY").put("input",JSONObject().put("source","a").put("target","b"))))
                        conn.outputStream.use { it.write(request.toString().toByteArray(Charsets.UTF_8)) }
                        val response=JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                            .getJSONObject("result").getJSONObject("structuredContent")
                        check(response.getString("status")=="DIFFERENT" && response.getBoolean("complete")); checks++
                    } finally { conn.disconnect() }
                }
            }
            stage="ui"
            activity=startActivitySync(Intent(targetContext,MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) as MainActivity
            onMain { dialog=showDirectoryComparison(checkNotNull(activity),a,b) }
            waitForIdleSync()
            onMain { checkNotNull(dialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
            fun contains(view: View, text: String): Boolean = (view is TextView && view.text.toString().contains(text)) ||
                (view is ViewGroup && (0 until view.childCount).any { contains(view.getChildAt(it),text) })
            var complete=false
            repeat(80) {
                if (!complete) {
                    onMain { complete=dialog?.window?.decorView?.let { contains(it,checkNotNull(activity).getString(R.string.directory_finished)) } == true }
                    if (!complete) Thread.sleep(100)
                }
            }
            check(complete); checks++
            onMain { dialog?.dismiss() }
            waitForIdleSync()
            checks++
            stage="binary-analysis-ui"
            val binaryUiFile=File(root,"binary-ui.bin").apply {
                writeBytes("UUQA binary analysis fixture 0123456789".toByteArray(Charsets.US_ASCII))
            }
            fun findBinaryView(view: View, predicate: (View)->Boolean): View? {
                if(predicate(view)) return view
                if(view is ViewGroup) for(i in 0 until view.childCount) findBinaryView(view.getChildAt(i),predicate)?.let { return it }
                return null
            }
            onMain { checkNotNull(activity).showBinaryAnalysis(binaryUiFile) }
            waitForIdleSync()
            var binaryReady=false
            repeat(80) {
                if(!binaryReady) {
                    onMain {
                        val dlg=checkNotNull(activity).rootedDialogs.lastOrNull()?.dlg as? AlertDialog
                        binaryReady=dlg?.isShowing==true && dlg.window?.decorView?.let { contains(it,"RAW") }==true
                    }
                    if(!binaryReady) Thread.sleep(50)
                }
            }
            check(binaryReady); checks++
            var binaryTabs=0
            onMain {
                val dlg=checkNotNull(activity).rootedDialogs.lastOrNull()?.dlg as? AlertDialog
                val decor=checkNotNull(dlg?.window?.decorView)
                for(labelRes in listOf(R.string.binary_analysis_tab_disasm,R.string.binary_analysis_tab_strings,
                        R.string.binary_analysis_tab_structure,R.string.binary_analysis_tab_overview)) {
                    val label=targetContext.getString(labelRes)
                    val button=findBinaryView(decor) { it is UuButton && it.text.toString()==label }
                    checkNotNull(button).performClick()
                    binaryTabs++
                }
            }
            waitForIdleSync()
            check(binaryTabs==4); checks++
            onMain { (checkNotNull(activity).rootedDialogs.lastOrNull()?.dlg as? AlertDialog)?.dismiss() }
            waitForIdleSync()
            stage="line-editor-input"
            val original=a.resolve("script.txt").readBytes()
            onMain {
                dialog=showLineEditor(checkNotNull(activity),a.resolve("script.txt"),String(original,Charsets.UTF_8),original,"UTF-8","UTF-8")
            }
            fun find(view: View, predicate: (View)->Boolean): View? {
                if(predicate(view)) return view
                if(view is ViewGroup) for(i in 0 until view.childCount) find(view.getChildAt(i),predicate)?.let { return it }
                return null
            }
            fun isRowInput(view: View, row: Int): Boolean {
                if (view !is UuTextField) return false
                val base = targetContext.getString(R.string.line_edit_row_input, row)
                val desc = view.contentDescription?.toString().orEmpty()
                return desc == base || desc.startsWith(base + " \u00b7 ")
            }
            onMain {
                val rootView=checkNotNull(dialog?.window?.decorView)
                outcome.putBoolean("inspection_initial_ime_blocked",checkNotNull(dialog?.window).attributes.flags and android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM != 0)
                val button=find(rootView) { it is UuButton && it.text.toString()==checkNotNull(activity).getString(R.string.line_edit_translate) }
                checkNotNull(button).performClick()
            }
            var input:UuTextField?=null
            repeat(80) {
                if(input==null) {
                    onMain { input=dialog?.window?.decorView?.let { rootView -> find(rootView) { it is UuTextField && it.isShown } as? UuTextField } }
                    if(input==null) Thread.sleep(100)
                }
            }
            onMain {
                checkNotNull(input)
                check(checkNotNull(dialog?.window).attributes.flags and android.view.WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM == 0)
            };checks++
            stage="line-editor-ime"
            val point=IntArray(2)
            var x=0f;var y=0f
            onMain {
                val field=checkNotNull(input)
                field.getLocationOnScreen(point)
                x=point[0]+field.width/2f;y=point[1]+field.height/2f
            }
            val time=android.os.SystemClock.uptimeMillis()
            for(action in listOf(android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_UP)) {
                val event=android.view.MotionEvent.obtain(time,android.os.SystemClock.uptimeMillis(),action,x,y,0)
                try { sendPointerSync(event) } finally { event.recycle() }
            }
            var ime=false
            repeat(80) {
                if(!ime) {
                    onMain { ime=androidx.core.view.ViewCompat.getRootWindowInsets(checkNotNull(input))?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==true }
                    if(!ime) Thread.sleep(100)
                }
            }
            if(!ime) onMain {
                outcome.putBoolean("inspection_editor_focus",input?.hasFocus()==true)
                outcome.putBoolean("inspection_window_focus",input?.hasWindowFocus()==true)
                outcome.putInt("inspection_editor_flags",dialog?.window?.attributes?.flags ?: 0)
            }
            check(ime);checks++
            stage="line-editor-nested-input"
            var child:AlertDialog?=null
            onMain {
                child=UuDialogBuilder(checkNotNull(activity)).setMessage(R.string.line_edit_start).setNegativeButton(R.string.action_close,null).show()
            }
            waitForIdleSync()
            var blocked=false
            repeat(40) {
                if(!blocked) {
                    onMain { blocked=checkNotNull(dialog?.window).attributes.flags and android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE != 0 }
                    if(!blocked) Thread.sleep(50)
                }
            }
            check(blocked)
            onMain {
                child?.dismiss()
                (targetContext.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                    .hideSoftInputFromWindow(checkNotNull(input).windowToken,0)
                dialog?.dismiss()
            };checks++
            stage="streaming-timeline"
            onMain {
                val card=AgentTurnCard(checkNotNull(activity),"Synthetic stream",{})
                card.setAnswer("Hello")
                card.updateStream(AgentStreamText("fixture:0",true,"first"))
                card.updateStream(AgentStreamText("fixture:0",true,"first second",false))
                card.updateStream(AgentStreamText("fixture:1",false,"Hello",false))
                var bodies=0
                fun count(view:View) {
                    if(view is TextView && view.text.toString()=="Hello" && view.visibility==View.VISIBLE) bodies++
                    if(view is ViewGroup) for(i in 0 until view.childCount) count(view.getChildAt(i))
                }
                count(card.view);check(bodies==1)
                val reason=checkNotNull(find(card.view) {it is UuActionRow && it.contentDescription?.toString()?.startsWith(targetContext.getString(R.string.agent_reasoning))==true})
                reason.performClick()
                check(find(card.view) {it is TextView && it.text.toString()=="first second" && it.visibility==View.VISIBLE}!=null)
                card.setAnswer("")
                card.updateStream(AgentStreamText("fixture:1",false,"Partial"))
                check(find(card.view) {it is UuActionRow && it.contentDescription?.toString()?.contains(targetContext.getString(R.string.agent_stream_partial))==true}!=null)
            };checks++
            fun openDialog(accept: (AlertDialog) -> Boolean = { true }, action: () -> Unit): AlertDialog {
                lateinit var existing: Set<android.app.Dialog>
                onMain {
                    existing = checkNotNull(activity).rootedDialogs.map { it.dlg }.toSet()
                    action()
                }
                repeat(80) {
                    var attached: AlertDialog? = null
                    onMain {
                        attached = checkNotNull(activity).rootedDialogs.lastOrNull {
                            it.dlg !in existing && it.dlg.window?.decorView?.isAttachedToWindow == true &&
                                (it.dlg as? AlertDialog)?.let(accept) == true
                        }?.dlg as? AlertDialog
                    }
                    attached?.let { waitForIdleSync(); return it }
                    Thread.sleep(50)
                }
                error("Dialog did not attach")
            }
            stage="v7.4-dialogs"
            val uiProjectRoot = root.resolve("ui-workspace").apply { mkdirs() }
            val uiProject = WorkspaceProject.initialize(uiProjectRoot, "UI Project")
            dialog = openDialog { checkNotNull(activity).showWorkspaceProjectDialog(uiProjectRoot) }
            waitForIdleSync()
            onMain {
                val panel = checkNotNull(dialog?.window?.decorView)
                check(contains(panel, uiProject.id) && contains(panel, targetContext.getString(R.string.workspace_project_edit)))
                dialog?.dismiss()
            }; checks++
            dialog = openDialog { checkNotNull(activity).showWorkflowManager(uiProjectRoot) }
            waitForIdleSync()
            onMain {
                val panel = checkNotNull(dialog?.window?.decorView)
                check(contains(panel, targetContext.getString(R.string.workflow_install)) && contains(panel, "workspace-overview"))
                dialog?.dismiss()
            }; checks++
            dialog = openDialog { checkNotNull(activity).showAgentToolPolicyDialog() }
            waitForIdleSync()
            onMain {
                val panel = checkNotNull(dialog?.window?.decorView)
                check(contains(panel, "schemaVersion") && contains(panel, targetContext.getString(R.string.agent_policy_edit)))
                dialog?.dismiss()
            }; checks++
            dialog = openDialog { checkNotNull(activity).showScriptLocalizationCenter(uiProjectRoot) }
            waitForIdleSync()
            onMain {
                val panel = checkNotNull(dialog?.window?.decorView)
                check(contains(panel, targetContext.getString(R.string.script_center_workspace_on, "UI Project", "UTF-8", 0)) &&
                    contains(panel, targetContext.getString(R.string.script_center_extract)) &&
                    contains(panel, targetContext.getString(R.string.script_center_profile_manage)))
                dialog?.dismiss()
            }; checks++
            stage = "v7.4-script-ui"
            val scriptUiSource = File(uiProjectRoot, "sources/game/line.txt").apply {
                parentFile?.mkdirs()
                writeText("Hello script\n")
            }
            dialog = openDialog { checkNotNull(activity).showScriptLocalizationCenter(uiProjectRoot) }
            waitForIdleSync()
            onMain {
                val panel = checkNotNull(dialog?.window?.decorView)
                val button = find(panel) { it is UuButton && it.text.toString() == targetContext.getString(R.string.script_center_extract) } as? UuButton
                checkNotNull(button).performClick()
            }
            var scriptExtracted = false
            repeat(120) {
                if (!scriptExtracted) {
                    onMain {
                        val panel = dialog?.window?.decorView
                        scriptExtracted = panel != null && contains(panel, targetContext.getString(R.string.script_center_view_pieces, 1))
                    }
                    if (!scriptExtracted) Thread.sleep(50)
                }
            }
            check(scriptExtracted); checks++
            val translationsDialog = openDialog {
                val panel = checkNotNull(dialog?.window?.decorView)
                checkNotNull(find(panel) {
                    it is UuActionRow && it.text.toString().contains(targetContext.getString(R.string.script_center_edit_translations))
                }).performClick()
            }
            waitForIdleSync()
            onMain {
                val input = find(checkNotNull(translationsDialog.window?.decorView)) { it is UuTextField } as? UuTextField
                checkNotNull(input).setText(JSONObject().put("Hello script", "Hello translated").toString())
                translationsDialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            waitForIdleSync()
            val preflightDialog = openDialog {
                val panel = checkNotNull(dialog?.window?.decorView)
                val button = find(panel) {
                    it is UuButton && it.text.toString() == targetContext.getString(R.string.script_center_preflight)
                } as? UuButton
                checkNotNull(button).performClick()
            }
            waitForIdleSync()
            onMain {
                val button = preflightDialog.getButton(AlertDialog.BUTTON_POSITIVE)
                check(button.isEnabled)
                button.performClick()
            }
            var scriptWritten: File? = null
            repeat(120) {
                if (scriptWritten == null) {
                    val artifacts = File(uiProjectRoot, "artifacts")
                    scriptWritten = artifacts.listFiles()?.mapNotNull { dir ->
                        File(dir, "sources/game/line.txt").takeIf { it.isFile && it.readText() == "Hello translated\n" }
                    }?.firstOrNull()
                    if (scriptWritten == null) Thread.sleep(50)
                }
            }
            check(scriptWritten != null && scriptUiSource.readText() == "Hello script\n"); checks++
            onMain {
                if (preflightDialog.isShowing) preflightDialog.dismiss()
                if (dialog?.isShowing == true) dialog?.dismiss()
            }
            waitForIdleSync()
            stage = "v7.5-dialogs"
            dialog = openDialog { checkNotNull(activity).showArchiveConvertDialog(checkNotNull(smokeConvertZip)) }
            waitForIdleSync()
            onMain {
                val panel = checkNotNull(dialog?.window?.decorView)
                check(contains(panel, targetContext.getString(R.string.archive_convert_title)) &&
                    contains(panel, "TAR") && contains(panel, "7Z"))
                dialog?.dismiss()
            }; checks++
            onMain { checkNotNull(activity).enterMultiSelect(activity.activeTab, checkNotNull(smokeRenameUiFile)) }
            dialog = openDialog { checkNotNull(activity).showBatchRenameDialog() }
            waitForIdleSync()
            onMain {
                val panel = checkNotNull(dialog?.window?.decorView)
                check(contains(panel, targetContext.getString(R.string.batch_rename_title)) &&
                    contains(panel, targetContext.getString(R.string.batch_rename_apply)))
                dialog?.dismiss()
                checkNotNull(activity).exitAllMultiSelect()
                checkNotNull(activity).syncAllTabAdapters()
            }; checks++
            stage="streaming-settings"
            var savedStream=false
            dialog = openDialog {
                checkNotNull(activity).showAgentModelSettings("https://model.example/v1","fixture",4096,
                    AgentCredentials(root.resolve("unused-credentials")),false) {_,_,_,stream,complete->savedStream=stream;complete(null)}
            }
            var ready=false
            repeat(60) {if(!ready) {onMain {ready=dialog?.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled==true};if(!ready) Thread.sleep(50)}}
            check(ready)
            onMain {
                val option=find(checkNotNull(dialog?.window?.decorView)) {it is UuSwitch && it.contentDescription==targetContext.getString(R.string.agent_stream_enable)} as UuSwitch
                check(!option.isChecked);option.performClick();check(option.isChecked)
                checkNotNull(dialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            check(savedStream);checks++
            stage="project-rules-ui"
            val ruleFile=root.resolve("rules-source.txt").apply {writeText("radio")}
            val ruleDraft=TranslationDraft.open(ruleFile,"UTF-8","UTF-8")
            dialog = openDialog {
                checkNotNull(activity).showTranslationRules(ruleDraft,{true},{})
            }
            waitForIdleSync()
            onMain {
                val panel=checkNotNull(dialog?.window?.decorView)
                (find(panel) {it is UuSwitch} as UuSwitch).performClick()
                checkNotNull(find(panel) {it is UuActionRow && it.text == targetContext.getString(R.string.translation_term_add)}).performClick()
            }
            waitForIdleSync()
            onMain {
                val editor=checkNotNull(activity).rootedDialogs.last().dlg as AlertDialog
                val content=checkNotNull(editor.window?.decorView)
                (find(content) {it is UuTextField && it.hint==targetContext.getString(R.string.translation_term_source)} as UuTextField).setText("radio")
                (find(content) {it is UuTextField && it.hint==targetContext.getString(R.string.translation_term_target)} as UuTextField).setText("无线电")
                editor.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            waitForIdleSync()
            onMain {
                checkNotNull(dialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                check(ruleDraft.rules.enabled && ruleDraft.rules.terms.single().target=="无线电")
            };checks++
            stage="translation-memory-ui"
            val memoryStore = TranslationProjectStore(root.resolve("memory-store"))
            val memoryDraft = TranslationDraft.open(root.resolve("memory-source.txt").apply { writeText("radio\nradio") }, "UTF-8", "UTF-8")
            memoryStore.saveMemory(root, 0, TranslationMemory(listOf(TranslationMemoryEntry("radio", "无线电"))))
            var memoryEdits = 0
            dialog = openDialog {
                checkNotNull(activity).showTranslationMemory(memoryDraft, 0 to 2, { true }, memoryStore) { memoryEdits++ }
            }
            var memoryReady=false
            repeat(80) {if(!memoryReady) {
                onMain {memoryReady=find(checkNotNull(dialog?.window?.decorView)) {it is UuButton && it.text==targetContext.getString(R.string.translation_memory_collect) && it.isEnabled}!=null}
                if(!memoryReady) Thread.sleep(50)
            }}
            check(memoryReady)
            val title = targetContext.getString(R.string.translation_memory_batch)
            fun batchAction() = find(checkNotNull(dialog?.window?.decorView)) { it is UuActionRow && it.text.startsWith(title) }
            fun openPreview() = openDialog { checkNotNull(batchAction()).performClick() }
            val firstPreview = openPreview()
            onMain {
                check(find(checkNotNull(firstPreview.window?.decorView)) {
                    it is TextView && it.text == targetContext.getString(R.string.line_edit_row, 2)
                } != null)
                firstPreview.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            }
            waitForIdleSync()
            onMain {
                check(memoryEdits == 0 && memoryDraft.progress().unprocessed == 2)
            }
            val secondPreview = openPreview()
            onMain { secondPreview.getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
            waitForIdleSync()
            onMain {
                check(memoryEdits == 1 && memoryDraft.preview() == "无线电\n无线电")
                check(batchAction() == null)
                dialog?.dismiss()
                memoryDraft.undo()
                check(memoryDraft.progress().unprocessed == 2)
            };checks++
            stage="localization-project-ui"
            val projectA=root.resolve("project-a").apply {mkdir();resolve("text.txt").writeText("abc")}
            val projectB=root.resolve("project-b").apply {mkdir();resolve("text.txt").writeText("abc")}
            dialog = openDialog {
                showLocalizationProject(checkNotNull(activity),projectA,projectB)
            }
            waitForIdleSync()
            onMain {
                checkNotNull(dialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            var projectReady=false
            repeat(80) {if(!projectReady) {
                onMain {projectReady=dialog?.getButton(AlertDialog.BUTTON_NEUTRAL)?.isEnabled==true}
                if(!projectReady) Thread.sleep(50)
            }}
            check(projectReady)
            onMain {checkNotNull(dialog).getButton(AlertDialog.BUTTON_NEUTRAL).performClick()}
            var exported=false
            repeat(80) {if(!exported) {exported=root.resolve("localization-report.json").isFile;if(!exported) Thread.sleep(50)}}
            check(exported && JSONObject(root.resolve("localization-report.json").readText()).getString("status")=="NO_FINDINGS")
            onMain {dialog?.dismiss()};checks++
            stage="project-cancel-before-ui-delivery"
            dialog = openDialog {
                showLocalizationProject(checkNotNull(activity),projectA,projectB)
            }
            waitForIdleSync()
            onMain {
                checkNotNull(dialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
                val computed=java.util.concurrent.CountDownLatch(1)
                // Queue behind the real check, while holding its pending UI callback deliberately.
                TranslationProjectIo.executor.execute {computed.countDown()}
                check(computed.await(5,java.util.concurrent.TimeUnit.SECONDS))
                checkNotNull(dialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            waitForIdleSync()
            onMain {
                check(!checkNotNull(dialog).getButton(AlertDialog.BUTTON_NEUTRAL).isEnabled)
                check(find(checkNotNull(dialog?.window?.decorView)) {it is TextView && it.text==targetContext.getString(R.string.msg_cancelled)}!=null)
                dialog?.dismiss()
            };checks++
            check(original.contentEquals(a.resolve("script.txt").readBytes()));checks++
            stage="translation-continuous-offline"
            val continuousSource=a.resolve("continuous.txt").apply {
                writeText((1..6).joinToString("\r\n",postfix="\r\n") { "Hello {name} $it" })
            }
            val continuousBytes=continuousSource.readBytes()
            val continuousDraft=TranslationDraft.open(continuousSource,"UTF-8","UTF-8")
            val batchPlan=TranslationBatchPlan(0,6,2,1,32000,"Translate selected rows")
            var batchSnapshot:TranslationSnapshot?=null
            fun runner(plan:TranslationBatchPlan,resume:Boolean)=TranslationBatchRunner(continuousDraft,
                TranslationBatchCommand(plan,resume),"a".repeat(64),AgentRequest(),"offline",{batchSnapshot=it})
            fun translate(run:TranslationBatchRunner,turn:TranslationTurn) {
                run.beforeRequest(100,200);run.usage(AgentModelUsage(50,20,null,null,1))
                val rows=turn.invoke(TranslationTurn.READ,JSONObject()).getJSONArray("rows")
                run.beforeRequest(200,200);run.usage(AgentModelUsage(80,30,null,null,1))
                turn.invoke(TranslationTurn.PROPOSE,JSONObject().put("revision",turn.token).put("translations",org.json.JSONArray(
                    (0 until rows.length()).map {rows.getJSONObject(it).getString("original").replace("Hello","你好")})))
            }
            val firstRun=runner(batchPlan,false)
            val firstResult=firstRun.run {translate(firstRun,it)}
            check(firstResult.reason==TranslationBatchReason.BATCH_LIMIT && firstResult.cursor==2 && firstResult.requests==2);checks++
            continuousDraft.edit(2,"Manual {name}")
            continuousDraft.confirm(3,true)
            val secondRun=runner(batchPlan.copy(maxBatches=3),true)
            val resumedRows=mutableListOf<Int>()
            val secondResult=secondRun.run {resumedRows+=it.rows;translate(secondRun,it)}
            check(resumedRows==listOf(4,5) && secondResult.status==TranslationBatchStatus.COMPLETE && secondResult.skipped==2 &&
                continuousDraft.value(2)=="Manual {name}" && continuousDraft.state(3)==TranslationRowState.CONFIRMED);checks++
            val restoredBatch=TranslationDraft(TranslationSnapshot.read(checkNotNull(batchSnapshot).json()))
            check(restoredBatch.batch()==secondResult && continuousSource.readBytes().contentEquals(continuousBytes));checks++
            stage="translation-continuous-panel"
            var selectedCommand:TranslationBatchCommand?=null
            dialog = openDialog {
                checkNotNull(activity).showTranslationBatchPanel(TranslationDraft.open(continuousSource,"UTF-8","UTF-8"),0 to 2,
                    "Translate selected rows",{null},{},start={selectedCommand=it})
            }
            waitForIdleSync()
            onMain {
                val panel=checkNotNull(dialog?.window?.decorView)
                check(find(panel) {it is UuTextField && it.contentDescription==targetContext.getString(R.string.translation_batch_budget)}!=null)
                checkNotNull(dialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            check(selectedCommand?.plan?.let {it.start==0 && it.end==6 && it.size==2 && it.maxBatches==3 && it.budget==32000L && it.contextMode==TranslationContextMode.ISOLATED}==true);checks++
            waitForIdleSync()
            stage="translation-context-option"
            dialog = openDialog {
                checkNotNull(activity).showTranslationBatchPanel(TranslationDraft.open(continuousSource,"UTF-8","UTF-8"),0 to 2,
                    "Translate selected rows",{null},{},start={selectedCommand=it})
            }
            waitForIdleSync()
            onMain {
                val panel=checkNotNull(dialog?.window?.decorView)
                val option=find(panel) {it is UuSwitch && it.contentDescription==targetContext.getString(R.string.translation_context_enable)} as UuSwitch
                check(!option.isChecked);option.performClick()
                check(option.isChecked && find(panel) {it is TextView && it.isShown && it.text.toString()==targetContext.getString(R.string.translation_context_notice)}!=null)
                checkNotNull(dialog).getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            check(selectedCommand?.plan?.contextMode==TranslationContextMode.BOUNDED_V1);checks++
            waitForIdleSync()
            stage="translation-panel-cancel-isolation"
            var panelTrace:OperationTrace?=null
            try {
                onMain {
                    val scope=AppDiagnostics.enterIntent("translation_panel_navigation",newChain=true)
                    panelTrace=scope.trace;scope.trace.retain()
                    try {
                        checkNotNull(activity).showTranslationBatchPanel(continuousDraft,0 to 2,"Translate selected rows",{null},{},start={error("Unexpected request")})
                        dialog=checkNotNull(activity).rootedDialogs.last().dlg as AlertDialog
                    } finally {AppDiagnostics.leaveIntent(scope)}
                }
                waitForIdleSync()
                onMain {dialog?.cancel()}
                waitForIdleSync()
                check(checkNotNull(panelTrace?.chain).isCancelled().not());checks++
            } finally {panelTrace?.success();panelTrace?.release()}
            stage="translation-preview-error-location"
            val legacySource = root.resolve("output-check.txt").apply {
                writeText((List(39) { "row" } + "📝").joinToString("\r\n"))
            }
            val legacyDraft = TranslationDraft.open(legacySource, "UTF-8", "CP932")
            onMain {
                val host = checkNotNull(activity)
                val workbench = TranslationWorkspaceView(host, legacyDraft, {}, { error("Unexpected request") }, {}, {}, {}, {}, { null })
                dialog = UuDialogBuilder(host, keepChainOpen = false).setView(workbench).create()
                checkNotNull(dialog).apply { belowTabs(fillViewport = true); show() }
            }
            waitForIdleSync()
            fun outputRowVisible(): Boolean {
                val row = find(checkNotNull(dialog?.window?.decorView)) {
                    it is UuTextField && isRowInput(it, 40)
                }
                return row?.getGlobalVisibleRect(android.graphics.Rect()) == true
            }
            onMain {
                check(!outputRowVisible())
                checkNotNull(find(checkNotNull(dialog?.window?.decorView)) {
                    it is UuButton && it.text == targetContext.getString(R.string.translation_preview)
                }).performClick()
            }
            var located = false
            repeat(80) { if (!located) {
                onMain { located = outputRowVisible() }
                if (!located) Thread.sleep(50)
            } }
            check(located)
            onMain {
                val panel = checkNotNull(dialog?.window?.decorView)
                for ((field, expected) in listOf(R.string.translation_start to "1", R.string.translation_count to "8")) {
                    check(find(panel) { it is UuTextField && it.contentDescription == targetContext.getString(field)
                        && it.text.toString() == expected } != null)
                }
                check(legacyDraft.revision == 0L)
            }; checks++
            stage="translation-clear-history-only"
            onMain {
                legacyDraft.edit(0, "manual")
                legacyDraft.reset(0)
                val panel = checkNotNull(dialog?.window?.decorView)
                (find(panel) { it is TranslationWorkspaceView } as TranslationWorkspaceView).refresh()
                checkNotNull(find(panel) { it is UuIconButton && it.contentDescription == targetContext.getString(R.string.translation_options) }).performClick()
            }
            waitForIdleSync()
            onMain {
                val menu = checkNotNull(activity).rootedDialogs.last().dlg as AlertDialog
                val action = checkNotNull(find(checkNotNull(menu.window?.decorView)) {
                    it is UuActionRow && it.text == targetContext.getString(R.string.translation_reset_all)
                })
                check(action.isEnabled && legacyDraft.canUndo())
                action.performClick()
            }
            waitForIdleSync()
            onMain {
                val confirm = checkNotNull(activity).rootedDialogs.last().dlg as AlertDialog
                check(confirm !== dialog)
                confirm.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            waitForIdleSync()
            onMain {
                check(!legacyDraft.canUndo() && legacyDraft.progress().unprocessed == 40)
                val undo = checkNotNull(find(checkNotNull(dialog?.window?.decorView)) {
                    it is UuButton && it.text == targetContext.getString(R.string.translation_undo)
                })
                check(!undo.isEnabled)
                dialog?.dismiss()
            }; checks++
            stage="translation-workbench-ui"
            val draft=TranslationDraft.open(a.resolve("script.txt"),"UTF-8","UTF-8")
            draft.setBatch(TranslationBatchCheckpoint(TranslationBatchPlan(0,1,1,1,32000,"Translate selected rows"),signature="a".repeat(64),lastCount=1))
            val sessionDirectory=File(targetContext.noBackupFilesDir,"agent-sessions")
            val previousSessionFiles=sessionDirectory.list()?.toSet().orEmpty()
            val sessions=AgentSessionStore(sessionDirectory)
            var testSession:AgentSession?=null
            try {
                dialog = openDialog {
                    checkNotNull(activity).showAgent(draft)
                }
                repeat(80) {
                    if(testSession==null) {
                        val created=sessionDirectory.list().orEmpty().filter { it !in previousSessionFiles && it.matches(Regex("[a-f0-9]{32}\\.gz")) }
                        testSession=created.map { sessions.open(it.removeSuffix(".gz")) }.firstOrNull { it.translation && it.workspace==a.path }
                        if(testSession==null) Thread.sleep(100)
                    }
                }
                checkNotNull(testSession)
                var row:UuTextField?=null
                repeat(80) {
                    if(row==null) {
                        onMain { row=dialog?.window?.decorView?.let { view -> find(view) { it is UuTextField &&
                            isRowInput(it, 1) && it.isShown } as? UuTextField } }
                        if(row==null) Thread.sleep(100)
                    }
                }
                stage="translation-continuous-receipt"
                var receiptPanel:AlertDialog?=null
                onMain {
                    checkNotNull(find(checkNotNull(dialog?.window?.decorView)) {
                        it is UuActionRow && it.text.toString().lineSequence().first()==targetContext.getString(R.string.translation_batch_badge,targetContext.getString(R.string.translation_batch_paused))
                    }).performClick()
                    stage="translation-continuous-receipt-open"
                    receiptPanel=checkNotNull(activity).rootedDialogs.last().dlg as AlertDialog
                    check(receiptPanel!==dialog && find(checkNotNull(receiptPanel?.window?.decorView)) {
                        it is UuTextField && it.contentDescription==targetContext.getString(R.string.translation_batch_budget)
                    }!=null)
                }
                waitForIdleSync() // The native onShow message binds the location row after show() returns.
                onMain {
                    stage="translation-continuous-receipt-locate"
                    checkNotNull(find(checkNotNull(receiptPanel?.window?.decorView)) {
                        it is UuActionRow && it.text.toString().lineSequence().first()==targetContext.getString(R.string.translation_locate_batch)
                    }).performClick()
                    stage="translation-continuous-receipt-dismiss"
                    check(receiptPanel?.isShowing==false)
                    draft.setBatch(null)
                    (find(checkNotNull(dialog?.window?.decorView)) {it is TranslationWorkspaceView} as TranslationWorkspaceView).refresh()
                };checks++
                stage="translation-range-ime"
                var rangeInput:UuTextField?=null
                onMain {
                    (targetContext.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                        .hideSoftInputFromWindow(checkNotNull(dialog?.window?.decorView).windowToken,0)
                }
                waitForIdleSync()
                // The underlying window regains input asynchronously after closing the batch receipt.
                var stableCenter: Pair<Float, Float>? = null
                repeat(80) {
                    if (rangeInput == null) {
                        onMain {
                            val field = find(checkNotNull(dialog?.window?.decorView)) {
                                it is UuTextField && it.isShown && it.contentDescription == targetContext.getString(R.string.translation_start)
                            } as? UuTextField
                            val visible = android.graphics.Rect()
                            if (field != null && field.hasWindowFocus() && field.isEnabled && field.getLocalVisibleRect(visible)) {
                                field.getLocationOnScreen(point)
                                val center = point[0] + visible.exactCenterX() to point[1] + visible.exactCenterY()
                                if (stableCenter == center) { rangeInput = field; x = center.first; y = center.second }
                                stableCenter = center
                            } else stableCenter = null
                        }
                        if (rangeInput == null) Thread.sleep(50)
                    }
                }
                checkNotNull(rangeInput) { "Range field did not regain window focus" }
                val touchTime = android.os.SystemClock.uptimeMillis()
                for(action in listOf(android.view.MotionEvent.ACTION_DOWN,android.view.MotionEvent.ACTION_UP)) {
                    val event=android.view.MotionEvent.obtain(touchTime,android.os.SystemClock.uptimeMillis(),action,x,y,0)
                    try { sendPointerSync(event) } finally { event.recycle() }
                }
                ime=false
                repeat(80) {
                    if(!ime) {
                        onMain { ime=androidx.core.view.ViewCompat.getRootWindowInsets(checkNotNull(rangeInput))?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime())==true }
                        if(!ime) Thread.sleep(100)
                    }
                }
                if (!ime) onMain {
                    outcome.putBoolean("range_field_focus", rangeInput?.hasFocus() == true)
                    outcome.putBoolean("range_window_focus", rangeInput?.hasWindowFocus() == true)
                    outcome.putInt("range_window_flags", checkNotNull(dialog?.window).attributes.flags)
                }
                check(ime)
                waitForIdleSync()
                var workspaceView:TranslationWorkspaceView?=null
                var workspaceHeight=0
                onMain {
                    workspaceView=find(checkNotNull(dialog?.window?.decorView)) { it is TranslationWorkspaceView } as? TranslationWorkspaceView
                    val view=checkNotNull(workspaceView)
                    workspaceHeight=view.layoutParams.height
                    view.layoutParams=view.layoutParams.apply { height=5*UuMetrics.px(targetContext,R.dimen.touch_target) }
                }
                waitForIdleSync()
                onMain { check(checkNotNull(rangeInput).isShown && checkNotNull(rangeInput).hasFocus()) };checks++
                onMain {
                    val table=checkNotNull(find(checkNotNull(dialog?.window?.decorView)) { it is androidx.recyclerview.widget.RecyclerView && it.isShown })
                    val bounds=android.graphics.Rect()
                    check(table.getGlobalVisibleRect(bounds) && bounds.height()>=UuMetrics.px(targetContext,R.dimen.touch_target))
                    checkNotNull(rangeInput).setText("1")
                    checkNotNull(workspaceView).apply { layoutParams=layoutParams.apply { height=workspaceHeight } }
                    (targetContext.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager)
                        .hideSoftInputFromWindow(checkNotNull(rangeInput).windowToken,0)
                };checks++
                waitForIdleSync()
                onMain { checkNotNull(row).setText("manual {name}") }
                check(draft.value(0)=="manual {name}");checks++
                onMain {
                    checkNotNull(find(checkNotNull(dialog?.window?.decorView)) { it is UuButton && it.text.toString()==checkNotNull(activity).getString(R.string.translation_undo) }).performClick()
                }
                check(draft.value(0)=="Hello {name}");checks++
                onMain {
                    checkNotNull(find(checkNotNull(dialog?.window?.decorView)) { it is UuTextField && isRowInput(it, 1) } as? UuTextField).setText("persisted {name}")
                }
                var saved=false
                repeat(80) {
                    if(!saved) {
                        saved=sessions.openTranslation(checkNotNull(testSession))?.value(0)=="persisted {name}"
                        if(!saved) Thread.sleep(100)
                    }
                }
                check(saved);checks++
                stage="translation-row-review"
                fun visibleControl(label: Int): View = checkNotNull(find(checkNotNull(dialog?.window?.decorView)) {
                    it is UuButton && it.isShown && it.text.toString()==checkNotNull(activity).getString(label)
                })
                fun currentRow(): UuTextField = checkNotNull(find(checkNotNull(dialog?.window?.decorView)) {
                    it is UuTextField && it.isShown && isRowInput(it, 1)
                } as? UuTextField)
                stage="translation-rejected-paste"
                onMain {
                    val input = currentRow()
                    val before = input.text.toString()
                    val revision = draft.revision
                    input.text?.append("x".repeat(65_537))
                    check(input.text.toString() == before && draft.value(0) == before && draft.revision == revision)
                };checks++
                fun rowAction(label: Int, enabled: Boolean = true, rowNumber:Int=1) {
                    onMain {
                        checkNotNull(find(checkNotNull(dialog?.window?.decorView)) {
                            it is UuIconButton && it.isShown && it.contentDescription==targetContext.getString(R.string.translation_row_options,rowNumber)
                        }).performClick()
                    }
                    waitForIdleSync()
                    onMain {
                        val menu=checkNotNull(activity).rootedDialogs.last().dlg as AlertDialog
                        val action=checkNotNull(find(checkNotNull(menu.window?.decorView)) {
                            it is UuActionRow && it.text.toString()==targetContext.getString(label)
                        })
                        check(action.isEnabled==enabled)
                        if(enabled) action.performClick() else menu.dismiss()
                    }
                    waitForIdleSync()
                }
                stage="translation-review-navigation"
                fun navigationAction(label:Int, enabled:Boolean=true) {
                    onMain {
                        checkNotNull(find(checkNotNull(dialog?.window?.decorView)) {
                            it is UuIconButton && it.contentDescription==targetContext.getString(R.string.translation_options)
                        }).performClick()
                    }
                    waitForIdleSync()
                    onMain {
                        val menu=checkNotNull(activity).rootedDialogs.last().dlg as AlertDialog
                        val action=checkNotNull(find(checkNotNull(menu.window?.decorView)) {
                            it is UuActionRow && it.text.toString()==targetContext.getString(label)
                        })
                        check(action.isEnabled==enabled)
                        if(enabled) action.performClick() else menu.dismiss()
                    }
                    waitForIdleSync()
                }
                navigationAction(R.string.translation_next_unprocessed)
                onMain {check(checkNotNull(rangeInput).text.toString()=="2")};checks++
                navigationAction(R.string.translation_next_review)
                onMain {check(checkNotNull(rangeInput).text.toString()=="1")};checks++
                onMain {draft.edit(2,"Review third");checkNotNull(workspaceView).refresh()}
                rowAction(R.string.translation_confirm_next)
                check(draft.state(0)==TranslationRowState.CONFIRMED && draft.state(2)==TranslationRowState.DRAFT)
                onMain {
                    check(checkNotNull(rangeInput).text.toString()=="3")
                    checkNotNull(workspaceView).locateRows(0,1)
                };checks++
                waitForIdleSync()
                onMain {
                    currentRow().setText("missing marker")
                    check(draft.state(0)==TranslationRowState.DRAFT)
                };checks++
                rowAction(R.string.translation_confirm_row,enabled=false)
                onMain { visibleControl(R.string.translation_check).performClick() }
                var finding:View?=null
                val findingText=targetContext.getString(R.string.line_edit_row_error,1,targetContext.getString(R.string.line_edit_marker_error))
                repeat(80) {
                    if(finding==null) {
                        onMain { finding=find(checkNotNull(dialog?.window?.decorView)) {
                            it is UuActionRow && it.isShown && it.text.toString()==findingText
                        } }
                        if(finding==null) Thread.sleep(100)
                    }
                }
                onMain { checkNotNull(finding).performClick() }
                waitForIdleSync()
                onMain { check(currentRow().text.toString()=="missing marker") };checks++
                onMain {
                    currentRow().setText("reviewed {name}")
                }
                rowAction(R.string.translation_confirm_row)
                check(draft.state(0)==TranslationRowState.CONFIRMED);checks++
                saved=false
                repeat(80) {
                    if(!saved) {
                        saved=sessions.openTranslation(checkNotNull(testSession))?.state(0)==TranslationRowState.CONFIRMED
                        if(!saved) Thread.sleep(100)
                    }
                }
                check(saved);checks++
                waitForIdleSync()
                onMain { row=currentRow() }
                stage="translation-compact-actions"
                onMain {checkNotNull(workspaceView).locateRows(2,1)}
                waitForIdleSync()
                onMain {
                    checkNotNull(workspaceView).setGenerating(true,true)
                    check(visibleControl(R.string.action_cancel).isEnabled)
                }
                rowAction(R.string.translation_confirm_next,enabled=false,rowNumber=3)
                check(draft.state(2)==TranslationRowState.DRAFT);checks++
                navigationAction(R.string.translation_next_review,enabled=false);checks++
                stage="translation-export-editability"
                onMain {
                    checkNotNull(workspaceView).setGenerating(true,false)
                    check(!visibleControl(R.string.translation_generate).isEnabled)
                }
                waitForIdleSync()
                fun thirdRow()=checkNotNull(find(checkNotNull(dialog?.window?.decorView)) {
                    it is UuTextField && it.isShown && isRowInput(it, 3)
                } as? UuTextField)
                onMain {
                    draft.setBatch(TranslationBatchCheckpoint(TranslationBatchPlan(0,3,1,3,32000,"Translate selected rows"),signature="a".repeat(64)))
                    checkNotNull(workspaceView).refresh(false)
                    val badge=checkNotNull(find(checkNotNull(dialog?.window?.decorView)) {
                        it is UuActionRow && it.isShown && it.text.toString().startsWith(targetContext.getString(R.string.translation_batch_badge,targetContext.getString(R.string.translation_batch_paused)))
                    })
                    check(!badge.isEnabled)
                    for(action in listOf<()->Unit>({checkNotNull(workspaceView).begin {}},{checkNotNull(workspaceView).batchWindow()})) {
                        var busy=false
                        try {action()} catch(e:TranslationProblem) {busy=e.reason=="DRAFT_BUSY"}
                        check(busy)
                    }
                    check(!thirdRow().isEnabled && !visibleControl(R.string.translation_undo).isEnabled)
                    thirdRow().setText("Blocked programmatic change")
                    check(draft.value(2)=="Review third")
                };checks++
                navigationAction(R.string.translation_batch_title,enabled=false);checks++
                onMain {
                    draft.setBatch(null)
                    checkNotNull(workspaceView).setGenerating(true,true)
                }
                waitForIdleSync()
                onMain {
                    check(thirdRow().isEnabled && thirdRow().text.toString()=="Review third")
                    checkNotNull(workspaceView).setGenerating(false)
                };checks++
                onMain {
                    check(find(checkNotNull(dialog?.window?.decorView)) {
                        it is UuButton && it.text.toString()==targetContext.getString(R.string.agent_send) && it.isShown
                    }==null)
                };checks++
                onMain {checkNotNull(workspaceView).locateRows(0,1)}
                waitForIdleSync()
                onMain {row=currentRow()}
                onMain {
                    checkNotNull(find(checkNotNull(dialog?.window?.decorView)) { it is UuButton && it.text.toString()==checkNotNull(activity).getString(R.string.translation_chat) }).performClick()
                    check(row?.isShown==false)
                    checkNotNull(find(checkNotNull(dialog?.window?.decorView)) { it is UuButton && it.text.toString()==checkNotNull(activity).getString(R.string.translation_tab) }).performClick()
                    check(row?.isShown==true)
                };checks++
                onMain {
                    checkNotNull(find(checkNotNull(dialog?.window?.decorView)) {
                        it is UuIconButton && it.contentDescription==targetContext.getString(R.string.translation_options)
                    }).performClick()
                }
                waitForIdleSync()
                onMain {
                    val menu=checkNotNull(activity).rootedDialogs.last().dlg as AlertDialog
                    checkNotNull(find(checkNotNull(menu.window?.decorView)) {
                        it is UuActionRow && it.text.toString()==targetContext.getString(R.string.translation_instructions)
                    }).performClick()
                    check(row?.isShown==false)
                    check(find(checkNotNull(dialog?.window?.decorView)) {
                        it is UuButton && it.text.toString()==targetContext.getString(R.string.agent_send) && it.isShown
                    }!=null)
                    visibleControl(R.string.translation_tab).performClick()
                };checks++
                waitForIdleSync()
                onMain {
                    checkNotNull(find(checkNotNull(dialog?.window?.decorView)) { it is UuIconButton && it.contentDescription==checkNotNull(activity).getString(R.string.agent_conversation_settings) }).performClick()
                    check(row?.isShown==false)
                    dialog?.dismiss()
                };checks++
            } finally {
                onMain { dialog?.dismiss() }
                testSession?.let { owned ->
                    repeat(80) { if(TranslationEditors.heldByOther(owned.id,this)) Thread.sleep(100) }
                    sessions.delete(sessions.open(owned.id)) { AppDiagnostics.store?.deleteAgentSession(it) }
                }
            }
            check(original.contentEquals(a.resolve("script.txt").readBytes()));checks++
            stage = "translation-workbench-tab"
            val act = checkNotNull(activity)
            val external = File(android.os.Environment.getExternalStorageDirectory(), "Download").takeIf { it.isDirectory && it.canWrite() }?.canonicalFile
                ?: checkNotNull(targetContext.getExternalFilesDir(null)).canonicalFile
            val sampleDir = Files.createTempDirectory(external.toPath(), "uu-workbench-").toFile()
            val tabSource = sampleDir.resolve("passage.txt").apply { writeBytes(original) }
            var sourcePreview: AlertDialog? = null
            val existingIds = sessions.list().map { it.id }.toSet()
            lateinit var folderTab: TabState
            var tab: TabState? = null
            try {
                onMain {
                    folderTab = act.activeTab
                    check(act.tabs.size < MainActivity.MAX_TABS)
                }
                val entryLabel = act.getString(R.string.translation_open_tab)
                val source = openDialog(accept = { contains(checkNotNull(it.window?.decorView), entryLabel) }) {
                    check(act.previewClickedFile(SearchResult(tabSource, "Hello {name}", 1, 1), "e"))
                }
                sourcePreview = source
                // The first two hits are in "Hello {name}", the next is on physical line two.
                onMain {
                    val nextHit = checkNotNull(find(checkNotNull(source.window?.decorView)) {
                        it is UuButton && it.text.toString() == act.getString(R.string.search_next)
                    })
                    nextHit.performClick()
                    nextHit.performClick()
                }
                val notice = openDialog {
                    checkNotNull(find(checkNotNull(source.window?.decorView)) {
                        it is UuActionRow && it.isShown && it.text.toString() == entryLabel
                    }).performClick()
                }
                val encodings = openDialog { notice.getButton(AlertDialog.BUTTON_POSITIVE).performClick() }
                onMain {
                    val list = encodings.listView
                    val index = (0 until list.count).first { list.getItemAtPosition(it).toString() == "UTF-8" }
                    list.performItemClick(list.getChildAt(index - list.firstVisiblePosition), index, list.getItemIdAtPosition(index))
                }
                repeat(80) {
                    if (tab == null) {
                        onMain { tab = act.tabs.firstOrNull { it.translationWorkbench?.source == tabSource } }
                        if (tab == null) Thread.sleep(50)
                    }
                }
                val workbenchTab = checkNotNull(tab)
                val panel = checkNotNull(workbenchTab.translationWorkbench).content
                fun localInput(row: Int, parent: View = panel) = find(parent) {
                    it is UuTextField && isRowInput(it, row)
                } as? UuTextField
                var ready = false
                repeat(80) {
                    if (!ready) {
                        onMain {
                            ready = act.activeTab === workbenchTab && panel.isAttachedToWindow &&
                                localInput(2)?.let { it.isShown && it.isEnabled } == true
                        }
                        if (!ready) Thread.sleep(50)
                    }
                }
                check(ready)
                onMain {
                    check(act.findViewById<View>(R.id.tabBar).isShown)
                    check(!act.findViewById<View>(R.id.toolbar).isShown)
                    val startField = find(panel) {
                        it is UuTextField && it.contentDescription == act.getString(R.string.translation_start)
                    } as? UuTextField
                    check(startField?.text.toString() == "2")
                    checkNotNull(localInput(2)).setText("Kept")
                    check(localInput(1)?.isEnabled != true)
                    checkNotNull(find(panel) {
                        it is UuButton && it.isShown && it.text.toString() == targetContext.getString(R.string.translation_preview)
                    }).performClick()
                }; checks++
                var sectionShown = false
                repeat(80) {
                    if (!sectionShown) {
                        onMain {
                            sectionShown = find(panel) {
                                it is TextView && it.isShown && it.text.toString() == "Kept" && it !is UuTextField
                            } != null
                        }
                        if (!sectionShown) Thread.sleep(50)
                    }
                }
                check(sectionShown); checks++
                fun readerButton(label: Int) = checkNotNull(find(panel) {
                    it is UuButton && it.isShown && it.text.toString() == targetContext.getString(label)
                } as? UuButton)
                onMain {
                    check(!readerButton(R.string.translation_reader_previous).isEnabled)
                    check(readerButton(R.string.translation_reader_next).performClick())
                    check(find(panel) { it is TextView && it.isShown && it.text.toString() == "More" } != null)
                    check(!readerButton(R.string.translation_reader_next).isEnabled)
                    act.viewPager.setCurrentItem(act.tabs.indexOf(folderTab), false)
                }; checks++
                waitForIdleSync()
                onMain {
                    check(act.activeTab === folderTab && act.findViewById<View>(R.id.toolbar).isShown)
                    act.viewPager.setCurrentItem(act.tabs.indexOf(workbenchTab), false)
                }
                waitForIdleSync()
                onMain {
                    check(act.activeTab === workbenchTab)
                    check(workbenchTab.translationWorkbench?.content === panel)
                    check(!readerButton(R.string.translation_reader_next).isEnabled)
                    check(readerButton(R.string.translation_reader_previous).performClick())
                    check(find(panel) { it is TextView && it.isShown && it.text.toString() == "Kept" } != null)
                    act.onBackPressed()
                    check(localInput(2)?.isShown == true)
                }; checks++
                stage = "translation-workbench-edit-reading-row"
                onMain { readerButton(R.string.translation_preview).performClick() }
                var editVisible = false
                repeat(80) {
                    if (!editVisible) {
                        onMain { editVisible = find(panel) { it is UuButton && it.isShown &&
                            it.text.toString() == act.getString(R.string.translation_reader_edit) } != null }
                        if (!editVisible) Thread.sleep(50)
                    }
                }
                check(editVisible)
                onMain {
                    readerButton(R.string.translation_reader_next).performClick()
                    readerButton(R.string.translation_reader_edit).performClick()
                }
                var editingThird = false
                repeat(80) {
                    if (!editingThird) {
                        onMain {
                            editingThird = localInput(3)?.let { input ->
                                input.hasFocus() && androidx.core.view.ViewCompat.getRootWindowInsets(input)
                                    ?.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()) == true
                            } == true
                        }
                        if (!editingThird) Thread.sleep(50)
                    }
                }
                check(editingThird); checks++
                onMain {
                    val input = checkNotNull(localInput(3))
                    act.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                        .hideSoftInputFromWindow(input.windowToken, 0)
                    input.clearFocus()
                    val countField = checkNotNull(find(panel) {
                        it is UuTextField && it.contentDescription == act.getString(R.string.translation_count)
                    } as? UuTextField)
                    check(countField.text.toString() == "2")
                    countField.setText("8")
                    val previewAction = checkNotNull(find(panel) { it is UuButton && it.text.toString() == act.getString(R.string.translation_preview) })
                    check(!previewAction.isEnabled)
                    check(contains(panel, act.getString(R.string.translation_range_hint, 2)))
                    countField.setText("2")
                    check(previewAction.isEnabled)
                }; checks++
                stage = "translation-workbench-new-chat"
                val sessionLabel = act.getString(R.string.agent_sessions)
                val picker = openDialog {
                    checkNotNull(find(panel) {
                        it is UuActionRow && it.isShown && it.contentDescription == sessionLabel
                    }).performClick()
                }
                val ordinary = openDialog { picker.getButton(AlertDialog.BUTTON_NEUTRAL).performClick() }
                onMain {
                    check(act.activeTab === workbenchTab && workbenchTab.translationWorkbench?.sessionId?.invoke() != null)
                    ordinary.dismiss()
                }
                waitForIdleSync()
                onMain { check(localInput(2)?.text.toString() == "Kept") }; checks++
                stage = "translation-workbench-reopen"
                lateinit var savedId: String
                onMain {
                    savedId = checkNotNull(workbenchTab.translationWorkbench?.sessionId?.invoke())
                    act.closeTab(workbenchTab)
                }
                repeat(80) { if (TranslationEditors.heldByOther(savedId, this)) Thread.sleep(50) }
                check(!TranslationEditors.heldByOther(savedId, this))
                val title = sessions.open(savedId).title
                dialog = openDialog { act.showAgent() }
                fun pickSavedWorkbench() {
                    val picker = openDialog {
                        val sessionRow = find(checkNotNull(dialog?.window?.decorView)) {
                            it is UuActionRow && it.contentDescription == targetContext.getString(R.string.agent_sessions)
                        }
                        checkNotNull(sessionRow).performClick()
                    }
                    onMain {
                        (find(checkNotNull(picker.window?.decorView)) { it is UuTextField } as? UuTextField)
                            ?.setText(title)
                    }
                    waitForIdleSync()
                    var choice: View? = null
                    repeat(80) {
                        if (choice == null) {
                            onMain {
                                choice = find(checkNotNull(picker.window?.decorView)) {
                                    it is UuChoiceCell && it.text.toString().contains(title)
                                }
                            }
                            if (choice == null) Thread.sleep(50)
                        }
                    }
                    onMain { checkNotNull(choice).performClick() }
                }
                pickSavedWorkbench()
                var restored: TabState? = null
                repeat(80) {
                    if (restored == null) {
                        onMain {
                            val current = act.activeTab
                            current.translationWorkbench?.takeIf { it.sessionId() == savedId }?.let { workbench ->
                                if (localInput(2, workbench.content)?.text.toString() == "Kept") {
                                    checkNotNull(find(workbench.content) {
                                        it is UuTextField && it.contentDescription == targetContext.getString(R.string.translation_start)
                                    } as? UuTextField).let { check(it.text.toString() == "2") }
                                    restored = current
                                    tab = current
                                }
                            }
                        }
                        if (restored == null) Thread.sleep(50)
                    }
                }
                checkNotNull(restored); checks++
                stage = "translation-workbench-tab-capacity"
                val extraTabs = mutableListOf<TabState>()
                try {
                    var remaining = 0
                    onMain { remaining = MainActivity.MAX_TABS - act.tabs.size }
                    repeat(remaining) {
                        onMain { act.addTab(selectNew = false); extraTabs.add(act.tabs.last()) }
                        waitForIdleSync()
                    }
                    onMain {
                        act.viewPager.setCurrentItem(act.tabs.indexOf(folderTab), false)
                        val before = act.rootedDialogs.map { it.dlg }
                        act.showTranslationAgent(tabSource, "UTF-8", 2)
                        check(act.rootedDialogs.map { it.dlg } == before)
                        check(act.tabs.size == MainActivity.MAX_TABS)
                    }; checks++
                    waitForIdleSync()
                    pickSavedWorkbench()
                    waitForIdleSync()
                    onMain { check(act.activeTab === restored && act.tabs.size == MainActivity.MAX_TABS) }; checks++
                } finally {
                    for (extra in extraTabs.asReversed()) {
                        onMain { act.closeTab(extra) }
                        waitForIdleSync()
                    }
                }
                check(tabSource.readBytes().contentEquals(original))
            } finally {
                onMain {
                    dialog?.dismiss()
                    sourcePreview?.dismiss()
                    tab?.let(act::closeTab)
                    act.tabs.firstOrNull { it.translationWorkbench?.source == tabSource }?.let(act::closeTab)
                }
                val opened = sessions.list().filter { it.id !in existingIds && it.translation && it.workspace == sampleDir.path }
                for (owned in opened) {
                    repeat(80) { if (TranslationEditors.heldByOther(owned.id, this)) Thread.sleep(50) }
                    sessions.delete(sessions.open(owned.id)) { AppDiagnostics.store?.deleteAgentSession(it) }
                }
                check(sampleDir.deleteRecursively())
            }
            check(original.contentEquals(a.resolve("script.txt").readBytes())); checks++
            val pluginZip = File("/sdcard/Download/sample-uupk.zip")
            val pluginSample = File("/sdcard/Download/uu-plugin-test.uupk")
            if (pluginZip.isFile && pluginSample.isFile) {
                stage = "plugin"
                val pluginCtx = targetContext
                val pluginTemp = Files.createTempDirectory(pluginCtx.cacheDir.toPath(), "uu-plugin-smoke-").toFile()
                var installedPlugin: LocalPlugin? = null
                try {
                    val plugin = PluginStore.install(pluginCtx, Uri.fromFile(pluginZip))
                    installedPlugin = plugin
                    check(plugin.id == "sample-uupk" && plugin.extensions == listOf("uupk") &&
                        plugin.canList && plugin.canExtract && plugin.canPack && plugin.canProgress); checks++
                    PluginStore.setEnabled(pluginCtx, plugin.id, true)
                    PluginRegistry.refresh(pluginCtx)
                    check(PluginRegistry.formatFor("probe.uupk") == "plugin:${plugin.id}"); checks++
                    PluginStore.setToolsAllowed(pluginCtx, plugin.id, true)
                    PluginRegistry.refresh(pluginCtx)
                    check(PluginRegistry.canAutomate(plugin.id)); checks++
                    PluginStore.setCapabilityAllowed(pluginCtx, plugin.id, PluginCapability.EXTRACT, false)
                    val capDenied = try {
                        WorkspaceContext.with(root) { PluginAccess.automated { PluginAccess.requirePlugin(plugin.id, PluginCapability.EXTRACT) } }
                        false
                    } catch (_: McpInputException) { true }
                    check(capDenied && PluginRegistry.can(plugin.id, PluginCapability.LIST) &&
                        !PluginRegistry.can(plugin.id, PluginCapability.EXTRACT)); checks++
                    PluginStore.setCapabilityAllowed(pluginCtx, plugin.id, PluginCapability.EXTRACT, true)
                    WorkspaceContext.with(root) { PluginAccess.automated { PluginAccess.requirePlugin(plugin.id, PluginCapability.EXTRACT) } }
                    checks++
                    McpTasks { _, _ -> error("Plugin skill smoke should not queue uu work") }.use { pluginTasks ->
                        val pluginRuntime = WorkspaceSkillRuntime(McpWorkspace(root), pluginTasks, draftDir=File(root,".mcp-drafts"))
                        check(pluginRuntime.skills().any { it.name == "PLUGIN_SAMPLE_UUPK" }); checks++
                        val probeInRoot = File(root,"plugin-probe.uupk").apply { writeBytes(pluginSample.readBytes()) }
                        val pluginListResult = pluginRuntime.invokeSkill("PLUGIN_SAMPLE_UUPK",
                            JSONObject().put("action","list").put("archive","plugin-probe.uupk"))
                        check(!pluginListResult.isError && pluginListResult.data.optJSONArray("entries")?.length() == 2); checks++
                        check(probeInRoot.delete()); checks++
                    }
                    val pluginWs = File(root,"plugin-ws").apply { mkdirs() }
                    val pluginProject = WorkspaceProject.initialize(pluginWs,"Plugin workspace")
                    pluginProject.updateConfig("plugin-whitelist","other-plugin")
                    val denied = try {
                        WorkspaceContext.with(pluginWs) { PluginAccess.automated { PluginAccess.requirePlugin(plugin.id) } }
                        false
                    } catch (_: McpInputException) { true }
                    check(denied); checks++
                    pluginProject.updateConfig("plugin-whitelist",plugin.id)
                    WorkspaceContext.with(pluginWs) { PluginAccess.automated { PluginAccess.requirePlugin(plugin.id) } }
                    checks++
                    val library = PluginStore.verifiedLibrary(plugin).absolutePath
                    val archive = File(pluginTemp, "probe.uupk").apply { writeBytes(pluginSample.readBytes()) }
                    val listed = JSONObject(PluginCore.pluginCall(library, "list",
                        JSONObject().put("archive", archive.absolutePath).toString()).orEmpty())
                    check(listed.getJSONArray("entries").length() == 2); checks++
                    val pluginOut = File(pluginTemp, "out")
                    val extracted = JSONObject(PluginCore.pluginCall(library, "extract",
                        JSONObject().put("archive", archive.absolutePath).put("output", pluginOut.absolutePath).toString()).orEmpty())
                    check(extracted.getInt("extracted") == 2 && File(pluginOut, "hello.txt").readText() == "Hello plugin\n" &&
                        File(pluginOut, "sub/data.bin").readBytes().contentEquals(ByteArray(16) { it.toByte() })); checks++
                    check(PluginCore.pluginProgressTotal() > 0L); checks++
                    val packSource = File(pluginTemp, "pack-src").apply { mkdirs(); resolve("p.txt").writeText("Packed") }
                    val packed = File(pluginTemp, "packed.uupk")
                    val pack = JSONObject(PluginCore.pluginCall(library, "pack",
                        JSONObject().put("source", packSource.absolutePath).put("output", packed.absolutePath).toString()).orEmpty())
                    check(pack.getInt("packed") == 1 && packed.isFile); checks++
                    PluginStore.setEnabled(pluginCtx, plugin.id, false)
                    check(PluginRegistry.formatFor("probe.uupk") == null && !PluginRegistry.canAutomate(plugin.id)); checks++
                    check(PluginStore.remove(pluginCtx, plugin) && !plugin.directory.exists()); checks++
                    installedPlugin = null
                } finally {
                    try { installedPlugin?.let { PluginStore.remove(pluginCtx, it) } } catch (_: Throwable) {}
                    pluginTemp.deleteRecursively()
                }
            }
            outcome.putString("inspection_state","pass")
        } catch (e: Throwable) {
            code=Activity.RESULT_CANCELED
            outcome.putString("inspection_state","failed");outcome.putString("inspection_stage",stage)
            outcome.putString("inspection_error",e.javaClass.simpleName)
            e.stackTrace.firstOrNull {it.className.startsWith("com.usefulunpacker.")}?.let {
                outcome.putString("inspection_location","${it.fileName}:${it.lineNumber}")
            }
        } finally {
            onMain { dialog?.dismiss(); activity?.finish() }
            if (!root.deleteRecursively()) { code=Activity.RESULT_CANCELED;outcome.putString("inspection_cleanup","failed") }
        }
        outcome.putInt("inspection_checks",checks)
        finish(code,outcome)
    }
}
