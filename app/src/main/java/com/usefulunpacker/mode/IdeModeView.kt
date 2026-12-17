package com.usefulunpacker

import android.content.Context
import android.graphics.Typeface
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.ListView
import android.widget.TextView
import java.io.File
import java.nio.charset.CharacterCodingException
import com.usefulunpacker.featureThread as thread

/** Monospace multiline editor surface for the IDE mode. */
private class IdeCodeEditor(ctx: Context) : androidx.appcompat.widget.AppCompatEditText(ctx) {
    init {
        setTextColor(ctx.getColor(R.color.text_primary))
        setHintTextColor(ctx.getColor(R.color.text_hint))
        setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13.5f)
        typeface = Typeface.MONOSPACE
        gravity = Gravity.TOP or Gravity.START
        setHorizontallyScrolling(false)
        setLineSpacing(0f, 1.22f)
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        background = null
        setPadding(ctx.dp(14), ctx.dp(12), ctx.dp(14), ctx.dp(14))
        setInputType(
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS,
        )
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
    }
}

/**
 * IDE mode surface: a polished workspace browser plus an embedded text editor.
 * Documents stay cached per path while the Activity lives so switching files
 * or tabs never destroys unsaved edits.
 */
internal class IdeModeView(private val activity: MainActivity) : LinearLayout(activity) {
    private val prefs = activity.prefs
    private val documents = LinkedHashMap<String, TextDocumentSession>()

    private var workspaceRoot: File? = null
    private var project: WorkspaceProject? = null
    private var currentDir: File? = null
    private var currentKey: String? = null
    private var current: TextDocumentSession? = null
    private var listingGeneration = 0
    private var loading = false
    private var suppressEditor = false
    private var allEntries: List<Entry> = emptyList()
    private var browserEntries: List<Entry> = emptyList()
    private var recentWorkspaces: List<String> = parseRecentWorkspaces(prefs.getString("ide_recent_workspaces", null))
    private var imeCompact = false

    private data class Entry(val file: File, val isDir: Boolean, val dirty: Boolean, val isParent: Boolean = false)

    private val header = ModeHeaderBar(activity, R.string.ide_title, iconRes = R.drawable.ic_code).apply {
        addAction(UuButton(activity).apply {
            actionStyle = ActionStyle.TEXT
            setText(R.string.ide_workspace)
            setOnClickListener { showWorkspaceChooser() }
        })
        addAction(UuButton(activity).apply {
            actionStyle = ActionStyle.TEXT
            setText(R.string.workspace_project_title)
            setOnClickListener { activity.showWorkspaceProjectDialog(workspaceRoot) }
        })
    }

    private val browserView = LinearLayout(activity).apply {
        orientation = VERTICAL
        setBackgroundColor(C["surface_dark"]!!)
    }
    private val pathText = TextView(activity).apply {
        setTextColor(C["primary"]!!)
        textSize = 12.5f
        typeface = Typeface.MONOSPACE
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
    }
    private val pathCaption = TextView(activity).apply {
        setTextColor(C["tertiary"]!!)
        textSize = 10f
        letterSpacing = 0.08f
        text = activity.getString(R.string.ide_workspace)
        maxLines = 1
    }
    private val workspaceCard = LinearLayout(activity).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(activity.dp(12), activity.dp(12), activity.dp(12), activity.dp(12))
        background = roundedBg(activity.dp(16), C["surface"]!!, activity.dp(1), C["hairline"]!!)
        val accent = C["accent"]!!
        addView(iconView(activity, R.drawable.ic_folder, activity.dp(17), accent).apply {
            background = roundedBg(activity.dp(10), withAlpha(accent, 0x26))
            layoutParams = LayoutParams(activity.dp(34), activity.dp(34))
        })
        val textCol = LinearLayout(activity).apply {
            orientation = VERTICAL
            setPadding(activity.dp(10), 0, 0, 0)
        }
        textCol.addView(pathCaption, LayoutParams(MATCH, WRAP))
        textCol.addView(pathText, LayoutParams(MATCH, WRAP).apply { topMargin = activity.dp(2) })
        addView(textCol, LayoutParams(0, WRAP, 1f))
        addView(iconView(activity, R.drawable.ic_chevron_right, activity.dp(14), C["tertiary"]!!),
            LayoutParams(activity.dp(18), activity.dp(18)))
        foreground = ripple(activity, C["ripple"]!!)
        isClickable = true
        isFocusable = true
        setOnClickListener { showWorkspaceChooser() }
    }
    private val browserFilter = UuTextField(activity).apply {
        setSingleLine(true)
        setHint(R.string.ide_filter_hint)
        imeOptions = EditorInfo.IME_ACTION_DONE
    }
    private val workspaceSearchButton = UuButton(activity).apply {
        actionStyle = ActionStyle.TEXT
        setText(R.string.ide_workspace_search)
        setOnClickListener { showWorkspaceSearch() }
    }
    private val newFileButton = UuButton(activity).apply {
        actionStyle = ActionStyle.TEXT
        setText(R.string.ide_new_file)
        setOnClickListener { createNewFile() }
    }
    private val browserToolsRow = LinearLayout(activity).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(browserFilter, LayoutParams(0, WRAP, 1f))
        addView(workspaceSearchButton, LayoutParams(WRAP, WRAP).apply { marginStart = activity.dp(4) })
        addView(newFileButton, LayoutParams(WRAP, WRAP).apply { marginStart = activity.dp(2) })
    }
    private val browserHint = TextView(activity).apply {
        setTextColor(C["tertiary"]!!)
        textSize = 10.5f
        setText(R.string.ide_browser_hint)
        setPadding(activity.dp(4), 0, activity.dp(4), 0)
    }
    private val fileList = ListView(activity).apply {
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        divider = android.graphics.drawable.ColorDrawable(C["hairline"]!!)
        dividerHeight = activity.dp(1)
        setBackgroundColor(android.graphics.Color.TRANSPARENT)
        clipToPadding = false
        setPadding(0, activity.dp(4), 0, activity.dp(4))
    }
    private val emptyLabel = textView(activity, activity.getString(R.string.ide_empty), 12f, C["tertiary"]!!).apply {
        gravity = Gravity.CENTER
        layoutParams = LayoutParams(MATCH, WRAP).apply { topMargin = activity.dp(10) }
    }
    private val emptyView = LinearLayout(activity).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setPadding(activity.dp(20), activity.dp(24), activity.dp(20), activity.dp(24))
        addView(iconView(activity, R.drawable.ic_file, activity.dp(24), withAlpha(C["tertiary"]!!, 0x88)))
        addView(emptyLabel)
        visibility = GONE
    }
    private val browserLoading = LinearLayout(activity).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER
        setBackgroundColor(C["surface"]!!)
        addView(UuProgressBar(activity), LayoutParams(activity.dp(20), activity.dp(20)))
        addView(textView(activity, activity.getString(R.string.ide_loading), 12f, C["secondary"]!!).apply {
            layoutParams = LayoutParams(WRAP, WRAP).apply { marginStart = activity.dp(10) }
        })
        visibility = GONE
    }

    private val editorView = LinearLayout(activity).apply {
        orientation = VERTICAL
        setBackgroundColor(C["surface_dark"]!!)
    }
    private val fileNameText = TextView(activity).apply {
        setTextColor(C["primary"]!!)
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
    }
    private val filePathText = TextView(activity).apply {
        setTextColor(C["tertiary"]!!)
        textSize = 10.5f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
    }
    private val undoButton = toolButton(R.string.editor_undo)
    private val redoButton = toolButton(R.string.editor_redo)
    private val findButton = toolButton(R.string.ide_find)
    private val jumpButton = toolButton(R.string.ide_jump_line)
    private val copyButton = toolButton(R.string.line_edit_save_copy)
    private val encodingButton = toolButton(R.string.settings_text_encoding)
    private val editorActionsRow = UuActionBar(activity).apply {
        setBackgroundColor(C["surface"]!!)
        setPadding(activity.dp(4), 0, activity.dp(4), 0)
        addView(undoButton)
        addView(redoButton)
        addView(findButton)
        addView(jumpButton)
        addView(copyButton)
        addView(encodingButton)
    }
    private val editorActions = UuHorizontalScrollView(activity).apply {
        setBackgroundColor(C["surface"]!!)
        addView(editorActionsRow)
    }
    private val findQuery = UuTextField(activity).apply {
        setSingleLine(true)
        setHint(R.string.ide_find_hint)
    }
    private val replaceText = UuTextField(activity).apply {
        setSingleLine(true)
        setHint(R.string.ide_replace_hint)
    }
    private val findPanel = LinearLayout(activity).apply {
        orientation = VERTICAL
        setPadding(activity.dp(8), activity.dp(8), activity.dp(8), activity.dp(8))
        background = roundedBg(activity.dp(16), C["surface"]!!, activity.dp(1), C["hairline"]!!)
        visibility = GONE
    }
    private val editor = IdeCodeEditor(activity)
    private val statusText = TextView(activity).apply {
        setTextColor(C["tertiary"]!!)
        textSize = 10.5f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        setPadding(activity.dp(14), activity.dp(6), activity.dp(14), activity.dp(6))
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(C["surface_dark"]!!)
        addView(header, LayoutParams(MATCH, WRAP))
        val body = FrameLayout(activity)
        addView(body, LayoutParams(MATCH, 0, 1f))

        // ── Browser ────────────────────────────────────────────────
        browserView.addView(workspaceCard, LayoutParams(MATCH, WRAP).apply {
            setMargins(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(6))
        })
        browserView.addView(browserToolsRow, LayoutParams(MATCH, WRAP).apply {
            setMargins(activity.dp(12), 0, activity.dp(12), activity.dp(2))
        })
        browserView.addView(browserHint, LayoutParams(MATCH, WRAP).apply {
            setMargins(activity.dp(16), 0, activity.dp(16), activity.dp(8))
        })
        val listCard = FrameLayout(activity).apply {
            background = roundedBg(activity.dp(16), C["surface"]!!, activity.dp(1), C["hairline"]!!)
        }
        listCard.addView(fileList, FrameLayout.LayoutParams(MATCH, MATCH))
        listCard.addView(emptyView, FrameLayout.LayoutParams(MATCH, MATCH))
        listCard.addView(browserLoading, FrameLayout.LayoutParams(MATCH, MATCH))
        browserView.addView(listCard, LayoutParams(MATCH, 0, 1f).apply {
            setMargins(activity.dp(12), 0, activity.dp(12), activity.dp(12))
        })
        fileList.adapter = fileAdapter()
        body.addView(browserView, FrameLayout.LayoutParams(MATCH, MATCH))

        // ── Editor ─────────────────────────────────────────────────
        editorView.addView(UuActionBar(activity).apply {
            setBackgroundColor(C["surface"]!!)
            setPadding(activity.dp(6), activity.dp(6), activity.dp(8), activity.dp(6))
            addView(UuIconButton(activity).apply {
                setImageResource(R.drawable.ic_arrow_back)
                contentDescription = activity.getString(R.string.ide_files)
                setOnClickListener { returnToBrowser() }
            }, LayoutParams(activity.dp(44), activity.dp(44)))
            val fileCol = LinearLayout(activity).apply {
                orientation = VERTICAL
                setPadding(activity.dp(6), 0, activity.dp(6), 0)
            }
            fileCol.addView(fileNameText, LayoutParams(MATCH, WRAP))
            fileCol.addView(filePathText, LayoutParams(MATCH, WRAP))
            addView(fileCol, LayoutParams(0, WRAP, 1f))
            addView(UuButton(activity).apply {
                actionStyle = ActionStyle.PRIMARY
                setText(R.string.action_save)
                setOnClickListener { saveCurrent(copy = false) }
            }, LayoutParams(WRAP, WRAP))
        }, LayoutParams(MATCH, WRAP))
        editorView.addView(editorActions, LayoutParams(MATCH, WRAP))
        editorView.addView(findPanel, LayoutParams(MATCH, WRAP).apply {
            setMargins(activity.dp(10), activity.dp(8), activity.dp(10), 0)
        })
        val editorCard = FrameLayout(activity).apply {
            background = roundedBg(activity.dp(16), C["surface"]!!, activity.dp(1), C["hairline"]!!)
            addView(editor, FrameLayout.LayoutParams(MATCH, MATCH))
        }
        editorView.addView(editorCard, LayoutParams(MATCH, 0, 1f).apply {
            setMargins(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(6))
        })
        editorView.addView(View(activity).apply { setBackgroundColor(C["hairline"]!!) }, LayoutParams(MATCH, activity.dp(1)))
        editorView.addView(statusText, LayoutParams(MATCH, WRAP))

        // Find / replace card rows.
        findPanel.addView(LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(findQuery, LayoutParams(0, WRAP, 1f))
            addView(UuButton(activity).apply {
                actionStyle = ActionStyle.TEXT
                setText(R.string.ide_find_next)
                setOnClickListener { findNext() }
            }, LayoutParams(WRAP, WRAP))
            addView(UuButton(activity).apply {
                actionStyle = ActionStyle.TEXT
                setText(R.string.action_close)
                setOnClickListener { findPanel.visibility = View.GONE }
            }, LayoutParams(WRAP, WRAP))
        })
        findPanel.addView(LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(replaceText, LayoutParams(0, WRAP, 1f))
            addView(UuButton(activity).apply {
                actionStyle = ActionStyle.TEXT
                setText(R.string.ide_replace_all)
                setOnClickListener { replaceAll() }
            }, LayoutParams(WRAP, WRAP))
        })

        body.addView(editorView, FrameLayout.LayoutParams(MATCH, MATCH))
        editorView.visibility = GONE

        undoButton.setOnClickListener {
            val active = current ?: return@setOnClickListener
            if (active.undo()) applySessionText(active)
        }
        redoButton.setOnClickListener {
            val active = current ?: return@setOnClickListener
            if (active.redo()) applySessionText(active)
        }
        findButton.setOnClickListener {
            findPanel.visibility = if (findPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
        }
        jumpButton.setOnClickListener { jumpToLine() }
        copyButton.setOnClickListener { saveCurrent(copy = true) }
        encodingButton.setOnClickListener { showEncodingPicker() }

        editor.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (suppressEditor) return
                val session = current ?: return
                val next = s?.toString() ?: ""
                if (next != session.text) {
                    session.update(next)
                    updateEditorStatus()
                }
            }
        })
        editor.setOnClickListener { updateEditorStatus() }
        editor.setOnFocusChangeListener { _, _ -> updateEditorStatus() }

        browserFilter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { applyBrowserFilter() }
        })
        val saved = prefs.getString("ide_workspace", null)?.let(::File)
        val fallback = activity.activeTab.currentDir
        setWorkspace(saved?.takeIf { it.isDirectory && it.canRead() } ?: fallback)
        relayoutForConfiguration()
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(this) { _, insets ->
            val shortLandscape = resources.configuration.orientation ==
                android.content.res.Configuration.ORIENTATION_LANDSCAPE &&
                resources.configuration.screenHeightDp < 520
            setImeCompact(shortLandscape &&
                insets.isVisible(androidx.core.view.WindowInsetsCompat.Type.ime()))
            insets
        }
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        androidx.core.view.ViewCompat.requestApplyInsets(this)
    }

    /** With the IME open on a short landscape screen, reclaim toolbar/status rows for text. */
    private fun setImeCompact(compact: Boolean) {
        if (imeCompact == compact) return
        imeCompact = compact
        editorActions.visibility = if (compact) View.GONE else View.VISIBLE
        statusText.visibility = if (compact) View.GONE else View.VISIBLE
    }

    /** Keep the landscape browser dense and give the editor one clear header. */
    internal fun relayoutForConfiguration() {
        val cfg = resources.configuration
        val compactLandscape = cfg.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE &&
            cfg.screenHeightDp < 520
        if (!compactLandscape) setImeCompact(false)
        browserHint.visibility = if (compactLandscape) View.GONE else View.VISIBLE
        val vPad = activity.dp(if (compactLandscape) 8 else 12)
        workspaceCard.setPadding(activity.dp(12), vPad, activity.dp(12), vPad)
        (workspaceCard.layoutParams as? LayoutParams)?.let { lp ->
            lp.setMargins(
                activity.dp(12),
                activity.dp(if (compactLandscape) 8 else 10),
                activity.dp(12),
                activity.dp(if (compactLandscape) 6 else 8),
            )
            workspaceCard.layoutParams = lp
        }
    }

    private fun toolButton(label: Int) = UuButton(activity).apply {
        actionStyle = ActionStyle.TEXT
        setText(label)
    }

    private fun workspaceLabel(root: File): String =
        if (root == android.os.Environment.getExternalStorageDirectory()) activity.getString(R.string.home_storage_root)
        else root.name.ifBlank { root.absolutePath }

    /** Compact code shown in the chip and status line; the picker keeps the full locale labels. */
    private fun encodingLabel(code: String): String = when (code) {
        "SHIFT-JIS" -> "SHIFT-JIS"
        "GBK" -> "GBK"
        "UTF-16" -> "UTF-16"
        else -> "UTF-8"
    }

    private fun encodingChoiceLabel(code: String): String = activity.getString(when (code) {
        "SHIFT-JIS" -> R.string.encoding_sjis
        "GBK" -> R.string.encoding_gbk
        "UTF-16" -> R.string.encoding_utf16
        else -> R.string.encoding_utf8
    })

    private fun fileAdapter() = object : BaseAdapter() {
        override fun getCount(): Int = browserEntries.size
        override fun getItem(position: Int): Entry = browserEntries[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getView(position: Int, view: View?, parent: ViewGroup): View {
            val entry = getItem(position)
            val accent = if (entry.isDir) C["warning"]!! else C["accent"]!!
            val row = LinearLayout(activity).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = activity.dp(56)
                setPadding(activity.dp(14), activity.dp(9), activity.dp(12), activity.dp(9))
                foreground = ripple(activity, C["ripple"]!!)
                isClickable = true
                isFocusable = true
                addView(iconView(activity,
                    if (entry.isDir) R.drawable.ic_folder else R.drawable.ic_file,
                    activity.dp(18), accent).apply {
                    background = roundedBg(activity.dp(10), withAlpha(accent, 0x24))
                    layoutParams = LayoutParams(activity.dp(34), activity.dp(34))
                })
                val names = LinearLayout(activity).apply {
                    orientation = VERTICAL
                    setPadding(activity.dp(11), 0, activity.dp(8), 0)
                }
                val up = entry.isParent
                val title = if (up) ".." else entry.file.name.ifEmpty { "/" } + if (entry.isDir) "/" else ""
                val sub = when {
                    up -> activity.getString(R.string.nav_up)
                    entry.isDir -> activity.getString(R.string.ide_folder)
                    else -> fmt(entry.file.length())
                }
                names.addView(primaryText(activity, title, 13.5f, bold = entry.isDir).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                })
                names.addView(textView(activity, sub, 10.5f, C["tertiary"]!!).apply {
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
                addView(names, LayoutParams(0, WRAP, 1f))
                if (entry.dirty) {
                    addView(textView(activity, activity.getString(R.string.ide_dirty), 9.5f, C["accent"]!!).apply {
                        background = roundedBg(activity.dp(99), withAlpha(C["accent"]!!, 0x24))
                        setPadding(activity.dp(7), activity.dp(3), activity.dp(7), activity.dp(3))
                        maxLines = 1
                    }, LayoutParams(WRAP, WRAP).apply { marginEnd = activity.dp(6) })
                }
                if (entry.isDir) {
                    addView(iconView(activity, R.drawable.ic_chevron_right, activity.dp(14), C["tertiary"]!!),
                        LayoutParams(activity.dp(18), activity.dp(18)))
                }
                mergeIntoA11yNode(if (sub.isNotBlank()) "$title，$sub" else title)
                setOnClickListener { openEntry(entry) }
            }
            return row
        }
    }

    private fun openEntry(entry: Entry) {
        if (entry.isDir) navigateTo(entry.file) else openFile(entry.file)
    }

    fun currentWorkspaceRoot(): File? = workspaceRoot

    fun setWorkspace(root: File) {
        val canonical = try { root.canonicalFile } catch (_: Exception) { null } ?: return
        if (!canonical.isDirectory || !canonical.canRead()) return
        workspaceRoot = canonical
        project = WorkspaceProject.open(canonical)
        WorkspaceProject.applyRuntimeSettings(canonical, prefs)
        currentDir = canonical
        recentWorkspaces = updateRecentWorkspaces(recentWorkspaces, canonical.absolutePath)
        prefs.edit()
            .putString("ide_workspace", canonical.absolutePath)
            .putString("ide_recent_workspaces", encodeRecentWorkspaces(recentWorkspaces))
            .apply()
        if (browserFilter.text?.isNotEmpty() == true) browserFilter.setText("")
        updateHeader()
        showBrowser()
        navigateTo(canonical)
    }

    fun openFile(file: File) { openFileAtLine(file, null) }

    private fun openFileAtLine(file: File, targetLine: Int?) {
        val canonical = try { file.canonicalFile } catch (_: Exception) { null } ?: return
        if (!canonical.isFile) return
        val workspace = workspaceRoot
        if (workspace == null || !canonical.toPath().startsWith(workspace.toPath())) {
            val parent = canonical.parentFile ?: return
            setWorkspace(parent)
            if (workspaceRoot == null) return
        }
        val key = canonical.path
        documents[key]?.let {
            bindDocument(it)
            applyInitialLine(it, targetLine)
            return
        }
        if (canonical.length() > TextDocumentSession.MAX_BYTES) {
            UuNotice.makeText(activity, activity.getString(R.string.ide_too_large), android.widget.Toast.LENGTH_LONG).show()
            return
        }
        if (loading) return
        loading = true
        val generation = listingGeneration
        showBrowserLoading(true)
        val fallbackEncoding = WorkspaceProject.findFor(canonical)?.config?.encoding
            ?: prefs.getString("text_encoding", "UTF-8") ?: "UTF-8"
        thread {
            val result = try {
                Result.success(TextDocumentSession.load(canonical, fallbackEncoding))
            } catch (e: Exception) {
                Result.failure(e)
            }
            activity.runFeatureOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                loading = false
                showBrowserLoading(false)
                if (generation != listingGeneration) return@runFeatureOnUiThread
                val session = result.getOrNull()
                if (session == null) {
                    val error = result.exceptionOrNull()
                    val reason = (error as? IdeDocumentException)?.reason ?: "OPEN_FAILED"
                    val failure = AppDiagnostics.begin("ide_open").fail(FailureCode.IO, reason, notifyUser = false)
                    val message = when (reason) {
                        "FILE_LIMIT" -> activity.getString(R.string.ide_too_large)
                        "NOT_TEXT" -> activity.getString(R.string.ide_not_text)
                        else -> activity.getString(R.string.ide_open_failed)
                    }
                    UuNotice.makeText(activity, "$message [${failure.logId}]", android.widget.Toast.LENGTH_LONG).show()
                    return@runFeatureOnUiThread
                }
                documents[key] = session
                bindDocument(session)
                applyInitialLine(session, targetLine)
            }
        }
    }

    private fun applyInitialLine(session: TextDocumentSession, line: Int?) {
        if (line == null) return
        val offset = session.lineStartOffset(line)
        editor.setSelection(offset.coerceIn(0, session.text.length))
        updateEditorStatus()
    }

    private fun showBrowserLoading(show: Boolean) {
        browserLoading.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun bindDocument(session: TextDocumentSession) {
        current = session
        currentKey = session.file.absolutePath
        suppressEditor = true
        editor.setText(session.text)
        editor.setSelection(0)
        suppressEditor = false
        val root = workspaceRoot
        filePathText.text = try {
            val relative = root?.let { session.file.relativeTo(it).path }.orEmpty()
            when {
                relative.isEmpty() || relative == session.file.name ->
                    root?.let { workspaceLabel(it) } ?: session.file.parent ?: ""
                else -> relative
            }
        } catch (_: Exception) { session.file.name }
        showEditor()
        updateEditorStatus()
    }

    private fun applySessionText(session: TextDocumentSession) {
        suppressEditor = true
        val selection = editor.selectionStart.coerceIn(0, session.text.length)
        editor.setText(session.text)
        editor.setSelection(selection.coerceIn(0, session.text.length))
        suppressEditor = false
        updateEditorStatus()
    }

    private fun showBrowser() {
        header.visibility = View.VISIBLE
        browserView.visibility = View.VISIBLE
        editorView.visibility = View.GONE
        editorView.resetMotion()
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            browserView.animate().cancel()
            browserView.alpha = 0f
            browserView.translationX = -activity.dp(12).toFloat()
            browserView.animate().alpha(1f).translationX(0f).setDuration(180L)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        } else {
            browserView.resetMotion()
        }
    }

    private fun showEditor() {
        // The editor bar already carries back/file/save; hiding the outer ModeHeaderBar
        // avoids two stacked back arrows and frees landscape height.
        header.visibility = View.GONE
        browserView.visibility = View.GONE
        browserView.resetMotion()
        editorView.visibility = View.VISIBLE
        editorActions.visibility = if (imeCompact) View.GONE else View.VISIBLE
        statusText.visibility = if (imeCompact) View.GONE else View.VISIBLE
        if (android.animation.ValueAnimator.areAnimatorsEnabled()) {
            editorView.animate().cancel()
            editorView.alpha = 0f
            editorView.translationX = activity.dp(18).toFloat()
            editorView.animate().alpha(1f).translationX(0f).setDuration(190L)
                .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
        } else {
            editorView.resetMotion()
        }
    }

    private fun returnToBrowser(): Boolean {
        showBrowser()
        currentDir?.let { navigateTo(it) }
        return true
    }

    private fun applyBrowserFilter() {
        val query = browserFilter.text?.toString().orEmpty()
        browserEntries = if (query.isBlank()) allEntries else allEntries.filter {
            !it.isParent && ideEntryNameMatches(it.file.name, query)
        }
        (fileList.adapter as? BaseAdapter)?.notifyDataSetChanged()
        val empty = browserEntries.isEmpty()
        emptyLabel.text = activity.getString(
            if (empty && allEntries.isNotEmpty() && query.isNotBlank()) R.string.ide_no_match_files else R.string.ide_empty
        )
        emptyView.visibility = if (empty) View.VISIBLE else View.GONE
    }

    private fun navigateTo(dir: File) {
        val root = workspaceRoot ?: return
        val target = try { dir.canonicalFile } catch (_: Exception) { return }
        if (!target.toPath().startsWith(root.toPath()) || !target.isDirectory) return
        val changedDir = currentDir != target
        currentDir = target
        if (changedDir && browserFilter.text?.isNotEmpty() == true) browserFilter.setText("")
        val relative = try { target.toRelativeString(root) } catch (_: Exception) { "" }
        pathText.text = workspaceLabel(root) + if (relative.isNotEmpty() && relative != ".") "/$relative" else ""
        val generation = ++listingGeneration
        thread {
            val entries = ArrayList<Entry>()
            if (target != root) target.parentFile?.takeIf {
                try { it.canonicalFile.toPath().startsWith(root.toPath()) } catch (_: Exception) { false }
            }?.let { entries.add(Entry(it, true, false, isParent = true)) }
            val listed = try {
                target.listFiles()?.sortedWith(compareBy<File>({ !it.isDirectory }, { it.name.lowercase() }))?.take(2000).orEmpty()
            } catch (_: Exception) { emptyList() }
            for (file in listed) {
                if (!file.isDirectory && !file.isFile) continue
                val dirty = documents[try { file.canonicalPath } catch (_: Exception) { file.absolutePath }]?.isDirty == true
                entries.add(Entry(file, file.isDirectory, dirty))
            }
            activity.runFeatureOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                if (generation != listingGeneration) return@runFeatureOnUiThread
                allEntries = entries
                applyBrowserFilter()
            }
        }
    }

    private fun updateHeader() {
        val root = workspaceRoot
        val prefix = if (project != null) activity.getString(R.string.ide_project_workspace) + " · " else ""
        pathCaption.text = if (project != null) activity.getString(R.string.ide_project_workspace_with_artifacts)
            else activity.getString(R.string.ide_workspace)
        header.titleView.text = activity.getString(R.string.ide_title)
        header.setSubtitle(root?.let { prefix + workspaceLabel(it) + " · " + it.absolutePath }
            ?: activity.getString(R.string.ide_no_workspace))
    }

    private fun updateEditorStatus() {
        val session = current ?: return
        val start = editor.selectionStart.coerceAtLeast(0)
        val (line, column) = session.lineColumn(start)
        val state = if (session.isDirty) activity.getString(R.string.ide_dirty) else activity.getString(R.string.ide_clean)
        val encoding = encodingLabel(session.outputEncoding)
        statusText.text = activity.getString(R.string.ide_status, encoding, line, column, state)
        fileNameText.text = session.file.name + if (session.isDirty) " *" else ""
        encodingButton.text = encoding
        undoButton.isEnabled = session.history.canUndo()
        redoButton.isEnabled = session.history.canRedo()
    }

    private fun showWorkspaceSearch() {
        val root = workspaceRoot ?: return
        val queryField = UuTextField(activity).apply {
            setSingleLine(true)
            setHint(R.string.ide_workspace_search_hint)
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        val searchButton = UuButton(activity).apply {
            actionStyle = ActionStyle.SECONDARY
            setText(R.string.ide_workspace_search)
        }
        val status = textView(activity, "", 11f, C["secondary"]!!)
        val results = LinearLayout(activity).apply { orientation = VERTICAL }
        val listHeight = activity.dp((resources.configuration.screenHeightDp * 0.42f).toInt().coerceIn(160, 320))
        val scroll = UuScrollView(activity).apply {
            addView(results, LayoutParams(MATCH, WRAP))
        }
        val body = LinearLayout(activity).apply {
            orientation = VERTICAL
            setPadding(activity.dp(12), activity.dp(8), activity.dp(12), activity.dp(8))
            addView(LinearLayout(activity).apply {
                orientation = HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(queryField, LayoutParams(0, WRAP, 1f))
                addView(searchButton, LayoutParams(WRAP, WRAP).apply { marginStart = activity.dp(6) })
            }, LayoutParams(MATCH, WRAP))
            addView(status, LayoutParams(MATCH, WRAP).apply { topMargin = activity.dp(8); bottomMargin = activity.dp(4) })
            addView(scroll, LayoutParams(MATCH, listHeight))
        }
        val dialog = UuDialogBuilder(activity)
            .setTitle(R.string.ide_workspace_search_title)
            .setView(body)
            .setNegativeButton(R.string.action_close, null)
            .create()
        var generation = 0
        fun runSearch() {
            val query = queryField.text?.toString().orEmpty().trim()
            if (query.isEmpty()) {
                status.setText(R.string.ide_workspace_search_hint)
                return
            }
            val gen = ++generation
            val step = AppDiagnostics.begin("ide_workspace_search")
            status.setText(R.string.ide_workspace_search_status)
            results.removeAllViews()
            searchButton.isEnabled = false
            thread {
                val hits = try { searchIdeWorkspace(root, query, maxHits = 100) } catch (_: Exception) { null }
                if (hits == null) step.fail(FailureCode.IO, "IDE_SEARCH_FAILED", notifyUser = false)
                else {
                    step.note("hits=${hits.size}")
                    step.success()
                }
                activity.runFeatureOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                    if (gen != generation || !dialog.isShowing) return@runFeatureOnUiThread
                    searchButton.isEnabled = true
                    if (hits == null) {
                        status.setText(R.string.ide_workspace_search_failed)
                        return@runFeatureOnUiThread
                    }
                    status.text = if (hits.isEmpty()) activity.getString(R.string.ide_workspace_search_empty)
                        else activity.getString(R.string.ide_workspace_search_found, hits.size)
                    for (hit in hits) {
                        val file = File(hit.path)
                        val relative = try { file.relativeTo(root).path } catch (_: Exception) { file.name }
                        val row = LinearLayout(activity).apply {
                            orientation = VERTICAL
                            setPadding(activity.dp(10), activity.dp(8), activity.dp(10), activity.dp(8))
                            background = ripple(activity, C["ripple"]!!)
                            isClickable = true
                            isFocusable = true
                            addView(primaryText(activity, "$relative:${hit.line}", 12f, bold = true).apply {
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                            })
                            addView(textView(activity, hit.text, 11f, C["secondary"]!!).apply {
                                maxLines = 2
                                ellipsize = android.text.TextUtils.TruncateAt.END
                            })
                            setOnClickListener {
                                dialog.dismiss()
                                openFileAtLine(file, hit.line)
                            }
                        }
                        results.addView(row, LayoutParams(MATCH, WRAP))
                    }
                }
            }
        }
        searchButton.setOnClickListener { runSearch() }
        queryField.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH || actionId == EditorInfo.IME_ACTION_DONE) {
                runSearch()
                true
            } else false
        }
        dialog.setOnDismissListener { generation++ }
        dialog.show()
        dialog.keepTabsTappable()
        queryField.requestFocus()
    }

    private fun showWorkspaceChooser() {
        val currentPath = workspaceRoot?.absolutePath
        val recent = recentWorkspaces.filter { it != currentPath && File(it).isDirectory }
        val canInit = workspaceRoot != null && project == null
        if (recent.isEmpty() && !canInit) { chooseWorkspace(); return }
        val labels = ArrayList<String>().apply {
            addAll(recent)
            add(activity.getString(R.string.ide_other_workspace))
            if (canInit) add(activity.getString(R.string.ide_project_init))
        }
        UuDialogBuilder(activity)
            .setTitle(R.string.ide_choose_workspace)
            .setItems(labels.toTypedArray()) { _, which ->
                when {
                    which < recent.size -> setWorkspace(File(recent[which]))
                    which == recent.size -> chooseWorkspace()
                    else -> initializeProject()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show().also { it.keepTabsTappable() }
    }

    private fun initializeProject() {
        val root = workspaceRoot ?: return
        val step = AppDiagnostics.begin("ide_project_init")
        try {
            val initialized = WorkspaceProject.initialize(root)
            step.success()
            project = initialized
            WorkspaceProject.applyRuntimeSettings(initialized.root, prefs)
            updateHeader()
            UuNotice.makeText(activity, activity.getString(R.string.ide_project_created), android.widget.Toast.LENGTH_SHORT).show()
        } catch (failure: Exception) {
            step.fail(FailureCode.IO, "IDE_PROJECT_INIT_FAILED", notifyUser = false)
            UuNotice.makeText(activity, activity.getString(R.string.ide_project_failed), android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun chooseWorkspace() {
        val start = workspaceRoot ?: android.os.Environment.getExternalStorageDirectory()
        showFolderPickerDialog(activity, start, allowFiles = false) { picked -> setWorkspace(picked) }
    }

    private fun createNewFile() {
        val dir = currentDir ?: return
        val input = UuTextField(activity).apply {
            setSingleLine(true)
            setHint(R.string.ide_new_file_hint)
        }
        val dialog = UuDialogBuilder(activity)
            .setTitle(R.string.ide_new_file_title)
            .setView(input)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.ide_new_file_create, null)
            .create()
        dialog.setOnShowListener {
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val name = validIdeNewFileName(input.text?.toString().orEmpty())
                if (name == null) {
                    UuNotice.makeText(activity, activity.getString(R.string.ide_new_file_invalid), android.widget.Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val target = File(dir, name)
                if (target.exists()) {
                    UuNotice.makeText(activity, activity.getString(R.string.ide_new_file_exists), android.widget.Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val canonicalDir = try { dir.canonicalFile } catch (_: Exception) { return@setOnClickListener }
                val canonicalTarget = try { target.canonicalFile } catch (_: Exception) { return@setOnClickListener }
                if (canonicalTarget.parentFile != canonicalDir) {
                    UuNotice.makeText(activity, activity.getString(R.string.ide_new_file_invalid), android.widget.Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                val step = AppDiagnostics.begin("ide_new_file")
                try {
                    if (!target.createNewFile()) {
                        step.fail(FailureCode.INVALID_RESULT, "IDE_FILE_EXISTS", notifyUser = false)
                        UuNotice.makeText(activity, activity.getString(R.string.ide_new_file_exists), android.widget.Toast.LENGTH_SHORT).show()
                        return@setOnClickListener
                    }
                    step.success()
                    dialog.dismiss()
                    if (browserFilter.text?.isNotEmpty() == true) browserFilter.setText("")
                    navigateTo(dir)
                    openFile(target)
                    UuNotice.makeText(activity, activity.getString(R.string.ide_new_file_created, name), android.widget.Toast.LENGTH_SHORT).show()
                } catch (failure: Exception) {
                    step.fail(FailureCode.IO, "IDE_NEW_FILE_FAILED", notifyUser = false)
                    AppDiagnostics.failure("ide_new_file", failure)
                    UuNotice.makeText(activity, activity.getString(R.string.ide_new_file_failed), android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
        dialog.show()
        dialog.keepTabsTappable()
    }

    private fun showEncodingPicker() {
        val session = current ?: return
        val codes = TEXT_ENCODINGS.toList()
        val labels = codes.map { encodingChoiceLabel(it) }.toTypedArray()
        val selected = codes.indexOf(session.outputEncoding).coerceAtLeast(0)
        UuDialogBuilder(activity).setTitle(R.string.settings_text_encoding)
            .setSingleChoiceItems(labels, selected) { dialog, which ->
                dialog.dismiss()
                val active = current
                if (active === session) {
                    session.outputEncoding = codes[which]
                    updateEditorStatus()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show().also { it.keepTabsTappable() }
    }

    private fun findNext() {
        val session = current ?: return
        val query = findQuery.text?.toString().orEmpty()
        if (query.isEmpty()) return
        val from = editor.selectionEnd.coerceAtLeast(0)
        var at = session.text.indexOf(query, from)
        if (at < 0) at = session.text.indexOf(query)
        if (at < 0) {
            UuNotice.makeText(activity, activity.getString(R.string.ide_no_match), android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        editor.requestFocus()
        editor.setSelection(at, at + query.length)
        updateEditorStatus()
    }

    private fun replaceAll() {
        val session = current ?: return
        val query = findQuery.text?.toString().orEmpty()
        if (query.isEmpty()) return
        val replacement = replaceText.text?.toString().orEmpty()
        val count = session.replaceAll(query, replacement)
        if (count == 0) {
            UuNotice.makeText(activity, activity.getString(R.string.ide_no_match), android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        applySessionText(session)
        UuNotice.makeText(activity, activity.getString(R.string.ide_replaced, count), android.widget.Toast.LENGTH_SHORT).show()
    }

    private fun jumpToLine() {
        val session = current ?: return
        val input = UuTextField(activity).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setHint(R.string.ide_jump_line_hint)
            setText("1")
            selectAll()
        }
        UuDialogBuilder(activity)
            .setTitle(R.string.ide_jump_line)
            .setView(input)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val active = current ?: return@setPositiveButton
                val line = input.text?.toString()?.toIntOrNull() ?: return@setPositiveButton
                val offset = session.lineStartOffset(line)
                editor.requestFocus()
                editor.setSelection(offset.coerceIn(0, active.text.length))
                updateEditorStatus()
            }
            .show().also { it.keepTabsTappable() }
    }

    private fun saveCurrent(copy: Boolean) {
        val session = current ?: return
        val step = AppDiagnostics.begin(if (copy) "ide_save_copy" else "ide_save")
        try {
            val bytes = session.encode()
            if (copy) {
                val parent = session.file.parentFile ?: throw IllegalStateException("No parent directory")
                val output = uniqueFile(parent, lineEditCopyName(session.file))
                writeOutputAtomically(output, replaceExisting = false) { staged -> staged.writeBytes(bytes); true }
                step.success()
                UuNotice.makeText(activity, activity.getString(R.string.ide_saved_copy, output.name), android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            if (!session.sourceUnchanged()) {
                val failure = step.fail(FailureCode.INVALID_RESULT, "STALE_SOURCE", notifyUser = false)
                UuNotice.makeText(activity, activity.getString(R.string.ide_stale_source), android.widget.Toast.LENGTH_LONG, failure.logId).show()
                return
            }
            writeOutputAtomically(session.file) { staged -> staged.writeBytes(bytes); true }
            session.markSaved(bytes)
            step.success()
            updateEditorStatus()
            UuNotice.makeText(activity, activity.getString(R.string.msg_saved), android.widget.Toast.LENGTH_SHORT).show()
        } catch (_: CharacterCodingException) {
            step.fail(FailureCode.INVALID_RESULT, "UNMAPPABLE_TEXT", notifyUser = false)
            UuNotice.makeText(activity, activity.getString(R.string.line_edit_unmappable), android.widget.Toast.LENGTH_LONG).show()
        } catch (failure: Exception) {
            step.fail(FailureCode.IO, "IDE_SAVE_FAILED", notifyUser = false)
            AppDiagnostics.failure("ide_save", failure)
            UuNotice.makeText(activity, activity.getString(R.string.ide_save_failed), android.widget.Toast.LENGTH_LONG).show()
        }
    }

    /** Back from editor returns to the workspace browser; back from browser exits the mode. */
    fun handleBack(): Boolean {
        if (editorView.visibility == View.VISIBLE) {
            returnToBrowser()
            return true
        }
        return false
    }
}
