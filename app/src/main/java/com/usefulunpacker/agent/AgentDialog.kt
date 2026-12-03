package com.usefulunpacker

import android.app.AlertDialog
import android.content.Context
import android.graphics.Rect
import android.os.Environment
import android.text.InputFilter
import android.text.InputType
import android.view.View
import android.view.WindowManager
import android.view.KeyEvent
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import java.io.File
import java.util.concurrent.CancellationException
import java.util.concurrent.CompletableFuture
import org.json.JSONObject

private const val PREF_AGENT_BASE_URL = "agent_base_url"
private const val PREF_AGENT_MODEL = "agent_model"
private const val PREF_AGENT_OUTPUT_TOKENS = "agent_output_tokens"
private const val PREF_AGENT_STREAMING = "agent_streaming"
private const val MAX_PROMPT_CHARS = 4096

private data class AgentDraft(val text: String, val unsavedSession: AgentSession?)

internal fun MainActivity.showAgent(initialTranslation: TranslationDraft? = null, openingTabId: Int = activeTab.tabId) {
    val storage = Environment.getExternalStorageDirectory()
    val initialDir = currentDir
    val ownerTabId = openingTabId
    val store = AgentSessionStore(File(noBackupFilesDir, "agent-sessions"))
    val credentials = AgentCredentials(File(noBackupFilesDir, "agent-credentials"))
    fun newSession() = AgentSession(
        baseUrl = prefs.getString(PREF_AGENT_BASE_URL, "").orEmpty(),
        model = prefs.getString(PREF_AGENT_MODEL, "").orEmpty(),
        streaming = prefs.getBoolean(PREF_AGENT_STREAMING, false),
        maxOutputTokens = prefs.getInt(PREF_AGENT_OUTPUT_TOKENS, DEFAULT_AGENT_OUTPUT_TOKENS)
            .takeIf { it in AGENT_OUTPUT_TOKEN_RANGE } ?: DEFAULT_AGENT_OUTPUT_TOKENS,
    )
    var translation = initialTranslation
    var session = newSession().let { if (initialTranslation == null) it else it.copy(
        workspace = initialTranslation.source.parent, taskMode = AgentTaskMode.LOCALIZATION, translation = true)
        .withName(getString(R.string.translation_session, initialTranslation.source.name)) }
    var translationView: TranslationWorkspaceView? = null
    var persistTranslation: () -> Unit = {}
    var exportTranslation: () -> Unit = {}
    val translationOwner = Any()
    var claimedTranslation: String? = null
    var releaseTranslation: () -> Unit = {}
    val translationHost = FrameLayout(this).apply { isVisible = false }
    val drafts = mutableMapOf<String, AgentDraft>()
    var pendingReference: AgentReferenceDocument? = null
    var activeRequest: AgentRequest? = null
    var activeBatch: TranslationBatchRunner? = null
    var pendingBatch: TranslationBatchCommand? = null
    var openBatch: () -> Unit = {}
    var activeApproval: AlertDialog? = null
    val conversation = agentForm()
    val scroll = UuScrollView(this).apply {
        setBackgroundColor(context.getColor(R.color.bg_surface_dark))
        addView(conversation)
    }
    val sessionRow = UuActionRow(this)
    val sessionNameRow = UuActionRow(this)
    val workspaceRow = UuActionRow(this)
    val engineRow = UuActionRow(this)
    val modelRow = UuActionRow(this)
    val permissionRow = UuActionRow(this)
    val contextRow = UuActionRow(this)
    val documentsRow = UuActionRow(this)
    val tasksRow = UuActionRow(this).apply {
        bind(getString(R.string.task_center_title), navigation = true) { showTaskCenter() }
    }
    val referenceRow = UuActionRow(this).apply { isVisible = false; maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
    val labels = listOf(R.string.agent_perm_read, R.string.agent_perm_archive,
        R.string.agent_perm_edit, R.string.agent_perm_full).map(::getString)
    val status = TextView(this).apply {
        UuMetrics.text(this)
        setTextIsSelectable(true)
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }
    val prompt = agentField(R.string.agent_prompt, MAX_PROMPT_CHARS).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        imeOptions = imeOptions or EditorInfo.IME_FLAG_NO_EXTRACT_UI
        minLines = 1
        maxLines = 3
    }
    val send = UuButton(this).apply {
        actionStyle = ActionStyle.PRIMARY
        setText(R.string.agent_send)
    }
    val stop = UuButton(this).apply {
        actionStyle = ActionStyle.TEXT
        setText(R.string.action_cancel)
        visibility = View.GONE
    }
    val mode = UuButton(this).apply { actionStyle = ActionStyle.TEXT }
    val modeBar = UuActionBar(this).apply {
        addView(mode, LinearLayout.LayoutParams(0, WRAP, 1f))
        addView(referenceRow, LinearLayout.LayoutParams(0, WRAP, 1f))
    }
    val rows = listOf(sessionRow, sessionNameRow, workspaceRow, engineRow, modelRow, permissionRow, contextRow,
        documentsRow, referenceRow)
    sessionRow.maxLines = 2
    sessionRow.ellipsize = android.text.TextUtils.TruncateAt.END
    val details = agentSection(sessionNameRow, workspaceRow, engineRow, modelRow, permissionRow, contextRow, documentsRow, tasksRow)
        .apply { visibility = View.GONE }
    val settings = UuIconButton(this).apply {
        setImageResource(R.drawable.ic_settings)
        contentDescription = getString(R.string.agent_conversation_settings)
    }
    val close = UuButton(this).apply {
        actionStyle = ActionStyle.TEXT
        setText(R.string.action_close)
    }
    val workbench = UuButton(this).apply { actionStyle = ActionStyle.TEXT; setText(R.string.translation_tab); isVisible = initialTranslation != null }
    conversation.addView(details)
    conversation.addSpaced(TextView(this).apply {
        UuMetrics.text(this)
        setTextColor(context.getColor(R.color.text_secondary))
        setText(R.string.agent_data_notice)
    }, R.dimen.space_sm)
    val turnCards = mutableMapOf<Int, AgentTurnCard>()
    val messages = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    conversation.addView(messages)
    val conversationHeader = UuActionBar(this).apply {
        setBackgroundColor(context.getColor(R.color.bg_surface_raised))
        addView(sessionRow, LinearLayout.LayoutParams(0, WRAP, 1f))
        addView(settings, LinearLayout.LayoutParams(WRAP, WRAP))
        addView(workbench, LinearLayout.LayoutParams(WRAP, WRAP))
        addView(close, LinearLayout.LayoutParams(WRAP, WRAP))
    }
    lateinit var changeView: AgentChangesView
    val composer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    fun returnToConversation() {
        changeView.isVisible = false
        scroll.isVisible = true
        conversationHeader.isVisible = true
        translationHost.isVisible = false
        composer.isVisible = true; modeBar.isVisible = true
        workbench.setText(R.string.translation_tab)
    }
    changeView = AgentChangesView(this) {
        returnToConversation()
        composer.isVisible = true
    }.apply { isVisible = false }
    fun showFileChange(change: AgentFileChange) {
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(prompt.windowToken, 0)
        prompt.clearFocus()
        changeView.show(change)
        changeView.isVisible = true
        translationHost.isVisible = false
        scroll.isVisible = false
        conversationHeader.isVisible = false
        composer.isVisible = false
    }
    val panel = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        addView(conversationHeader)
        addView(FrameLayout(context).apply {
            addView(scroll, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(changeView, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(translationHost, FrameLayout.LayoutParams(MATCH, MATCH))
        }, LinearLayout.LayoutParams(MATCH, 0, 1f))
        addView(status)
        addView(composer.apply {
            val inset = UuMetrics.px(context, R.dimen.space_sm)
            setPadding(inset, 0, inset, inset)
            setBackgroundColor(context.getColor(R.color.bg_surface_raised))
            addView(modeBar)
            addView(UuActionBar(context).apply {
                addView(prompt, LinearLayout.LayoutParams(0, WRAP, 1f))
                addView(send, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(8) })
                addView(stop, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(8) })
            })
        })
    }
    val dialog = UuDialogBuilder(this).setView(panel).create()
    dialog.setOnKeyListener { _, key, event ->
        if (key == KeyEvent.KEYCODE_BACK && (changeView.isVisible || translationHost.isVisible)) {
            if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
                if (!translationHost.isVisible || translationView?.backToTable() != true) returnToConversation()
                composer.isVisible = !translationHost.isVisible
            }
            true
        } else false
    }
    status.setOnClickListener {
        UuDialogBuilder(this, keepChainOpen = false).setTitle(R.string.agent_title)
            .setMessage(status.text).setNegativeButton(R.string.action_close, null)
            .create().also {
                rootDialogToTab(it, ownerTabId)
                it.belowTabs(fitContent = true)
                it.show()
            }
    }
    panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
        if (isFinishing || isDestroyed) return@addOnLayoutChangeListener
        val keyboard = ViewCompat.getRootWindowInsets(panel)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        val compact = keyboard && panel.height < 6 * UuMetrics.px(this, R.dimen.touch_target)
        modeBar.isVisible = !compact && !translationHost.isVisible
        val lines = if (compact) 1 else 3
        if (prompt.maxLines != lines) prompt.maxLines = lines
    }
    close.setOnClickListener { dialog.dismiss() }

    fun showTranslation() {
        if (translationView == null) return
        scroll.isVisible = false; changeView.isVisible = false; translationHost.isVisible = true
        conversationHeader.isVisible = true; composer.isVisible = false; modeBar.isVisible = false
        (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.hideSoftInputFromWindow(prompt.windowToken, 0)
        prompt.clearFocus()
        workbench.setText(R.string.translation_chat)
    }
    workbench.setOnClickListener { if (translationHost.isVisible) returnToConversation() else showTranslation() }
    fun bindTranslation() {
        translationHost.removeAllViews()
        workbench.isVisible = translation != null
        if (translation != null && !TranslationEditors.claim(session.id, translationOwner)) {
            translationView = null
            status.setText(R.string.translation_busy); status.isVisible = true
            return
        }
        if (translation != null) claimedTranslation = session.id
        translationView = translation?.let { draft -> TranslationWorkspaceView(this, draft, { persistTranslation() }, {
            if (prompt.text.isNullOrBlank()) prompt.setText(getString(R.string.translation_prompt))
            send.performClick()
        }, { exportTranslation() }, {
            returnToConversation(); prompt.requestFocus()
            (getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)?.showSoftInput(prompt, InputMethodManager.SHOW_IMPLICIT)
        }, { stop.performClick() }, { openBatch() }, { activeBatch?.phase }).also { translationHost.addView(it, FrameLayout.LayoutParams(MATCH, MATCH)) } }
        if (translationView != null) showTranslation()
    }

    fun isOpen() = dialog.window?.decorView?.isAttachedToWindow == true

    fun showSettings(expanded: Boolean) {
        if (expanded && translationHost.isVisible) returnToConversation()
        details.visibility = if (expanded) View.VISIBLE else View.GONE
        settings.isSelected = expanded
        if (expanded) scroll.scrollTo(0, 0)
    }

    settings.setOnClickListener { showSettings(translationHost.isVisible || details.visibility != View.VISIBLE) }

    fun setReference(document: AgentReferenceDocument?) {
        pendingReference = document
        referenceRow.isVisible = document != null
        referenceRow.valueText = document?.title(this)
    }

    referenceRow.bind(getString(R.string.agent_document_remove), onClick = { setReference(null) })
    documentsRow.bind(getString(R.string.agent_documents), navigation = true, onClick = {
        showAgentDocumentPicker(ownerTabId) { document ->
            setReference(document)
            showSettings(false)
        }
    })

    var followPending = false
    var followReply: View? = null
    fun followLatest(reply: View? = null) {
        if (!scroll.isVisible) return
        if (reply != null) followReply = reply
        if (followPending) return
        followPending = true
        conversation.doOnLayout {
            val answer = followReply
            followReply = null
            followPending = false
            if (!scroll.isVisible) return@doOnLayout
            val bottom = (conversation.height - scroll.height).coerceAtLeast(0)
            val top = if (answer == null) bottom else {
                if (!answer.isAttachedToWindow) return@doOnLayout
                val bounds = Rect().also(answer::getDrawingRect)
                conversation.offsetDescendantRectToMyCoords(answer, bounds)
                bounds.top.coerceIn(0, bottom)
            }
            scroll.scrollTo(0, top)
        }
    }

    fun addTurn(question: String): AgentTurnCard =
        AgentTurnCard(this, question, ::showFileChange).also { messages.addSpaced(it.view, R.dimen.space_sm) }

    fun trimVisibleTurns() {
        if (messages.childCount > 24) {
            val expired = messages.getChildAt(0)
            turnCards.entries.removeAll { it.value.view === expired }
            messages.removeViewAt(0)
        }
    }

    fun showStatus(text: CharSequence) {
        status.text = text
        status.visibility = View.VISIBLE
    }

    fun recordStorageFailure(feature: String): AppFailure {
        val scope = AppDiagnostics.enterIntent(feature, newChain = true)
        try {
            return AppDiagnostics.begin("session_storage").fail(FailureCode.IO,
                "Agent session could not be saved, loaded or deleted", notifyUser = false)
        } finally {
            AppDiagnostics.leaveIntent(scope)
        }
    }

    fun storageFailure() = showStatus(getString(R.string.agent_storage_failed, recordStorageFailure(session.feature).logId))

    var pendingDraftSave: Runnable? = null
    fun flushTranslation(release: Boolean = false) {
        pendingDraftSave?.let(panel::removeCallbacks)
        pendingDraftSave = null
        val draft = translation ?: return
        val owner = session.id
        if (claimedTranslation != owner) return
        val snapshot = draft.snapshot()
        featureThread {
            try { store.saveTranslation(owner, snapshot) }
            catch (_: CancellationException) { AppDiagnostics.begin("translation_autosave").cancelled() }
            catch (_: Exception) {
                val failure = recordStorageFailure("agent_session_$owner")
                runFeatureOnUiThread {
                    if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                    if (isOpen() && session.id == owner) showStatus(getString(R.string.agent_storage_failed, failure.logId))
                    else UuNotice.failure(this, getString(R.string.agent_storage_failed, failure.logId), android.widget.Toast.LENGTH_LONG).show()
                }
            } finally { if (release) TranslationEditors.release(owner, translationOwner) }
        }
    }
    releaseTranslation = { flushTranslation(release = true); claimedTranslation = null }
    persistTranslation = {
        pendingDraftSave?.let(panel::removeCallbacks)
        pendingDraftSave = Runnable { flushTranslation() }.also { panel.postDelayed(it, 750) }
    }

    fun sessionTitle(item: AgentSession): String =
        item.title.ifBlank { getString(R.string.agent_new_session) }

    fun refreshRows() {
        sessionRow.valueText = sessionTitle(session)
        sessionNameRow.valueText = sessionTitle(session)
        workspaceRow.valueText = session.workspace
        modelRow.valueText = listOf(session.model, session.baseUrl).filter(String::isNotEmpty).joinToString("\n")
        permissionRow.valueText = labels[session.permission.ordinal]
        mode.setText(session.taskMode.labelId)
        mode.contentDescription = getString(R.string.agent_mode_current, getString(session.taskMode.labelId))
        contextRow.valueText = getString(if (session.context.isEmpty()) R.string.agent_context_empty else R.string.agent_context_set)
    }

    fun applySession(next: AgentSession) {
        if (next.id != session.id) { releaseTranslation(); setReference(null) }
        session = next
        refreshRows()
    }

    fun refreshChangeReceipts() {
        session.turns.forEachIndexed { index, exchange ->
            turnCards[index]?.setChanges(exchange.changes, exchange.changesIncomplete)
        }
    }
    fun loadSession(next: AgentSession, clearDraft: Boolean = true) {
        if (next.id != session.id) releaseTranslation()
        if (!next.translation) translation = null
        returnToConversation()
        composer.isVisible = true
        turnCards.clear()
        applySession(next)
        followReply = null
        messages.removeAllViews()
        for ((index, turn) in session.turns.withIndex().toList().takeLast(8)) {
            addTurn(turn.question).apply {
                turnCards[index] = this
                setChanges(turn.changes, turn.changesIncomplete)
                setAnswer(turn.answer)
                turn.activity.forEach { event ->
                    event.reasoning?.let(::appendReasoning)
                    event.stream?.let(::updateStream)
                    event.tool?.let(::updateTool)
                    event.usage?.let(::appendUsage)
                }
            }
        }
        followLatest()
        status.visibility = View.GONE
        if (clearDraft) prompt.text?.clear()
        bindTranslation()
    }

    fun switchSession(next: AgentSession, nextTranslation: TranslationDraft? = null) {
        if (next.id == session.id) {
            if (next.revision > session.revision) loadSession(next, clearDraft = false)
            return
        }
        val draft = prompt.text.toString()
        releaseTranslation()
        if (draft.isNotBlank()) {
            drafts[session.id] = AgentDraft(draft, session.takeIf { it.revision == 0L })
        }
        translation = nextTranslation
        loadSession(next)
        drafts.remove(next.id)?.let {
            prompt.setText(it.text)
            prompt.setSelection(prompt.length())
        }
    }

    fun setBusy(busy: Boolean, cancellable: Boolean = busy) {
        rows.forEach { it.isEnabled = !busy }
        mode.isEnabled = !busy
        prompt.isEnabled = !busy
        send.visibility = if (busy) View.GONE else View.VISIBLE
        stop.visibility = if (cancellable) View.VISIBLE else View.GONE
        stop.isEnabled = cancellable
        if (session.translation) { workspaceRow.isEnabled = false; engineRow.isEnabled = false; mode.isEnabled = false }
        translationView?.setGenerating(busy, cancellable)
    }

    fun saveSettings(
        next: AgentSession,
        saved: (AgentSession) -> Unit = {},
        failed: (AppFailure) -> Unit = {},
    ) {
        if (next.translation && claimedTranslation != session.id) { showStatus(getString(R.string.translation_busy)); return }
        val snapshot = if (next.translation) translation?.snapshot() else null
        setBusy(true, cancellable = false)
        featureThread {
            var failure: AppFailure? = null
            val updated = try { store.save(next, translation = snapshot) } catch (_: Exception) {
                failure = recordStorageFailure(next.feature)
                null
            }
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed || !isOpen()) return@runFeatureOnUiThread
                setBusy(false)
                if (updated != null) {
                    applySession(updated)
                    status.visibility = View.GONE
                    saved(updated)
                } else failure?.let {
                    showStatus(getString(R.string.agent_storage_failed, it.logId))
                    failed(it)
                }
            }
        }
    }

    fun renameSession() {
        val current = session
        val nameInput = agentField(R.string.agent_session_name, AGENT_SESSION_NAME_LIMIT, current.customName.orEmpty())
        val body = agentForm().apply { addView(nameInput) }
        val rename = UuDialogBuilder(this).setTitle(R.string.agent_session_rename)
            .setMessage(R.string.agent_session_name_hint)
            .setView(UuScrollView(this).apply { addView(body) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save, null)
            .show()
        rename.keepTabsTappable()
        val saveButton = rename.getButton(AlertDialog.BUTTON_POSITIVE)
        val cancelButton = rename.getButton(AlertDialog.BUTTON_NEGATIVE)
        saveButton.setOnClickListener {
            val renamed = current.withName(nameInput.text.toString())
            if (renamed.customName == current.customName) {
                rename.dismiss()
                return@setOnClickListener
            }
            nameInput.isEnabled = false
            saveButton.isEnabled = false
            cancelButton.isEnabled = false
            rename.setCancelable(false)
            saveSettings(renamed, saved = { rename.dismiss() }, failed = {
                if (rename.window?.decorView?.isAttachedToWindow == true) {
                    nameInput.isEnabled = true
                    nameInput.error = getString(R.string.agent_storage_failed, it.logId)
                    saveButton.isEnabled = true
                    cancelButton.isEnabled = true
                    rename.setCancelable(true)
                }
            })
        }
    }

    fun deleteSession() {
        val target = session
        if (TranslationEditors.heldByOther(target.id, translationOwner)) { showStatus(getString(R.string.translation_busy)); return }
        UuDialogBuilder(this).setTitle(R.string.agent_delete_session)
            .setMessage(R.string.agent_delete_session_detail)
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_delete) { _, _ ->
                setBusy(true, cancellable = false)
                featureThread {
                    val deleted = try {
                        store.delete(target) { AppDiagnostics.store?.deleteAgentSession(it) }
                        true
                    } catch (_: Exception) { false }
                    runFeatureOnUiThread {
                        if (isFinishing || isDestroyed || !isOpen()) return@runFeatureOnUiThread
                        setBusy(false)
                        if (deleted) {
                            drafts.remove(target.id)
                            loadSession(newSession())
                        } else storageFailure()
                    }
                }
            }.show().keepTabsTappable()
    }

    fun openSession(choice: AgentSessionSummary) {
        if (choice.id == session.id && choice.revision == session.revision) return
        drafts[choice.id]?.unsavedSession?.let { switchSession(it); return }
        setBusy(true, cancellable = false)
        showStatus(getString(R.string.agent_sessions_loading))
        featureThread {
            var openedTranslation: TranslationDraft? = null
            val opened = try { store.open(choice.id).also { openedTranslation = store.openTranslation(it) } } catch (_: Exception) { null }
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed || !isOpen()) return@runFeatureOnUiThread
                setBusy(false)
                if (opened == null) {
                    val failure = recordStorageFailure("agent_session_${choice.id}")
                    showStatus(getString(R.string.agent_storage_failed, failure.logId))
                } else {
                    status.visibility = View.GONE
                    switchSession(opened, openedTranslation)
                }
            }
        }
    }

    sessionRow.bind(getString(R.string.agent_sessions), navigation = true, onClick = {
        setBusy(true, cancellable = false)
        showStatus(getString(R.string.agent_sessions_loading))
        featureThread {
            val catalog = try { store.catalog() } catch (_: Exception) { null }
            runFeatureOnUiThread {
                if (isFinishing || isDestroyed || !isOpen()) return@runFeatureOnUiThread
                setBusy(false)
                if (catalog == null) {
                    storageFailure()
                    return@runFeatureOnUiThread
                }
                status.visibility = View.GONE
                val warning = catalog.unreadableCount.takeIf { it > 0 }?.let { count ->
                    getString(R.string.agent_sessions_partial, count, recordStorageFailure(session.feature).logId)
                }
                val available = (catalog.sessions + drafts.values.mapNotNull { it.unsavedSession?.summary } +
                    session.summary).distinctBy { it.id }.associateBy { it.id }
                val choices = available.values.map {
                    AgentSessionChoice(it.id, it.title.ifBlank { getString(R.string.agent_new_session) },
                        it.id == session.id, it.id in drafts)
                }
                showAgentSessionPicker(
                    ownerTabId, choices, warning,
                    onSelect = { id -> available[id]?.let(::openSession) },
                    onNew = { switchSession(newSession()) },
                    onRename = ::renameSession,
                    onDelete = if (session.revision > 0) ::deleteSession else null,
                )
            }
        }
    })
    sessionNameRow.bind(getString(R.string.agent_session_name), navigation = true, onClick = ::renameSession)
    workspaceRow.bind(getString(R.string.agent_workspace), navigation = true, onClick = {
        showFolderPickerDialog(this, session.workspace?.let(::File) ?: initialDir) { chosen ->
            if (session.workspace != chosen.path) {
                val next = if (session.turns.isEmpty()) session.copy(workspace = chosen.path)
                    else AgentSession(workspace = chosen.path, baseUrl = session.baseUrl, model = session.model,
                        context = session.context, maxOutputTokens = session.maxOutputTokens, taskMode = session.taskMode, streaming = session.streaming)
                saveSettings(next, saved = { loadSession(it, clearDraft = false) })
            }
        }
    })
    fun checkEngine(directory: File) {
        if (!isOpen()) return
        val scope = AppDiagnostics.enterIntent("agent_engine_check", newChain = true)
        val step = AppDiagnostics.begin("detect_game_engine")
        setBusy(true, cancellable = false)
        showStatus(getString(R.string.agent_engine_checking))
        try {
            featureThread {
                var notice: String? = null
                val summary = try {
                    val workspace = requireAgentWorkspace(storage, directory)
                    val result = detectGameEngine(workspace.root.toPath())
                    engineCheckText(result).also { step.success() }
                } catch (e: AgentClientException) {
                    val failure = step.fail(e.code, "Cannot read the selected game directory", notifyUser = false)
                    notice = getString(R.string.agent_engine_failed, failure.logId)
                    null
                } catch (e: Exception) {
                    val failure = step.fail(FailureCode.IO, "Could not identify the game engine", notifyUser = false)
                    notice = getString(R.string.agent_engine_failed, failure.logId)
                    null
                }
                runFeatureOnUiThread {
                    if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                    if (!isOpen()) return@runFeatureOnUiThread
                    setBusy(false)
                    if (summary == null) {
                        notice?.let(::showStatus)
                        return@runFeatureOnUiThread
                    }
                    status.visibility = View.GONE
                    if (details.visibility == View.VISIBLE) showSettings(false)
                    val title = getString(R.string.agent_engine_result, visibleAgentText(directory.name))
                    val answer = addTurn(title).setAnswer(summary)
                    trimVisibleTurns()
                    followLatest(answer)
                }
            }
        } finally {
            AppDiagnostics.leaveIntent(scope)
        }
    }
    engineRow.bind(getString(R.string.agent_engine_check), onClick = {
        val selected = session.workspace?.let(::File)
        if (selected != null) checkEngine(selected)
        else showFolderPickerDialog(this, initialDir, onPick = ::checkEngine)
    })
    modelRow.bind(getString(R.string.agent_model_settings), navigation = true, onClick = {
        showAgentModelSettings(session.baseUrl, session.model, session.maxOutputTokens, credentials, session.streaming) { url, modelName, limit, streaming, completed ->
            val changed = session.baseUrl != url || session.model != modelName || session.maxOutputTokens != limit || session.streaming != streaming
            if (!changed) {
                completed(null)
            } else {
                val clearDraft = session.changesModelEndpoint(url)
                val next = session.withModelSettings(url, modelName, limit, streaming)
                val reload = next.id != session.id
                saveSettings(next, saved = {
                    if (reload) loadSession(it, clearDraft)
                    prefs.edit().putString(PREF_AGENT_BASE_URL, url).putString(PREF_AGENT_MODEL, modelName)
                        .putInt(PREF_AGENT_OUTPUT_TOKENS, limit).putBoolean(PREF_AGENT_STREAMING, streaming).apply()
                    completed(null)
                }, failed = completed)
            }
        }
    })
    permissionRow.bind(getString(R.string.agent_permission), navigation = true, onClick = {
        UuDialogBuilder(this).setTitle(R.string.agent_permission)
            .setSingleChoiceItems(labels.toTypedArray(), session.permission.ordinal) { picker, index ->
                picker.dismiss()
                val permission = AgentPermission.entries[index]
                if (permission != session.permission) saveSettings(session.copy(permission = permission))
            }
            .setNegativeButton(R.string.action_close, null)
            .show().keepTabsTappable()
    })
    mode.setOnClickListener {
        val modes = AgentTaskMode.entries
        val names = modes.map { getString(it.labelId) }.toTypedArray()
        UuDialogBuilder(this).setTitle(R.string.agent_mode_title)
            .setSingleChoiceItems(names, session.taskMode.ordinal) { picker, index ->
                picker.dismiss()
                val chosen = modes[index]
                if (chosen != session.taskMode) saveSettings(session.copy(taskMode = chosen))
            }
            .setNegativeButton(R.string.action_close, null).show().keepTabsTappable()
    }
    contextRow.bind(getString(R.string.agent_context), navigation = true, onClick = {
        val context = agentField(R.string.agent_context_hint, AGENT_CONTEXT_LIMIT, session.context).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            minLines = 4
        }
        val body = agentForm().apply { addView(context) }
        UuDialogBuilder(this).setTitle(R.string.agent_context)
            .setMessage(R.string.agent_context_notice)
            .setView(UuScrollView(this).apply { addView(body) })
            .setNegativeButton(R.string.action_cancel, null)
            .setPositiveButton(R.string.action_save) { _, _ ->
                val value = context.text.toString()
                if (value != session.context) saveSettings(session.copy(context = value))
            }
            .show().keepTabsTappable()
    })

    fun approve(approval: AgentApproval, request: AgentRequest): Boolean {
        val choice = CompletableFuture<Boolean>()
        runFeatureOnUiThread(onUnavailable = { choice.complete(false) }) {
            if (isFinishing || isDestroyed) { choice.complete(false); return@runFeatureOnUiThread }
            if (!isOpen() || activeRequest !== request) { choice.complete(false); return@runFeatureOnUiThread }
            val details = TextView(this).apply {
                UuMetrics.text(this)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                setTextIsSelectable(true)
                text = getString(R.string.agent_approval_detail, visibleAgentText(session.workspace.orEmpty()),
                    approval.name, visibleAgentText(approval.input.toString(2), keepNewlines = true))
            }
            val approvalDialog = UuDialogBuilder(this).setTitle(R.string.agent_approval)
                .setView(UuScrollView(this).apply { addView(details) })
                .setNegativeButton(R.string.action_cancel) { _, _ -> choice.complete(false) }
                .setPositiveButton(R.string.agent_approve) { _, _ -> choice.complete(true) }
                .create()
            approvalDialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            rootDialogToTab(approvalDialog, ownerTabId)
            approvalDialog.keepTabsTappable {
                if (activeApproval === approvalDialog) activeApproval = null
                choice.complete(false)
            }
            activeApproval = approvalDialog
            approvalDialog.show()
        }
        return choice.get()
    }

    exportTranslation = export@ {
        val draft = translation ?: return@export
        if (claimedTranslation != session.id) { showStatus(getString(R.string.translation_busy)); return@export }
        if (activeRequest != null) return@export
        if (session.permission < AgentPermission.EDIT_FILES) {
            showSettings(true); showStatus(getString(R.string.translation_permission)); return@export
        }
        val owner = session.id
        val snapshot = draft.snapshot()
        UuDialogBuilder(this).setTitle(R.string.line_edit_save_copy)
            .setMessage(getString(R.string.translation_export_notice, visibleAgentText(draft.source.name), snapshot.edits.size))
            .setNegativeButton(R.string.action_cancel, null).setPositiveButton(R.string.action_save) { _, _ ->
                if (!isOpen() || session.id != owner || session.permission < AgentPermission.EDIT_FILES || activeRequest != null) return@setPositiveButton
                if(draft.revision!=snapshot.revision) {
                    val failure=AppDiagnostics.begin("translation_export").fail(FailureCode.INVALID_RESULT,"STALE_DRAFT",notifyUser=false)
                    showStatus(getString(R.string.translation_failed,"STALE_DRAFT",failure.logId));return@setPositiveButton
                }
                val scope = AppDiagnostics.enterIntent("translation_export", newChain = true)
                setBusy(true, cancellable = false)
                try {
                    featureThread {
                        var failure: AppFailure? = null
                        var issue: LineEditIssue? = null
                        val output = try {
                            TranslationDraft(snapshot).export().also { scope.trace.publishOutput(it); scope.trace.success() }
                        } catch (e: Exception) {
                            val problem = e as? TranslationProblem
                            issue = problem?.issue
                            failure = scope.trace.fail(if (issue == null) FailureCode.IO else FailureCode.INVALID_RESULT,
                                problem?.reason ?: "TRANSLATION_EXPORT_FAILED", notifyUser = false)
                            null
                        }
                        runFeatureOnUiThread {
                            if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                            if (!isOpen() || session.id != owner) return@runFeatureOnUiThread
                            setBusy(false)
                            if (output != null) showStatus(getString(R.string.translation_saved, visibleAgentText(output.name)))
                            else {
                                issue?.let { if (translation === draft && draft.revision == snapshot.revision) translationView?.revealOutputIssue(it) }
                                showStatus(getString(R.string.translation_failed, issue?.message(this) ?: failure?.detail.orEmpty(), failure?.logId.orEmpty()))
                            }
                        }
                    }
                } finally { AppDiagnostics.leaveIntent(scope) }
            }.show()
    }

    stop.setOnClickListener {
        activeRequest?.cancel()
        activeApproval?.dismiss()
        stop.isEnabled = false
    }
    openBatch = batchPanel@ {
        val draft=translation ?: return@batchPanel
        if (activeRequest!=null && activeBatch==null) {showStatus(getString(R.string.translation_busy));return@batchPanel}
        try {
            // Reading a saved receipt is local; consent is still checked before sending/resuming.
            val window=draft.batch()?.plan?.let {it.start to minOf(it.size,it.end-it.start)}
                ?: checkNotNull(translationView).batchWindow()
            showTranslationBatchPanel(draft,window,prompt.text.toString().trim().ifEmpty {getString(R.string.translation_prompt)},
                {activeBatch},{persistTranslation();translationView?.refresh()},onReview={
                    if(isOpen() && translation===draft && activeRequest==null) draft.batch()?.let {
                        if(it.lastCount>0) translationView?.locateRows(it.lastStart,it.lastCount)
                    }
                }) { command ->
                if(isOpen() && translation===draft && activeRequest==null) {
                    pendingBatch=command;prompt.setText(command.plan.instructions);send.performClick()
                }
            }
        } catch(e: TranslationProblem) {
            val failure=AppDiagnostics.begin("translation_batch_setup").fail(FailureCode.INVALID_RESULT,e.reason,notifyUser=false)
            showStatus(getString(R.string.translation_failed,e.reason,failure.logId))
        }
    }
    send.setOnClickListener {
        if (activeRequest != null) return@setOnClickListener
        val batchCommand=pendingBatch;pendingBatch=null
        val selected = session.workspace?.let(::File)
        val endpoint = agentEndpoint(session.baseUrl)
        val question = prompt.text.toString().trim()
        val reference = pendingReference
        val localEngine = !session.translation && session.canCheckEngineLocally(question, reference != null)
        val missing = when {
            selected == null -> R.string.agent_choose_workspace
            !localEngine && (endpoint == null || session.model.isBlank()) -> R.string.agent_model_missing
            question.isBlank() -> R.string.agent_prompt
            else -> null
        }
        if (missing != null || selected == null) {
            if (missing == R.string.agent_choose_workspace || missing == R.string.agent_model_missing) showSettings(true)
            showStatus(getString(missing ?: R.string.agent_invalid_settings))
            return@setOnClickListener
        }
        val originalSession = session
        val attachedTranslation = translation
        var editorPin:AutoCloseable?=null
        val translationTurn = try {
            if (originalSession.translation && (attachedTranslation == null || translationView == null || claimedTranslation != originalSession.id)) throw TranslationProblem("MISSING_DRAFT")
            if(attachedTranslation!=null) editorPin=TranslationEditors.pin(originalSession.id,translationOwner)
            if(batchCommand!=null) {translationView?.batchWindow();null} else translationView?.begin {
                try { store.saveTranslation(originalSession.id, checkNotNull(attachedTranslation).snapshot()) }
                finally {
                    runFeatureOnUiThread {
                        if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                        if (isOpen() && session.id == originalSession.id) translationView?.refreshRange()
                    }
                }
            }
        } catch (e: Exception) {
            editorPin?.close()
            val reason = (e as? TranslationProblem)?.reason ?: "INVALID_DRAFT"
            val failure = AppDiagnostics.begin("translation_batch").fail(FailureCode.INVALID_RESULT, reason, notifyUser = false)
            showStatus(getString(R.string.translation_failed, reason, failure.logId))
            return@setOnClickListener
        }
        val request = AgentRequest()
        val scope = AppDiagnostics.enterIntent(originalSession.feature, newChain = true)
        val trace = scope.trace
        trace.chain?.let { dialogChainTabs[it] = ownerTabId }
        activeRequest = request
        val receiptTrace=if(batchCommand!=null) AppDiagnostics.begin("translation_receipt") else null
        val batchRunner=batchCommand?.let { command -> TranslationBatchRunner(checkNotNull(attachedTranslation),command,
            translationBatchSignature(originalSession,checkNotNull(attachedTranslation)),request,trace.id,
            persist={snapshot -> try {store.saveTranslation(originalSession.id,snapshot)} catch(_: Exception) {
                throw AgentClientException("session_storage",FailureCode.IO,"Batch checkpoint could not be saved")
            }}, progress={checkpoint ->
                receiptTrace?.event(checkpoint.totals().record())
                runFeatureOnUiThread {
                    if(isFinishing || isDestroyed) return@runFeatureOnUiThread
                    if(isOpen() && activeRequest===request) translationView?.showBatchProgress(checkpoint)
                }
            }) }
        activeBatch=batchRunner
        val taskControl = TaskCenterControls.register(trace.id, state = {
            if (request.cancellationRequested) "CANCELLING" else if(batchRunner==null) "RUNNING" else batchRunner.phase.takeUnless {it=="FINISHED"}
        }, pause=batchRunner?.let {runner -> {runner.pause()}}) {
            request.cancel()
            if (activeRequest === request) {
                activeApproval?.dismiss()
                stop.isEnabled = false
            }
        }
        setBusy(true)
        if (details.visibility == View.VISIBLE) showSettings(false)
        showStatus(getString(R.string.agent_running))
        val turn = addTurn(question)
        turnCards[originalSession.turns.size] = turn
        followLatest()
        try {
            featureThread {
                request.setWorker(Thread.currentThread())
                var persisted: AgentSession? = null
                var updated: AgentSession? = null
                var answer: String? = null
                var error: AppFailure? = null
                var cancelled = false
                var referenceDelivered = false
                val activityHistory = AgentActivityHistory(rolling=batchRunner!=null)
                var changes: AgentChangeCapture? = null
                try {
                    request.checkActive()
                    val selectedWorkspace = requireAgentWorkspace(storage, selected)
                    val capture = AgentChangeCapture(selectedWorkspace.root)
                    changes = capture
                    val workspace = McpWorkspace(selectedWorkspace.root, capture::watch)
                    val localTokens = if (localEngine) emptyList() else savedMcpTokens(this, prefs)
                    val key = if (localEngine) "" else try {
                        credentials.read(checkNotNull(endpoint)).orEmpty()
                    } catch (_: Exception) {
                        throw AgentClientException("credential_read", FailureCode.IO, "Agent API key could not be read")
                    }
                    val client = if (localEngine) null else
                        AgentClient(checkNotNull(endpoint), originalSession.model, key, request, localTokens)
                    val safeQuestion = client?.redact(question) ?: question
                    val running = try {
                        store.beginTurn(originalSession, safeQuestion)
                    } catch (_: Exception) {
                        throw AgentClientException("session_storage", FailureCode.IO, "Agent question could not be saved")
                    }
                    persisted = running
                    runFeatureOnUiThread {
                        if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                        if (!isOpen() || activeRequest !== request) return@runFeatureOnUiThread
                        prompt.text?.clear()
                        trimVisibleTurns()
                    }
                    request.checkActive()
                    answer = if (client == null) {
                        val step = AppDiagnostics.begin("detect_game_engine")
                        val result = try {
                            detectGameEngine(workspace.root.toPath()).also { request.checkActive() }
                        } catch (e: CancellationException) {
                            step.cancelled()
                            throw e
                        } catch (_: Exception) {
                            error = step.fail(FailureCode.IO, "Could not identify the game engine", notifyUser = false)
                            return@featureThread
                        }
                        step.note("model_requests=0")
                        step.success()
                        engineCheckText(result)
                    } else {
                        val previous = originalSession.historyWindow().flatMap {
                            listOf(AgentClient.message("user", it.question), AgentClient.message("assistant", it.answer))
                        }
                        val worker = McpArchiveWorker(workspace, prefs, strFnOf(this))
                        val credentialScope = AppDiagnostics.enterIntent(running.feature, localTokens + key)
                        try {
                            val tasks = McpTasks(agentFeature = running.feature, workspaceRoot = workspace.root, execute = worker::execute)
                            try {
                                val runtime = WorkspaceSkillRuntime(workspace, tasks, prefs)
                                fun invokeModel(selectedTurn: TranslationTurn?, continuous: Boolean): String = client.complete(
                                    if(continuous) emptyList() else previous, safeQuestion, runtime, running.permission, running.context,
                                    reference = if(continuous) null else reference,
                                    onReferenceDelivered = { referenceDelivered = true },
                                    confirm = { approval ->
                                        approve(approval, request).also { approved -> if (approved) capture.enable(approval) }
                                    },
                                    deleteFile = { deleteAgentFile(workspace, it) },
                                    maxOutputTokens = running.maxOutputTokens,
                                    streaming = running.streaming,
                                    onText = { text ->
                                        activityHistory.stream(text)
                                        runFeatureOnUiThread {
                                            if (isFinishing || isDestroyed || !isOpen() || activeRequest !== request) return@runFeatureOnUiThread
                                            val follow = !scroll.canScrollVertically(1)
                                            turn.updateStream(text)
                                            turn.trimActivity()
                                            if(follow) followLatest()
                                        }
                                    },
                                    mode = running.taskMode,
                                    translation = selectedTurn,
                                    finishOnTranslationProposal=continuous,
                                    translationReference=if(continuous && batchCommand?.plan?.contextMode==TranslationContextMode.BOUNDED_V1)
                                        TranslationContext.build(checkNotNull(attachedTranslation).document,checkNotNull(selectedTurn).rows) else null,
                                    beforeRequest={bytes,limit -> if(continuous) batchRunner?.beforeRequest(bytes,limit)},
                                    onUsage = { usage ->
                                        if(continuous) batchRunner?.usage(usage)
                                        activityHistory.usage(usage)
                                        runFeatureOnUiThread {
                                            if (isFinishing || isDestroyed || !isOpen() || activeRequest !== request) {
                                                return@runFeatureOnUiThread
                                            }
                                            turn.appendUsage(usage)
                                        }
                                    },
                                    onReasoning = { reasoning ->
                                        activityHistory.reasoning(reasoning)
                                        runFeatureOnUiThread {
                                            if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                                            if (!isOpen() || activeRequest !== request) return@runFeatureOnUiThread
                                            val follow = !scroll.canScrollVertically(1)
                                            turn.appendReasoning(reasoning)
                                            if(continuous) turn.trimActivity()
                                            if (follow) followLatest()
                                        }
                                    },
                                ) { rawEvent ->
                                    val event=if(continuous) rawEvent.copy(callIndex=rawEvent.callIndex+(batchRunner?.toolOffset ?: 0)) else rawEvent
                                    if (!event.readOnly && (event.stage == AgentToolStage.SUCCESS ||
                                            event.stage == AgentToolStage.CANCELLED || event.failure != null)) capture.pause()
                                    activityHistory.tool(event)
                                    runFeatureOnUiThread {
                                        if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                                        if (!isOpen() || activeRequest !== request) return@runFeatureOnUiThread
                                        val follow = !scroll.canScrollVertically(1)
                                        turn.updateTool(event)
                                        if(continuous) turn.trimActivity()
                                        if (follow) followLatest()
                                    }
                                }
                                val response=if(batchRunner!=null) {
                                    val result=batchRunner.run {selectedTurn -> invokeModel(selectedTurn,true)}
                                    batchReceiptText(result.totals())
                                } else invokeModel(translationTurn,false)
                                response
                            } finally {
                                tasks.closeAndAwait()
                            }
                        } finally {
                            AppDiagnostics.leaveIntent(credentialScope)
                        }
                    }.take(MAX_PROMPT_CHARS).dropLastWhile(Char::isHighSurrogate)
                    request.checkActive()
                    val result = checkNotNull(answer)
                    updated = try {
                        store.save(running.completeTurn(AgentExchange(safeQuestion, result, activityHistory.snapshot(), capture.finish(), capture.incomplete)), inFlight = true)
                    } catch (_: Exception) {
                        throw AgentClientException("session_storage", FailureCode.IO, "Agent answer could not be saved")
                    }
                    trace.success()
                } catch (_: CancellationException) {
                    cancelled = true
                    trace.cancelled()
                } catch (_: InterruptedException) {
                    cancelled = true
                    trace.cancelled()
                } catch (e: AgentClientException) {
                    val code=if(request.cancellationRequested && e.stage=="session_storage") {trace.cancelled();FailureCode.CLEANUP} else e.code
                    error = AppDiagnostics.begin(e.stage).fail(code, e.message.orEmpty(), notifyUser = false)
                } catch (e: TranslationProblem) {
                    error = AppDiagnostics.begin("translation_batch").fail(FailureCode.INVALID_RESULT,e.reason,notifyUser=false)
                } catch (e: Exception) {
                    error = AppDiagnostics.begin("agent_request").fail(FailureCode.IO,
                        "Agent request failed (${e.javaClass.simpleName})", notifyUser = false)
                } finally {
                    if(request.cancellationRequested) Thread.interrupted()
                    if (updated == null && persisted != null) {
                        val pending = checkNotNull(persisted)
                        updated = try {
                            val files = changes?.finish().orEmpty()
                            store.save(pending.completeTurn(pending.turns.last().copy(answer=if(batchRunner!=null) answer.orEmpty() else pending.turns.last().answer, activity = activityHistory.snapshot(),
                                changes = files, changesIncomplete = changes?.incomplete == true)), inFlight = true)
                        } catch (_: Exception) {
                            error = recordStorageFailure(pending.feature)
                            null
                        }
                    }
                    if(batchRunner!=null) attachedTranslation?.batch()?.let {receiptTrace?.event(it.totals().record())}
                    taskControl.close()
                    receiptTrace?.success()
                    request.setWorker(null)
                    persisted?.let { store.finish(it.id) }
                    editorPin?.close()
                    runFeatureOnUiThread {
                        if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                        if (!isOpen() || activeRequest !== request) return@runFeatureOnUiThread
                        activeRequest = null
                        activeBatch = null
                        activeApproval?.dismiss()
                        setBusy(false)
                        if (referenceDelivered) setReference(null)
                        val saved = updated ?: persisted
                        if (saved != null) {
                            applySession(saved)
                            refreshChangeReceipts()
                        } else {
                            messages.removeView(turn.view)
                        }
                        val follow = !scroll.canScrollVertically(1)
                        val replyView = answer?.let(turn::setAnswer)
                        if (localEngine && updated != null) turn.markLocal()
                        val failure = error
                        when {
                            failure != null -> showStatus(when {
                                failure.stage == "workspace" -> getString(R.string.agent_invalid_workspace)
                                failure.stage == "credential_read" -> getString(R.string.agent_key_read_failed, failure.logId)
                                failure.stage == "session_storage" -> getString(R.string.agent_storage_failed, failure.logId)
                                failure.stage == "detect_game_engine" -> getString(R.string.agent_engine_failed, failure.logId)
                                failure.stage == "model_budget" -> getString(R.string.agent_budget_failed, failure.logId)
                                agentTransportStageLabel(failure.stage) != null -> getString(R.string.agent_transport_failed,
                                    getString(checkNotNull(agentTransportStageLabel(failure.stage))),failure.detail,failure.logId)
                                failure.stage == "translation_batch" -> getString(R.string.translation_failed, failure.detail, failure.logId)
                                else -> getString(R.string.agent_failed, "${failure.code.name} · ${failure.logId}")
                            })
                            cancelled -> showStatus(getString(R.string.msg_cancelled))
                            else -> if (translationTurn != null && !translationTurn.applied) showStatus(getString(R.string.translation_no_proposal)) else status.visibility = View.GONE
                        }
                        if (follow && replyView != null) followLatest(replyView)
                    }
                }
            }
        } finally {
            AppDiagnostics.leaveIntent(scope)
        }
    }

    refreshRows()
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
        WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN)
    rootDialogToTab(dialog, ownerTabId)
    dialog.belowTabs(fillViewport = true) {
        activeRequest?.cancel()
        releaseTranslation()
        activeApproval?.dismiss()
    }
    dialog.show()
    bindTranslation()
    if (initialTranslation != null) saveSettings(session)
}

private fun requireAgentWorkspace(storage: File, selected: File): McpWorkspace {
    val root = storage.canonicalFile
    val directory = selected.canonicalFile
    if (directory == root || !directory.toPath().startsWith(root.toPath()) ||
        !directory.isDirectory || !directory.canRead()) {
        throw AgentClientException("workspace", FailureCode.INVALID_RESULT,
            "Choose a readable subdirectory of shared storage")
    }
    return McpWorkspace(directory)
}

private fun Context.engineCheckText(result: JSONObject): String = buildString {
    val state = result.getString("status")
    if (state == "unknown") append(getString(R.string.agent_engine_unknown))
    if (state == "ambiguous") appendLine(getString(R.string.agent_engine_multiple))
    val matches = result.getJSONArray("matches")
    for (index in 0 until matches.length()) {
        if (index > 0) appendLine()
        val candidate = matches.getJSONObject(index)
        val engine = candidate.getString("engine")
        val evidence = candidate.getJSONArray("evidence")
        val markers = List(evidence.length()) { visibleAgentText(evidence.getString(it)) }.joinToString(", ")
        val label = if (candidate.getString("confidence") == "high") R.string.agent_engine_match
            else R.string.agent_engine_likely
        append(getString(label, engine, markers))
    }
    if (result.optBoolean("truncated")) append("\n").append(getString(R.string.agent_engine_sampled))
}

internal fun MainActivity.agentForm() = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    val gutter = resources.getDimensionPixelSize(R.dimen.space_xl)
    setPadding(gutter, gutter / 2, gutter, gutter / 2)
}

internal fun Context.agentSection(vararg items: View) = UuActionPanel(this).apply {
    setPadding(0, 0, 0, 0)
    background = roundedBg(UuMetrics.px(context, R.dimen.corner_card), context.getColor(R.color.bg_surface),
        dp(1), context.getColor(R.color.hairline))
    items.forEach { addView(it) }
}

internal fun LinearLayout.addSpaced(view: View, gap: Int) {
    addView(view, LinearLayout.LayoutParams(MATCH, WRAP).apply {
        topMargin = UuMetrics.px(context, gap)
    })
}

internal fun MainActivity.agentField(hintId: Int, maxChars: Int, initial: String = "") = UuTextField(this).apply {
    isSaveEnabled = false
    setHint(hintId)
    setSingleLine()
    filters = arrayOf(InputFilter.LengthFilter(maxChars))
    setText(initial)
}
