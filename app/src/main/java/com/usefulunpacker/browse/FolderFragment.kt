package com.usefulunpacker

import android.app.AlertDialog
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.fragment.app.Fragment
import java.io.File
import com.usefulunpacker.featureThread as thread

/**
 * One folder window (tab). Inflates [R.layout.folder_view], binds a [TabState]'s
 * view references, and wires up directory navigation + item selection.
 */
class FolderFragment : Fragment() {

    lateinit var tab: TabState
        private set

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        // Use the shared TabState owned by MainActivity.tabs, keyed by tab id.
        // This keeps per-tab state (currentDir, selection, etc.) consistent
        // between the fragment and the activity's active-tab delegation.
        val act = activity as MainActivity
        val id = arguments?.getInt(ARG_TAB_ID) ?: 0
        // Bind to the managed TabState by position. Never fabricate an unmanaged
        // one — a stale/out-of-range position (after closeTab/rebuild) falls back
        // to the nearest valid tab so the view and the delegated state stay in sync.
        tab = act.tabs.getOrNull(id) ?: act.tabs[act.tabs.lastIndex]
        tab.translationWorkbench?.let { workbench ->
            return FrameLayout(act).apply {
                (workbench.content.parent as? ViewGroup)?.removeView(workbench.content)
                addView(workbench.content, FrameLayout.LayoutParams(MATCH, MATCH))
                if (act.hasWallpaper()) applyBackdropInTree(this)
            }
        }
        val root = inflater.inflate(R.layout.folder_view, container, false)

        tab.listFiles = root.findViewById(R.id.listFiles)
        tab.tvPath = root.findViewById(R.id.tvPath)
        tab.tvCount = root.findViewById(R.id.tvCount)
        tab.tvEmpty = root.findViewById(R.id.tvEmpty)
        tab.bottomBar = root.findViewById(R.id.bottomBar)
        tab.tvSelected = root.findViewById(R.id.tvSelected)
        tab.progress = root.findViewById(R.id.progress)
        tab.btnExtract = root.findViewById(R.id.btnExtract)
        tab.fabExtract = root.findViewById(R.id.fabExtract)
        tab.previewRoot = root.findViewById(R.id.previewRoot)
        tab.tvPreviewTitle = root.findViewById(R.id.tvPreviewTitle)
        tab.previewList = root.findViewById(R.id.previewList)
        tab.tvPreviewStats = root.findViewById(R.id.tvPreviewStats)
        tab.btnPreviewFilter = root.findViewById(R.id.btnPreviewFilter)
        tab.previewFilterBar = root.findViewById(R.id.previewFilterBar)
        tab.etPreviewFilter = root.findViewById(R.id.etPreviewFilter)
        tab.btnPreviewFilterClear = root.findViewById(R.id.btnPreviewFilterClear)
        tab.btnPreviewSearch = root.findViewById(R.id.btnPreviewSearch)
        tab.btnPreviewOverflow = root.findViewById(R.id.btnPreviewOverflow)

        // ── 主界面（hub）────────────────────────────────────────────
        // 视图引用在这里绑；内容（卡片）由 showHome 现查现画 —— 最近/书签/
        // 回收站数都是「当下」的状态，不在绑定时缓存（不变式 8）。
        tab.homeRoot = root.findViewById(R.id.homeRoot)
        tab.pathBar = root.findViewById(R.id.pathBar)
        tab.panel = root.findViewById(R.id.panel)

        tab.previewList.enableFastScroll()
        root.findViewById<ImageButton>(R.id.btnPreviewBack).setOnClickListener { act.exitPreview(tab) }
        tab.btnPreviewExtractAll = root.findViewById(R.id.btnPreviewExtractAll)
        tab.btnPreviewExtract = root.findViewById(R.id.btnPreviewExtract)
        tab.btnPreviewMerge = root.findViewById(R.id.btnPreviewMerge)
        tab.btnPreviewExtractAll.setOnClickListener {
            val src = tab.previewSrc ?: return@setOnClickListener
            act.exitPreview(tab)
            act.extractAll(uniqueFile(src.parentFile ?: return@setOnClickListener, src.nameWithoutExtension), src, tab.previewFormat, tab.previewPwd, tab)
        }
        tab.btnPreviewExtract.setOnClickListener {
            val sel = tab.previewSelected.filter { p -> tab.previewSelected.none { o -> o != p && o.startsWith(p + "/") } }
            if (sel.isEmpty()) { act.toast(act.getString(R.string.msg_select_one)); return@setOnClickListener }
            val src = tab.previewSrc ?: return@setOnClickListener
            act.showOutputDirDialog(src, sel, tab.previewFormat, tab.previewPwd, tab)
        }
        tab.btnPreviewMerge.setOnClickListener {
            val sel = tab.previewSelected.filter { p -> tab.previewSelected.none { o -> o != p && o.startsWith(p + "/") } }
            if (sel.isEmpty()) { act.toast(act.getString(R.string.msg_select_one)); return@setOnClickListener }
            val src = tab.previewSrc ?: return@setOnClickListener
            act.showMergeTargetPicker(src, sel, tab.previewFormat, tab.previewPwd, tab)
        }
        // Preview top-bar actions: filter + search (icon) + overflow menu (编辑/条目/转换).
        fun applyPreviewFilter(query: String) {
            tab.previewSearchQuery = query
            (tab.previewList.adapter as? PreviewAdapter)?.let { adapter ->
                adapter.searchQuery = query
            }
            act.updatePreviewStats(tab)
        }
        fun setPreviewFilterBarVisible(show: Boolean) {
            tab.previewFilterBar.visibility = if (show) View.VISIBLE else View.GONE
            val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
                as? android.view.inputmethod.InputMethodManager
            if (show) {
                if (tab.etPreviewFilter.text?.toString().orEmpty() != tab.previewSearchQuery) {
                    tab.etPreviewFilter.setText(tab.previewSearchQuery)
                    tab.etPreviewFilter.setSelection(tab.etPreviewFilter.text?.length ?: 0)
                }
                tab.etPreviewFilter.requestFocus()
                tab.etPreviewFilter.post {
                    imm?.showSoftInput(tab.etPreviewFilter, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
                }
            } else {
                if (tab.etPreviewFilter.text?.isNotEmpty() == true) tab.etPreviewFilter.setText("")
                applyPreviewFilter("")
                tab.etPreviewFilter.clearFocus()
                imm?.hideSoftInputFromWindow(tab.etPreviewFilter.windowToken, 0)
            }
        }
        tab.btnPreviewFilter.setOnClickListener {
            setPreviewFilterBarVisible(tab.previewFilterBar.visibility != View.VISIBLE)
        }
        tab.btnPreviewFilterClear.setOnClickListener { tab.etPreviewFilter.setText("") }
        tab.etPreviewFilter.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val query = s?.toString().orEmpty()
                if (query != tab.previewSearchQuery) applyPreviewFilter(query)
            }
        })
        tab.btnPreviewSearch.setOnClickListener { act.previewSearch(tab) }
        // 编辑：仅可封包格式；否则 toast 提示。
        fun doEdit() {
            if (tab.previewFormat !in setOf("xp3", "pfs", "iso", "nsa", "7z", "ypf", "rgss", "rpa", "int")) {
                act.toast(act.getString(R.string.edit_only_pack))
                return
            }
            val src = tab.previewSrc ?: return
            act.exitPreview(tab)
            // Next-frame delay: exitPreview triggers navTab (list refresh +
            // FileObserver restart); starting the edit dialog on the same frame
            // can stack two window ops that Honor drops one of (dialog vanishes).
            act.viewPager.post { act.startEditArchive(src, tab.previewFormat, tab.previewPwd, tab) }
        }
        fun doZipManage() {
            if (tab.previewFormat != "zip") {
                act.toast(act.getString(R.string.zip_manage_only_zip))
                return
            }
            act.previewZipManage(tab)
        }
        fun doConvertIso() {
            if (tab.previewFormat != "iso") {
                act.toast(act.getString(R.string.convert_only_iso))
                return
            }
            val src = tab.previewSrc ?: return
            act.exitPreview(tab)
            act.viewPager.post { act.convertIso(src, toCso = true) }
        }
        fun doOpenWorkspace(selectedOnly: Boolean) {
            act.openWorkspaceFromPreview(tab, selectedOnly)
        }
        tab.btnPreviewOverflow.setOnClickListener { v ->
            com.usefulunpacker.UuPopupMenu(act, v).apply {
                action(1, R.string.edit_archive) { doEdit() }
                action(2, R.string.zip_manage) { doZipManage() }
                action(3, R.string.action_convert_cso) { doConvertIso() }
                action(4, R.string.ws_open) { doOpenWorkspace(false) }
                action(5, R.string.ws_open_selected) { doOpenWorkspace(true) }
                show()
            }
        }

        // Default extract/compress button action for this tab.
        tab.btnExtract.setOnClickListener { act.extract(tab) }
        tab.fabExtract.setOnClickListener { act.extract(tab) }

        // Compression-mode "→" folder button, created per-tab on its bottom bar.
        tab.btnFolderNext = com.usefulunpacker.UuButton(requireContext()).apply {
            text = "→"
            visibility = View.GONE
            setOnClickListener { tab.selectedFile?.let { if (it.isDirectory) act.enterBrowserAt(tab, it) } }
        }
        tab.bottomBar.addView(tab.btnFolderNext, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Set up this tab's debounce-refresh action (FileObserver → nav).
        tab.refreshAction = { (activity as? MainActivity)?.navTab(tab, tab.currentDir) }

        // Up button
        root.findViewById<ImageButton>(R.id.btnUp).setOnClickListener {
            tab.currentDir.parentFile?.let { (activity as? MainActivity)?.enterBrowserAt(tab, it) }
        }
        // Picker-mode "✓ pick this dir" button (dir-mode only; hidden otherwise).
        val btnPickDir = root.findViewById<Button>(R.id.btnPickDir)
        btnPickDir.setOnClickListener {
            tab.pickerCallback?.invoke(tab.currentDir)
        }
        btnPickDir.visibility = if (tab.pickerCallback != null && !tab.pickerAllowFiles) View.VISIBLE else View.GONE

        // Per-tab batch action bar (multi-select). Added to this tab's folderRoot.
        tab.batchBar = buildBatchBar(root)

        // List item click
        tab.listFiles.onItemClickListener = AdapterView.OnItemClickListener { _, _, pos, _ ->
            val f = tab.listFiles.adapter.getItem(pos) as File
            val act = activity as MainActivity
            // Picker mode: tapping a FILE (when files are allowed) picks it.
            if (tab.pickerCallback != null && tab.pickerAllowFiles && f.isFile) {
                tab.pickerCallback?.invoke(f)
                return@OnItemClickListener
            }
            // Picker dir-mode: file taps do nothing; directories navigate.
            if (tab.pickerCallback != null && !tab.pickerAllowFiles && f.isFile) {
                return@OnItemClickListener
            }
            if (tab.multiSelectMode) { act.toggleMultiSelect(tab, f); return@OnItemClickListener }
            if (f.isDirectory) {
                // Picker mode always navigates (never enters compress selection).
                if (tab.pickerCallback != null) { act.enterBrowserAt(tab, f); return@OnItemClickListener }
                val isCompressMode = act.prefs.getInt("work_mode", 0) == 1
                if (isCompressMode) {
                    tab.selectedFile = f
                    tab.tvSelected.text = act.getString(R.string.folder_selected, f.name)
                    tab.bottomBar.visibility = View.VISIBLE
                    tab.fabExtract.visibility = View.GONE
                    tab.btnExtract.text = act.getString(R.string.msg_compress_title)
                    tab.btnExtract.setOnClickListener { showCompressFormatPicker(act, f, act.prefs, tab.currentDir, tab) { act.navTab(tab, tab.currentDir) } }
                    if (act.activeTab === tab) tab.btnFolderNext?.visibility = View.VISIBLE
                    tab.progress.visibility = View.GONE
                } else {
                    act.enterBrowserAt(tab, f)
                }
                return@OnItemClickListener
            }
            if (act.tryTap(tab)) act.select(tab, f)
        }

        // Long-press menu
        tab.listFiles.onItemLongClickListener = AdapterView.OnItemLongClickListener { _, _, pos, _ ->
            if (tab.pickerCallback != null) return@OnItemLongClickListener false
            val f = tab.listFiles.adapter.getItem(pos) as File
            val act = activity as MainActivity
            // 菜单是「标签 → 动作」的列表，不是下标 switch：条目会随文件类型增减
            // （目录没有「转换」），下标分派时每加一项都要重排后面所有 case。
            val items = mutableListOf<Pair<String, () -> Unit>>()
            items += act.getString(R.string.action_copy) to { act.copySingleFile(tab, f) }
            items += act.getString(R.string.action_copy_path) to {
                (requireContext().getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager)
                    .setPrimaryClip(android.content.ClipData.newPlainText("p", f.path))
                act.toast(act.getString(R.string.msg_copied))
            }
            items += act.getString(R.string.action_move) to {
                tab.fileToMove = f; act.updatePasteButton(); act.toast(act.getString(R.string.msg_selected_nav, f.name))
            }
            items += act.getString(R.string.action_rename) to {
                showRenameDialog(act, f, tab.currentDir, act.bookmarks) { act.saveBookmarks(); act.navTab(tab, tab.currentDir) }
            }
            items += act.getString(R.string.action_delete) to { act.confirmDeleteSingle(tab, f) }
            items += act.getString(R.string.action_select) to { act.enterMultiSelect(tab, f) }
            if (f.isDirectory) items += act.getString(R.string.directory_menu) to { showDirectoryComparison(act, f); Unit }
            if (f.isDirectory) items += act.getString(R.string.engine_text_menu) to { act.showEngineTextExtraction(f); Unit }
            if (!f.isDirectory) items += act.getString(R.string.binary_analysis_menu) to { act.showBinaryAnalysis(f); Unit }
            items += act.getString(R.string.action_file_info) to {
                if (f.isDirectory) {
                    // Count on a worker thread — a huge folder's top
                    // level can still jank the UI thread on tap.
                    // Capture the context up front: requireContext()
                    // after the async gap can throw on a detached
                    // fragment, and the guard needs isDestroyed too.
                    val ctx = requireContext()
                    val act2 = act
                    thread {
                        val fileCount = f.listFiles()?.size ?: 0
                        val eta = fileCount / 200
                        act2.runFeatureOnUiThread {
                            if (act2.isFinishing || act2.isDestroyed) return@runFeatureOnUiThread
                            com.usefulunpacker.UuDialogBuilder(ctx)
                                .setTitle(act.getString(R.string.action_file_info))
                                .setMessage(act.getString(R.string.msg_calc_dir_size_prompt, f.name, fileCount, eta, eta + 3))
                                .setPositiveButton(act.getString(R.string.calc_size)) { _, _ -> calcDirSize(act, f) }
                                .setNegativeButton(R.string.action_cancel, null).show().also { it.keepTabsTappable() }
                        }
                    }
                } else {
                    act.showFileInfoDialog(f)
                }
            }
            items += act.getString(R.string.action_scan) to { act.showSignatureScan(f) }
            // 转换入口：目录没有可转的东西，文件一律给 —— 能不能转由选择器自己说
            // （不可用的目标灰掉并附一句原因），比在这里猜扩展名更诚实。
            if (f.isFile) {
                items += act.getString(R.string.action_convert_media) to { showMediaConvertDialog(act, f) }
                if (ArchiveConverter.sourceFormatOf(f) != null) {
                    items += act.getString(R.string.archive_convert_menu) to { act.showArchiveConvertDialog(f) }
                }
            }
            items += act.getString(R.string.action_share) to { act.shareFile(f) }

            com.usefulunpacker.UuDialogBuilder(requireContext())
                .setTitle(f.name)
                .setItems(items.map { it.first }.toTypedArray()) { _, w -> items[w].second() }
                .setNegativeButton(R.string.action_cancel, null).show().also { it.keepTabsTappable() }
            true
        }

        // If the tab's directory was set before this fragment bound its views
        // (e.g. during app startup), render it now.
        tab.viewsBound = true
        val act2 = activity as? MainActivity
        if (act2 != null) {
            // 壁纸模式下本 tab 刚创建的 folderRoot/panel/pathBar/bottomBar/previewRoot
            // 都带不透明底，会把 R.id.root 上的壁纸重新挡死。
            //
            // 关键：这里必须遍历**本 fragment 自己的子树**，不能调 act2.refreshBackdrop()。
            // onCreateView 返回时本 view 还没挂到 ViewPager 上，从 R.id.root 往下走
            // 根本走不到这里 —— 那样只有第一个窗口透得出壁纸（写过一版，就是这个 bug）。
            if (act2.hasWallpaper()) applyBackdropInTree(root)
            // Restore an in-tab preview if the tab was previewing before the
            // fragment's view was recreated (swipe far / rebuildPager / rotate);
            // otherwise render the normal browser.
            // 新 tab 的主界面优先（addTab 置 homeVisible）；恢复会话/既有 tab
            // 走原来的预览 / 浏览器分支。
            if (tab.homeVisible) {
                act2.showHome(tab)
            } else if (tab.previewActive && tab.previewEntries.isNotEmpty()) {
                // 预览分支不经过 navTab：必须手动回填路径栏，否则重建出的
                // 视图停留在 XML 默认文本「/」（预览盖住列表，路径条却暴露）。
                tab.tvPath.text = tab.displayPath().absolutePath
                // ONE title builder: writing src.name here (as this used to)
                // dropped the encryption note the first render had put up.
                tab.tvPreviewTitle.text = act2.previewTitleOf(tab)
                act2.syncPreview(tab)
                act2.updatePreviewStats(tab)
            } else {
                act2.navTab(tab, tab.currentDir)
            }
            act2.applyLayer(tab)
            act2.syncMultiBar(tab)
        }

        return root
    }

    private fun buildBatchBar(root: View): LinearLayout {
        val act = activity as MainActivity
        val gap = requireContext().dp(4)
        val batchBar = LinearLayout(requireContext()).apply {
            tag = "batchBar"
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(C["surface_dim"]!!); visibility = View.GONE
            setPadding(requireContext().dp(12), requireContext().dp(6), requireContext().dp(12), requireContext().dp(6))
            layoutParams = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams(
                androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.MATCH_PARENT,
                androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomToBottom = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
                startToStart = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
                endToEnd = androidx.constraintlayout.widget.ConstraintLayout.LayoutParams.PARENT_ID
            }
        }
        val tvBatchCount = TextView(requireContext()).apply { setTextColor(C["primary"]!!); textSize = 12f }
        fun b(text: String, style: ActionStyle) = UuButton(requireContext()).apply {
            this.text = text
            actionStyle = style
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = gap }
        }
        // Emoji lives in the string resource (one leading glyph per item) — never
        // concatenate another here or the button shows doubled icons. The tag
        // drives mode-based visibility in syncMultiBar (text matching broke when
        // v5.13.0 prefixed extra emojis: the extract button started with 📦 and
        // was hidden in extract mode).
        val btnBatchExtract = b(act.getString(R.string.batch_extract), ActionStyle.SECONDARY).apply { tag = "extract"; setOnClickListener { activate(); act.startBatchExtract() } }
        val btnBatchPreview = b(act.getString(R.string.action_preview), ActionStyle.SECONDARY).apply { tag = "preview"; setOnClickListener { activate(); act.startBatchPreviewOnly() } }
        val btnBatchRename = b(act.getString(R.string.batch_rename_action), ActionStyle.SECONDARY).apply { setOnClickListener { activate(); act.showBatchRenameDialog() } }
        val btnBatchCompress = b(act.getString(R.string.batch_compress), ActionStyle.SECONDARY).apply { tag = "compress"; setOnClickListener { activate(); act.startBatchCompress() } }
        val btnBatchCopy = b(act.getString(R.string.action_copy), ActionStyle.SECONDARY).apply { setOnClickListener { activate(); act.startBatchCopy() } }
        val btnBatchMove = b(act.getString(R.string.action_move), ActionStyle.SECONDARY).apply { setOnClickListener { activate(); act.startBatchMove() } }
        val btnBatchDelete = b(act.getString(R.string.action_delete), ActionStyle.DANGER).apply { setOnClickListener { activate(); act.confirmBatchDelete() } }
        val btnBatchCancel = b("✕ " + act.getString(R.string.action_cancel), ActionStyle.TEXT).apply { setOnClickListener { act.exitAllMultiSelect() } }
        val batchScroll = com.usefulunpacker.UuHorizontalScrollView(requireContext()).apply {
            isHorizontalScrollBarEnabled = false
            isVerticalScrollBarEnabled = false
            isFillViewport = true
            // Inner row fills the scroll area and right-aligns its buttons (the
            // count label stays pinned to the left). On a narrow screen the row
            // overflows and scrolls instead of overflowing the bar.
            addView(LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END or Gravity.CENTER_VERTICAL
                addView(btnBatchPreview)
                addView(btnBatchExtract)
                addView(btnBatchRename)
                addView(btnBatchCompress)
                addView(btnBatchCopy)
                addView(btnBatchMove)
                addView(btnBatchDelete)
                addView(btnBatchCancel)
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        batchBar.addView(tvBatchCount, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        batchBar.addView(batchScroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        (root as? ViewGroup)?.addView(batchBar)
        return batchBar
    }

    /** Makes this fragment's tab the active one, so batch ops target it. */
    private fun activate() {
        (activity as? MainActivity)?.let {
            val idx = it.tabs.indexOf(tab)
            if (idx >= 0) {
                it.activeTabIndex = idx
                // Keep the pager in sync so a batch op launched from a visible
                // tab targets the right window even if the index was stale.
                it.viewPager.currentItem = idx
            }
        }
    }

    override fun onDestroyView() {
        // Only stop the observer when this tab was genuinely removed. If the
        // fragment's view is being torn down for a still-alive tab (e.g. during
        // rebuildPager adapter swap), leave the observer intact so the tab keeps
        // auto-refreshing; it's re-registered anyway on onResume/nav.
        val act = activity as? MainActivity
        if (act == null || !act.tabs.contains(tab)) tab.stopObserver()
        if (tab.translationWorkbench != null) (view as? FrameLayout)?.removeAllViews()
        // Views are gone — clear the bound flag so a debounce refresh firing
        // in the rebind window can't write into the detached ListView/TextViews
        // (onCreateView sets it back once the new views exist). Also drop the
        // opStrip refs: a running inline controller must not keep writing into
        // (or retaining) a detached view tree; it goes headless until rebind.
        tab.viewsBound = false
        super.onDestroyView()
    }

    companion object {
        private const val ARG_TAB_ID = "tab_id"
        fun newInstance(tabId: Int): FolderFragment =
            FolderFragment().apply { arguments = Bundle().apply { putInt(ARG_TAB_ID, tabId) } }
    }
}
