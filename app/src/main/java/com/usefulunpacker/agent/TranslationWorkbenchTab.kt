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
        val sessionId = workbench.sessionId() ?: continue
        array.put(org.json.JSONObject()
            .put("source", workbench.source.absolutePath)
            .put("session", sessionId)
            .put("active", tab === activeTab))
    }
    if (array.length() > 0) outState.putString("uu_workbench_tabs", array.toString())
}

/** Reattach workbenches saved in the Activity Bundle; existing workbench tabs are not duplicated. */
internal fun MainActivity.restoreWorkbenchTabs(savedInstanceState: android.os.Bundle?) {
    val raw = savedInstanceState?.getString("uu_workbench_tabs") ?: return
    val array = com.usefulunpacker.observedAttempt("workbench_restore") { org.json.JSONArray(raw) }.getOrNull() ?: return
    val store = AgentSessionStore(File(noBackupFilesDir, "agent-sessions"))
    for (index in 0 until array.length()) {
        val item = array.optJSONObject(index) ?: continue
        val sessionId = item.optString("session")
        val source = File(item.optString("source"))
        val active = item.optBoolean("active")
        if (!sessionId.matches(Regex("[a-f0-9]{32}")) || !source.isFile) continue
        if (tabs.any { it.translationWorkbench?.sessionId?.invoke() == sessionId }) {
            if (active) focusTranslationWorkbench(sessionId)
            continue
        }
        featureThread {
            val session = try { store.open(sessionId) } catch (_: Exception) { null } ?: return@featureThread
            val draft = try { store.openTranslation(session) } catch (_: Exception) { null } ?: return@featureThread
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                if (!source.isFile || !tabs.any { it.translationWorkbench?.sessionId?.invoke() == sessionId } && tabs.size >= MainActivity.MAX_TABS) return@runFeatureOnUiThread
                if (tabs.any { it.translationWorkbench?.sessionId?.invoke() == sessionId }) {
                    if (active) focusTranslationWorkbench(sessionId)
                    return@runFeatureOnUiThread
                }
                addTab(source.parentFile, selectNew = active) { tab ->
                    showAgent(draft, tab.tabId, workbenchTab = tab, restoredSession = session)
                }
                if (active) viewPager.post { focusTranslationWorkbench(sessionId) }
            }
        }
    }
}
