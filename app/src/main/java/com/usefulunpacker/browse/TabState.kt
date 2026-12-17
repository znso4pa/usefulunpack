package com.usefulunpacker

import android.os.FileObserver
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.*
import com.google.android.material.floatingactionbutton.FloatingActionButton
import java.io.File
import java.util.Collections

/**
 * Holds all per-tab state + view references for one folder window.
 * Each tab (FolderFragment) owns exactly one [TabState].
 *
 * Kept as a plain holder so the existing MainActivity extension functions can
 * read/write `currentDir`, `selectedFile`, `multiSelected`, etc. against the
 * active tab's state.
 */
class TabState(val tabId: Int) {
    var currentDir: File = File("/")

    /**
     * What this tab's path bar must show.
     *
     * Derived, never stored: an open preview covers the list but not the bar, and
     * the bar is written in far fewer places than the preview is rendered in
     * (session restore, tab switch, fragment rebuild). Keeping the value derived
     * is what stops the bar from falling back to the layout's default `/`.
     */
    fun displayPath(): File =
        if (previewActive) previewSrc?.parentFile ?: currentDir else currentDir
    // Optional custom name shown in the tab strip; empty = default "窗口 N".
    var title: String = ""
    var selectedFile: File? = null
    var fileToMove: File? = null
    var multiFiles: List<File> = emptyList()
    var multiSelectMode: Boolean = false
    val multiSelected: MutableSet<File> = Collections.synchronizedSet(mutableSetOf<File>())

    // FileObserver + debounce handler for this tab's directory.
    var dirObserver: FileObserver? = null
    val refreshHandler: Handler = Handler(Looper.getMainLooper())
    // Assigned by the folder fragment to refresh this tab's current directory.
    var refreshAction: (() -> Unit)? = null
    val refreshRunnable: Runnable = Runnable { refreshAction?.invoke() }

    // View references (bound by FolderFragment.onCreateView).
    lateinit var listFiles: ListView
    lateinit var tvPath: TextView
    lateinit var tvCount: TextView
    lateinit var tvEmpty: TextView
    lateinit var bottomBar: LinearLayout
    lateinit var tvSelected: TextView
    lateinit var progress: ProgressBar
    lateinit var btnExtract: Button
    lateinit var fabExtract: FloatingActionButton
    var btnFolderNext: Button? = null
    var batchBar: LinearLayout? = null

    // In-tab archive preview views (bound by FolderFragment).
    lateinit var previewRoot: LinearLayout
    lateinit var tvPreviewTitle: TextView
    lateinit var previewList: ListView
    lateinit var tvPreviewStats: TextView
    lateinit var btnPreviewExtractAll: Button
    lateinit var btnPreviewExtract: Button
    lateinit var btnPreviewMerge: Button
    lateinit var btnPreviewFilter: ImageButton
    lateinit var previewFilterBar: LinearLayout
    lateinit var etPreviewFilter: EditText
    lateinit var btnPreviewFilterClear: ImageButton
    lateinit var btnPreviewSearch: ImageButton
    lateinit var btnPreviewOverflow: ImageButton


    // In-tab archive preview state (FAB preview renders INSIDE this tab, so the
    // ViewPager stays swipeable — no modal dialog on top).
    var previewActive: Boolean = false
    var previewEntries: List<ArchiveEntry> = emptyList()
    var previewSrc: File? = null
    var previewFormat: String = ""
    var previewPwd: String = ""
    var previewOpenKey: String? = null
    /** Encryption token of the open archive (xp3 only; see `xp3SchemeToken`).
     *  Probed once when the preview opens — it cannot be derived from the
     *  entry list, so it is state, and the title is built from it in one place
     *  (`previewTitleOf`) for both the first render and a view rebuild. */
    var previewEncNote: String = ""
    val previewSelected: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    val previewExpanded: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    var previewSearchQuery: String = ""

    // ── 主界面（hub）─────────────────────────────────────────────────
    // 每个 tab 一个入口页（C2「命令中心」：命令面板 + 两张 hero 卡 + 快捷入口
    // + 最近归档/书签）。hub 盖住 pathBar + panel，是这页的「顶层」—— 与
    // previewRoot 同一套路。实现见 browse/HomeHub.kt。
    //
    // 新 tab 默认落在主界面（`addTab` 置 true）；恢复会话的 tab 直接回到文件
    // 浏览器（默认 false）—— 恢复的是「你上次在哪儿」，所以不进 session。
    var homeVisible: Boolean = false

    // View refs（FolderFragment.onCreateView 绑定；nullable 因为可能还没绑）。
    var homeRoot: FrameLayout? = null
    var pathBar: LinearLayout? = null
    // 文件列表那一层。hub 显示时和 hub 一起配平可见性：hub 页面在有壁纸时是透明的
    // （透 R.id.root 的壁纸），列表不藏就会从下面透出来。见 browse/HomeHub.kt。
    var panel: View? = null

    /** Whether a background operation is in flight for this tab. */
    @Volatile var operationActive: Boolean = false

    /**
     * 一次性「跳过去之后把这一项滚进视野」请求（全局搜索点结果时设）。
     *
     * 列表是 `navTab` 在**工作线程**里扫完目录才换上的，所以调用方没法直接
     * `setSelectionFromTop` —— 那一刻 adapter 还是空的那一份。改成把目标路径挂在这里，
     * `navTab` 换完 adapter 再消费它（换之前 `indexOf` 找不到目标）。
     * 消费即清空，避免下次无关导航又跳一次。
     */
    var pendingLocatePath: String? = null

    /** Whether the folder fragment has bound this tab's views yet. */
    @Volatile var viewsBound: Boolean = false

    // Per-tab double-tap debounce timestamp (avoids cross-tab tap interference).
    var lastTapAt: Long = 0L

    // Path/file picker mode: when set, this tab runs as a picker (opened via
    // openPickerInTab). Tapping a file / the "pick this dir" button invokes the
    // callback, then the tab is closed and control returns to the origin tab.
    var pickerCallback: ((File) -> Unit)? = null
    var pickerAllowFiles: Boolean = false
    var pickerOriginTab: TabState? = null

    // 预览工作区身份：非空 = 该 tab 浏览的是 cacheDir/ws/<hash> 下的工作区目录
    // （由预览 ⋮「在窗口中打开」创建）。关闭 tab 时据此弹出「同时清理缓存？」。
    var wsDir: File? = null

    // Lives for the tab's lifetime, including pager rebuilds when another tab closes.
    internal var translationWorkbench: TranslationWorkbenchTab? = null

    fun stopObserver() {
        dirObserver?.stopWatching()
        dirObserver = null
        refreshHandler.removeCallbacks(refreshRunnable)
    }

    fun cleanup() {
        stopObserver()
    }
}
