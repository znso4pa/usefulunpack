package com.usefulunpacker

import java.nio.file.Files
import java.util.concurrent.CancellationException
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class LocalizationProjectTest {
    @get:Rule val tmp=TemporaryFolder()
    private fun dirs()=tmp.newFolder().canonicalFile to tmp.newFolder().canonicalFile
    @Test fun independentKnownDigestAndDeliveryReportNeverContainPayloadOrAbsoluteRoots() {
        val (a,b)=dirs();a.resolve("script.txt").writeText("abc");b.resolve("script.txt").writeText("abc")
        val report=LocalizationProject.check(a,b);assertTrue(report.complete);assertEquals("NO_FINDINGS",report.status)
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",report.entries.single().sourceHash)
        assertEquals(6L,report.bytesRead)
        val json=report.deliveryJson().toString();assertFalse(json.contains(a.path));assertFalse(json.contains("abc"))
        assertEquals("uu-localization-project-v1",report.deliveryJson().getString("schema"))
    }
    @Test fun reportHashDescribesValidatedSnapshotEvenIfSameSizeFileChangesWithRestoredMetadata() {
        val(a,b)=dirs();val file=a.resolve("script.txt").apply {writeText("abc")};b.resolve("script.txt").writeText("abc")
        val modified=Files.getLastModifiedTime(file.toPath());var changed=false
        val report=LocalizationProject.check(a,b,cancelled={
            // Fault injection at the shared row-validation boundary, after snapshots were read.
            // Restoring mtime deliberately defeats an attributes-only re-read check.
            if(!changed && Thread.currentThread().stackTrace.any {it.className==LocalizationChecker::class.java.name && it.methodName=="checkRow"}) {
                file.writeText("XYZ");Files.setLastModifiedTime(file.toPath(),modified);changed=true
            }
            false
        })
        assertTrue("mutation phase must run",changed);assertEquals("XYZ",file.readText())
        assertEquals(modified,Files.getLastModifiedTime(file.toPath()))
        assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",report.entries.single().sourceHash)
    }
    @Test fun siblingDeliveryReportCannotPolluteTheNextScanAndNestedRootsAreRejected() {
        val(a,b)=dirs();a.resolve("script.txt").writeText("abc");b.resolve("script.txt").writeText("abc")
        val first=LocalizationProject.check(a,b)
        b.parentFile.resolve("localization-report.json").writeText(first.deliveryJson().toString())
        assertEquals(first.entries,LocalizationProject.check(a,b).entries)
        val nested=a.resolve("translation").apply {mkdir()}
        try {LocalizationProject.check(a,nested);fail("nested roots")} catch(e:LocalizationCheckException) {assertEquals("OVERLAPPING_PROJECT_ROOTS",e.reason)}
    }
    @Test fun missingExtraAndNonTextAssetsAreNotSilentlyCertified() {
        val(a,b)=dirs();a.resolve("missing.txt").writeText("before");b.resolve("extra.txt").writeText("after")
        a.resolve("picture.png").writeBytes(byteArrayOf(0,1));b.resolve("picture.png").writeBytes(byteArrayOf(2))
        val r=LocalizationProject.check(a,b);assertFalse(r.complete);assertEquals("INCOMPLETE",r.status)
        assertEquals(setOf("MISSING_TRANSLATION","EXTRA_TRANSLATION"),r.entries.map {it.status}.toSet());assertEquals(2,r.ignored)
        assertEquals("INCOMPLETE",LocalizationProject.check(tmp.newFolder().canonicalFile,tmp.newFolder().canonicalFile).status)
    }
    @Test fun reusesPlaceholderRulesAndStoresOnlyCoverageNotTextExcerpts() {
        val(a,b)=dirs();a.resolve("script.txt").writeText("Private source {name}");b.resolve("script.txt").writeText("私有译文")
        val r=LocalizationProject.check(a,b,profile="named");assertEquals("REVIEW_REQUIRED",r.status);assertTrue(r.complete)
        assertEquals(1,r.entries.single().report!!.totalIssues);assertTrue(r.entries.single().report!!.issues.isEmpty())
        assertFalse(r.deliveryJson().toString().contains("Private source"));assertFalse(r.deliveryJson().toString().contains("私有译文"))
        b.resolve("script.txt").writeText("one\ntwo");assertFalse(LocalizationProject.check(a,b,profile="named").complete)
    }
    @Test fun encodingUnknownGrammarAndSymlinksAreExplicitlyNotCovered() {
        val(a,b)=dirs();a.resolve("script.txt").writeText("text");b.resolve("script.txt").writeBytes(byteArrayOf(0xFF.toByte()))
        val r=LocalizationProject.check(a,b);assertEquals("CHOOSE_ENCODING",r.entries.single().reason);assertFalse(r.complete)
        b.resolve("script.txt").writeText("text");Files.createSymbolicLink(a.resolve("link.txt").toPath(),b.resolve("script.txt").toPath())
        val links=LocalizationProject.check(a,b);assertTrue(links.entries.any {it.reason=="SYMLINK"});assertFalse(links.complete)
        val outside=tmp.newFolder().canonicalFile;Files.createSymbolicLink(outside.resolve("alias").toPath(),a.toPath())
        try {LocalizationProject.check(outside.resolve("alias"),b);fail("linked root")} catch(e:LocalizationCheckException) {assertEquals("INVALID_PROJECT_ROOT",e.reason)}
    }
    @Test fun limitsAndCancellationCannotBecomeNoFindings() {
        val(a,b)=dirs();a.resolve("a.txt").writeText("abc");b.resolve("a.txt").writeText("abc")
        listOf(LocalizationProject.check(a,b,maxBytes=5),LocalizationProject.check(a,b,maxDurationMs=0)).forEach {assertTrue(it.limited);assertFalse(it.complete)}
        a.resolve("b.txt").writeText("x");assertTrue(LocalizationProject.check(a,b,maxFiles=1).limited)
        try {LocalizationProject.check(a,b,cancelled={true});fail("cancel")} catch(_:CancellationException) {}
    }
    @Test fun cliMcpAgentAndUutShareProjectScopeWithoutWriteTasks() {
        val root=tmp.newFolder().canonicalFile;val a=root.resolve("source").apply {mkdir()};val b=root.resolve("translation").apply {mkdir()}
        a.resolve("text.txt").writeText("Hi {who}");b.resolve("text.txt").writeText("你好 {who}")
        val cli=UuCommands.dispatch(listOf("check","source","translation","--project","--profile","named","-j"),UuCommands.Ctx(null,root))
        assertEquals(cli.text,0,cli.exitCode);assertEquals("project",JSONObject(cli.text).getString("scope"))
        McpTasks {_,_->error("read-only must not queue write task")}.use {tasks ->
            val runtime=WorkspaceSkillRuntime(McpWorkspace(root),tasks)
            val args=JSONObject().put("source","source").put("translation","translation").put("scope","project").put("profile","named")
            val result=runtime.invokeSkill("LOCALIZATION_CHECK",args);assertFalse(result.data.toString(),result.isError)
            assertEquals("NO_FINDINGS",result.data.getString("status"))
            val metadata=AgentReadTool.LOCALIZATION_CHECK.metadata(result.data)
            assertEquals("project",metadata.getString("scope"));assertFalse(metadata.toString().contains("你好"))
            assertTrue(AgentPermission.READ_ONLY.tools(runtime.skills(),AgentTaskMode.LOCALIZATION).getValue("LOCALIZATION_CHECK").accepts(args))
            assertFalse("LOCALIZATION_CHECK" in AgentPermission.READ_ONLY.tools(runtime.skills()))
            assertFalse(runtime.invokeSkill("validate_uut",JSONObject().put("script","uu check source translation --project --profile named -j")).isError)
            assertTrue(runtime.invokeSkill("LOCALIZATION_CHECK",JSONObject(args.toString()).put("source","../escape")).isError)
            assertTrue(runtime.invokeSkill("LOCALIZATION_CHECK",JSONObject(args.toString()).put("scope","all")).isError)
        }
    }
}
