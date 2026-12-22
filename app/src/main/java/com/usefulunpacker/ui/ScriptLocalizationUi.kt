package com.usefulunpacker

import android.app.AlertDialog
import android.graphics.Color
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.graphics.drawable.toDrawable
import androidx.core.widget.doAfterTextChanged
import com.usefulunpacker.scripttext.ScriptCompileReport
import com.usefulunpacker.scripttext.ScriptExtractLimits
import com.usefulunpacker.scripttext.ScriptExtraction
import com.usefulunpacker.scripttext.ScriptProfile
import com.usefulunpacker.scripttext.ScriptProfileStore
import com.usefulunpacker.scripttext.ScriptTemplateFormat
import com.usefulunpacker.scripttext.ScriptTextKind
import com.usefulunpacker.scripttext.ScriptTextPipeline
import com.usefulunpacker.scripttext.ScriptTextPiece
import com.usefulunpacker.scripttext.ScriptTranslations
import com.usefulunpacker.scripttext.ScriptWorkspaceSupport
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

/** Entry point for the profile-driven generic script localization center. */
internal fun MainActivity.showScriptLocalizationCenter(initialRoot: File? = null) {
    val fallback = activeTab.currentDir.takeIf { it.isDirectory }
        ?: android.os.Environment.getExternalStorageDirectory()
    val root = initialRoot?.takeIf { it.isDirectory } ?: fallback
    ScriptLocalizationDialog(this, root).show()
}

/**
 * One tab-owned dialog for the complete local loop:
 * profile management → extraction → template/translation edit → preflight → output copy.
 * The generic pipeline stays in scripttext; this surface never rewrites the source folder.
 */
private class ScriptLocalizationDialog(
    private val activity: MainActivity,
    initialRoot: File,
) {
    private var root: File = initialRoot
    private var project: WorkspaceProject? = null
    private var profileRoot: File = initialRoot
    private var profiles: List<Pair<ScriptProfile, Boolean>> = emptyList()
    private var profileId: String = "plain-text"
    private var extraction: ScriptExtraction? = null
    private var extractionRoot: File? = null
    private var format: ScriptTemplateFormat = ScriptTemplateFormat.DICT
    private var translations: ScriptTranslations? = null
    private var translationsText: String = ""
    private var translationsLabel: String = ""
    private var copyUnchanged: Boolean = false
    private var outputDir: File = initialRoot
    private var busy: Boolean = false
    private var closed: Boolean = false
    private var lastChainId: String = ""

    private val pad = UuMetrics.px(activity, R.dimen.space_lg)
    private val status = TextView(activity).apply {
        UuMetrics.text(this)
        setTextColor(activity.getColor(R.color.text_secondary))
        setPadding(pad / 2, pad / 2, pad / 2, pad / 2)
        text = activity.getString(R.string.script_center_intro)
    }
    private val progress = UuProgressBar(activity).apply {
        visibility = View.GONE
    }
    private val statusRow = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        setPadding(pad / 2, 0, pad / 2, 0)
        addView(progress, LinearLayout.LayoutParams(activity.dp(18), activity.dp(18)).apply {
            marginEnd = activity.dp(10)
        })
        addView(status, LinearLayout.LayoutParams(0, WRAP, 1f))
    }
    private val body = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad / 2, pad, pad)
    }
    private val rootView = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(statusRow, LinearLayout.LayoutParams(MATCH, WRAP))
        addView(UuScrollView(activity).apply { addView(body) }, LinearLayout.LayoutParams(MATCH, 0, 1f))
    }
    private lateinit var dialog: AlertDialog

    fun show() {
        refreshWorkspaceAndProfiles()
        outputDir = ScriptWorkspaceSupport.defaultOutputDir(root, profileId, project)
        dialog = UuDialogBuilder(activity, keepChainOpen = false)
            .setTitle(R.string.script_center_title)
            .setView(rootView)
            .setNegativeButton(R.string.action_close, null)
            .create()
        dialog.setOnDismissListener { closed = true }
        render()
        dialog.belowTabs(swipeAreaDp = 110f, fillViewport = true, also = { closed = true })
        dialog.show()
    }

    private fun refreshWorkspaceAndProfiles(preferredId: String? = null) {
        project = ScriptWorkspaceSupport.projectFor(root, activity.activeTab.currentDir)
        profileRoot = project?.root ?: root
        profiles = ScriptProfileStore.list(profileRoot)
        val ids = profiles.map { it.first.id }
        profileId = preferredId?.takeIf { it in ids }
            ?: profileId.takeIf { it in ids }
            ?: "plain-text".takeIf { it in ids }
            ?: profiles.firstOrNull()?.first?.id
            ?: "plain-text"
    }

    private fun selectedProfile(): ScriptProfile {
        val base = profiles.firstOrNull { it.first.id == profileId }?.first
            ?: ScriptProfileStore.load(profileRoot, profileId)
        return ScriptWorkspaceSupport.adaptEncoding(base, project)
    }

    private fun selectedWorkspaceProfile(): Boolean = ScriptProfileStore.isWorkspaceProfile(profileRoot, profileId)

    private fun resetExtraction() {
        extraction = null
        extractionRoot = null
        translations = null
        translationsText = ""
        translationsLabel = ""
    }

    private fun setBusy(value: Boolean, message: CharSequence? = null) {
        busy = value
        progress.visibility = if (value) View.VISIBLE else View.GONE
        if (message != null) status.text = message
    }

    private fun render() {
        if (closed) return
        body.removeAllViews()
        val projectNow = project

        body.addView(UuActionRow(activity).apply {
            bind(
                activity.getString(R.string.script_center_source, root.name.ifEmpty { root.absolutePath }),
                root.absolutePath,
                navigation = true,
                onClick = if (busy) null else ({ chooseSourceFolder() }),
            )
        })
        body.addView(textView(activity,
            if (projectNow != null) {
                activity.getString(R.string.script_center_workspace_on, projectNow.name, projectNow.config.encoding,
                    projectNow.dictionaryPairs(1024).size)
            } else {
                activity.getString(R.string.script_center_workspace_off)
            },
            12f, C["secondary"]!!).apply {
            setPadding(pad / 2, pad / 3, pad / 2, pad / 2)
        })

        val profile = selectedProfile()
        val extensionText = profile.extensions.joinToString(", ").ifEmpty { "*" }
        val encodingNote = if (!profile.sourceEncodingExplicit || !profile.targetEncodingExplicit) {
            "\n" + activity.getString(R.string.script_center_workspace_encoding_note)
        } else ""
        body.addView(UuActionRow(activity).apply {
            bind(
                activity.getString(R.string.script_center_profile, profile.name),
                profile.id,
                navigation = true,
                onClick = if (busy) null else ({ chooseProfile() }),
            )
        })
        body.addView(textView(activity,
            activity.getString(R.string.script_center_profile_detail, profile.adapter, profile.driver.wire,
                extensionText, profile.sourceEncoding, profile.targetEncoding, profile.rules.size) + encodingNote,
            11.5f, C["tertiary"]!!).apply {
            setPadding(pad / 2, 0, pad / 2, pad / 2)
            setLineSpacing(0f, 1.1f)
        })
        body.addView(UuActionRow(activity).apply {
            bind(activity.getString(R.string.script_center_profile_manage), navigation = true,
                onClick = if (busy) null else ({ editProfile(profile) }))
        })
        if (selectedWorkspaceProfile()) {
            body.addView(UuActionRow(activity).apply {
                bind(activity.getString(R.string.script_center_profile_delete), navigation = true,
                    onClick = if (busy) null else ({ deleteProfile(profile) }))
            })
        }

        body.addView(UuButton(activity).apply {
            actionStyle = ActionStyle.PRIMARY
            setText(R.string.script_center_extract)
            isEnabled = !busy
            setOnClickListener { startExtract() }
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            topMargin = activity.dp(8)
        })

        val ex = extraction
        if (ex == null || extractionRoot != root) {
            body.addView(textView(activity, activity.getString(R.string.script_center_no_extraction), 12f, C["secondary"]!!).apply {
                setPadding(pad / 2, pad, pad / 2, 0)
            })
            return
        }

        val truncated = if (ex.report.truncated) activity.getString(R.string.script_center_extract_truncated) else ""
        body.addView(textView(activity,
            activity.getString(R.string.script_center_extract_summary, ex.report.filesScanned,
                ex.report.pieces.size, ex.report.items.size, ex.report.skipped, truncated),
            12.5f, C["primary"]!!).apply {
            setPadding(pad / 2, pad, pad / 2, 0)
            setLineSpacing(0f, 1.1f)
        })
        if (ex.report.notes.isNotEmpty()) {
            body.addView(textView(activity, ex.report.notes.joinToString(" · "), 11f, C["tertiary"]!!).apply {
                setPadding(pad / 2, pad / 4, pad / 2, 0)
                maxLines = 3
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
        }
        body.addView(UuActionRow(activity).apply {
            bind(activity.getString(R.string.script_center_view_pieces, ex.report.pieces.size),
                activity.getString(R.string.script_center_view_pieces_hint), navigation = true,
                onClick = { showPieces(ex) })
        })
        body.addView(UuActionRow(activity).apply {
            bind(activity.getString(R.string.script_center_template_format, formatLabel(format)), navigation = true,
                onClick = if (busy) null else ({ chooseFormat() }))
        })
        body.addView(UuActionRow(activity).apply {
            bind(activity.getString(R.string.script_center_edit_translations), translationsSummary(), navigation = true,
                onClick = if (busy) null else ({ editTranslations(ex) }))
        })
        body.addView(UuActionRow(activity).apply {
            bind(activity.getString(R.string.script_center_load_translations), navigation = true,
                onClick = if (busy) null else ({ chooseTranslationsFile() }))
        })
        body.addView(UuActionRow(activity).apply {
            bind(activity.getString(R.string.script_center_output, outputDir.absolutePath), navigation = true,
                onClick = if (busy) null else ({ editOutputDir() }))
        })
        body.addView(UuActionRow(activity).apply {
            bind(
                activity.getString(R.string.script_center_changed_only),
                activity.getString(if (copyUnchanged) R.string.script_center_scope_all else R.string.script_center_scope_changed_only),
                navigation = true,
                onClick = if (busy) null else ({
                    copyUnchanged = !copyUnchanged
                    render()
                }),
            )
        })
        if (outputDir.isDirectory) {
            body.addView(UuActionRow(activity).apply {
                bind(activity.getString(R.string.script_center_open_output), navigation = true, onClick = {
                    dialog.dismiss()
                    activity.enterBrowserAt(activity.activeTab, outputDir)
                })
            })
        }
        if (lastChainId.isNotEmpty()) {
            body.addView(textView(activity, activity.getString(R.string.line_edit_chain, lastChainId), 11f, C["tertiary"]!!).apply {
                setPadding(pad / 2, pad / 2, pad / 2, 0)
            })
        }
        body.addView(UuButton(activity).apply {
            actionStyle = ActionStyle.PRIMARY
            setText(R.string.script_center_preflight)
            isEnabled = !busy && translations != null
            setOnClickListener { startPreflight() }
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            topMargin = activity.dp(10)
        })
        if (translations == null) {
            body.addView(textView(activity, activity.getString(R.string.script_center_translations_empty), 11.5f, C["secondary"]!!).apply {
                setPadding(pad / 2, pad / 4, pad / 2, 0)
            })
        }
    }

    private fun formatLabel(format: ScriptTemplateFormat): String = activity.getString(when (format) {
        ScriptTemplateFormat.DICT -> R.string.script_center_format_dict
        ScriptTemplateFormat.ITEMS -> R.string.script_center_format_items
        ScriptTemplateFormat.CSV -> R.string.script_center_format_csv
        ScriptTemplateFormat.TSV -> R.string.script_center_format_tsv
    })

    private fun translationsSummary(): String {
        val current = translations ?: return activity.getString(R.string.script_center_translations_none)
        val count = when (current) {
            is ScriptTranslations.Dictionary -> current.map.size
            is ScriptTranslations.Items -> current.items.size
        }
        val label = translationsLabel.ifEmpty { activity.getString(R.string.script_center_translations_pasted) }
        return activity.getString(R.string.script_center_translations_ready, label, count)
    }

    private fun chooseSourceFolder() {
        if (busy) return
        showFolderPicker(activity, root, allowFiles = false) { picked ->
            if (closed || !picked.isDirectory) return@showFolderPicker
            root = try { picked.canonicalFile } catch (_: Exception) { picked }
            refreshWorkspaceAndProfiles()
            resetExtraction()
            lastChainId = ""
            outputDir = ScriptWorkspaceSupport.defaultOutputDir(root, profileId, project)
            status.text = activity.getString(R.string.script_center_intro)
            render()
        }
    }

    private fun chooseProfile() {
        if (busy || profiles.isEmpty()) return
        val labels = profiles.map { (profile, builtin) ->
            val tag = activity.getString(if (builtin) R.string.script_profile_builtin_tag else R.string.script_profile_workspace_tag)
            "${profile.name} (${profile.id}) · $tag"
        }.toTypedArray()
        val selected = profiles.indexOfFirst { it.first.id == profileId }.coerceAtLeast(0)
        val picker = UuDialogBuilder(activity, keepChainOpen = false)
            .setTitle(R.string.script_center_profile_pick)
            .setSingleChoiceItems(labels, selected) { picked, index ->
                picked.dismiss()
                if (index in profiles.indices) {
                    profileId = profiles[index].first.id
                    resetExtraction()
                    lastChainId = ""
                    outputDir = ScriptWorkspaceSupport.defaultOutputDir(root, profileId, project)
                    render()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        picker.show()
        picker.keepTabsTappable()
    }

    private fun editProfile(profile: ScriptProfile) {
        if (busy) return
        val input = UuTextField(activity).apply {
            setSingleLine(false)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 8
            maxLines = 16
            filters = arrayOf(InputFilter.LengthFilter(128 * 1024))
        }
        input.setText(try {
            ScriptProfileStore.rawJson(profileRoot, profileId)
        } catch (_: Exception) {
            profile.toJson().toString(2)
        })
        val sub = UuDialogBuilder(activity, keepChainOpen = false)
            .setTitle(R.string.script_center_profile_edit_title)
            .setMessage(R.string.script_center_profile_edit_hint)
            .setView(UuScrollView(activity).apply { addView(input) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm, null)
            .create()
        sub.setOnShowListener {
            sub.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val saved = try {
                    ScriptProfileStore.save(profileRoot, input.text?.toString().orEmpty())
                } catch (e: Exception) {
                    input.error = e.message ?: e.javaClass.simpleName
                    null
                }
                if (saved != null) {
                    sub.dismiss()
                    refreshWorkspaceAndProfiles(saved.id)
                    resetExtraction()
                    lastChainId = ""
                    outputDir = ScriptWorkspaceSupport.defaultOutputDir(root, profileId, project)
                    activity.toast(activity.getString(R.string.script_center_profile_saved, saved.id))
                    render()
                }
            }
        }
        sub.show()
        sub.keepTabsTappable()
    }

    private fun deleteProfile(profile: ScriptProfile) {
        if (busy) return
        val confirm = UuDialogBuilder(activity, keepChainOpen = false)
            .setTitle(R.string.script_center_profile_delete)
            .setMessage(activity.getString(R.string.script_center_profile_delete_confirm, profile.id))
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm) { _, _ ->
                val removed = try { ScriptProfileStore.deleteWorkspace(profileRoot, profile.id) } catch (_: Exception) { false }
                if (removed) {
                    refreshWorkspaceAndProfiles()
                    resetExtraction()
                    lastChainId = ""
                    outputDir = ScriptWorkspaceSupport.defaultOutputDir(root, profileId, project)
                    activity.toast(activity.getString(R.string.script_center_profile_deleted, profile.id))
                    render()
                } else {
                    activity.failureNotice(activity.getString(R.string.script_center_failed, "DELETE_PROFILE_FAILED"))
                }
            }
            .create()
        confirm.show()
        confirm.keepTabsTappable()
    }

    private fun startExtract() {
        if (busy || closed) return
        val source = root
        val profile = selectedProfile()
        val projectSnapshot = project
        val cancelled = AtomicBoolean(false)
        setBusy(true, activity.getString(R.string.script_center_extracting, profile.name))
        render()
        featureThread(trace = null) {
            var result: ScriptExtraction? = null
            var failure: String? = null
            var chainId = ""
            try {
                WorkspaceContext.with(projectSnapshot?.root) {
                    val scope = AppDiagnostics.enterIntent("script_localize_extract", newChain = true)
                    chainId = scope.trace.id
                    try {
                        val step = AppDiagnostics.begin("script_extract")
                        try {
                            val extracted = ScriptTextPipeline.extract(source, profile, ScriptExtractLimits()) {
                                cancelled.get() || AppDiagnostics.isCancellationRequested()
                            }
                            step.note("profile=${extracted.report.profileId} files=${extracted.report.filesScanned} " +
                                "pieces=${extracted.report.pieces.size} items=${extracted.report.items.size} truncated=${extracted.report.truncated}")
                            step.success()
                            result = extracted
                        } catch (e: CancellationException) {
                            step.cancelled()
                            throw e
                        } catch (e: Exception) {
                            step.fail(if (e is McpInputException) FailureCode.INVALID_RESULT else FailureCode.IO,
                                "Script extraction failed: ${e.message ?: e.javaClass.simpleName}", e, notifyUser = false)
                            failure = e.message ?: e.javaClass.simpleName
                        }
                    } finally {
                        AppDiagnostics.leaveIntent(scope)
                    }
                }
            } catch (_: CancellationException) {
                cancelled.set(true)
            }
            activity.runFeatureOnUiThread {
                if (activity.isFinishing || activity.isDestroyed || closed) return@runFeatureOnUiThread
                setBusy(false)
                val extracted = result
                if (extracted != null && !cancelled.get()) {
                    extraction = extracted
                    extractionRoot = source
                    translations = null
                    translationsText = ""
                    translationsLabel = ""
                    lastChainId = chainId
                    outputDir = ScriptWorkspaceSupport.defaultOutputDir(source, profile.id, projectSnapshot)
                    status.text = activity.getString(R.string.script_center_extract_done, chainId)
                    render()
                } else {
                    status.text = if (cancelled.get()) activity.getString(R.string.script_center_cancelled)
                    else activity.getString(R.string.script_center_failed, failure ?: "EXTRACT_FAILED")
                    render()
                }
            }
        }
    }

    private fun showPieces(ex: ScriptExtraction) {
        val list = ListView(activity).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            divider = Color.TRANSPARENT.toDrawable()
            dividerHeight = UuMetrics.px(activity, R.dimen.space_xs)
            visibility = View.GONE
        }
        val empty = TextView(activity).apply {
            UuMetrics.text(this)
            gravity = Gravity.CENTER
            setText(R.string.script_center_piece_empty)
            visibility = View.GONE
        }
        val search = UuTextField(activity).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setHint(R.string.script_center_piece_search)
        }
        val summary = TextView(activity).apply {
            UuMetrics.text(this)
            text = activity.getString(R.string.script_center_pieces_summary, ex.report.pieces.size, ex.report.items.size)
        }
        val margin = UuMetrics.px(activity, R.dimen.space_lg)
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(margin, 0, margin, 0)
            addView(summary)
            addView(search, LinearLayout.LayoutParams(MATCH, WRAP).apply {
                topMargin = UuMetrics.px(activity, R.dimen.space_sm)
            })
            addView(list, LinearLayout.LayoutParams(MATCH, 0, 1f))
            addView(empty, LinearLayout.LayoutParams(MATCH, 0, 1f))
        }
        val piecesDialog = UuDialogBuilder(activity, keepChainOpen = false)
            .setTitle(R.string.script_center_pieces_title)
            .setView(content)
            .setNegativeButton(R.string.action_close, null)
            .create()
        var shown: List<ScriptTextPiece> = ex.report.pieces
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = shown.size
            override fun getItem(position: Int): ScriptTextPiece = shown[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val piece = shown[position]
                val location = if (piece.line > 0) "${piece.path}:${piece.line}" else piece.path
                val label = buildString {
                    append(location)
                    piece.speaker?.let { append(" · ").append(visibleAgentText(it)) }
                    append(" · ").append(kindLabel(piece.kind))
                    append(" · ").append(visibleAgentText(piece.text.lineSequence().firstOrNull().orEmpty()))
                }
                return (convertView as? UuChoiceCell ?: UuChoiceCell(parent.context)).apply {
                    bind(label, listMode = true) { showPieceDetail(piece) }
                }
            }
        }
        list.adapter = adapter
        list.emptyView = empty
        fun applyFilter(query: String) {
            val needle = query.trim()
            shown = if (needle.isEmpty()) ex.report.pieces else ex.report.pieces.filter { piece ->
                piece.text.contains(needle, ignoreCase = true) ||
                    piece.path.contains(needle, ignoreCase = true) ||
                    piece.speaker?.contains(needle, ignoreCase = true) == true ||
                    piece.locator?.contains(needle, ignoreCase = true) == true
            }
            adapter.notifyDataSetChanged()
            if (shown.isEmpty()) {
                empty.setText(if (ex.report.pieces.isEmpty()) R.string.script_center_piece_empty else R.string.script_center_piece_no_match)
                empty.visibility = View.VISIBLE
                list.visibility = View.GONE
            } else {
                empty.visibility = View.GONE
                list.visibility = View.VISIBLE
            }
        }
        search.doAfterTextChanged { applyFilter(it?.toString().orEmpty()) }
        applyFilter("")
        piecesDialog.belowTabs(fillViewport = true, swipeAreaDp = 110f)
        piecesDialog.show()
    }

    private fun showPieceDetail(piece: ScriptTextPiece) {
        val location = if (piece.line > 0) "${piece.path}:${piece.line}" else piece.path + (piece.locator?.let { " · $it" }.orEmpty())
        val message = buildString {
            append(location)
            piece.speaker?.let { append('\n').append(activity.getString(R.string.engine_text_speaker, visibleAgentText(it))) }
            append('\n').append(kindLabel(piece.kind))
            append("\n\n").append(visibleAgentText(piece.text, keepNewlines = true))
        }
        val detail = UuDialogBuilder(activity, keepChainOpen = false)
            .setTitle(R.string.script_center_piece_detail_title)
            .setMessage(message)
            .setNegativeButton(R.string.action_close, null)
            .setNeutralButton(R.string.engine_text_copy) { _, _ ->
                copyToClipboard(activity, piece.text)
                activity.toast(activity.getString(R.string.engine_text_copied))
            }
            .create()
        detail.show()
        detail.keepTabsTappable()
    }

    private fun kindLabel(kind: ScriptTextKind): String = activity.getString(when (kind) {
        ScriptTextKind.DIALOGUE -> R.string.engine_text_kind_dialogue
        ScriptTextKind.NAME -> R.string.engine_text_kind_name
        ScriptTextKind.CHOICE -> R.string.engine_text_kind_choice
        ScriptTextKind.UNFINISH -> R.string.script_center_kind_unfinish
    })

    private fun chooseFormat() {
        if (busy) return
        val formats = ScriptTemplateFormat.entries.toTypedArray()
        val labels = formats.map { formatLabel(it) }.toTypedArray()
        val selected = formats.indexOf(format).coerceAtLeast(0)
        val picker = UuDialogBuilder(activity, keepChainOpen = false)
            .setTitle(R.string.script_center_format_title)
            .setSingleChoiceItems(labels, selected) { picked, index ->
                picked.dismiss()
                if (index in formats.indices) {
                    format = formats[index]
                    translations = null
                    translationsText = ""
                    translationsLabel = ""
                    render()
                }
            }
            .setNegativeButton(R.string.action_cancel, null)
            .create()
        picker.show()
        picker.keepTabsTappable()
    }

    private fun editTranslations(ex: ScriptExtraction) {
        if (busy) return
        val initial = if (translationsText.isNotBlank()) translationsText
        else ScriptWorkspaceSupport.templateText(ex, format, project)
        val input = UuTextField(activity).apply {
            setSingleLine(false)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 10
            maxLines = 24
            filters = arrayOf(InputFilter.LengthFilter(ScriptTranslations.MAX_BYTES))
        }
        input.setText(initial)
        val sub = UuDialogBuilder(activity, keepChainOpen = false)
            .setTitle(R.string.script_center_translations_title)
            .setMessage(R.string.script_center_translations_hint)
            .setView(UuScrollView(activity).apply { addView(input) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm, null)
            .create()
        sub.setOnShowListener {
            sub.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val text = input.text?.toString().orEmpty()
                val parsed = try {
                    ScriptTranslations.parse(text)
                } catch (e: Exception) {
                    input.error = e.message ?: e.javaClass.simpleName
                    null
                }
                if (parsed != null) {
                    translations = parsed
                    translationsText = text
                    translationsLabel = activity.getString(R.string.script_center_translations_pasted)
                    sub.dismiss()
                    render()
                }
            }
        }
        sub.show()
        sub.keepTabsTappable()
    }

    private fun chooseTranslationsFile() {
        if (busy) return
        showFolderPicker(activity, root, allowFiles = true) { picked ->
            if (closed || !picked.isFile) return@showFolderPicker
            if (picked.length() > ScriptTranslations.MAX_BYTES) {
                activity.failureNotice(activity.getString(R.string.script_center_translations_too_large))
                return@showFolderPicker
            }
            featureThread(trace = null) {
                var parsed: ScriptTranslations? = null
                var text = ""
                var error: String? = null
                try {
                    text = picked.readText(Charsets.UTF_8)
                    parsed = ScriptTranslations.parse(text)
                } catch (e: Exception) {
                    error = e.message ?: e.javaClass.simpleName
                }
                activity.runFeatureOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed || closed) return@runFeatureOnUiThread
                    val loaded = parsed
                    if (loaded != null) {
                        translations = loaded
                        translationsText = text
                        translationsLabel = picked.name
                        render()
                        activity.toast(activity.getString(R.string.script_center_translations_loaded, picked.name))
                    } else {
                        activity.failureNotice(activity.getString(R.string.script_center_failed, error ?: "TRANSLATIONS_INVALID"))
                    }
                }
            }
        }
    }

    private fun editOutputDir() {
        if (busy) return
        val input = UuTextField(activity).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setText(outputDir.absolutePath)
        }
        val sub = UuDialogBuilder(activity, keepChainOpen = false)
            .setTitle(R.string.script_center_output_title)
            .setMessage(R.string.script_center_output_hint)
            .setView(UuScrollView(activity).apply { addView(input) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_confirm, null)
            .create()
        sub.setOnShowListener {
            sub.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val candidate = try {
                    ScriptWorkspaceSupport.resolveOutputPath(root, input.text?.toString().orEmpty())
                } catch (e: Exception) {
                    input.error = e.message ?: e.javaClass.simpleName
                    null
                }
                if (candidate != null) {
                    outputDir = candidate
                    sub.dismiss()
                    render()
                }
            }
        }
        sub.show()
        sub.keepTabsTappable()
    }

    private fun startPreflight() {
        if (busy || closed) return
        val ex = extraction ?: return
        val trans = translations
        if (trans == null) {
            activity.toast(activity.getString(R.string.script_center_translations_empty))
            return
        }
        val out = outputDir
        val projectSnapshot = project
        val copyUnchangedSnapshot = copyUnchanged
        val cancelled = AtomicBoolean(false)
        setBusy(true, activity.getString(R.string.script_center_preflighting))
        render()
        featureThread(trace = null) {
            var report: ScriptCompileReport? = null
            var failure: String? = null
            try {
                WorkspaceContext.with(projectSnapshot?.root) {
                    val scope = AppDiagnostics.enterIntent("script_localize_preflight", newChain = true)
                    try {
                        val step = AppDiagnostics.begin("script_preflight")
                        try {
                            val result = ScriptTextPipeline.preflight(ex, trans, out, copyUnchanged = copyUnchangedSnapshot, isCancelled = {
                                cancelled.get() || AppDiagnostics.isCancellationRequested()
                            })
                            step.note("profile=${result.profileId} planned=${result.filesPlanned} changedFiles=${result.changedFiles} " +
                                "changed=${result.changedPieces} empty=${result.emptyTranslationPieces} errors=${result.errors.size} " +
                                "changedOnly=${!copyUnchangedSnapshot}")
                            if (result.errors.isEmpty()) step.success()
                            else step.fail(FailureCode.INVALID_RESULT, "Script preflight reported ${result.errors.size} error(s)", notifyUser = false)
                            report = result
                        } catch (e: CancellationException) {
                            step.cancelled()
                            throw e
                        } catch (e: Exception) {
                            step.fail(if (e is McpInputException) FailureCode.INVALID_RESULT else FailureCode.IO,
                                "Script preflight failed: ${e.message ?: e.javaClass.simpleName}", e, notifyUser = false)
                            failure = e.message ?: e.javaClass.simpleName
                        }
                    } finally {
                        AppDiagnostics.leaveIntent(scope)
                    }
                }
            } catch (_: CancellationException) {
                cancelled.set(true)
            }
            activity.runFeatureOnUiThread {
                if (activity.isFinishing || activity.isDestroyed || closed) return@runFeatureOnUiThread
                setBusy(false)
                val result = report
                if (result != null) {
                    status.text = activity.getString(R.string.script_center_preflight_done)
                    render()
                    showPreflightDialog(result, ex, trans, out, projectSnapshot, copyUnchangedSnapshot)
                } else if (cancelled.get()) {
                    status.text = activity.getString(R.string.script_center_cancelled)
                    render()
                } else {
                    status.text = activity.getString(R.string.script_center_failed, failure ?: "PREFLIGHT_FAILED")
                    render()
                    activity.failureNotice(activity.getString(R.string.script_center_failed, failure ?: "PREFLIGHT_FAILED"))
                }
            }
        }
    }

    private fun showPreflightDialog(
        report: ScriptCompileReport,
        ex: ScriptExtraction,
        trans: ScriptTranslations,
        out: File,
        projectSnapshot: WorkspaceProject?,
        copyUnchangedSnapshot: Boolean,
    ) {
        val content = TextView(activity).apply {
            UuMetrics.text(this)
            setTextIsSelectable(true)
            text = buildPreflightText(report)
        }
        val preflight = UuDialogBuilder(activity, keepChainOpen = false)
            .setTitle(R.string.script_center_preflight_title)
            .setView(UuScrollView(activity).apply { addView(content) })
            .setNegativeButton(R.string.action_close, null)
            .setPositiveButton(R.string.script_center_write_copy, null)
            .create()
        var writing = false
        preflight.setOnShowListener {
            preflight.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                if (writing || report.errors.isNotEmpty()) return@setOnClickListener
                writing = true
                val positive = preflight.getButton(AlertDialog.BUTTON_POSITIVE)
                val negative = preflight.getButton(AlertDialog.BUTTON_NEGATIVE)
                positive.isEnabled = false
                negative.isEnabled = false
                content.text = StringBuilder(content.text).append("\n\n")
                    .append(activity.getString(R.string.script_center_writing)).toString()
                val cancelled = AtomicBoolean(false)
                featureThread(trace = null) {
                    var compiled: ScriptCompileReport? = null
                    var failure: String? = null
                    var chainId = ""
                    WorkspaceContext.with(projectSnapshot?.root) {
                        val scope = AppDiagnostics.enterIntent("script_localize_compile", newChain = true)
                        chainId = scope.trace.id
                        try {
                            val step = AppDiagnostics.begin("script_compile")
                            try {
                                val result = ScriptTextPipeline.compile(ex, trans, out, copyUnchanged = copyUnchangedSnapshot, isCancelled = {
                                    cancelled.get() || AppDiagnostics.isCancellationRequested()
                                })
                                step.note("profile=${result.profileId} planned=${result.filesPlanned} written=${result.filesWritten} " +
                                    "changed=${result.changedPieces} empty=${result.emptyTranslationPieces} errors=${result.errors.size}")
                                if (result.errors.isEmpty()) {
                                    ScriptWorkspaceSupport.publishOutputs(scope.trace, out, result.outputs)
                                    step.success()
                                } else {
                                    step.fail(FailureCode.PARTIAL_FAILURE, "Script compile reported ${result.errors.size} error(s)", notifyUser = false)
                                }
                                compiled = result
                            } catch (e: CancellationException) {
                                step.cancelled()
                                throw e
                            } catch (e: Exception) {
                                step.fail(if (e is McpInputException) FailureCode.INVALID_RESULT else FailureCode.IO,
                                    "Script compile failed: ${e.message ?: e.javaClass.simpleName}", e, notifyUser = false)
                                failure = e.message ?: e.javaClass.simpleName
                            }
                        } finally {
                            AppDiagnostics.leaveIntent(scope)
                        }
                    }
                    activity.runFeatureOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                        writing = false
                        if (!preflight.isShowing) return@runFeatureOnUiThread
                        negative.isEnabled = true
                        val result = compiled
                        if (result != null) {
                            lastChainId = chainId
                            if (result.errors.isEmpty()) {
                                val success = activity.getString(R.string.script_center_written, result.filesWritten, out.absolutePath) +
                                    "\n" + activity.getString(R.string.line_edit_chain, chainId)
                                content.text = StringBuilder(content.text).append("\n\n").append(success).toString()
                                status.text = activity.getString(R.string.script_center_written, result.filesWritten, out.absolutePath)
                                activity.toast(activity.getString(R.string.script_center_written, result.filesWritten, out.absolutePath))
                            } else {
                                val failed = activity.getString(R.string.script_center_write_failed,
                                    result.errors.firstOrNull() ?: "COMPILE_FAILED")
                                content.text = StringBuilder(content.text).append("\n\n").append(failed).toString()
                                activity.failureNotice(failed)
                            }
                            if (!closed) render()
                        } else {
                            val failed = activity.getString(R.string.script_center_write_failed, failure ?: "COMPILE_FAILED")
                            content.text = StringBuilder(content.text).append("\n\n").append(failed).toString()
                            activity.failureNotice(failed)
                        }
                    }
                }
            }
        }
        preflight.show()
        preflight.keepTabsTappable()
        if (report.errors.isNotEmpty()) {
            preflight.getButton(AlertDialog.BUTTON_POSITIVE).isEnabled = false
        }
    }

    private fun buildPreflightText(report: ScriptCompileReport): String = buildString {
        append(activity.getString(R.string.script_center_preflight_summary, report.profileId, report.filesPlanned,
            report.changedFiles, report.changedPieces, report.unchangedPieces, report.emptyTranslationPieces,
            report.errors.size))
        append("\n").append(activity.getString(if (report.copyUnchanged) {
            R.string.script_center_scope_all
        } else {
            R.string.script_center_scope_changed_only
        }))
        if (report.diffs.isNotEmpty()) {
            append("\n\n").append(activity.getString(R.string.script_center_preflight_diffs, report.diffs.size))
            for (diff in report.diffs.take(60)) {
                val where = diff.locator?.takeIf { it.isNotEmpty() }
                    ?: if (diff.line > 0) "${diff.path}:${diff.line}" else diff.path
                append("\n• ").append(visibleAgentText(where)).append(": ")
                    .append(visibleAgentText(diff.original, keepNewlines = true))
                    .append(" → ").append(visibleAgentText(diff.translated, keepNewlines = true))
            }
            if (report.diffs.size > 60) append("\n…")
        }
        if (report.errors.isNotEmpty()) {
            append("\n\n").append(activity.getString(R.string.script_center_preflight_errors))
            for (error in report.errors.take(40)) append("\n• ").append(visibleAgentText(error))
            if (report.errors.size > 40) append("\n…")
        }
        if (report.outputs.isNotEmpty()) {
            append("\n\n").append(activity.getString(R.string.script_center_preflight_outputs))
            for (path in report.outputs.take(40)) append("\n• ").append(visibleAgentText(path))
            if (report.outputs.size > 40) append("\n…")
        }
        if (report.notes.isNotEmpty()) {
            append("\n\n").append(activity.getString(R.string.script_center_preflight_notes))
            for (note in report.notes.take(20)) append("\n• ").append(visibleAgentText(note))
        }
    }
}
