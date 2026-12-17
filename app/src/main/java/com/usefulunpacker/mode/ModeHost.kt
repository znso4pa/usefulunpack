package com.usefulunpacker

import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.constraintlayout.widget.ConstraintLayout
import java.io.File

internal enum class AppMode { FILES, TERMINAL, IDE, TRANSLATION }

/**
 * Activity-level mode layer mounted below the toolbar/tab chrome and above the
 * file ViewPager. File mode keeps the existing tab stack untouched; IDE and
 * translation are single persistent views whose content survives mode switches.
 */
internal class ModeHost(
    private val activity: MainActivity,
    private val host: FrameLayout,
) {
    private var ideView: IdeModeView? = null
    private var translationView: TranslationModeView? = null
    var visibleMode: AppMode = AppMode.FILES
        private set

    init {
        host.visibility = View.GONE
        host.isClickable = true
    }

    private fun setFileChromeVisible(visible: Boolean) {
        val toolbar = activity.findViewById<View>(R.id.toolbar)
        val divider = activity.findViewById<View>(R.id.dividerToolbar)
        toolbar?.visibility = if (visible) View.VISIBLE else View.GONE
        divider?.visibility = if (visible) View.VISIBLE else View.GONE
        val lp = host.layoutParams as? ConstraintLayout.LayoutParams ?: return
        val target = if (visible) R.id.dividerToolbar else R.id.dividerTabBar
        if (lp.topToBottom != target) {
            lp.topToBottom = target
            host.layoutParams = lp
        }
    }

    fun showIde(file: File? = null, workspace: File? = null) {
        activity.hideTerminalLayer()
        val view = ideView ?: IdeModeView(activity).also { created ->
            ideView = created
            host.addView(created, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        translationView?.visibility = View.GONE
        if (workspace != null && workspace.isDirectory) {
            view.setWorkspace(workspace)
        }
        if (file != null && file.isFile) {
            val canonicalFile = try { file.canonicalFile } catch (_: Exception) { file }
            val savedRoot = activity.prefs.getString("ide_workspace", null)?.let(::File)
                ?.takeIf { it.isDirectory }
                ?.let { try { it.canonicalFile } catch (_: Exception) { null } }
            val root = workspace
                ?: savedRoot?.takeIf { canonicalFile.toPath().startsWith(it.toPath()) }
                ?: canonicalFile.parentFile
            if (root != null) {
                val canonicalRoot = try { root.canonicalFile } catch (_: Exception) { root }
                if (view.currentWorkspaceRoot() != canonicalRoot) view.setWorkspace(canonicalRoot)
            }
            view.openFile(canonicalFile)
        }
        translationView?.resetMotion()
        view.visibility = View.VISIBLE
        host.visibility = View.VISIBLE
        visibleMode = AppMode.IDE
        setFileChromeVisible(false)
        activity.btnAddFolder?.visibility = View.GONE
        view.playRiseIn(activity.dp(14), duration = 220L)
    }

    fun showTranslation() {
        activity.hideTerminalLayer()
        val view = translationView ?: TranslationModeView(activity).also { created ->
            translationView = created
            host.addView(created, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        ideView?.resetMotion()
        ideView?.visibility = View.GONE
        view.visibility = View.VISIBLE
        host.visibility = View.VISIBLE
        visibleMode = AppMode.TRANSLATION
        setFileChromeVisible(false)
        activity.btnAddFolder?.visibility = View.GONE
        view.playRiseIn(activity.dp(14), duration = 220L)
        view.onShown()
    }

    fun hideMode() {
        if (visibleMode == AppMode.FILES && host.visibility == View.GONE) return
        val focused = activity.currentFocus
        if (focused != null) {
            (activity.getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as? android.view.inputmethod.InputMethodManager)?.hideSoftInputFromWindow(focused.windowToken, 0)
            focused.clearFocus()
        }
        ideView?.resetMotion()
        translationView?.resetMotion()
        host.visibility = View.GONE
        visibleMode = AppMode.FILES
        setFileChromeVisible(true)
        activity.updateTitle()
    }

    fun onTabChanged() {
        if (visibleMode != AppMode.FILES) hideMode()
    }

    fun onConfigurationChanged() {
        ideView?.relayoutForConfiguration()
    }

    fun handleBack(): Boolean {
        if (visibleMode == AppMode.FILES || host.visibility != View.VISIBLE) return false
        if (visibleMode == AppMode.IDE) {
            val ide = ideView
            if (ide != null && ide.handleBack()) return true
        }
        hideMode()
        return true
    }

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    }
}
