package com.usefulunpacker

import android.view.View
import android.view.inputmethod.InputMethodManager
import java.io.File

internal class TranslationWorkbenchTab(
    val source: File,
    val content: View,
    val sessionId: () -> String?,
    val onBack: () -> Boolean,
    val onClose: () -> Unit,
) {
    fun releaseInput() {
        val focused = content.findFocus() ?: return
        if (!focused.onCheckIsTextEditor()) return
        focused.context.getSystemService(InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(focused.windowToken, 0)
        focused.clearFocus()
    }
}

internal fun MainActivity.openTranslationWorkbench(
    draft: TranslationDraft,
    initialLine: Int = 0,
    restoredSession: AgentSession? = null,
    editorOwner: Any = Any(),
    selectNew: Boolean = true,
) {
    modeHost.hideMode()
    addTab(draft.source.parentFile, selectNew) { tab ->
        showAgent(draft, tab.tabId, workbenchTab = tab, initialWorkbenchLine = initialLine,
            restoredSession = restoredSession, translationOwner = editorOwner)
    }
}

internal fun MainActivity.focusTranslationWorkbench(sessionId: String): Boolean {
    val index = tabs.indexOfFirst { it.translationWorkbench?.sessionId?.invoke() == sessionId }
    if (index < 0) return false
    viewPager.setCurrentItem(index, false)
    return true
}

internal fun MainActivity.hasRoomForTranslationWorkbench(): Boolean {
    if (tabs.size < MainActivity.MAX_TABS) return true
    AppDiagnostics.begin("translation_open").fail(FailureCode.INVALID_RESULT,
        "WORKBENCH_TAB_LIMIT", notifyUser = false)
    UuNotice.failure(this, getString(R.string.msg_max_tabs), android.widget.Toast.LENGTH_LONG).show()
    return false
}

/** Persist open workbench tabs across Activity recreation (e.g. font scale/locale). */
internal fun MainActivity.saveWorkbenchTabs(outState: android.os.Bundle) {
    val array = org.json.JSONArray()
    for (tab in tabs) {
        val workbench = tab.translationWorkbench ?: continue
        val sessionId = workbench.sessionId.invoke() ?: continue
        array.put(org.json.JSONObject()
            .put("source", workbench.source.absolutePath)
            .put("session", sessionId)
            .put("active", tab === activeTab))
    }
    if (array.length() > 0) outState.putString("uu_workbench_tabs", array.toString())
    else pendingWorkbenchRestore?.let { outState.putString("uu_workbench_tabs", it) }
}

/** Reattach workbenches saved in the Activity Bundle, in the original order, after any old lease/request settles. */
internal fun MainActivity.restoreWorkbenchTabs(savedInstanceState: android.os.Bundle?) {
    val raw = savedInstanceState?.getString("uu_workbench_tabs") ?: return
    val array = com.usefulunpacker.observedAttempt("workbench_restore") { org.json.JSONArray(raw) }.getOrNull() ?: return
    pendingWorkbenchRestore = raw
    val store = AgentSessionStore(File(noBackupFilesDir, "agent-sessions"))
    data class Saved(val source: File, val sessionId: String, val active: Boolean)
    data class Loaded(val source: File, val session: AgentSession, val draft: TranslationDraft, val active: Boolean, val owner: Any)
    val saved = ArrayList<Saved>()
    for (index in 0 until array.length()) {
        val item = array.optJSONObject(index) ?: continue
        val sessionId = item.optString("session")
        val source = File(item.optString("source"))
        if (!sessionId.matches(Regex("[a-f0-9]{32}")) || !source.isFile) continue
        if (tabs.any { it.translationWorkbench?.sessionId?.invoke() == sessionId }) {
            if (item.optBoolean("active")) focusTranslationWorkbench(sessionId)
            continue
        }
        saved += Saved(source, sessionId, item.optBoolean("active"))
    }
    if (saved.isEmpty()) { pendingWorkbenchRestore = null; return }
    featureThread {
        val loaded = ArrayList<Loaded>()
        for (item in saved) {
            var session: AgentSession? = null
            var draft: TranslationDraft? = null
            var owner: Any? = null
            for (attempt in 0 until 50) {
                if (isFinishing || isDestroyed) break
                val candidate = Any()
                if (!TranslationEditors.heldByOther(item.sessionId, candidate)) {
                    try {
                        val opened = store.open(item.sessionId)
                        val openedDraft = store.openTranslation(opened)
                        if (openedDraft != null) {
                            session = opened
                            draft = openedDraft
                            owner = candidate
                            break
                        }
                    } catch (_: Exception) { /* an old request/lease may still be settling */ }
                }
                Thread.sleep(100)
            }
            val openedDraft = draft ?: continue
            val openedSession = session ?: continue
            if (openedDraft.source.canonicalFile != item.source.canonicalFile) continue
            if (!translationSourceEligible(openedDraft.source)) continue
            loaded += Loaded(item.source, openedSession, openedDraft, item.active, checkNotNull(owner))
        }
        runFeatureOnUiThread {
            if (isFinishing || isDestroyed) return@runFeatureOnUiThread
            var activeTab: TabState? = null
            val soleHome = tabs.size == 1 && tabs[0].let { tab ->
                tab.homeVisible && tab.currentDir == android.os.Environment.getExternalStorageDirectory() &&
                    tab.previewSrc == null && tab.wsDir == null && tab.translationWorkbench == null
            }
            if (loaded.isNotEmpty() && soleHome) {
                tabs.removeAt(0)
                activeTabIndex = 0
            }
            for (entry in loaded) {
                if (tabs.size >= MainActivity.MAX_TABS) {
                    toast(getString(R.string.msg_max_tabs))
                    break
                }
                addTab(entry.source.parentFile, selectNew = false) { tab ->
                    showAgent(entry.draft, tab.tabId, workbenchTab = tab, restoredSession = entry.session, translationOwner = entry.owner)
                }
                if (entry.active) activeTab = tabs.lastOrNull()
            }
            pendingWorkbenchRestore = null
            activeTab?.let { target -> viewPager.post { viewPager.setCurrentItem(tabs.indexOf(target), false) } }
        }
    }
}
