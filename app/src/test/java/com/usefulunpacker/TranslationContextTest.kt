package com.usefulunpacker

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class TranslationContextTest {
    private fun context(count:Int=20,selected:List<Int> = listOf(8,9,10,11)) = JSONObject(TranslationContext.build(
        LineEditDocument((0 until count).joinToString("\n") {"original-$it"}),selected))
    @Test fun includesOpeningAndNearbyRowsButNotTargetsOrRemoteRows() {
        val j=context();val rows=j.getJSONArray("rows")
        assertEquals(listOf(1,2,5,6,7,8,13),(0 until rows.length()).map {rows.getJSONObject(it).getInt("line")})
        assertFalse(j.toString().contains("original-8\""));assertFalse(j.toString().contains("original-19"))
        assertEquals(0,j.getInt("omittedRows"))
    }
    @Test fun edgesAndOpeningOverlapNeverDuplicateCurrentRows() {
        val first=context(8,listOf(0,1,2,3)).getJSONArray("rows")
        assertEquals(1,first.length());assertEquals(5,first.getJSONObject(0).getInt("line"))
        val last=context(8,listOf(6,7)).getJSONArray("rows")
        assertEquals(listOf(1,2,3,4,5,6),(0 until last.length()).map {last.getJSONObject(it).getInt("line")})
    }
    @Test fun utf8LimitOmitsWholeRowsWithoutCuttingEmojiOrSentences() {
        val doc=LineEditDocument((0..15).joinToString("\n") {if(it==0) "🙂".repeat(300) else "界".repeat(200)+it})
        val raw=TranslationContext.build(doc,listOf(8,9));val j=JSONObject(raw)
        assertTrue(raw.toByteArray(Charsets.UTF_8).size<=TranslationContext.MAX_BYTES)
        assertTrue(j.getInt("omittedRows")>0)
        val rows=j.getJSONArray("rows")
        for(i in 0 until rows.length()) {val r=rows.getJSONObject(i);assertEquals(doc.original(r.getInt("line")-1),r.getString("original"))}
    }
    @Test fun nearestPreviousRowsWinWhenTheBudgetCannotFitThemAll() {
        val doc=LineEditDocument((0..15).joinToString("\n") {if(it<2) "界".repeat(300) else "界".repeat(200)+it})
        val rows=JSONObject(TranslationContext.build(doc,listOf(8,9))).getJSONArray("rows")
        val lines=(0 until rows.length()).map {rows.getJSONObject(it).getInt("line")}
        assertTrue(8 in lines);assertFalse(5 in lines);assertEquals(lines.sorted(),lines)
    }
    @Test fun referenceContainsImmutableSourceNotUnreviewedTranslations() {
        val root=java.nio.file.Files.createTempDirectory("context-source-").toFile().canonicalFile
        try {
            val d=TranslationDraft.open(root.resolve("text.txt").apply {writeText("opening\nkeep\nselected")},"UTF-8","UTF-8")
            d.edit(0,"invented character fact")
            val s=TranslationContext.build(d.document,listOf(2))
            assertTrue(s.contains("opening"));assertFalse(s.contains("invented character fact"));assertFalse(s.contains(root.path))
        } finally {root.deleteRecursively()}
    }
    @Test fun legacyPlanStaysIsolatedAndContextChoiceRoundTrips() {
        val p=TranslationBatchPlan(0,8,instructions="Translate")
        assertEquals(TranslationContextMode.ISOLATED,TranslationBatchPlan.read(p.json().apply {remove("c")} ).contextMode)
        val enabled=p.copy(contextMode=TranslationContextMode.BOUNDED_V1)
        assertEquals(enabled,TranslationBatchPlan.read(enabled.json()))
        assertNotEquals(p,enabled)
        assertThrows(Exception::class.java) {TranslationBatchPlan.read(p.json().put("c","UNKNOWN"))}
    }
    @Test fun resumeCannotSilentlyChangeContextPolicy() {
        val root=java.nio.file.Files.createTempDirectory("context-resume-").toFile().canonicalFile
        try {
            val d=TranslationDraft.open(root.resolve("text.txt").apply {writeText("one\ntwo")},"UTF-8","UTF-8")
            val plan=TranslationBatchPlan(0,2,instructions="Translate")
            val cp=TranslationBatchCheckpoint(plan,signature="a".repeat(64));d.setBatch(cp)
            val runner=TranslationBatchRunner(d,TranslationBatchCommand(plan.copy(contextMode=TranslationContextMode.BOUNDED_V1),true),
                "a".repeat(64),AgentRequest(),"ctx",{})
            assertEquals("BATCH_CONFIG_CHANGED",assertThrows(TranslationProblem::class.java) {runner.run {fail("No model call")}}.reason)
            assertEquals(cp,d.batch())
        } finally {root.deleteRecursively()}
    }
    @Test fun invalidTargetsAreRejectedBeforeCollectingOtherRows() {
        for(rows in listOf(emptyList(),listOf(-1),listOf(20),listOf(1,1),listOf(2,1),listOf(1,3)))
            assertThrows(TranslationProblem::class.java) {context(selected=rows)}
    }
}
