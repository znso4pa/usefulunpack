package com.usefulunpacker

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TranslationNavigationTest {
    @get:Rule val temp=TemporaryFolder()
    private fun draft(count:Int=6)=TranslationDraft.open(temp.newFolder().canonicalFile.resolve("source.txt").apply {
        writeText((1..count).joinToString("\n") {"Line $it"})
    },"UTF-8","UTF-8")
    @Test fun pendingReviewExcludesUntouchedAndConfirmedRowsAndWrapsOnce() {
        val d=draft();d.edit(1,"Manual");d.edit(4,"Another");d.confirm(3,true)
        assertEquals(1,d.findNextRow(-1,TranslationRowTarget.NEEDS_REVIEW))
        assertEquals(4,d.findNextRow(1,TranslationRowTarget.NEEDS_REVIEW))
        assertEquals(1,d.findNextRow(4,TranslationRowTarget.NEEDS_REVIEW))
        d.confirm(1,true);d.confirm(4,true)
        assertNull(d.findNextRow(-1,TranslationRowTarget.NEEDS_REVIEW))
        assertEquals(0,d.findNextRow(-1,TranslationRowTarget.UNPROCESSED))
        assertEquals(2,d.findNextRow(0,TranslationRowTarget.UNPROCESSED))
    }
    @Test fun unchangedAiProposalStillNeedsReviewAndIsNotUnprocessed() {
        val d=draft(1);val turn=d.begin(0,1)
        turn.invoke(TranslationTurn.READ,JSONObject())
        turn.invoke(TranslationTurn.PROPOSE,JSONObject().put("revision",turn.token).put("translations",JSONArray(listOf("Line 1"))))
        assertEquals(0,d.changedCount());assertEquals(0,d.findNextRow(0,TranslationRowTarget.NEEDS_REVIEW))
        assertNull(d.findNextRow(-1,TranslationRowTarget.UNPROCESSED))
        d.confirm(0,true);assertNull(d.findNextRow(0,TranslationRowTarget.NEEDS_REVIEW))
    }
    @Test fun navigationDoesNotMutateDraftHistoryRevisionOrDisk() {
        val d=draft();d.edit(5,"Edited");val snapshot=d.snapshot().json().toString();val bytes=d.source.readBytes()
        repeat(100) {assertEquals(5,d.findNextRow(it%6,TranslationRowTarget.NEEDS_REVIEW))}
        assertEquals(snapshot,d.snapshot().json().toString());assertArrayEquals(bytes,d.source.readBytes())
    }
    @Test fun restoringOrUndoingAConfirmationImmediatelyChangesTheDerivedNavigation() {
        val d=draft();d.edit(2,"Edited");d.confirm(2,true)
        assertNull(d.findNextRow(-1,TranslationRowTarget.NEEDS_REVIEW))
        d.undo();assertEquals(2,d.findNextRow(-1,TranslationRowTarget.NEEDS_REVIEW))
        d.reset(2);assertNull(d.findNextRow(-1,TranslationRowTarget.NEEDS_REVIEW))
        assertEquals(2,d.findNextRow(1,TranslationRowTarget.UNPROCESSED))
    }
    @Test fun invalidCursorNeverSelectsAnUnrelatedRow() {
        val d=draft()
        for(i in listOf(-2,6,Int.MAX_VALUE)) assertEquals("INVALID_RANGE",assertThrows(TranslationProblem::class.java) {
            d.findNextRow(i,TranslationRowTarget.UNPROCESSED)
        }.reason)
    }
    @Test fun theLastPhysicalRowRemainsReachableInAMaximumSizeDocument() {
        val d=draft(20000);d.edit(19999,"Final edited row")
        assertEquals(19999,d.findNextRow(-1,TranslationRowTarget.NEEDS_REVIEW))
        assertEquals(19999,d.findNextRow(19999,TranslationRowTarget.NEEDS_REVIEW))
        d.confirm(19999,true);assertNull(d.findNextRow(-1,TranslationRowTarget.NEEDS_REVIEW))
    }
}
