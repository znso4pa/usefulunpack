package com.usefulunpacker

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AgentSessionControllerTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun store() = AgentSessionStore(tmp.newFolder())
    private fun controller(store: AgentSessionStore, owner: Any = Any()) = AgentSessionController(store, owner)

    @Test fun switchPlanStashesUnsentPromptAndRestoresTargetDraft() {
        val sessions = controller(store())
        val current = AgentSession()
        val target = AgentSession()
        sessions.unsavedSession(current.id) // no draft before switching
        sessions.stash(target, "draft for the target") // pre-existing draft must come back
        val plan = sessions.switchPlan(current, target, "half-written question")
        assertFalse(plan.sameSession)
        assertTrue(plan.stashedDraft)
        assertEquals("draft for the target", plan.restoreDraft)
        assertEquals("half-written question", sessions.take(current.id)?.text)
        assertNull(sessions.take(target.id))
    }

    @Test fun blankPromptIsNotStashedAndSameSessionOnlyReloadsNewerRevision() {
        val sessions = controller(store())
        val current = AgentSession()
        assertFalse(sessions.stash(current, "   "))
        assertFalse(sessions.hasDraft(current.id))

        val same = sessions.switchPlan(current, current.copy(revision = 0), "")
        assertTrue(same.sameSession)
        assertFalse(same.reload)
        val newer = sessions.switchPlan(current, current.copy(revision = 3), "")
        assertTrue(newer.reload)
        assertNull(newer.restoreDraft)
    }

    @Test fun unsentDraftOnlySurvivesForAnUnpersistedSession() {
        val sessions = controller(store())
        val fresh = AgentSession()
        sessions.stash(fresh, "next question")
        assertEquals(fresh.summary, sessions.draftSummaries().single())
        val persisted = AgentSession(revision = 2)
        sessions.stash(persisted, "next question")
        assertEquals(1, sessions.draftSummaries().size) // persisted sessions do not add a list entry
    }

    @Test fun oneEditorLeaseRejectsASecondOwnerAndReleasesAfterFlush() {
        val first = Any()
        val second = Any()
        val sessions = controller(store(), first)
        val id = AgentSession().id
        assertTrue(sessions.claim(id))
        assertFalse(controller(store(), second).claim(id))
        assertTrue(controller(store(), second).heldByOther(id))
        sessions.release(id)
        assertTrue(controller(store(), second).claim(id))
    }

    @Test fun staleSessionSaveIsRejectedByRevision() {
        val directory = tmp.newFolder()
        val writer = AgentSessionStore(directory)
        val saved = writer.save(AgentSession())
        val controller = AgentSessionController(AgentSessionStore(directory), Any())
        val updated = controller.saveNow(saved.copy(permission = AgentPermission.EDIT_FILES))
        assertEquals(AgentPermission.EDIT_FILES, updated.permission)
        assertThrows(Exception::class.java) { controller.saveNow(saved) }
    }

    @Test fun translationSnapshotAndSessionDeletionGoThroughTheSameController() {
        val directory = tmp.newFolder()
        val source = tmp.newFolder().canonicalFile.resolve("script.txt").apply { writeText("Hello\n") }
        val draft = TranslationDraft.open(source, "UTF-8", "UTF-8")
        draft.edit(0, "你好")
        val store = AgentSessionStore(directory)
        val sessions = controller(store)
        val saved = sessions.saveNow(AgentSession(translation = true), draft.snapshot())
        sessions.saveTranslation(saved.id, draft.snapshot())
        sessions.stash(saved, "still typing")
        sessions.deleteNow(saved) { }
        assertNull(sessions.take(saved.id))
        assertThrows(Exception::class.java) { sessions.open(saved.id) }
    }

    @Test fun staleReleaseDoesNotDropANewerClaimOfTheSameSession() {
        val first = Any()
        val second = Any()
        val sessions = controller(store(), first)
        val id = AgentSession().id
        assertTrue(sessions.claim(id))
        val oldGeneration = sessions.generationFor(id)
        assertTrue(sessions.claim(id))
        val newGeneration = sessions.generationFor(id)
        assertNotEquals(oldGeneration, newGeneration)

        sessions.release(id, oldGeneration)
        assertTrue(controller(store(), second).heldByOther(id))

        sessions.release(id, newGeneration)
        assertTrue(controller(store(), second).claim(id))
    }
}
