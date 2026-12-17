package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.URI
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class McpListenerTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun skillRuntimeWorksWithoutListenerAndMcpUsesTheSameArchiveContract() {
        val root = tmp.newFolder()
        val workspace = McpWorkspace(root)
        val tasks = McpTasks { task, command ->
            check(command.action == McpCommand.Action.PACK)
            check(command.source == "-source")
            check(command.format == "zip")
            task.publish(command.output) { workspace.resolve(command.output).writeText("packed") }
        }
        val runtime = WorkspaceSkillRuntime(workspace, tasks)
        val toolNames = runtime.skills().map { it.name }
        assertTrue(toolNames.containsAll(listOf("COMPRESS", "EXTRACT", "SCAN", "UU_HASH")))
        assertEquals(toolNames.size, toolNames.toSet().size)
        try {
            val write = runtime.invokeSkill("WRITE_TEXT",
                JSONObject().put("path", "-source").put("text", "contents"))
            assertFalse(write.isError)
            val input = JSONObject().put("source", "-source").put("output", "-local.zip").put("waitMs", 3000)
            val local = runtime.invokeSkill("COMPRESS", input)
            assertFalse(local.isError)
            assertEquals("SUCCESS", local.data.getString("state"))
            assertEquals("packed", root.resolve("-local.zip").readText())

            val bad = runtime.invokeSkill("EXTRACT", JSONObject().put("archive", "input.zip")
                .put("output", "out").put("entries", JSONArray().put("first\nsecond")))
            assertTrue(bad.isError)
            assertEquals("INVALID_RESULT", bad.data.getString("errorCode"))
            assertTrue(bad.data.has("logId"))

            McpListener(McpProtocol(runtime, "test"), tasks, root).use { listener ->
                val remote = call(listener, "skill_call", JSONObject().put("skill", "COMPRESS")
                    .put("input", JSONObject(input.toString()).put("output", "-remote.zip")))
                assertFalse(remote.getBoolean("isError"))
                assertEquals("SUCCESS", remote.getJSONObject("structuredContent").getString("state"))
                assertEquals("packed", root.resolve("-remote.zip").readText())
            }
        } finally {
            tasks.close()
        }
    }

    @Test fun clientDiscoversToolsAndRunsAWorkspaceScriptOverHttp() {
        val root = tmp.newFolder()
        val workspace = McpWorkspace(root)
        val tasks = McpTasks { task, step ->
            val src = workspace.resolve(step.source)
            val dst = workspace.resolve(step.output)
            task.publish(step.output) { Files.copy(src.toPath(), dst.toPath()) }
        }
        McpListener(McpProtocol(workspace, tasks, "test"), tasks, root).use { listener ->
            val endpoint = URI(listener.url)
            val init = request(endpoint, listener.token, "initialize",
                JSONObject().put("protocolVersion", "2025-11-25")).rpcResult()
            assertEquals("2025-11-25", init.getString("protocolVersion"))
            assertTrue(init.getString("instructions").contains(VnGuide.URI))
            assertTrue(init.getJSONObject("capabilities").has("resources"))
            val tools = request(endpoint, listener.token, "tools/list").rpcResult().getJSONArray("tools")
            val toolNames = (0 until tools.length()).map { tools.getJSONObject(it).getString("name") }.toSet()
            assertTrue(toolNames.containsAll(setOf("vn_guide", "skill_list", "skill_call", "reference_search",
                "reference_read", "scan_signatures", "write_text", "run_uut", "task_list", "task_retry", "task_skip", "task_resolve")))
            val resource = request(endpoint, listener.token, "resources/list").rpcResult()
                .getJSONArray("resources").getJSONObject(0)
            assertEquals(VnGuide.URI, resource.getString("uri"))
            assertFalse(resource.has("text"))
            val guide = request(endpoint, listener.token, "resources/read", JSONObject().put("uri", VnGuide.URI))
                .rpcResult().getJSONArray("contents").getJSONObject(0)
            assertEquals(AgentReferenceDocument.VN_GUIDE.readText(), guide.getString("text"))
            val guideTool = call(listener, "vn_guide", JSONObject())
            assertFalse(guideTool.getBoolean("isError"))
            assertEquals(guide.getString("text"), guideTool.getJSONObject("structuredContent").getString("text"))
            val search = call(listener, "reference_search", JSONObject().put("query", "partial XOR"))
                .getJSONObject("structuredContent").getJSONArray("documents")
            assertTrue(search.length() in 1..8)
            val match = search.getJSONObject(0)
            assertEquals("partial-xor", match.getString("documentId"))
            assertFalse(match.has("text"))
            val reference = call(listener, "reference_read", JSONObject().put("documentId", match.getString("documentId"))
                .put("reason", "Check how to work on a bounded region")).getJSONObject("structuredContent")
            assertEquals(AgentReferenceDocument.PARTIAL_XOR.readText(), reference.getString("text"))
            val unsupported = request(endpoint, listener.token, "resources/read",
                JSONObject().put("uri", "file:///not-a-server-resource"))
            assertEquals(-32002, JSONObject(unsupported.second).getJSONObject("error").getInt("code"))
            val schemas = call(listener, "skill_list", JSONObject().put("names", JSONArray(listOf("run_uut"))))
                .getJSONObject("structuredContent").getJSONArray("skills")
            assertEquals(1, schemas.length())
            assertEquals("RUN_UUT", schemas.getJSONObject(0).getString("name"))

            val rejected = call(listener, "run_uu", JSONObject().put("argv", JSONArray(listOf("cp", "../outside", "copy"))))
            assertTrue(rejected.getBoolean("isError"))

            call(listener, "write_text", JSONObject().put("path", "in.txt").put("text", "翻訳"))
            call(listener, "write_text", JSONObject().put("path", "run.uut").put("text", "uu cp in.txt out.txt"))
            val job = call(listener, "run_uut", JSONObject().put("path", "run.uut"))
                .getJSONObject("structuredContent")
            val status = awaitTask(listener, job.getString("taskId"))
            assertEquals("SUCCESS", status.getString("state"))
            assertEquals("翻訳", root.resolve("out.txt").readText())
        }
    }

    @Test fun engineCheckUsesKnownMarkersAndDoesNotFollowLinkedDirectories() {
        val root = tmp.newFolder()
        val directory = tmp.newFolder()
        directory.resolve("rmmz_core.js").writeText("marker")
        Files.createSymbolicLink(root.resolve("js").toPath(), directory.toPath())
        val nested = root.resolve("www/js").apply { mkdirs() }
        nested.resolve("rpg_core.js").writeText("marker")
        McpTasks { _, _ -> error("Engine identification must not start a job") }.use { tasks ->
            val runtime = WorkspaceSkillRuntime(McpWorkspace(root), tasks)
            val args = JSONObject().put("path", ".")
            val result = runtime.invokeSkill("DETECT_GAME_ENGINE", args)
            assertFalse(result.isError)
            assertEquals("matched", result.data.getString("status"))
            val engine = result.data.getJSONArray("matches").getJSONObject(0)
            assertEquals("RPG Maker MV", engine.getString("engine"))
            assertEquals("high", engine.getString("confidence"))
            assertEquals("www/js/rpg_core.js", engine.getJSONArray("evidence").getString(0))

            nested.resolve("rmmz_core.js").writeText("marker")
            assertEquals("ambiguous", runtime.invokeSkill("DETECT_GAME_ENGINE", args).data.getString("status"))
            assertTrue(runtime.invokeSkill("DETECT_GAME_ENGINE", JSONObject().put("path", "js")).isError)

            val looseFiles = root.resolve("loose").apply { mkdirs() }
            looseFiles.resolve("data.xp3").writeText("an extension alone is a clue")
            val weak = runtime.invokeSkill("DETECT_GAME_ENGINE", JSONObject().put("path", "loose")).data
                .getJSONArray("matches").getJSONObject(0)
            assertEquals("KiriKiri", weak.getString("engine"))
            assertEquals("likely", weak.getString("confidence"))
        }
    }

    @Test fun vnInspectionPrefersExistingTranslationsAndReturnsOnlyWorkspaceMetadata() {
        val root = tmp.newFolder()
        val project = root.resolve("project").apply { mkdirs() }
        val marker = project.resolve("renpy").apply { mkdirs() }
        marker.resolve("__init__.py").writeText("engine module")
        val game = project.resolve("game").apply { mkdirs() }
        game.resolve("main.rpy").writeText("script content stays local")
        game.resolve("main.rpyc").writeText("compiled content stays local")
        game.resolve("data.rpa").writeText("archive content stays local")
        val translation = game.resolve("tl/zh").apply { mkdirs() }
        translation.resolve("dialogue.rpy").writeText("translation content stays local")
        val outside = tmp.newFolder().apply { resolve("linked.rpy").writeText("outside workspace") }
        Files.createSymbolicLink(game.resolve("scripts").toPath(), outside.toPath())
        McpTasks { _, _ -> error("VN inspection must not start an archive task") }.use { tasks ->
            val runtime = WorkspaceSkillRuntime(McpWorkspace(root), tasks)
            val report = runtime.invokeSkill("VN_INSPECT", JSONObject().put("path", "project"))
            assertFalse(report.isError)
            val data = AgentReadTool.VN_INSPECT.metadata(report.data)
            assertEquals("inspect_existing_translation", data.getString("next"))
            assertEquals("Ren'Py", data.getJSONObject("engine").getJSONArray("matches")
                .getJSONObject(0).getString("engine"))
            val candidates = data.getJSONArray("candidates")
            val byKind = (0 until candidates.length()).map(candidates::getJSONObject)
                .associate { it.getString("kind") to it.getString("path") }
            assertEquals("project/game/tl/zh/dialogue.rpy", byKind["existing_translation"])
            assertEquals("project/game/main.rpy", byKind["script_source"])
            assertEquals("project/game/main.rpyc", byKind["compiled_or_binary"])
            assertEquals("project/game/data.rpa", byKind["archive"])
            assertFalse(data.toString().contains("stays local"))
            assertFalse(data.toString().contains("linked.rpy"))
        }
    }

    @Test fun commandHelpExposesAllUuCommandsUutSyntaxAndFormats() {
        val root = tmp.newFolder()
        val workspace = McpWorkspace(root)
        val worker = McpArchiveWorker(workspace)
        val tasks = McpTasks(worker::execute)
        McpListener(McpProtocol(workspace, tasks, "test"), tasks, root).use { listener ->
            val help = call(listener, "command_help", JSONObject()).getJSONObject("structuredContent")
            val cmdNames = help.getJSONArray("commandNames").toStringSet()
            assertEquals(UuCommands.cmdCount + 1, cmdNames.size)
            for (expected in listOf("x", "c", "l", "cat", "grep", "sed", "enc", "tr", "guess", "scan", "set", "add", "rmd", "run")) {
                assertTrue("missing $expected", expected in cmdNames)
            }
            val extractFmts = help.getJSONArray("extractFormats").toStringSet()
            for (fmt in listOf("xp3", "pfs", "nsa", "rpa", "int", "bgi", "lpk", "rgss", "rpgmv", "zip", "7z", "rar")) {
                assertTrue("missing extract format $fmt", fmt in extractFmts)
            }
            val packFmts = help.getJSONArray("packFormats").toStringSet()
            for (fmt in listOf("xp3", "pfs", "pf6", "nsa", "rpa", "int", "lpk", "rgss3a", "zip", "7z")) {
                assertTrue("missing pack format $fmt", fmt in packFmts)
            }
            assertTrue(help.getJSONArray("uutSyntax").length() >= 6)
        }
    }

    @Test fun executesAllUuFileCommandsAndFullUutScriptWithArgsLoopsAndCapture() {
        val root = tmp.newFolder()
        val workspace = McpWorkspace(root)
        val worker = McpArchiveWorker(workspace)
        val tasks = McpTasks(worker::execute)
        McpListener(McpProtocol(workspace, tasks, "test"), tasks, root).use { listener ->
            call(listener, "write_text", JSONObject().put("path", "s1.ks").put("text", "Hello world\nLine two"))
            call(listener, "write_text", JSONObject().put("path", "s2.ks").put("text", "Hello galgame"))

            // Direct uu command execution (uu hash) with stdout returned in task_status.
            val hashJob = call(listener, "run_uu", JSONObject().put("argv", JSONArray(listOf("hash", "s1.ks"))))
                .getJSONObject("structuredContent")
            val hashStatus = awaitTask(listener, hashJob.getString("taskId"))
            assertEquals("SUCCESS", hashStatus.getString("state"))
            assertTrue(hashStatus.getString("stdout").contains("MD5"))
            assertTrue(hashStatus.getString("stdout").contains("SHA-256"))

            // Full UUT script with positional args ($1, $2), set + $(...) capture, if/else,
            // for-glob loop, while + arithmetic, uu sed -i, pipe and redirection.
            val uut = """
                # Full UUT workflow
                uu mkdir ${'$'}1
                for f in *.ks
                  uu cp ${'$'}f ${'$'}1/${'$'}f -f
                  uu sed "Hello" "${'$'}2" ${'$'}1/${'$'}f -i
                end
                set hits = ${'$'}(uu grep "${'$'}2" ${'$'}1 | wc -l)
                if ${'$'}hits != "0"
                  set n = 0
                  while n < 2
                    set n = ${'$'}n + 1
                  end
                  echo "done:${'$'}n" > ${'$'}1/summary.txt
                else
                  return 1
                end
            """.trimIndent()
            val valid = call(listener, "validate_uut", JSONObject().put("script", uut))
                .getJSONObject("structuredContent")
            assertTrue(valid.getBoolean("valid"))
            assertEquals(4, valid.getInt("steps"))

            val uutJob = call(listener, "run_uut", JSONObject()
                .put("script", uut)
                .put("args", JSONArray(listOf("out_dir", "你好"))))
                .getJSONObject("structuredContent")
            val uutStatus = awaitTask(listener, uutJob.getString("taskId"))
            assertEquals("SUCCESS", uutStatus.getString("state"))
            assertEquals(0, uutStatus.getInt("exitCode"))
            assertEquals("你好 world\nLine two", root.resolve("out_dir/s1.ks").readText())
            assertEquals("你好 galgame", root.resolve("out_dir/s2.ks").readText())
            assertEquals("done:2\n", root.resolve("out_dir/summary.txt").readText())
        }
    }

    @Test fun packagedUutGuideXorExampleRoundTripsBytes() {
        val root = tmp.newFolder()
        val workspace = McpWorkspace(root)
        val fixture = byteArrayOf(0x00, 0x31, 0x55, 0xff.toByte())
        root.resolve("sample input.bin").writeBytes(fixture)
        val guide = AgentReferenceDocument.UUT_TRANSFORMS.readText()
        assertTrue(guide.contains("```uut\n"))
        val script = guide.substringAfter("```uut\n").substringBefore("\n```")
        val tasks = McpTasks(McpArchiveWorker(workspace)::execute)
        McpListener(McpProtocol(workspace, tasks, "test"), tasks, root).use { listener ->
            val input = JSONObject().put("script", script)
                .put("args", JSONArray(listOf("sample input.bin", "wrapped.bin", "restored.bin")))
            val valid = call(listener, "validate_uut", JSONObject().put("script", script))
                .getJSONObject("structuredContent")
            assertTrue(valid.toString(), valid.getBoolean("valid"))
            val task = call(listener, "run_uut", input).getJSONObject("structuredContent")
            val status = awaitTask(listener, task.getString("taskId"))
            assertEquals(status.toString(), "SUCCESS", status.getString("state"))
            val expectedWrapped = byteArrayOf(0xaa.toByte(), 0x9b.toByte(), 0xff.toByte(), 0x55)
            assertArrayEquals(expectedWrapped, root.resolve("wrapped.bin").readBytes())
            assertArrayEquals(fixture, root.resolve("restored.bin").readBytes())
            assertArrayEquals(fixture, root.resolve("sample input.bin").readBytes())
        }
    }

    @Test fun readAndWriteTextHandleShiftJisUtf16BomOverwriteAndPagination() {
        val root = tmp.newFolder()
        val workspace = McpWorkspace(root)
        val tasks = McpTasks(McpArchiveWorker(workspace)::execute)
        McpListener(McpProtocol(workspace, tasks, "test"), tasks, root).use { listener ->
            // Write Shift-JIS script and read back with auto-detection.
            call(listener, "write_text", JSONObject()
                .put("path", "script_sjis.ks")
                .put("text", "さくら咲く")
                .put("encoding", "SHIFT-JIS"))
            val sjisRead = call(listener, "read_text", JSONObject().put("path", "script_sjis.ks"))
                .getJSONObject("structuredContent")
            assertEquals("さくら咲く", sjisRead.getString("text"))
            assertEquals("SHIFT-JIS", sjisRead.getString("encoding"))
            assertFalse(sjisRead.getBoolean("bom"))

            // Write UTF-16LE with BOM, then overwrite in place with encoding="auto" (must preserve UTF-16 + BOM).
            call(listener, "write_text", JSONObject()
                .put("path", "utf16.ks")
                .put("text", "第一話")
                .put("encoding", "UTF-16")
                .put("bom", true))
            val rawBefore = root.resolve("utf16.ks").readBytes()
            assertEquals(0xFF.toByte(), rawBefore[0])
            assertEquals(0xFE.toByte(), rawBefore[1])

            call(listener, "write_text", JSONObject()
                .put("path", "utf16.ks")
                .put("text", "第二話・改")
                .put("overwrite", true))
            val utf16Read = call(listener, "read_text", JSONObject()
                .put("path", "utf16.ks")
                .put("offset", 0)
                .put("limit", 3)).getJSONObject("structuredContent")
            assertEquals("UTF-16", utf16Read.getString("encoding"))
            assertTrue(utf16Read.getBoolean("bom"))
            assertEquals("第二話", utf16Read.getString("text"))
            assertTrue(utf16Read.getBoolean("truncated"))
            assertEquals(3, utf16Read.getInt("nextOffset"))
            assertEquals(5, utf16Read.getInt("totalChars"))
        }
    }

    @Test fun singleFactorFileAndCommandAcceptanceMatrix() {
        for (repeat in 1..3) {
            for (side in if (repeat % 2 == 1) 0..1 else 1 downTo 0) {
                for (factor in listOf("line_endings", "write_encoding", "uu_hash_input", "uut_replacement")) {
                    val root = tmp.newFolder()
                    val workspace = McpWorkspace(root)
                    val tasks = McpTasks(McpArchiveWorker(workspace)::execute)
                    McpListener(McpProtocol(workspace, tasks, "test"), tasks, root).use { listener ->
                        val original = "Hello, {player}!\r\n"
                        root.resolve("source.ks").writeText(original)
                        var lineEndingResult = "n/a"
                        when (factor) {
                            "line_endings", "write_encoding" -> {
                                val lineEnding = if (factor == "line_endings" && side == 0) "\n" else "\r\n"
                                val utf8 = factor == "write_encoding" && side == 0
                                val encoding = if (utf8) "UTF-8" else "UTF-16"
                                val content = "Start${lineEnding}Ready, {player}!$lineEnding"
                                lineEndingResult = if (lineEnding == "\r\n") "CRLF" else "LF"
                                val reply = call(listener, "write_text", JSONObject().put("path", "result.txt")
                                    .put("text", content).put("encoding", encoding).put("bom", true))
                                assertFalse(reply.optBoolean("isError"))
                                val bom = if (utf8) byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte())
                                    else byteArrayOf(0xff.toByte(), 0xfe.toByte())
                                val expected = bom + content.toByteArray(if (utf8) Charsets.UTF_8 else Charsets.UTF_16LE)
                                assertArrayEquals(expected, root.resolve("result.txt").readBytes())
                            }
                            "uu_hash_input" -> {
                                if (side == 0) root.resolve("input.txt").writeText(original)
                                val queued = call(listener, "run_uu",
                                    JSONObject().put("argv", JSONArray(listOf("hash", "input.txt"))))
                                    .getJSONObject("structuredContent")
                                val result = awaitTask(listener, queued.getString("taskId"))
                                if (side == 0) {
                                    assertEquals("SUCCESS", result.getString("state"))
                                    val digest = java.security.MessageDigest.getInstance("SHA-256")
                                        .digest(original.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
                                    assertTrue(result.getString("stdout").contains(digest, ignoreCase = true))
                                } else {
                                    assertEquals("FAILED", result.getString("state"))
                                }
                            }
                            "uut_replacement" -> {
                                val replacement = if (side == 0) "Bonjour" else "Welcome"
                                val script = """
                                    uu mkdir out
                                    for f in *.ks
                                      uu cp ${'$'}f out/${'$'}f
                                      uu sed Hello ${'$'}1 out/${'$'}f -i
                                    end
                                """.trimIndent()
                                val queued = call(listener, "run_uut", JSONObject().put("script", script)
                                    .put("args", JSONArray(listOf(replacement)))).getJSONObject("structuredContent")
                                val result = awaitTask(listener, queued.getString("taskId"))
                                assertEquals("SUCCESS", result.getString("state"))
                                assertEquals(0, result.getInt("exitCode"))
                                val modified = root.resolve("out/source.ks").readBytes()
                                lineEndingResult = if ("\r\n" in modified.toString(Charsets.UTF_8)) "CRLF" else "LF"
                                assertArrayEquals(original.replace("Hello", replacement).toByteArray(Charsets.UTF_8), modified)
                            }
                        }
                        assertArrayEquals(original.toByteArray(Charsets.UTF_8), root.resolve("source.ks").readBytes())
                        println("WORKFLOW_MATRIX,$factor,$repeat,${if (side == 0) "A" else "B"},ok,$lineEndingResult")
                    }
                }
            }
        }
    }

    @Test fun archiveListPaginatesEntriesAndReportsFormatAndEncryption() {
        val root = tmp.newFolder()
        // Write real XP3 11-byte magic so magic sniffing identifies it even with a generic name.
        root.resolve("data.xp3").writeBytes(
            byteArrayOf(0x58, 0x50, 0x33, 0x0D, 0x0A, 0x20, 0x0A, 0x1A, 0x8B.toByte(), 0x67, 0x01)
        )
        val workspace = McpWorkspace(root)
        val tasks = McpTasks { _, _ -> }
        val protocol = McpProtocol(workspace, tasks, "test", archiveLister = { fmt, _, _ ->
            assertEquals("xp3", fmt)
            """[{"n":"a.ks","s":120,"d":false,"e":true},{"n":"b.ks","s":280,"d":false,"e":true}]""" to "cxdec:TestScheme"
        })
        McpListener(protocol, tasks, root).use { listener ->
            val listed = call(listener, "archive_list", JSONObject().put("path", "data.xp3"))
                .getJSONObject("structuredContent")
            assertEquals("xp3", listed.getString("format"))
            assertEquals("cxdec:TestScheme", listed.getString("encryption"))
            assertEquals(2, listed.getInt("totalEntries"))
            assertEquals(400L, listed.getLong("totalBytes"))
            val page2 = call(listener, "archive_list", JSONObject().put("path", "data.xp3").put("after", "a.ks"))
                .getJSONObject("structuredContent").getJSONArray("entries")
            assertEquals(1, page2.length())
            assertEquals("b.ks", page2.getJSONObject(0).getString("name"))
        }
    }

    @Test fun rejectsMissingTokenAndBrowserOrigin() {
        val root = tmp.newFolder()
        val tasks = McpTasks { _, _ -> fail("Unauthorised request must not run a task") }
        McpListener(McpProtocol(McpWorkspace(root), tasks, "test"), tasks, root).use { listener ->
            val endpoint = URI(listener.url)
            assertEquals(401, request(endpoint, "", "tools/list").first)
            assertEquals(403, request(endpoint, listener.token, "tools/list", origin = "https://example.test").first)
        }
    }

    @Test fun cancellingQueuedTaskIsTerminalAndStopsLaterScriptSteps() {
        val entered = CountDownLatch(1)
        val unblocked = CountDownLatch(1)
        val first = McpCommand.parse(listOf("cp", "input", "first"))
        val second = McpCommand.parse(listOf("cp", "input", "second"))
        val tasks = McpTasks { task, command ->
            check(command == first)
            entered.countDown()
            check(unblocked.await(3, TimeUnit.SECONDS))
            task.checkCancelled()
            throw McpInputException("First step failed")
        }
        tasks.use {
            val firstId = tasks.submit(listOf(first, second), script = true).getString("taskId")
            assertTrue(entered.await(3, TimeUnit.SECONDS))
            val queuedId = tasks.submit(listOf(second), script = false).getString("taskId")
            assertEquals("CANCELLED", tasks.cancel(queuedId).getString("state"))
            unblocked.countDown()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
            while (!tasks.get(firstId).done() && System.nanoTime() < deadline) Thread.yield()
            assertEquals("FAILED", tasks.get(firstId).snapshot().getString("state"))
            assertEquals(0, tasks.get(firstId).snapshot().getInt("completedSteps"))
        }
    }

    @Test fun workspaceRejectsSymlinksAndScriptRejectsShellCommands() {
        val workspace = McpWorkspace(tmp.newFolder())
        val outside = tmp.newFolder()
        Files.createSymbolicLink(workspace.root.resolve("link").toPath(), outside.toPath())
        assertThrows(McpInputException::class.java) { workspace.resolve("link/sub") }
        assertThrows(McpInputException::class.java) { workspace.resolveFrom(workspace.root, "../outside") }
        assertThrows(McpInputException::class.java) { McpCommand.script("sh -c \"id\"") }
        assertThrows(McpInputException::class.java) { McpCommand.script("rm -rf /") }
        assertThrows(McpInputException::class.java) { McpCommand.script("uu unknown_cmd a b") }
        // Real UUT constructs (chaining, set, if/for) are accepted.
        assertEquals(1, McpCommand.script("uu cp a b && uu cp c d").size)
        assertEquals(2, McpCommand.script("set f = test.zip\nuu x \$f out").size)
    }

    @Test fun defaultAndRootSelectionStayInsideDedicatedWorkspace() {
        val storage = tmp.newFolder()
        val default = openMcpWorkspace(storage, null)
        assertEquals(storage.canonicalFile.resolve(DEFAULT_MCP_WORKSPACE), default.root)
        assertEquals(default.root, openMcpWorkspace(storage, storage).root)
        val custom = storage.resolve("project").apply { mkdir() }
        assertEquals(custom.canonicalFile, openMcpWorkspace(storage, custom).root)
        assertThrows(McpInputException::class.java) { openMcpWorkspace(storage, tmp.newFolder()) }
    }

    @Test fun lpkPreservesEngineFilename() {
        assertEquals("DATA.LPK", lpkPackedName("DATA.LPK_extracted"))
        assertEquals("folder.lpk", lpkPackedName("folder"))
    }

    @Test fun persistentPortAndTokenSurviveRestartAndFallBackWhenPortIsOccupied() {
        val root = tmp.newFolder()
        val workspace = McpWorkspace(root)
        val savedToken = generateMcpToken()
        var chosenPort = 0

        McpTasks { _, _ -> }.use { tasks1 ->
            McpListener(McpProtocol(workspace, tasks1, "test"), tasks1, root, preferredPort = 0, fixedToken = savedToken).use { first ->
                chosenPort = first.port
                assertEquals(savedToken, first.token)
                assertEquals(200, request(URI(first.url), savedToken, "ping").first)

                // While 'first' holds chosenPort, a second listener requesting the same preferredPort falls back cleanly.
                McpTasks { _, _ -> }.use { occupiedTasks ->
                    McpListener(McpProtocol(workspace, occupiedTasks, "test"), occupiedTasks, root, preferredPort = chosenPort, fixedToken = savedToken).use { fallback ->
                        assertNotEquals(chosenPort, fallback.port)
                        assertEquals(savedToken, fallback.token)
                    }
                }
            }
        }

        // After closing 'first', restarting with preferredPort + fixedToken rebinds the exact same endpoint and token.
        McpTasks { _, _ -> }.use { tasks2 ->
            McpListener(McpProtocol(workspace, tasks2, "test"), tasks2, root, preferredPort = chosenPort, fixedToken = savedToken).use { second ->
                assertEquals(chosenPort, second.port)
                assertEquals(savedToken, second.token)
                assertEquals("http://127.0.0.1:$chosenPort/mcp", second.url)
                assertEquals(200, request(URI(second.url), savedToken, "ping").first)
            }
        }
    }

    @Test fun runUutEnforcesCompileTimeChecksAndReturnsSelfHealingDiagnostics() {
        val root = tmp.newFolder()
        val workspace = McpWorkspace(root)
        val tasks = McpTasks(McpArchiveWorker(workspace)::execute)
        McpListener(McpProtocol(workspace, tasks, "test"), tasks, root).use { listener ->
            // 1. Top-level 'grep' instead of 'uu grep' returns line, expectedUsage and fixHint on run_uut directly.
            val topLevelGrep = call(listener, "run_uut", JSONObject().put("script", "echo ok\ngrep pattern dir"))
            assertTrue(topLevelGrep.getBoolean("isError"))
            val grepDiag = topLevelGrep.getJSONObject("structuredContent")
            assertFalse(grepDiag.getBoolean("valid"))
            assertEquals(2, grepDiag.getInt("line"))
            assertTrue(grepDiag.getString("expectedUsage").contains("uu grep"))
            assertTrue(grepDiag.getString("fixHint").contains("uu "))

            // 2. Invalid flag or missing positional arg inside a loop with $vars is caught BEFORE queueing.
            val badFlag = call(listener, "run_uut", JSONObject().put("script", "for f in *.ks\n  uu sed \"a\" \"b\"\nend"))
            assertTrue(badFlag.getBoolean("isError"))
            val sedDiag = badFlag.getJSONObject("structuredContent")
            assertFalse(sedDiag.getBoolean("valid"))
            assertEquals(2, sedDiag.getInt("line"))
            assertTrue(sedDiag.getString("expectedUsage").contains("uu sed"))

            // 3. 'fi' or 'done' gives a clear block-closing fixHint.
            val badFi = call(listener, "run_uut", JSONObject().put("script", "if a = 1\n  echo hi\nfi"))
            assertTrue(badFi.getBoolean("isError"))
            assertEquals(3, badFi.getJSONObject("structuredContent").getInt("line"))
            assertTrue(badFi.getJSONObject("structuredContent").getString("fixHint").contains("end"))

            // 4. dryRun on run_uut validates without executing.
            val dry = call(listener, "run_uut", JSONObject()
                .put("script", "if \${x} == \"1\" then\n  uu mkdir out_dry\nend")
                .put("dryRun", true)).getJSONObject("structuredContent")
            assertTrue(dry.getBoolean("valid"))
            assertTrue(dry.getBoolean("dryRun"))
            assertFalse(root.resolve("out_dry").exists())
        }
    }

    @Test fun serverDeduplicatesInFlightAndIdempotentSubmissionsSupportsWaitMsAndTaskList() {
        val root = tmp.newFolder()
        root.resolve("a.txt").writeText("hello")
        val workspace = McpWorkspace(root)
        val started = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        var executions = 0
        val worker = McpArchiveWorker(workspace)
        val tasks = McpTasks { task, cmd ->
            executions++
            if (cmd.output == "slow.txt") {
                started.countDown()
                check(proceed.await(3, TimeUnit.SECONDS))
            }
            worker.execute(task, cmd)
        }
        McpListener(McpProtocol(workspace, tasks, "test"), tasks, root).use { listener ->
            // 1. Implicit fingerprint deduplication while a task is in-flight (no idempotencyKey passed).
            val first = call(listener, "run_uu", JSONObject()
                .put("argv", JSONArray(listOf("cp", "a.txt", "slow.txt"))))
                .getJSONObject("structuredContent")
            assertFalse(first.getBoolean("deduplicated"))
            assertTrue(started.await(3, TimeUnit.SECONDS))

            val retryInFlight = call(listener, "run_uu", JSONObject()
                .put("argv", JSONArray(listOf("cp", "a.txt", "slow.txt"))))
                .getJSONObject("structuredContent")
            assertTrue(retryInFlight.getBoolean("deduplicated"))
            assertEquals(first.getString("taskId"), retryInFlight.getString("taskId"))

            // 2. task_list finds the active task after a simulated client timeout.
            val runningList = call(listener, "task_list", JSONObject().put("state", "RUNNING"))
                .getJSONObject("structuredContent").getJSONArray("tasks")
            assertEquals(1, runningList.length())
            assertEquals(first.getString("taskId"), runningList.getJSONObject(0).getString("taskId"))

            proceed.countDown()
            val finished = call(listener, "task_status", JSONObject()
                .put("taskId", first.getString("taskId"))
                .put("waitMs", 3000)).getJSONObject("structuredContent")
            assertEquals("SUCCESS", finished.getString("state"))
            assertEquals(1, executions)

            // 3. Explicit idempotencyKey deduplicates even after task completion, and waitMs completes in one trip.
            val keyed1 = call(listener, "run_uu", JSONObject()
                .put("argv", JSONArray(listOf("cp", "a.txt", "fast.txt")))
                .put("idempotencyKey", "copy-fast-1")
                .put("waitMs", 3000)).getJSONObject("structuredContent")
            assertEquals("SUCCESS", keyed1.getString("state"))
            assertFalse(keyed1.getBoolean("deduplicated"))

            val keyed2 = call(listener, "run_uu", JSONObject()
                .put("argv", JSONArray(listOf("cp", "a.txt", "fast.txt")))
                .put("idempotencyKey", "copy-fast-1")
                .put("waitMs", 3000)).getJSONObject("structuredContent")
            assertTrue(keyed2.getBoolean("deduplicated"))
            assertEquals(keyed1.getString("taskId"), keyed2.getString("taskId"))
            assertEquals(2, executions)
        }
    }

    @Test fun guiToolsExposeSignatureScanCarvingDeepFileInspectionAndAppSettings() {
        val root = tmp.newFolder()
        // 1. Create a host file containing a 16-byte prefix followed by an embedded PNG image (32x16).
        val pngHeader = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x20, // width = 32
            0x00, 0x00, 0x00, 0x10, // height = 16
        )
        val hostBytes = ByteArray(16) { 0x41 } + pngHeader
        root.resolve("bundle.dat").writeBytes(hostBytes)
        root.resolve("sprite.png").writeBytes(pngHeader)

        val workspace = McpWorkspace(root)
        val tasks = McpTasks { _, _ -> }
        val protocol = McpProtocol(
            workspace,
            tasks,
            "test",
            signatureScanner = { _ ->
                listOf(
                    ScanHit(offset = 16L, label = "PNG image", size = pngHeader.size.toLong()),
                    ScanHit(offset = 1024L, label = "XP3 archive", size = 4096L, fileCount = 12, note = "cxdec"),
                )
            },
        )
        McpListener(protocol, tasks, root).use { listener ->
            // scan_signatures returns rich GUI metadata and carves hit 0 to an output file.
            val scanRes = call(listener, "scan_signatures", JSONObject()
                .put("path", "bundle.dat")
                .put("carveHitIndex", 0)
                .put("output", "carved.png")).getJSONObject("structuredContent")
            assertEquals(2, scanRes.getInt("totalHits"))
            val hit1 = scanRes.getJSONArray("hits").getJSONObject(1)
            assertEquals("f1", hit1.getString("fd"))
            assertEquals("0x400", hit1.getString("hexOffset"))
            assertEquals("xp3", hit1.getString("format"))
            assertTrue(hit1.getBoolean("needsCarve"))
            assertTrue(hit1.getBoolean("canExtract"))
            assertEquals("cxdec", hit1.getString("note"))
            assertEquals("carved.png", scanRes.getJSONObject("carved").getString("output"))
            assertArrayEquals(pngHeader, root.resolve("carved.png").readBytes())

            // inspect_file reports PNG dimensions, kind="image", and hex preview.
            val inspectedPng = call(listener, "inspect_file", JSONObject().put("path", "sprite.png"))
                .getJSONObject("structuredContent")
            assertEquals("image", inspectedPng.getString("kind"))
            assertEquals("png", inspectedPng.getJSONObject("imageInfo").getString("format"))
            assertEquals(32, inspectedPng.getJSONObject("imageInfo").getInt("width"))
            assertEquals(16, inspectedPng.getJSONObject("imageInfo").getInt("height"))
            assertTrue(inspectedPng.getString("hexPreview").contains("89 50 4E 47"))

            // app_settings reads and updates preferences with validation.
            val updated = call(listener, "app_settings", JSONObject()
                .put("action", "set")
                .put("key", "zip_encoding")
                .put("value", "SHIFT-JIS")).getJSONObject("structuredContent")
            assertEquals("SHIFT-JIS", updated.getString("value"))
            val fetched = call(listener, "app_settings", JSONObject().put("key", "zip_encoding"))
                .getJSONObject("structuredContent")
            assertEquals("SHIFT-JIS", fetched.getString("value"))
        }
    }

    @Test fun taskJournalPersistsReceiptsCleansStaleStagingAndRecoversInterruptedTasks() {
        val root = tmp.newFolder()
        root.resolve("a.txt").writeText("hello")
        val staleDir = root.resolve(".uu-mcp-leftover-123").apply { mkdir() }
        staleDir.resolve("partial.tmp").writeText("junk")
        val journal = root.resolve(MCP_JOURNAL_FILE)

        // Simulate a previous process that crashed while a task was RUNNING.
        val priorJournal = JSONArray().put(
            JSONObject()
                .put("taskId", "chain-crashed-1")
                .put("state", "RUNNING")
                .put("totalSteps", 2)
                .put("completedSteps", 1)
                .put("exitCode", 0)
                .put("summary", "uut (2 steps): x; c")
                .put("idempotencyKey", "prev-job")
        )
        journal.writeText(priorJournal.toString())

        val workspace = McpWorkspace(root)
        val activeCounts = mutableListOf<Int>()
        val tasks = McpTasks(
            journalFile = journal,
            onActiveCountChanged = { activeCounts.add(it) },
            execute = McpArchiveWorker(workspace)::execute,
        )
        McpListener(McpProtocol(workspace, tasks, "test"), tasks, root).use { listener ->
            // 1. Stale staging directory was cleaned up, while the journal file itself remained intact.
            assertFalse(staleDir.exists())
            assertTrue(journal.isFile)

            // 2. The crashed RUNNING task was recovered as INTERRUPTED and is queryable via task_status / task_list.
            val recovered = call(listener, "task_status", JSONObject().put("taskId", "chain-crashed-1"))
                .getJSONObject("structuredContent")
            assertEquals("INTERRUPTED", recovered.getString("state"))
            assertEquals(1, recovered.getInt("exitCode"))
            assertTrue(recovered.getString("error").contains("interrupted"))
            assertEquals("INTERRUPTED", recovered.getString("errorCode"))
            assertEquals("mcp_task_recovery", recovered.getString("stage"))
            assertTrue(recovered.getString("logId").isNotEmpty())

            // 3. New task executes, updates journal on disk, and notifies active count transitions (1 -> 0).
            val job = call(listener, "run_uu", JSONObject()
                .put("argv", JSONArray(listOf("cp", "a.txt", "b.txt")))
                .put("waitMs", 3000)).getJSONObject("structuredContent")
            assertEquals("SUCCESS", job.getString("state"))
            assertTrue(1 in activeCounts)
            assertEquals(0, activeCounts.last())

            val persisted = JSONArray(journal.readText())
            assertEquals(2, persisted.length())
        }
    }

    @Test fun privateTaskHistoryOmitsOutputTextAndCleanupDoesNotFollowLinks() {
        val root = tmp.newFolder()
        val appStorage = tmp.newFolder()
        val sibling = tmp.newFolder()
        val outside = sibling.resolve("keep.txt").apply { writeText("keep") }
        val stale = root.resolve(".uu-mcp-stale").apply { mkdir() }
        Files.createSymbolicLink(stale.resolve("linked-dir").toPath(), sibling.toPath())
        val legacy = root.resolve(MCP_JOURNAL_FILE).apply { writeText("[]") }
        val journal = privateMcpJournal(appStorage, root)
        assertFalse(legacy.exists())
        assertTrue(journal.toPath().startsWith(appStorage.toPath()))
        assertEquals(1, journal.parentFile!!.listFiles()!!.count { ".legacy-" in it.name })
        root.resolve("note.txt").writeText("ephemeral output text")
        val workspace = McpWorkspace(root)
        val tasks = McpTasks(journalFile = journal, stagingRoot = root, execute = McpArchiveWorker(workspace)::execute)
        McpListener(McpProtocol(workspace, tasks, "test"), tasks, root).use { listener ->
            assertFalse(stale.exists())
            assertEquals("keep", outside.readText())
            val job = call(listener, "run_uu", JSONObject()
                .put("argv", JSONArray(listOf("cat", "note.txt")))
                .put("waitMs", 3000)).getJSONObject("structuredContent")
            assertEquals("SUCCESS", job.getString("state"))
            assertTrue(job.getString("stdout").contains("ephemeral output text"))
            val list = call(listener, "task_list", JSONObject()).getJSONObject("structuredContent")
                .getJSONArray("tasks").getJSONObject(0)
            assertFalse(list.has("stdout"))
            assertFalse(journal.readText().contains("ephemeral output text"))
        }
    }

    @Test fun errorsLinkAgentResponsesToLocalLogsWithoutSavingInput() {
        val root = tmp.newFolder()
        val dir = tmp.newFolder()
        val previous = AppDiagnostics.store
        val recorded = mutableSetOf<String>()
        val store = DiagnosticStore(dir, onNewFailure = { id, feature ->
            assertTrue(feature.startsWith("mcp_"))
            recorded.add(id)
        })
        AppDiagnostics.store = store
        try {
            val workspace = McpWorkspace(root)
            val worker = McpArchiveWorker(workspace)
            val tasks = McpTasks { task, command -> worker.execute(task, command) }
            McpListener(McpProtocol(workspace, tasks, "test"), tasks, root).use { listener ->
                val denied = request(URI(listener.url), "", "tools/list")
                assertEquals(401, denied.first)
                assertEquals("mcp_transport", JSONObject(denied.second).getString("stage"))

                val response = call(listener, "run_uut",
                    JSONObject().put("script", "uu unknown private-script-marker"))
                assertTrue(response.getBoolean("isError"))
                val detail = response.getJSONObject("structuredContent")
                assertEquals("INVALID_RESULT", detail.getString("errorCode"))
                val logId = detail.getString("logId")
                val log = call(listener, "task_log", JSONObject().put("taskId", logId))
                    .getJSONObject("structuredContent").getString("log")
                assertTrue(log.contains("step=mcp_run_uut"))
                assertFalse(log.contains("private-script-marker"))
                assertTrue(recorded.contains(logId))
                val missing = call(listener, "read_text", JSONObject().put("path", "private-file-marker.txt"))
                    .getJSONObject("structuredContent")
                val missingLog = call(listener, "task_log", JSONObject().put("taskId", missing.getString("logId")))
                    .getJSONObject("structuredContent").getString("log")
                assertTrue(missingLog.contains("Text file does not exist"))
                assertFalse(missingLog.contains("private-file-marker"))
                store.flush()
                val reopened = DiagnosticStore(dir)
                try { assertEquals(logId, reopened.readEntry(logId)?.id) }
                finally { reopened.close() }

                val script = "uu cp missing.txt out.txt | wc > bad.txt\necho finished"
                val receipt = call(listener, "run_uut", JSONObject().put("script", script)
                    .put("keepGoing", true).put("waitMs", 3000))
                    .getJSONObject("structuredContent")
                assertEquals("PARTIAL_FAILURE", receipt.getString("state"))
                assertEquals(receipt.getString("taskId"), receipt.getString("logId"))
                assertFalse(root.resolve("bad.txt").exists())
            }
        } finally {
            AppDiagnostics.store = previous
            store.close()
        }
    }

    private fun awaitTask(listener: McpListener, taskId: String): JSONObject {
        val id = JSONObject().put("taskId", taskId)
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        var status: JSONObject
        do {
            status = call(listener, "task_status", id).getJSONObject("structuredContent")
        } while (status.getString("state") in setOf("QUEUED", "RUNNING") && System.nanoTime() < deadline)
        return status
    }

    private fun JSONArray.toStringSet(): Set<String> =
        (0 until length()).map { getString(it) }.toSet()

    private fun call(listener: McpListener, tool: String, args: JSONObject): JSONObject =
        request(URI(listener.url), listener.token, "tools/call",
            JSONObject().put("name", tool).put("arguments", args)).rpcResult()

    private fun Pair<Int, String>.rpcResult(): JSONObject {
        assertEquals(second, 200, first)
        return JSONObject(second).getJSONObject("result")
    }

    private fun request(url: URI, token: String, method: String, params: JSONObject = JSONObject(),
                        origin: String? = null): Pair<Int, String> {
        val payload = JSONObject().put("jsonrpc", "2.0").put("id", 1)
            .put("method", method).put("params", params).toString().toByteArray()
        return Socket(url.host, url.port).use { socket ->
            socket.soTimeout = 3000
            val header = buildString {
                append("POST /mcp HTTP/1.1\r\nHost: ${url.authority}\r\n")
                append("Content-Type: application/json\r\nAccept: application/json, text/event-stream\r\n")
                if (token.isNotEmpty()) append("Authorization: Bearer $token\r\n")
                if (origin != null) append("Origin: $origin\r\n")
                append("Content-Length: ${payload.size}\r\n\r\n")
            }
            socket.getOutputStream().write(header.toByteArray())
            socket.getOutputStream().write(payload)
            val response = socket.getInputStream().bufferedReader().readText()
            response.lineSequence().first().split(' ')[1].toInt() to response.substringAfter("\r\n\r\n")
        }
    }
}
