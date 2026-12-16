package com.usefulunpacker

import android.content.Context
import android.graphics.Rect
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.doOnLayout
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged

/**
 * Builds the Agent surface and owns its display-only state.
 *
 * The panel is deliberately free of session/persistence decisions: [AgentDialog]
 * keeps the state machine and the transport, while this class answers "what does
 * the conversation look like". Both hosts (dialog and translation tab) mount the
 * same [panel] root.
 */
internal class AgentPanel(
    val activity: MainActivity,
    val workbenchTab: TabState?,
    private val workspace: () -> String? = { null },
) {
    val labels: List<String> = listOf(
        R.string.agent_perm_read, R.string.agent_perm_archive,
        R.string.agent_perm_edit, R.string.agent_perm_full,
    ).map(activity::getString)

    val conversation = activity.agentForm()
    val scroll = UuScrollView(activity).apply {
        if (workbenchTab != null) id = R.id.translationWorkbenchChat
        setBackgroundColor(activity.getColor(R.color.bg_surface_dark))
        addView(conversation)
    }

    val sessionRow = UuActionRow(activity)
    val sessionNameRow = UuActionRow(activity)
    val workspaceRow = UuActionRow(activity)
    val engineRow = UuActionRow(activity)
    val modelRow = UuActionRow(activity)
    val permissionRow = UuActionRow(activity)
    val contextRow = UuActionRow(activity)
    val documentsRow = UuActionRow(activity)
    val tasksRow = UuActionRow(activity).apply {
        bind(activity.getString(R.string.task_center_title), navigation = true) { activity.showTaskCenter() }
    }
    val referenceRow = UuActionRow(activity).apply {
        isVisible = false
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
    }

    val rows = listOf(
        sessionRow, sessionNameRow, workspaceRow, engineRow, modelRow, permissionRow,
        contextRow, documentsRow, referenceRow,
    ).onEach {
        if (it === sessionRow) {
            it.maxLines = 2
            it.ellipsize = android.text.TextUtils.TruncateAt.END
        }
    }

    val status = TextView(activity).apply {
        UuMetrics.text(this)
        setTextIsSelectable(true)
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
        accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        visibility = View.GONE
    }

    val prompt = activity.agentField(R.string.agent_prompt, MAX_PROMPT_CHARS).apply {
        inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
        imeOptions = imeOptions or android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI
        minLines = 1
        maxLines = 3
    }

    val send = UuButton(activity).apply {
        actionStyle = ActionStyle.PRIMARY
        setText(R.string.agent_send)
        isEnabled = false
    }
    val stop = UuButton(activity).apply {
        actionStyle = ActionStyle.TEXT
        setText(R.string.action_cancel)
        visibility = View.GONE
    }
    val mode = UuButton(activity).apply { actionStyle = ActionStyle.SECONDARY }
    val modeBar = UuActionBar(activity).apply {
        addView(mode, LinearLayout.LayoutParams(WRAP, WRAP))
        addView(referenceRow, LinearLayout.LayoutParams(0, WRAP, 1f))
    }

    private val detailsHeader = TextView(activity).apply {
        UuMetrics.text(this)
        setText(R.string.agent_conversation_settings)
        setTextColor(activity.getColor(R.color.accent))
        val h = UuMetrics.px(activity, R.dimen.space_lg)
        setPadding(h, activity.dp(12), h, activity.dp(4))
        androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
    }
    val details = activity.agentSection(
        detailsHeader, sessionNameRow, workspaceRow, engineRow, modelRow, permissionRow, contextRow, documentsRow, tasksRow,
    ).apply { visibility = View.GONE }

    val settings = UuIconButton(activity).apply {
        setImageResource(R.drawable.ic_settings)
        contentDescription = activity.getString(R.string.agent_conversation_settings)
    }
    val close = UuButton(activity).apply {
        actionStyle = ActionStyle.TEXT
        setText(R.string.action_close)
    }
    val workbench = UuButton(activity).apply {
        actionStyle = ActionStyle.TEXT
        setText(R.string.translation_tab)
        isVisible = false
    }

    init {
        conversation.addView(details)
        conversation.addSpaced(TextView(activity).apply {
            UuMetrics.text(this)
            gravity = Gravity.CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.text_sm))
            setTextColor(activity.getColor(R.color.text_hint))
            setText(R.string.agent_data_notice)
        }, R.dimen.space_sm)
    }

    val welcomeStatus = TextView(activity).apply {
        UuMetrics.text(this)
        setTextColor(activity.getColor(R.color.text_secondary))
    }
    val welcome = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER_HORIZONTAL
        val p = UuMetrics.px(activity, R.dimen.space_xl)
        setPadding(p, p, p, p)
        background = roundedBg(UuMetrics.px(activity, R.dimen.corner_card),
            activity.getColor(R.color.bg_surface), activity.dp(1), activity.getColor(R.color.hairline))
        addView(TextView(activity).apply {
            text = "✦"
            gravity = Gravity.CENTER
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, resources.getDimension(R.dimen.text_title))
            setTextColor(activity.getColor(R.color.accent))
            val box = UuMetrics.px(activity, R.dimen.touch_target)
            layoutParams = LinearLayout.LayoutParams(box, box)
            background = roundedBg(box / 2,
                androidx.core.graphics.ColorUtils.blendARGB(activity.getColor(R.color.bg_surface),
                    activity.getColor(R.color.accent), 0.12f), activity.dp(1), activity.getColor(R.color.hairline))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        })
        addSpaced(TextView(activity).apply {
            UuMetrics.text(this, title = true)
            gravity = Gravity.CENTER
            setText(R.string.agent_welcome_title)
            setTextColor(activity.getColor(R.color.text_primary))
        }, R.dimen.space_md)
        addSpaced(TextView(activity).apply {
            UuMetrics.text(this)
            gravity = Gravity.CENTER
            setText(R.string.agent_welcome_body)
            setTextColor(activity.getColor(R.color.text_secondary))
            setLineSpacing(0f, 1.14f)
        }, R.dimen.space_sm)
        addSpaced(welcomeStatus.apply {
            gravity = Gravity.CENTER
            setTextColor(activity.getColor(R.color.text_secondary))
            val h = UuMetrics.px(activity, R.dimen.space_md)
            val v = UuMetrics.px(activity, R.dimen.space_xs)
            setPadding(h, v, h, v)
            background = roundedBg(UuMetrics.px(activity, R.dimen.corner_input),
                activity.getColor(R.color.bg_surface_raised), activity.dp(1), activity.getColor(R.color.hairline))
        }, R.dimen.space_md)
    }

    val turnCards = mutableMapOf<Int, AgentTurnCard>()
    val earlier = UuButton(activity).apply {
        actionStyle = ActionStyle.TEXT
        isVisible = false
    }
    val messages = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    init {
        conversation.addSpaced(welcome, R.dimen.space_sm)
        conversation.addView(earlier)
        conversation.addView(messages)
        prompt.doAfterTextChanged { updateSendEnabled() }
    }

    fun updateSendEnabled() {
        send.isEnabled = !prompt.text.isNullOrBlank()
    }

    val conversationHeader = UuActionBar(activity).apply {
        if (workbenchTab != null) id = R.id.translationWorkbenchHeader
        setBackgroundColor(activity.getColor(R.color.bg_surface_raised))
        addView(sessionRow, LinearLayout.LayoutParams(0, WRAP, 1f))
        addView(settings, LinearLayout.LayoutParams(WRAP, WRAP))
        addView(workbench, LinearLayout.LayoutParams(WRAP, WRAP))
        addView(close, LinearLayout.LayoutParams(WRAP, WRAP))
    }

    val composer = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }
    val translationHost = FrameLayout(activity).apply { isVisible = false }

    lateinit var changeView: AgentChangesView

    init {
        changeView = AgentChangesView(activity, { path ->
            val root = workspace()
            if (root.isNullOrBlank()) path else java.io.File(root, path).absolutePath
        }, {
            returnToConversation()
            composer.isVisible = true
        }).apply { isVisible = false }
    }

    fun returnToConversation() {
        changeView.isVisible = false
        scroll.isVisible = true
        conversationHeader.isVisible = true
        translationHost.isVisible = false
        composer.isVisible = true
        modeBar.isVisible = true
        workbench.setText(R.string.translation_tab)
    }

    fun showFileChange(change: AgentFileChange) {
        (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(prompt.windowToken, 0)
        prompt.clearFocus()
        changeView.show(change, root = workspace())
        changeView.isVisible = true
        translationHost.isVisible = false
        scroll.isVisible = false
        conversationHeader.isVisible = false
        composer.isVisible = false
    }

    val panel = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(conversationHeader)
        addView(FrameLayout(activity).apply {
            addView(scroll, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(changeView, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(translationHost, FrameLayout.LayoutParams(MATCH, MATCH))
        }, LinearLayout.LayoutParams(MATCH, 0, 1f))
        addView(status)
        addView(composer.apply {
            if (workbenchTab != null) id = R.id.translationWorkbenchComposer
            val inset = UuMetrics.px(activity, R.dimen.space_sm)
            setPadding(inset, 0, inset, inset)
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = roundedBg(UuMetrics.px(activity, R.dimen.corner_card),
                    activity.getColor(R.color.bg_surface), activity.dp(1), activity.getColor(R.color.hairline))
                val inner = UuMetrics.px(activity, R.dimen.space_xs)
                setPadding(inner, inner, inner, inner)
                addView(modeBar, LinearLayout.LayoutParams(MATCH, WRAP).apply {
                    bottomMargin = UuMetrics.px(activity, R.dimen.space_xs)
                })
                addView(UuActionBar(activity).apply {
                    addView(prompt, LinearLayout.LayoutParams(0, WRAP, 1f))
                    addView(send, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = activity.dp(8) })
                    addView(stop, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = activity.dp(8) })
                })
            })
        })
    }

    /** Shrink secondary chrome before layout when the IME leaves a short viewport. */
    fun bindCompactChrome() {
        panel.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (activity.isFinishing || activity.isDestroyed) return@addOnLayoutChangeListener
            val keyboard = ViewCompat.getRootWindowInsets(panel)?.isVisible(WindowInsetsCompat.Type.ime()) == true
            val compact = keyboard && panel.height < 6 * UuMetrics.px(activity, R.dimen.touch_target)
            modeBar.isVisible = !compact && !translationHost.isVisible
            val lines = if (compact) 1 else 3
            if (prompt.maxLines != lines) prompt.maxLines = lines
        }
    }

    fun showTranslation() {
        scroll.isVisible = false
        changeView.isVisible = false
        translationHost.isVisible = true
        conversationHeader.isVisible = true
        composer.isVisible = false
        modeBar.isVisible = false
        (activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager)
            ?.hideSoftInputFromWindow(prompt.windowToken, 0)
        prompt.clearFocus()
        workbench.setText(R.string.translation_chat)
    }

    fun showSettings(expanded: Boolean) {
        if (expanded && translationHost.isVisible) returnToConversation()
        details.visibility = if (expanded) View.VISIBLE else View.GONE
        settings.isSelected = expanded
        if (expanded) scroll.scrollTo(0, 0)
    }

    fun toggleSettings() = showSettings(translationHost.isVisible || details.visibility != View.VISIBLE)

    fun setReference(document: AgentReferenceDocument?) {
        referenceRow.isVisible = document != null
        referenceRow.valueText = document?.title(activity)
    }

    private var followPending = false
    private var followReply: View? = null
    fun resetFollowState() {
        followPending = false
        followReply = null
    }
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
        AgentTurnCard(activity, question, ::showFileChange).also {
            welcome.isVisible = false
            messages.addSpaced(it.view, R.dimen.space_sm)
        }

    fun insertTurn(question: String, position: Int): AgentTurnCard =
        AgentTurnCard(activity, question, ::showFileChange).also { card ->
            val lp = LinearLayout.LayoutParams(MATCH, WRAP).apply {
                topMargin = UuMetrics.px(activity, R.dimen.space_sm)
            }
            messages.addView(card.view, position, lp)
        }

    fun setEarlier(visible: Boolean, remaining: Int) {
        earlier.isVisible = visible
        if (visible) earlier.text = activity.getString(R.string.agent_load_earlier, remaining)
    }

    /** Keep the first previously visible card under the user's eye after prepending. */
    fun reveal(view: View) {
        if (!scroll.isVisible) return
        scroll.post {
            if (!view.isAttachedToWindow) return@post
            val bounds = Rect().also(view::getDrawingRect)
            conversation.offsetDescendantRectToMyCoords(view, bounds)
            scroll.scrollTo(0, bounds.top)
        }
    }

    fun showStatus(text: CharSequence) {
        status.text = text
        status.visibility = View.VISIBLE
    }

    fun refreshWelcome(session: AgentSession) {
        welcome.isVisible = session.turns.isEmpty() && !session.translation && messages.childCount == 0
    }

    fun sessionTitle(item: AgentSession): String =
        item.title.ifBlank { activity.getString(R.string.agent_new_session) }

    fun refreshRows(session: AgentSession) {
        val workspaceName = session.workspace?.let { java.io.File(it).name.ifBlank { it } }
            ?: activity.getString(R.string.agent_welcome_unset)
        val modelName = session.model.ifBlank { activity.getString(R.string.agent_welcome_unset) }
        val context = listOf(workspaceName, modelName, activity.getString(session.taskMode.labelId)).joinToString(" · ")
        sessionRow.updateTitle(sessionTitle(session))
        sessionRow.valueText = context
        sessionRow.contentDescription = activity.getString(R.string.agent_sessions)
        sessionNameRow.valueText = sessionTitle(session)
        workspaceRow.valueText = session.workspace
        modelRow.valueText = listOf(session.model, session.baseUrl).filter(String::isNotEmpty).joinToString("\n")
        welcomeStatus.text = activity.getString(R.string.agent_welcome_status, workspaceName, modelName)
        refreshWelcome(session)
        permissionRow.valueText = labels[session.permission.ordinal]
        mode.setText(session.taskMode.labelId)
        mode.contentDescription = activity.getString(R.string.agent_mode_current, activity.getString(session.taskMode.labelId))
        contextRow.valueText = activity.getString(
            if (session.context.isEmpty()) R.string.agent_context_empty else R.string.agent_context_set,
        )
    }

    fun refreshChangeReceipts(session: AgentSession) {
        session.turns.forEachIndexed { index, exchange ->
            turnCards[index]?.setChanges(exchange.changes, exchange.changesIncomplete)
        }
    }
}
