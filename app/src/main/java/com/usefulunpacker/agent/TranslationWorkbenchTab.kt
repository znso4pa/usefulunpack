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
