package com.usefulunpacker

/**
 * Session/translation state machine behind the Agent surface.
 *
 * It owns the store calls, the one-editor-per-draft lease and the unsent prompt
 * stash. UI code still decides *when* to call these methods (so dialogs, status
 * text and busy flags stay in [AgentDialog]), but the transitions themselves are
 * plain Kotlin and host-testable without an Activity.
 */
internal data class AgentDraft(val text: String, val unsavedSession: AgentSession?)

internal data class AgentSwitchPlan(
    val sameSession: Boolean,
    val reload: Boolean,
    val stashedDraft: Boolean,
    val restoreDraft: String?,
)

internal class AgentSessionController(
    private val store: AgentSessionStore,
    private val translationOwner: Any,
) {
    private val drafts = mutableMapOf<String, AgentDraft>()

    // ── store access ───────────────────────────────────────────────────
    fun catalog(): AgentSessionCatalog = store.catalog()
    fun open(id: String): AgentSession = store.open(id)
    fun openTranslation(session: AgentSession): TranslationDraft? = store.openTranslation(session)
    fun beginTurn(session: AgentSession, question: String): AgentSession = store.beginTurn(session, question)
    fun finish(id: String) = store.finish(id)
    fun saveNow(next: AgentSession, translation: TranslationSnapshot? = null): AgentSession =
        store.save(next, translation = translation)
    fun saveInFlight(next: AgentSession): AgentSession = store.save(next, inFlight = true)
    fun saveTranslation(id: String, snapshot: TranslationSnapshot) = store.saveTranslation(id, snapshot)
    fun deleteNow(target: AgentSession, removeLogs: (String) -> Unit) {
        store.delete(target, removeLogs)
        drafts.remove(target.id)
    }

    // ── editor lease ───────────────────────────────────────────────────
    private var claimId: String? = null
    private var claimGeneration: Long? = null
    fun claim(id: String): Boolean {
        val generation = TranslationEditors.claimVersion(id, translationOwner) ?: return false
        claimId = id
        claimGeneration = generation
        return true
    }
    fun generationFor(id: String): Long? = if (claimId == id) claimGeneration else null
    fun release(id: String) = release(id, generationFor(id))
    fun release(id: String, generation: Long?) {
        if (generation != null) TranslationEditors.release(id, translationOwner, generation)
        else TranslationEditors.release(id, translationOwner)
        if (claimId == id && (generation == null || generation == claimGeneration)) {
            claimId = null
            claimGeneration = null
        }
    }
    fun pin(id: String): AutoCloseable = TranslationEditors.pin(id, translationOwner)
    fun heldByOther(id: String): Boolean = TranslationEditors.heldByOther(id, translationOwner)

    // ── unsent prompt stash (one per session) ──────────────────────────
    fun stash(current: AgentSession, prompt: String): Boolean {
        if (prompt.isBlank()) return false
        drafts[current.id] = AgentDraft(prompt, current.takeIf { it.revision == 0L })
        return true
    }

    fun take(id: String): AgentDraft? = drafts.remove(id)
    fun unsavedSession(id: String): AgentSession? = drafts[id]?.unsavedSession
    fun dropDraft(id: String) { drafts.remove(id) }
    fun hasDraft(id: String): Boolean = id in drafts
    fun draftSummaries(): List<AgentSessionSummary> = drafts.values.mapNotNull { it.unsavedSession?.summary }

    /**
     * Decide what a session switch does before the UI reloads:
     * same session only reloads newer revisions; a different session stashes the
     * current prompt and returns the draft waiting for the target.
     */
    fun switchPlan(current: AgentSession, next: AgentSession, prompt: String): AgentSwitchPlan {
        if (next.id == current.id) {
            return AgentSwitchPlan(sameSession = true, reload = next.revision > current.revision, stashedDraft = false, restoreDraft = null)
        }
        val stashed = stash(current, prompt)
        return AgentSwitchPlan(
            sameSession = false,
            reload = false,
            stashedDraft = stashed,
            restoreDraft = take(next.id)?.text,
        )
    }
}
