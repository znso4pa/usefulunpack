package com.usefulunpacker

import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import com.usefulunpacker.featureThread as thread

/**
 * Translation mode landing surface. The existing translation workbench and its
 * session/lease machinery are reused unchanged; this view provides a polished
 * dedicated entry with recent sessions, source picking and engine extraction.
 */
internal class TranslationModeView(private val activity: MainActivity) : LinearLayout(activity) {
    private data class Recent(val id: String, val title: String, val subtitle: String)

    private val rows = LinearLayout(activity).apply { orientation = VERTICAL }
    private val recentCount = TextView(activity).apply {
        setTextColor(C["tertiary"]!!)
        textSize = 11f
        maxLines = 1
    }
    private val progress = UuProgressBar(activity)
    private val stateText = TextView(activity).apply {
        setTextColor(C["secondary"]!!)
        textSize = 12f
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        setText(R.string.translation_mode_loading)
    }
    private val stateRow = LinearLayout(activity).apply {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(activity.dp(4), activity.dp(8), activity.dp(4), activity.dp(8))
        addView(progress, LinearLayout.LayoutParams(activity.dp(18), activity.dp(18)).apply {
            marginEnd = activity.dp(10)
        })
        addView(stateText, LinearLayout.LayoutParams(0, WRAP, 1f))
    }
    private val emptyCard = LinearLayout(activity).apply {
        orientation = VERTICAL
        gravity = Gravity.CENTER
        setPadding(activity.dp(20), activity.dp(26), activity.dp(20), activity.dp(26))
        background = roundedBg(activity.dp(16), C["surface_dim"]!!, activity.dp(1), C["hairline"]!!)
        addView(iconView(activity, R.drawable.ic_translate, activity.dp(24), withAlpha(C["tertiary"]!!, 0x88)))
        addView(textView(activity, activity.getString(R.string.translation_mode_empty), 12f, C["tertiary"]!!).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = activity.dp(10) }
        })
        visibility = GONE
    }
    private var generation = 0
    private val projectStatus = TextView(activity).apply {
        setTextColor(C["secondary"]!!)
        textSize = 11f
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(C["surface_dark"]!!)
        addView(ModeHeaderBar(activity, R.string.translation_mode_title, iconRes = R.drawable.ic_translate),
            LinearLayout.LayoutParams(MATCH, WRAP))

        val content = LinearLayout(activity).apply {
            orientation = VERTICAL
            setPadding(activity.dp(16), activity.dp(14), activity.dp(16), activity.dp(24))
        }

        // ── Hero card: start or continue ───────────────────────────
        val accent = C["warning"]!!
        val hero = LinearLayout(activity).apply {
            orientation = VERTICAL
            setPadding(activity.dp(16), activity.dp(16), activity.dp(16), activity.dp(16))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(C["mode_translation_start"]!!, C["surface_dim"]!!),
            ).apply {
                cornerRadius = activity.dp(20).toFloat()
                setStroke(activity.dp(1), withAlpha(accent, 0x38))
            }
        }
        val heroTop = LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(iconView(activity, R.drawable.ic_translate, activity.dp(20), accent).apply {
                background = roundedBg(activity.dp(12), withAlpha(accent, 0x28))
                layoutParams = LinearLayout.LayoutParams(activity.dp(40), activity.dp(40))
            })
            addView(primaryText(activity, activity.getString(R.string.translation_mode_hero_title), 16.5f, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = activity.dp(12) }
                maxLines = 2
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        hero.addView(heroTop, LinearLayout.LayoutParams(MATCH, WRAP))
        hero.addView(textView(activity, activity.getString(R.string.translation_mode_intro), 12f, C["secondary"]!!).apply {
            setLineSpacing(0f, 1.15f)
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = activity.dp(12) }
        })
        hero.addView(projectStatus, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = activity.dp(8) })
        hero.addView(UuButton(activity).apply {
            actionStyle = ActionStyle.PRIMARY
            setText(R.string.translation_mode_pick_file)
            setOnClickListener { pickSourceFile() }
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = activity.dp(16) })
        hero.addView(UuButton(activity).apply {
            actionStyle = ActionStyle.SECONDARY
            setText(R.string.translation_mode_engine_scan)
            setOnClickListener { pickEngineFolder() }
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = activity.dp(8) })
        hero.addView(UuButton(activity).apply {
            actionStyle = ActionStyle.SECONDARY
            setText(R.string.translation_mode_script_center)
            setOnClickListener { activity.showScriptLocalizationCenter(startDir()) }
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = activity.dp(8) })
        content.addView(hero, LinearLayout.LayoutParams(MATCH, WRAP))

        // ── Recent sessions ────────────────────────────────────────
        content.addView(LinearLayout(activity).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(activity.dp(2), activity.dp(20), activity.dp(2), activity.dp(8))
            addView(textView(activity, activity.getString(R.string.translation_mode_recent), 12f, C["tertiary"]!!).apply {
                letterSpacing = 0.1f
                layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
            })
            addView(recentCount, LinearLayout.LayoutParams(WRAP, WRAP))
        }, LinearLayout.LayoutParams(MATCH, WRAP))
        content.addView(stateRow, LinearLayout.LayoutParams(MATCH, WRAP))
        content.addView(emptyCard, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            setMargins(0, activity.dp(6), 0, 0)
        })
        content.addView(rows, LinearLayout.LayoutParams(MATCH, WRAP))

        addView(UuScrollView(activity).apply {
            addView(content, LayoutParams(MATCH, WRAP))
        }, LinearLayout.LayoutParams(MATCH, 0, 1f))
    }

    fun onShown() {
        reload()
    }

    private fun startDir(): File {
        val dir = activity.activeTab.currentDir
        return if (dir.isDirectory) dir else android.os.Environment.getExternalStorageDirectory()
    }

    private fun pickSourceFile() {
        showFolderPickerDialog(activity, startDir(), allowFiles = true) { picked ->
            if (!picked.isFile) return@showFolderPickerDialog
            if (!translationSourceEligible(picked)) {
                val failure = AppDiagnostics.begin("translation_open").fail(
                    FailureCode.INVALID_RESULT, "CHOOSE_SHARED_SUBDIRECTORY", notifyUser = false)
                UuNotice.makeText(activity,
                    activity.getString(R.string.translation_failed, "CHOOSE_SHARED_SUBDIRECTORY", failure.logId),
                    android.widget.Toast.LENGTH_LONG).show()
                return@showFolderPickerDialog
            }
            if (picked.length() > TextDocumentSession.MAX_BYTES) {
                val failure = AppDiagnostics.begin("translation_open").fail(
                    FailureCode.INVALID_RESULT, "FILE_LIMIT", notifyUser = false)
                UuNotice.makeText(activity,
                    activity.getString(R.string.translation_failed, "FILE_LIMIT", failure.logId),
                    android.widget.Toast.LENGTH_LONG).show()
                return@showFolderPickerDialog
            }
            thread {
                val encoding = try {
                    detectBestEncoding(picked.readBytes())
                        ?: WorkspaceProject.effectiveEncodingFor(picked, activity.prefs)
                } catch (_: Exception) { null }
                activity.runFeatureOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                    if (encoding == null) {
                        val failure = AppDiagnostics.begin("translation_open").fail(
                            FailureCode.IO, "SOURCE_READ_FAILED", notifyUser = false)
                        UuNotice.makeText(activity,
                            activity.getString(R.string.translation_failed, "SOURCE_READ_FAILED", failure.logId),
                            android.widget.Toast.LENGTH_LONG).show()
                        return@runFeatureOnUiThread
                    }
                    activity.showTranslationAgent(picked, encoding, 0)
                }
            }
        }
    }

    private fun pickEngineFolder() {
        showFolderPickerDialog(activity, startDir(), allowFiles = false) { picked ->
            activity.showEngineTextExtraction(picked)
        }
    }

    private fun showLoading() {
        progress.visibility = View.VISIBLE
        stateText.setTextColor(C["secondary"]!!)
        stateText.setText(R.string.translation_mode_loading)
        stateRow.visibility = View.VISIBLE
    }

    private fun reload() {
        val gen = ++generation
        val workspaceDir = startDir()
        val project = WorkspaceProject.open(workspaceDir) ?: WorkspaceProject.findFor(workspaceDir)
        projectStatus.text = if (project != null) {
            WorkspaceProject.applyRuntimeSettings(project.root, activity.prefs)
            activity.getString(R.string.translation_mode_project_status, project.name, project.artifactsDir.absolutePath)
        } else {
            activity.getString(R.string.translation_mode_project_none)
        }
        showLoading()
        emptyCard.visibility = GONE
        recentCount.text = ""
        rows.removeAllViews()
        thread {
            val store = AgentSessionStore(File(activity.noBackupFilesDir, "agent-sessions"))
            val loaded = try {
                store.list().filter { it.translation }.take(50).map { session ->
                    val title = session.title.ifBlank { session.id }
                    val workspace = session.workspace?.let { File(it) }.let { parent ->
                        if (parent == null) "" else parent.name.ifEmpty { parent.absolutePath }
                    }
                    Recent(session.id, title, workspace)
                }
            } catch (_: Exception) { null }
            activity.runFeatureOnUiThread {
                if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                if (gen != generation) return@runFeatureOnUiThread
                if (loaded == null) {
                    val failure = AppDiagnostics.begin("translation_sessions").fail(
                        FailureCode.IO, "LIST_FAILED", notifyUser = false)
                    progress.visibility = View.GONE
                    stateText.setTextColor(C["error"]!!)
                    stateText.text = activity.getString(R.string.translation_mode_load_failed) + " [" + failure.logId + "]"
                    stateRow.visibility = View.VISIBLE
                    return@runFeatureOnUiThread
                }
                stateRow.visibility = View.GONE
                emptyCard.visibility = if (loaded.isEmpty()) View.VISIBLE else GONE
                recentCount.text = if (loaded.isEmpty()) "" else loaded.size.toString()
                val accent = C["accent"]!!
                loaded.forEachIndexed { index, session ->
                    val card = LinearLayout(activity).apply {
                        orientation = HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        minimumHeight = activity.dp(64)
                        setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10))
                        background = roundedBg(activity.dp(16), C["surface_dim"]!!, activity.dp(1), C["hairline"]!!)
                        foreground = ripple(activity, C["ripple"]!!)
                        isClickable = true
                        isFocusable = true
                        addView(iconView(activity, R.drawable.ic_translate, activity.dp(17), accent).apply {
                            background = roundedBg(activity.dp(10), withAlpha(accent, 0x26))
                            layoutParams = LinearLayout.LayoutParams(activity.dp(34), activity.dp(34))
                        })
                        val names = LinearLayout(activity).apply {
                            orientation = VERTICAL
                            setPadding(activity.dp(11), 0, activity.dp(8), 0)
                        }
                        names.addView(primaryText(activity, session.title, 13.5f, bold = true).apply {
                            maxLines = 1
                            ellipsize = android.text.TextUtils.TruncateAt.END
                        })
                        if (session.subtitle.isNotBlank()) {
                            names.addView(textView(activity, session.subtitle, 10.5f, C["tertiary"]!!).apply {
                                maxLines = 1
                                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
                            })
                        }
                        addView(names, LinearLayout.LayoutParams(0, WRAP, 1f))
                        addView(iconView(activity, R.drawable.ic_chevron_right, activity.dp(14), C["tertiary"]!!),
                            LinearLayout.LayoutParams(activity.dp(18), activity.dp(18)))
                        mergeIntoA11yNode(if (session.subtitle.isNotBlank()) "${session.title}，${session.subtitle}" else session.title)
                        setOnClickListener { activity.openTranslationSessionFromMode(session.id) }
                    }
                    card.attachPressScale(0.985f)
                    rows.addView(card, LinearLayout.LayoutParams(MATCH, WRAP).apply {
                        topMargin = activity.dp(8)
                    })
                    card.playRiseIn(activity.dp(8), delayMs = index.coerceAtMost(6) * 28L, duration = 190L)
                }
            }
        }
    }
}

/** Open a saved translation session from the translation mode landing. */
internal fun MainActivity.openTranslationSessionFromMode(sessionId: String) {
    if (focusTranslationWorkbench(sessionId)) {
        modeHost.hideMode()
        return
    }
    if (!hasRoomForTranslationWorkbench()) return
    val store = AgentSessionStore(File(noBackupFilesDir, "agent-sessions"))
    val scope = AppDiagnostics.enterIntent("translation_open", newChain = true)
    try {
        thread {
            val editor = Any()
            var ownsDraft = false
            var draftBusy = false
            var opened: AgentSession? = null
            var openedTranslation: TranslationDraft? = null
            var error: AppFailure? = null
            try {
                val candidate = store.open(sessionId)
                if (!candidate.translation) {
                    throw TranslationProblem("NOT_TRANSLATION")
                }
                if (TranslationEditors.claim(candidate.id, editor)) {
                    ownsDraft = true
                    opened = store.open(candidate.id)
                    openedTranslation = store.openTranslation(opened)
                } else {
                    draftBusy = true
                }
            } catch (e: Exception) {
                val reason = (e as? TranslationProblem)?.reason ?: e.javaClass.simpleName
                error = AppDiagnostics.begin("translation_open").fail(
                    FailureCode.INVALID_RESULT, reason, notifyUser = false)
            }
            val releaseEditor = { if (ownsDraft) TranslationEditors.release(sessionId, editor) }
            runFeatureOnUiThread(onUnavailable = releaseEditor) {
                try {
                    if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                    val loaded = opened
                    val draft = openedTranslation
                    when {
                        draftBusy -> UuNotice.failure(this, getString(R.string.translation_busy),
                            android.widget.Toast.LENGTH_LONG).show()
                        error != null || loaded == null || draft == null -> {
                            val failure = error ?: AppDiagnostics.begin("translation_open").fail(
                                FailureCode.INVALID_RESULT, "MISSING_DRAFT", notifyUser = false)
                            UuNotice.makeText(this,
                                getString(R.string.translation_failed, failure.detail, failure.logId),
                                android.widget.Toast.LENGTH_LONG).show()
                        }
                        !hasRoomForTranslationWorkbench() -> Unit
                        else -> {
                            openTranslationWorkbench(draft, restoredSession = loaded,
                                editorOwner = editor, selectNew = true)
                            ownsDraft = false
                        }
                    }
                } finally {
                    releaseEditor()
                }
            }
        }
    } finally {
        AppDiagnostics.leaveIntent(scope)
    }
}
