package com.usefulunpacker

import android.app.AlertDialog
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.text.InputType
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import androidx.core.widget.doAfterTextChanged
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicBoolean

private data class BinaryUiState(
    val inspect: JSONObject,
    val pe: JSONObject?,
    val elf: JSONObject?,
    val entropy: JSONObject?,
    val strings: Map<String, JSONArray>,
    val sampleBytes: Int,
    val disasm: JSONObject?,
    val arch: String?,
    val initialOffset: Long?,
)

private fun binaryJsonLong(value: Any?): Long? = when (value) {
    is Number -> value.toLong()
    is String -> value.toLongOrNull()
    else -> null
}

private fun binaryFormatFloat(value: Double): String = String.format(Locale.US, "%.2f", value)

private fun binaryFormatAddress(value: String): String {
    val raw = value.removePrefix("0x").uppercase(Locale.ROOT)
    return raw.padStart(8, '0')
}

/**
 * Concise x32dbg-inspired read-only binary deck: header chips, four simple
 * views (overview / disassembly / strings / structure), no editing or patching.
 */
internal fun MainActivity.showBinaryAnalysis(file: File) {
    val ownerTabId = activeTab.tabId
    val cancelled = AtomicBoolean(false)
    val panel = BinaryAnalysisPanel(this, file, cancelled)
    val dialog = UuDialogBuilder(this)
        .setTitle(R.string.binary_analysis_title)
        .setView(panel.root)
        .setNegativeButton(R.string.action_close, null)
        .create()
    panel.dialog = dialog
    rootDialogToTab(dialog, ownerTabId)
    dialog.belowTabs(fillViewport = true, also = { cancelled.set(true) })
    dialog.show()

    val scope = AppDiagnostics.enterIntent("binary_analysis", newChain = true)
    val step = AppDiagnostics.begin("analyze_binary")
    try {
        featureThread {
            try {
                val inspect = BinaryAnalysis.inspect(file)
                val pe = inspect.optJSONObject("pe")
                val elf = inspect.optJSONObject("elf")
                val entropy = if (file.length() > 0) {
                    BinaryAnalysis.entropy(
                        file, 0, minOf(file.length(), 2L * 1024 * 1024).toInt(), 4096,
                        checkCancelled = { if (cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException() },
                    )
                } else null
                val sampleLength = minOf(file.length(), 1024L * 1024L).toInt()
                val strings = LinkedHashMap<String, JSONArray>()
                for (encoding in listOf("ascii", "utf8", "utf16le", "shift_jis", "gbk")) {
                    if (cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException()
                    strings[encoding] = BinaryAnalysis.strings(
                        file, 0, sampleLength, 4, encoding, 150,
                        checkCancelled = { if (cancelled.get() || Thread.currentThread().isInterrupted) throw CancellationException() },
                    ).getJSONArray("strings")
                }
                val (arch, initialOffset) = when {
                    pe != null -> pe.optString("arch").takeIf { it == "x86" || it == "x64" } to binaryJsonLong(pe.opt("entryOffset"))
                    elf != null -> when (elf.optString("arch")) {
                        "x86-64" -> "x64" to (binaryJsonLong(elf.opt("entryOffset")) ?: 0L)
                        "x86" -> "x86" to (binaryJsonLong(elf.opt("entryOffset")) ?: 0L)
                        else -> null to null
                    }
                    else -> "x64" to 0L
                }
                val disasm = if (arch != null) {
                    BinaryDisassembly.disassemble(file, initialOffset, 256, arch, 64)
                } else null
                val state = BinaryUiState(inspect, pe, elf, entropy, strings, sampleLength, disasm, arch, initialOffset)
                step.note("binary bytes=${file.length()} arch=${arch ?: "unsupported"} strings=${strings["ascii"]?.length() ?: 0}")
                step.success()
                runFeatureOnUiThread {
                    if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                    if (!dialog.isShowing || cancelled.get()) return@runFeatureOnUiThread
                    panel.applyState(state)
                }
            } catch (_: CancellationException) {
                step.cancelled()
            } catch (e: Exception) {
                val failure = step.fail(FailureCode.IO, "Binary analysis failed (${e.javaClass.simpleName})", notifyUser = false)
                runFeatureOnUiThread {
                    if (isFinishing || isDestroyed) return@runFeatureOnUiThread
                    if (!dialog.isShowing || cancelled.get()) return@runFeatureOnUiThread
                    panel.showError(getString(R.string.binary_analysis_failed, failure.logId))
                    UuNotice.failure(this, getString(R.string.binary_analysis_failed, failure.logId), android.widget.Toast.LENGTH_LONG).show()
                }
            }
        }
    } finally {
        AppDiagnostics.leaveIntent(scope)
    }
}

private class EntropyHeatmapView(ctx: Context, private val blocks: List<Double>) : View(ctx) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    init { minimumHeight = ctx.dp(46) }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (blocks.isEmpty() || width <= 0 || height <= 0) return
        val gap = if (blocks.size > 100) 0f else 1.5f
        val step = width.toFloat() / blocks.size
        val accent = context.getColor(R.color.accent)
        val warning = context.getColor(R.color.state_warning)
        val dim = context.getColor(R.color.bg_surface_dim)
        for (i in blocks.indices) {
            val ratio = (blocks[i] / 8.0).coerceIn(0.0, 1.0).toFloat()
            paint.color = when {
                ratio >= 0.875f -> warning
                ratio >= 0.5f -> blend(dim, accent, ratio)
                else -> blend(dim, accent, ratio * 0.7f)
            }
            val barHeight = (height * ratio).coerceAtLeast(2f)
            canvas.drawRect(i * step + gap / 2f, height - barHeight, (i + 1) * step - gap / 2f, height.toFloat(), paint)
        }
    }

    private fun blend(a: Int, b: Int, t: Float): Int = androidx.core.graphics.ColorUtils.blendARGB(a, b, t)
}

private class BinaryAnalysisPanel(
    private val activity: MainActivity,
    private val file: File,
    private val cancelled: AtomicBoolean,
) {
    private val dp: (Int) -> Int = { activity.dp(it) }
    var dialog: AlertDialog? = null
    val root: LinearLayout
    private val headerInfo = LinearLayout(activity)
    private val formatBadge = TextView(activity)
    private val content = FrameLayout(activity)
    private val tabButtons = ArrayList<UuButton>(4)
    private val tabLabels = listOf(
        R.string.binary_analysis_tab_overview,
        R.string.binary_analysis_tab_disasm,
        R.string.binary_analysis_tab_strings,
        R.string.binary_analysis_tab_structure,
    )
    private var state: BinaryUiState? = null
    private var currentTab = 0
    private var disasmReport: JSONObject? = null
    private var disasmArch: String? = null
    private var disasmOffset: Long? = null
    private var disasmGeneration = 0

    init {
        val name = TextView(activity).apply {
            text = file.name
            setTextColor(C["primary"]!!)
            textSize = 16f
            typeface = Typeface.DEFAULT_BOLD
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
        }
        formatBadge.apply {
            text = "…"
            setTextColor(C["accent"]!!)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            includeFontPadding = false
            setPadding(dp(9), dp(4), dp(9), dp(4))
            background = roundedBg(dp(99), C["accent_soft"]!!, dp(1), C["accent_line"]!!)
            layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(10) }
        }
        val nameRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(name)
            addView(formatBadge)
        }
        headerInfo.orientation = LinearLayout.HORIZONTAL
        headerInfo.addView(TextView(activity).apply {
            UuMetrics.text(this)
            text = activity.getString(R.string.binary_analysis_loading)
            setTextColor(C["secondary"]!!)
            textSize = 12f
        })
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = roundedBg(dp(14), C["bg_surface_card"]!!, dp(1), C["hairline"]!!)
            addView(nameRow)
            addView(UuHorizontalScrollView(activity).apply {
                addView(headerInfo)
                layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) }
            })
        }
        val tabs = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { setMargins(0, dp(10), 0, dp(8)) }
        }
        tabLabels.forEachIndexed { index, label ->
            val button = UuButton(activity).apply {
                setText(label)
                actionStyle = ActionStyle.SECONDARY
                selectChoice(index == 0)
                setOnClickListener { renderTab(index) }
            }
            tabButtons += button
            tabs.addView(button, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                if (index > 0) marginStart = dp(6)
            })
        }
        content.minimumHeight = dp(300)
        root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(8), dp(14), dp(8))
            addView(header)
            addView(tabs)
            addView(content, LinearLayout.LayoutParams(MATCH, 0, 1f))
        }
        showLoading()
    }

    private fun showLoading() {
        content.removeAllViews()
        content.addView(TextView(activity).apply {
            UuMetrics.text(this)
            text = activity.getString(R.string.binary_analysis_loading)
            setTextColor(C["secondary"]!!)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(24), dp(16), dp(24))
        }, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
    }

    fun showError(message: CharSequence) {
        content.removeAllViews()
        content.addView(TextView(activity).apply {
            UuMetrics.text(this)
            text = message
            setTextColor(C["state_error"]!!)
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(24), dp(16), dp(24))
        }, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER))
    }

    private fun text(value: CharSequence, sp: Float = 11f, color: Int = C["primary"]!!,
                     mono: Boolean = false, bold: Boolean = false): TextView = TextView(activity).apply {
        text = value
        textSize = sp
        setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
        else if (mono) typeface = Typeface.MONOSPACE
    }

    private fun infoChip(label: String, value: String): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(10), dp(7), dp(10), dp(7))
        background = roundedBg(dp(10), C["bg_surface_dim"]!!, dp(1), C["hairline"]!!)
        layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(8) }
        addView(text(label, 9f, C["tertiary"]!!, bold = true).apply { letterSpacing = 0.08f })
        addView(text(value, 12f, C["primary"]!!, mono = true).apply {
            layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(3) }
        })
    }

    fun applyState(newState: BinaryUiState) {
        state = newState
        disasmReport = newState.disasm
        disasmArch = newState.arch
        disasmOffset = binaryJsonLong(newState.disasm?.opt("offset")) ?: newState.initialOffset
        updateHeader(newState)
        renderTab(currentTab)
    }

    private fun updateHeader(s: BinaryUiState) {
        val format = s.pe?.optString("format") ?: s.elf?.optString("format") ?: "RAW"
        formatBadge.text = format
        headerInfo.removeAllViews()
        val arch = s.pe?.optString("arch") ?: s.elf?.optString("arch") ?: "?"
        val entry = s.pe?.optString("entryRva") ?: s.elf?.optString("entry") ?: "0x0"
        val overlay = s.pe?.optJSONObject("overlay")?.optLong("size")
        val summary = s.entropy?.optJSONObject("summary")
        headerInfo.addView(infoChip(activity.getString(R.string.binary_analysis_overview_format), format))
        headerInfo.addView(infoChip(activity.getString(R.string.binary_analysis_overview_arch), arch))
        headerInfo.addView(infoChip(activity.getString(R.string.binary_analysis_overview_entry), entry))
        headerInfo.addView(infoChip(activity.getString(R.string.binary_analysis_overview_file_size), fmt(file.length())))
        if (overlay != null && overlay > 0) {
            headerInfo.addView(infoChip(activity.getString(R.string.binary_analysis_overview_overlay), fmt(overlay)))
        }
        if (summary != null && summary.has("mean")) {
            headerInfo.addView(infoChip(activity.getString(R.string.binary_analysis_overview_entropy), binaryFormatFloat(summary.optDouble("mean"))))
        }
    }

    private fun renderTab(index: Int) {
        val s = state ?: return
        currentTab = index
        tabButtons.forEachIndexed { i, button -> button.selectChoice(i == index) }
        val view = when (index) {
            0 -> buildOverview(s)
            1 -> buildDisasm()
            2 -> buildStrings(s)
            else -> buildStructure(s)
        }
        content.removeAllViews()
        content.addView(view, FrameLayout.LayoutParams(MATCH, MATCH))
    }

    private fun card(): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(12), dp(11), dp(12), dp(11))
        background = roundedBg(dp(12), C["bg_surface_card"]!!, dp(1), C["hairline"]!!)
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) }
    }

    private fun sectionTitle(title: String): TextView = text(title, 10f, C["tertiary"]!!, bold = true).apply {
        letterSpacing = 0.1f
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply {
            setMargins(0, dp(12), 0, dp(6))
        }
    }

    private fun factRow(label: String, value: String): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        setPadding(0, dp(4), 0, dp(4))
        addView(text(label, 11f, C["secondary"]!!).apply {
            layoutParams = LinearLayout.LayoutParams(dp(96), WRAP)
        })
        addView(text(value, 11f, C["primary"]!!, mono = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
            setTextIsSelectable(true)
        })
    }

    private fun buildOverview(s: BinaryUiState): View {
        val scroll = UuScrollView(activity)
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(20))
        }
        val entropy = s.entropy
        if (entropy != null) {
            val blocks = ArrayList<Double>()
            val rawBlocks = entropy.optJSONArray("blocks") ?: JSONArray()
            for (i in 0 until rawBlocks.length()) blocks += rawBlocks.getJSONObject(i).optDouble("entropy", 0.0)
            val summary = entropy.optJSONObject("summary")
            val card = card()
            card.addView(text(activity.getString(R.string.binary_analysis_overview_entropy), 10f, C["tertiary"]!!, bold = true).apply { letterSpacing = 0.1f })
            card.addView(EntropyHeatmapView(activity, blocks).apply {
                layoutParams = LinearLayout.LayoutParams(MATCH, dp(46)).apply { topMargin = dp(8) }
                background = roundedBg(dp(6), C["bg_surface_dim"]!!)
            })
            if (summary != null) {
                card.addView(text(activity.getString(
                    R.string.binary_analysis_entropy_sample,
                    fmt(entropy.optLong("scannedBytes")),
                    binaryFormatFloat(summary.optDouble("mean")),
                    binaryFormatFloat(summary.optDouble("max")),
                ), 10f, C["secondary"]!!, mono = true).apply {
                    layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) }
                })
            }
            col.addView(card)
        }
        val facts = ArrayList<Pair<String, String>>()
        s.pe?.let { pe ->
            val imports = pe.optJSONArray("imports")
            if (imports != null && imports.length() > 0) {
                var functions = 0
                for (i in 0 until imports.length()) functions += imports.getJSONObject(i).optJSONArray("functions")?.length() ?: 0
                val dlls = (0 until imports.length()).take(4).map { imports.getJSONObject(it).optString("dll") }
                facts += activity.getString(R.string.binary_analysis_overview_imports) to "${imports.length()} DLL · $functions fn · ${dlls.joinToString(", ")}"
            }
            pe.optJSONObject("exports")?.let { exp ->
                val funcs = exp.optJSONArray("functions")?.length() ?: 0
                facts += activity.getString(R.string.binary_analysis_overview_exports) to "${exp.optString("dllName")} · $funcs / ${exp.optLong("numberOfNames")}"
            }
            pe.optJSONObject("resources")?.let { res ->
                facts += activity.getString(R.string.binary_analysis_overview_data_dirs) to "${res.optInt("entryCount")} resource entries"
            }
            val dirs = pe.optJSONArray("dataDirectories")?.length() ?: 0
            if (dirs > 0) facts += activity.getString(R.string.binary_analysis_overview_data_dirs) to "$dirs directories"
            pe.optString("entrySection").takeIf { it.isNotEmpty() && it != "null" }?.let {
                facts += activity.getString(R.string.binary_analysis_overview_entry) to "$it · ${pe.optString("entryRva")}"
            }
        }
        s.elf?.let { elf ->
            val needed = elf.optJSONArray("needed")
            if (needed != null && needed.length() > 0) {
                facts += activity.getString(R.string.binary_analysis_overview_needed) to
                    (0 until minOf(needed.length(), 4)).joinToString(", ") { needed.optString(it) }
            }
            val interpreter = elf.optString("interpreter").takeIf { it.isNotEmpty() && it != "null" }
            if (interpreter != null) facts += activity.getString(R.string.binary_analysis_overview_interpreter) to interpreter
            val symbols = elf.optJSONArray("symbols")?.length() ?: 0
            if (symbols > 0) facts += activity.getString(R.string.binary_analysis_overview_symbols) to symbols.toString()
            elf.optString("buildId").takeIf { it.isNotEmpty() && it != "null" }?.let {
                facts += activity.getString(R.string.binary_analysis_overview_build_id) to it
            }
        }
        if (facts.isNotEmpty()) {
            val card = card()
            facts.forEach { (label, value) -> card.addView(factRow(label, value)) }
            col.addView(card)
        }
        val sections = s.pe?.optJSONArray("sections") ?: s.elf?.optJSONArray("sections")
        if (sections != null && sections.length() > 0) {
            col.addView(sectionTitle(activity.getString(R.string.binary_analysis_overview_sections)))
            val card = card()
            for (i in 0 until sections.length()) {
                if (i > 0) card.addView(View(activity).apply {
                    setBackgroundColor(C["divider_subtle"]!!)
                    layoutParams = LinearLayout.LayoutParams(MATCH, 1)
                })
                val sec = sections.getJSONObject(i)
                val name = sec.optString("name").ifEmpty { "#${sec.optInt("index", i)}" }
                val address = if (sec.has("virtualAddress")) sec.optString("virtualAddress") else sec.optString("address")
                val offset = if (sec.has("rawPointer")) sec.optLong("rawPointer") else sec.optLong("offset")
                val size = if (sec.has("rawSize")) sec.optLong("rawSize") else sec.optLong("size")
                val flags = buildList {
                    if (sec.optBoolean("readable") || !sec.has("readable")) add("R")
                    if (sec.optBoolean("writable")) add("W")
                    if (sec.optBoolean("executable")) add("X")
                }
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(7), 0, dp(7))
                    isClickable = true
                    setOnClickListener { jumpDisasmTo(offset.coerceAtLeast(0L)) }
                }
                val left = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
                }
                left.addView(text(name, 12f, C["primary"]!!, mono = true, bold = true))
                val detail = buildString {
                    append(address).append("  ·  file ").append(String.format(Locale.US, "0x%X", offset))
                    append("  ·  ").append(fmt(size))
                    sec.optDouble("entropy").takeIf { !it.isNaN() }?.let {
                        append("  ·  ").append(activity.getString(R.string.binary_analysis_section_entropy, binaryFormatFloat(it)))
                    }
                }
                left.addView(text(detail, 10f, C["secondary"]!!, mono = true).apply {
                    layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(2) }
                })
                row.addView(left)
                if (flags.isNotEmpty()) {
                    row.addView(text(flags.joinToString(" "), 10f, C["accent"]!!, mono = true, bold = true).apply {
                        setPadding(dp(6), 0, 0, 0)
                    })
                }
                card.addView(row)
            }
            col.addView(card)
        }
        if (col.childCount == 0) {
            col.addView(text(activity.getString(R.string.binary_analysis_empty), 12f, C["secondary"]!!).apply {
                setPadding(dp(8), dp(24), dp(8), dp(24))
            })
        }
        scroll.addView(col)
        return scroll
    }

    private fun buildDisasm(): View {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, 0)
        }
        val report = disasmReport
        val arch = disasmArch
        val top = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val info = text("", 10f, C["secondary"]!!, mono = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f)
        }
        if (arch == null) {
            root.addView(text(activity.getString(R.string.binary_analysis_disasm_unsupported), 12f, C["secondary"]!!).apply {
                setPadding(dp(8), dp(24), dp(8), dp(24))
            })
            return root
        }
        if (report == null) {
            root.addView(text(activity.getString(R.string.binary_analysis_loading), 12f, C["secondary"]!!).apply {
                setPadding(dp(8), dp(24), dp(8), dp(24))
            })
            return root
        }
        val instructions = report.optJSONArray("instructions") ?: JSONArray()
        val errors = report?.optJSONArray("errors") ?: JSONArray()
        val startOffset = binaryJsonLong(report?.opt("offset")) ?: disasmOffset ?: 0L
        val pageLength = report?.optInt("length")?.coerceAtLeast(1) ?: 256
        info.text = activity.getString(R.string.binary_analysis_disasm_page, instructions.length(), startOffset)
        val prev = UuButton(activity).apply {
            actionStyle = ActionStyle.SECONDARY
            setText(R.string.binary_analysis_disasm_prev)
            isEnabled = startOffset > 0L
            setOnClickListener { jumpDisasmTo((startOffset - 256L).coerceAtLeast(0L)) }
        }
        val next = UuButton(activity).apply {
            actionStyle = ActionStyle.SECONDARY
            setText(R.string.binary_analysis_disasm_next)
            isEnabled = startOffset + pageLength < file.length() && errors.length() == 0
            setOnClickListener { jumpDisasmTo(startOffset + pageLength) }
        }
        val copyAll = UuButton(activity).apply {
            actionStyle = ActionStyle.TEXT
            setText(R.string.binary_analysis_copy_all)
            isEnabled = instructions.length() > 0
            setOnClickListener {
                copyToClipboard(activity, disasmPlainText(report))
                UuNotice.makeText(activity, R.string.binary_analysis_copied, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        top.addView(info)
        top.addView(prev)
        top.addView(next)
        top.addView(copyAll)
        root.addView(top, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(6) })

        val jumpInput = UuTextField(activity).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_GO
            setHint(R.string.binary_analysis_disasm_jump_hint)
        }
        fun submitJump() {
            val raw = jumpInput.text?.toString()?.trim()?.removePrefix("0x")?.removePrefix("0X").orEmpty()
            val parsed = raw.toLongOrNull(16)
            if (parsed == null || parsed < 0 || parsed >= file.length()) {
                UuNotice.makeText(activity, R.string.binary_analysis_disasm_jump_invalid, android.widget.Toast.LENGTH_SHORT).show()
            } else {
                jumpDisasmTo(parsed)
            }
        }
        jumpInput.setOnEditorActionListener { _, _, _ -> submitJump(); true }
        val jumpButton = UuButton(activity).apply {
            actionStyle = ActionStyle.SECONDARY
            setText(R.string.binary_analysis_disasm_jump)
            setOnClickListener { submitJump() }
        }
        val jumpRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(jumpInput, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(jumpButton, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(6) })
        }
        root.addView(jumpRow, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(8) })

        if (errors.length() > 0 || instructions.length() == 0) {
            val message = if (errors.length() > 0) {
                val e = errors.getJSONObject(0)
                listOf(e.optString("code"), e.optString("detail")).filter { it.isNotEmpty() }.joinToString(" · ")
            } else activity.getString(R.string.binary_analysis_disasm_unsupported)
            root.addView(text(message, 12f, C["secondary"]!!, mono = true).apply {
                setPadding(dp(8), dp(24), dp(8), dp(24))
                setTextIsSelectable(true)
            })
            return root
        }

        val vertical = UuScrollView(activity)
        vertical.layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f)
        val horizontal = UuHorizontalScrollView(activity)
        val rows = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = roundedBg(dp(12), C["bg_surface_dark"]!!, dp(1), C["hairline"]!!)
            minimumWidth = activity.resources.displayMetrics.widthPixels - dp(60)
        }
        for (i in 0 until instructions.length()) {
            val row = instructions.getJSONObject(i)
            val sb = SpannableStringBuilder()
            fun appendColored(value: String, color: Int) {
                val start = sb.length
                sb.append(value)
                sb.setSpan(ForegroundColorSpan(color), start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            appendColored(binaryFormatAddress(row.optString("address")), C["accent"]!!)
            sb.append("  ")
            appendColored(row.optString("bytes").padEnd(32), C["tertiary_light"]!!)
            sb.append("  ")
            appendColored(row.optString("text"), C["primary"]!!)
            val target = row.optString("targetAddress")
            if (target.isNotEmpty() && !row.isNull("targetAddress")) {
                val suffix = buildString {
                    append("  ; -> ").append(target)
                    val targetOffset = binaryJsonLong(row.opt("targetOffset"))
                    if (targetOffset != null) append(" (file ").append(String.format(Locale.US, "0x%X", targetOffset)).append(')')
                }
                appendColored(suffix, C["state_warning"]!!)
            }
            rows.addView(TextView(activity).apply {
                text = sb
                textSize = 11f
                typeface = Typeface.MONOSPACE
                includeFontPadding = false
                isSingleLine = true
                setPadding(0, dp(3), 0, dp(3))
                setTextIsSelectable(true)
                setTextColor(C["primary"]!!)
            })
        }
        horizontal.addView(rows)
        vertical.addView(horizontal)
        root.addView(vertical)
        return root
    }

    private fun disasmPlainText(report: JSONObject?): String {
        val sb = StringBuilder()
        val instructions = report?.optJSONArray("instructions") ?: JSONArray()
        for (i in 0 until instructions.length()) {
            val row = instructions.getJSONObject(i)
            sb.append(binaryFormatAddress(row.optString("address"))).append("  ")
                .append(row.optString("bytes").padEnd(32)).append("  ")
                .append(row.optString("text"))
            val target = row.optString("targetAddress")
            if (target.isNotEmpty() && !row.isNull("targetAddress")) sb.append("  ; -> ").append(target)
            sb.append('\n')
        }
        return sb.toString().trimEnd('\n')
    }

    private fun jumpDisasmTo(offset: Long) {
        val clamped = offset.coerceIn(0L, maxOf(0L, file.length() - 1))
        disasmReport = null
        disasmOffset = clamped
        renderTab(1)
        loadDisasmPage(clamped)
    }

    private fun loadDisasmPage(offset: Long) {
        val arch = disasmArch ?: return
        val generation = ++disasmGeneration
        featureThread {
            try {
                val report = BinaryDisassembly.disassemble(file, offset, 256, arch, 64)
                activity.runFeatureOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                    if (dialog?.isShowing != true || cancelled.get() || generation != disasmGeneration) return@runFeatureOnUiThread
                    disasmReport = report
                    disasmOffset = binaryJsonLong(report.opt("offset")) ?: offset
                    if (currentTab == 1) renderTab(1)
                }
            } catch (e: Exception) {
                activity.runFeatureOnUiThread {
                    if (activity.isFinishing || activity.isDestroyed) return@runFeatureOnUiThread
                    if (dialog?.isShowing != true || cancelled.get() || generation != disasmGeneration) return@runFeatureOnUiThread
                    disasmReport = JSONObject()
                        .put("offset", offset)
                        .put("length", 0)
                        .put("instructions", JSONArray())
                        .put("errors", JSONArray().put(JSONObject()
                            .put("code", "DISASM_FAILED")
                            .put("detail", e.javaClass.simpleName)))
                    disasmOffset = offset
                    if (currentTab == 1) renderTab(1)
                }
            }
        }
    }

    private fun buildStrings(s: BinaryUiState): View {
        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, 0)
        }
        val encodings = listOf("ascii" to "ASCII", "utf8" to "UTF-8", "utf16le" to "UTF-16LE", "shift_jis" to "Shift-JIS", "gbk" to "GBK")
        var currentEncoding = "ascii"
        var allStrings: JSONArray = s.strings[currentEncoding] ?: JSONArray()
        var shown = ArrayList<Pair<Long, String>>()
        val search = UuTextField(activity).apply {
            setSingleLine(true)
            inputType = InputType.TYPE_CLASS_TEXT
            setHint(R.string.binary_analysis_strings_search)
        }
        val count = text("", 10f, C["secondary"]!!, mono = true)
        val empty = text(activity.getString(R.string.binary_analysis_strings_empty), 12f, C["secondary"]!!).apply {
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(24), dp(8), dp(24))
            visibility = View.GONE
        }
        val list = ListView(activity).apply {
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            divider = ColorDrawable(Color.TRANSPARENT)
            dividerHeight = dp(6)
        }
        val listHolder = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f)
            addView(list, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(empty, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER))
        }
        val adapter = object : BaseAdapter() {
            override fun getCount(): Int = shown.size
            override fun getItem(position: Int): Pair<Long, String> = shown[position]
            override fun getItemId(position: Int): Long = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                val (offset, value) = getItem(position)
                return (convertView as? UuChoiceCell ?: UuChoiceCell(parent.context)).apply {
                    bind(String.format(Locale.US, "%08X  %s", offset, value), listMode = true) {
                        copyToClipboard(activity, value)
                        UuNotice.makeText(activity, R.string.binary_analysis_copied, android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        fun applyFilter(query: String) {
            val needle = query.trim()
            val filtered = ArrayList<Pair<Long, String>>()
            for (i in 0 until allStrings.length()) {
                val item = allStrings.getJSONObject(i)
                val offset = item.optLong("offset")
                val value = item.optString("text")
                val hexOffset = String.format(Locale.US, "%08X", offset)
                if (needle.isEmpty() || value.contains(needle, ignoreCase = true) || hexOffset.contains(needle, ignoreCase = true)) {
                    filtered += offset to value
                }
            }
            shown = filtered
            adapter.notifyDataSetChanged()
            count.text = activity.getString(R.string.binary_analysis_strings_limit, shown.size, fmt(s.sampleBytes.toLong()))
            val isAllEmpty = allStrings.length() == 0
            empty.setText(if (isAllEmpty) R.string.binary_analysis_strings_empty else R.string.binary_analysis_strings_no_match)
            empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
            list.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
        }
        val encodingRow = UuHorizontalScrollView(activity)
        val encodingButtons = LinearLayout(activity).apply { orientation = LinearLayout.HORIZONTAL }
        val buttons = ArrayList<Pair<String, UuButton>>()
        encodings.forEachIndexed { i, (key, label) ->
            val button = UuButton(activity).apply {
                setText(label)
                selectChoice(i == 0)
                setOnClickListener {
                    currentEncoding = key
                    allStrings = s.strings[key] ?: JSONArray()
                    buttons.forEach { (k, b) -> b.selectChoice(k == currentEncoding) }
                    applyFilter(search.text?.toString().orEmpty())
                }
            }
            buttons += key to button
            encodingButtons.addView(button, LinearLayout.LayoutParams(WRAP, WRAP).apply { if (i > 0) marginStart = dp(6) })
        }
        encodingRow.addView(encodingButtons)
        search.doAfterTextChanged { applyFilter(it?.toString().orEmpty()) }
        list.adapter = adapter
        root.addView(search, LinearLayout.LayoutParams(MATCH, WRAP))
        root.addView(encodingRow, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            setMargins(0, dp(8), 0, 0)
        })
        root.addView(count, LinearLayout.LayoutParams(MATCH, WRAP).apply {
            setMargins(0, dp(8), 0, dp(2))
        })
        root.addView(listHolder)
        applyFilter("")
        return root
    }

    private fun buildStructure(s: BinaryUiState): View {
        val scroll = UuScrollView(activity)
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(20))
        }
        fun addBlock(title: String, body: String) {
            if (body.isBlank()) return
            col.addView(sectionTitle(title))
            col.addView(TextView(activity).apply {
                text = body.trimEnd()
                textSize = 11f
                typeface = Typeface.MONOSPACE
                setTextColor(C["primary"]!!)
                includeFontPadding = false
                setTextIsSelectable(true)
                setLineSpacing(dp(2).toFloat(), 1f)
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = roundedBg(dp(12), C["bg_surface_dark"]!!, dp(1), C["hairline"]!!)
            })
        }
        val copyRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) }
        }
        if (s.pe != null) {
            copyRow.addView(UuButton(activity).apply {
                actionStyle = ActionStyle.SECONDARY
                setText(R.string.binary_analysis_copy_pe_json)
                setOnClickListener {
                    copyToClipboard(activity, s.pe.toString(2))
                    UuNotice.makeText(activity, R.string.binary_analysis_copied, android.widget.Toast.LENGTH_SHORT).show()
                }
            }, LinearLayout.LayoutParams(0, WRAP, 1f))
        }
        if (s.elf != null) {
            copyRow.addView(UuButton(activity).apply {
                actionStyle = ActionStyle.SECONDARY
                setText(R.string.binary_analysis_copy_elf_json)
                setOnClickListener {
                    copyToClipboard(activity, s.elf.toString(2))
                    UuNotice.makeText(activity, R.string.binary_analysis_copied, android.widget.Toast.LENGTH_SHORT).show()
                }
            }, LinearLayout.LayoutParams(0, WRAP, 1f).apply { if (s.pe != null) marginStart = dp(6) })
        }
        if (copyRow.childCount > 0) col.addView(copyRow)
        s.pe?.let { pe ->
            addBlock(activity.getString(R.string.binary_analysis_structure_pe), buildString {
                appendLine("format   ${pe.optString("format")}  ${pe.optString("arch")}  machine ${pe.optString("machine")}")
                appendLine("entry    ${pe.optString("entryRva")}  file ${pe.opt("entryOffset")}")
                appendLine("base     ${pe.optString("imageBase")}  image ${pe.optLong("imageSize")}  headers ${pe.optLong("headersSize")}")
                appendLine("checksum ${pe.optString("checksum")}  timestamp ${pe.optLong("timeDateStamp")}  dll ${pe.optBoolean("dll")}")
                val dirs = pe.optJSONArray("dataDirectories") ?: JSONArray()
                if (dirs.length() > 0) {
                    appendLine()
                    appendLine("DATA DIRECTORIES")
                    for (i in 0 until dirs.length()) {
                        val d = dirs.getJSONObject(i)
                        appendLine("  ${d.optInt("index")}  ${d.optString("name").padEnd(24)} ${d.optString("rva").padEnd(12)} ${d.optLong("size")}")
                    }
                }
                pe.optJSONObject("exports")?.let { exp ->
                    appendLine()
                    appendLine("EXPORTS  ${exp.optString("dllName")}  base ${exp.optLong("base")}  names ${exp.optLong("numberOfNames")}")
                    val funcs = exp.optJSONArray("functions") ?: JSONArray()
                    for (i in 0 until funcs.length()) {
                        val f = funcs.getJSONObject(i)
                        appendLine("  ${f.optString("name").padEnd(32)} ord ${f.optLong("ordinal")}  ${f.optString("rva")}  file ${f.opt("offset")}")
                    }
                }
                pe.optJSONObject("resources")?.let { res ->
                    val types = res.optJSONArray("types") ?: JSONArray()
                    appendLine()
                    appendLine("RESOURCES  entries ${res.optInt("entryCount")}")
                    if (types.length() > 0) appendLine("  " + (0 until types.length()).joinToString(", ") {
                        val t = types.getJSONObject(it)
                        if (t.has("name")) t.optString("name") else "id ${t.optInt("id")}"
                    })
                }
            })
            val imports = pe.optJSONArray("imports") ?: JSONArray()
            if (imports.length() > 0) {
                col.addView(sectionTitle("IMPORTS"))
                for (i in 0 until imports.length()) {
                    val imp = imports.getJSONObject(i)
                    val funcs = imp.optJSONArray("functions") ?: JSONArray()
                    val labels = (0 until funcs.length()).map { index ->
                        val f = funcs.getJSONObject(index)
                        if (f.has("ordinal")) "#${f.optInt("ordinal")}" else f.optString("name").ifEmpty { f.optString("rva") }
                    }
                    val arrow = text("▸", 12f, C["accent"]!!, mono = true, bold = true)
                    val group = LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(dp(12), dp(9), dp(12), dp(9))
                        background = roundedBg(dp(12), C["bg_surface_dark"]!!, dp(1), C["hairline"]!!)
                        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) }
                    }
                    val header = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        isClickable = true
                        addView(arrow, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginEnd = dp(8) })
                        addView(text("${imp.optString("dll")}  (${funcs.length()})", 11f, C["primary"]!!, mono = true, bold = true),
                            LinearLayout.LayoutParams(0, WRAP, 1f))
                    }
                    val body = text(labels.joinToString(", "), 10f, C["secondary"]!!, mono = true).apply {
                        visibility = View.GONE
                        setPadding(0, dp(7), 0, 0)
                        setTextIsSelectable(true)
                    }
                    header.setOnClickListener {
                        val expand = body.visibility != View.VISIBLE
                        body.visibility = if (expand) View.VISIBLE else View.GONE
                        arrow.text = if (expand) "▾" else "▸"
                    }
                    group.addView(header)
                    group.addView(body)
                    col.addView(group)
                }
            }
        }
        s.elf?.let { elf ->
            addBlock(activity.getString(R.string.binary_analysis_structure_elf), buildString {
                appendLine("format   ${elf.optString("format")}  ${elf.optString("endian")} endian  ${elf.optString("arch")}  type ${elf.optString("type")}")
                appendLine("entry    ${elf.optString("entry")}  file ${elf.opt("entryOffset")}")
                elf.optString("interpreter").takeIf { it.isNotEmpty() && it != "null" }?.let { appendLine("interp   $it") }
                elf.optString("soname").takeIf { it.isNotEmpty() && it != "null" }?.let { appendLine("soname   $it") }
                elf.optString("rpath").takeIf { it.isNotEmpty() && it != "null" }?.let { appendLine("rpath    $it") }
                elf.optString("runpath").takeIf { it.isNotEmpty() && it != "null" }?.let { appendLine("runpath  $it") }
                elf.optString("buildId").takeIf { it.isNotEmpty() && it != "null" }?.let { appendLine("buildid  $it") }
                val notes = elf.optJSONArray("notes") ?: JSONArray()
                if (notes.length() > 0) {
                    appendLine()
                    appendLine("NOTES")
                    for (i in 0 until notes.length()) {
                        val note = notes.getJSONObject(i)
                        appendLine("  ${note.optString("name").padEnd(8)} ${note.optString("typeName").padEnd(18)} ${note.optString("desc").take(80)}")
                    }
                }
                val versionDefs = elf.optJSONArray("versionDefinitions") ?: JSONArray()
                if (versionDefs.length() > 0) {
                    appendLine()
                    appendLine("VERSION DEFINITIONS")
                    appendLine("  " + (0 until versionDefs.length()).joinToString(", ") { versionDefs.optString(it) })
                }
                val versionReqs = elf.optJSONArray("versionRequirements") ?: JSONArray()
                if (versionReqs.length() > 0) {
                    appendLine()
                    appendLine("VERSION REQUIREMENTS")
                    for (i in 0 until versionReqs.length()) {
                        val req = versionReqs.getJSONObject(i)
                        val versions = req.optJSONArray("versions") ?: JSONArray()
                        val labels = (0 until versions.length()).joinToString(", ") { versions.optString(it) }
                        appendLine("  ${req.optString("file")}: $labels")
                    }
                }
                val needed = elf.optJSONArray("needed") ?: JSONArray()
                if (needed.length() > 0) {
                    appendLine()
                    appendLine("NEEDED")
                    for (i in 0 until needed.length()) appendLine("  ${needed.optString(i)}")
                }
                val programs = elf.optJSONArray("programHeaders") ?: JSONArray()
                if (programs.length() > 0) {
                    appendLine()
                    appendLine("PROGRAM HEADERS")
                    for (i in 0 until programs.length()) {
                        val p = programs.getJSONObject(i)
                        val flags = buildString {
                            if (p.optBoolean("readable")) append('R')
                            if (p.optBoolean("writable")) append('W')
                            if (p.optBoolean("executable")) append('X')
                        }
                        appendLine("  ${p.optString("type").padEnd(14)} off ${p.optLong("offset").toString(16)}  va ${p.optString("vaddr").padEnd(12)} filesz ${p.optLong("filesz")} memsz ${p.optLong("memsz")} $flags")
                    }
                }
                val sections = elf.optJSONArray("sections") ?: JSONArray()
                if (sections.length() > 0) {
                    appendLine()
                    appendLine("SECTIONS")
                    for (i in 0 until sections.length()) {
                        val sec = sections.getJSONObject(i)
                        val flags = buildString {
                            if (sec.optBoolean("allocated")) append('A')
                            if (sec.optBoolean("writable")) append('W')
                            if (sec.optBoolean("executable")) append('X')
                        }
                        appendLine("  ${sec.optString("name").padEnd(18)} ${sec.optString("type").padEnd(10)} va ${sec.optString("address").padEnd(12)} off ${sec.optLong("offset").toString(16)} size ${sec.optLong("size")} $flags")
                    }
                }
                val symbols = elf.optJSONArray("symbols") ?: JSONArray()
                if (symbols.length() > 0) {
                    appendLine()
                    appendLine("DYNAMIC SYMBOLS")
                    for (i in 0 until symbols.length()) {
                        val sym = symbols.getJSONObject(i)
                        appendLine("  ${sym.optString("name").padEnd(28)} ${sym.optString("type").padEnd(7)} ${sym.optString("bind").padEnd(7)} ${sym.optString("value")} ${if (sym.optBoolean("defined")) "defined" else "import"}")
                    }
                }
            })
        }
        if (col.childCount == 0) {
            col.addView(text(activity.getString(R.string.binary_analysis_empty), 12f, C["secondary"]!!).apply {
                setPadding(dp(8), dp(24), dp(8), dp(24))
            })
        }
        scroll.addView(col)
        return scroll
    }
}
