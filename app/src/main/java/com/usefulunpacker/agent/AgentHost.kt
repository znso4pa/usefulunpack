package com.usefulunpacker

import android.app.AlertDialog
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import java.io.File

/**
 * One contract for the two places the Agent can live: a tab-safe dialog and a
 * regular file tab (the translation workbench). Close, back, liveness and input
 * release are the only semantics the session/transport code needs to know.
 */
internal interface AgentHost {
    val ownerTabId: Int
    /** Dialog root is the conversation; a workbench tab's root is the translation table. */
    val conversationIsRoot: Boolean
    fun isOpen(): Boolean
    fun close()
    fun releaseInput()
    fun install(
        root: View,
        sessionId: () -> String?,
        onBack: () -> Boolean,
        onClosed: () -> Unit,
    )
}

internal class AgentDialogHost(
    private val activity: MainActivity,
    override val ownerTabId: Int,
) : AgentHost {
    private var dialog: AlertDialog? = null
    override val conversationIsRoot: Boolean = true

    override fun install(root: View, sessionId: () -> String?, onBack: () -> Boolean, onClosed: () -> Unit) {
        val dlg = UuDialogBuilder(activity).setView(root).create()
        dlg.window?.setSoftInputMode(
            WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN,
        )
        dlg.setOnKeyListener { _, key, event ->
            key == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && !event.isCanceled && onBack()
        }
        activity.rootDialogToTab(dlg, ownerTabId)
        dlg.belowTabs(fillViewport = true, also = onClosed)
        dlg.show()
        dialog = dlg
    }

    override fun isOpen(): Boolean = dialog?.window?.decorView?.isAttachedToWindow == true

    override fun close() {
        dialog?.dismiss()
    }

    override fun releaseInput() {
        val focused = dialog?.window?.decorView?.findFocus() ?: return
        if (!focused.onCheckIsTextEditor()) return
        focused.context.getSystemService(android.view.inputmethod.InputMethodManager::class.java)
            ?.hideSoftInputFromWindow(focused.windowToken, 0)
        focused.clearFocus()
    }
}

internal class AgentTabHost(
    private val activity: MainActivity,
    private val tab: TabState,
    private val source: File,
) : AgentHost {
    override val ownerTabId: Int get() = tab.tabId
    override val conversationIsRoot: Boolean = false

    override fun install(root: View, sessionId: () -> String?, onBack: () -> Boolean, onClosed: () -> Unit) {
        tab.translationWorkbench = TranslationWorkbenchTab(source, root, sessionId, onBack, onClosed)
    }

    override fun isOpen(): Boolean = activity.tabs.contains(tab)

    override fun close() = activity.closeTab(tab)

    override fun releaseInput() { tab.translationWorkbench?.releaseInput() }
}
