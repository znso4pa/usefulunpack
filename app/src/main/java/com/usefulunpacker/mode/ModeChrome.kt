package com.usefulunpacker

import android.graphics.Typeface
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.LinearLayout.LayoutParams
import android.widget.TextView
import androidx.annotation.StringRes

/**
 * Shared top chrome for full-screen modes (IDE, translation, terminal-like
 * surfaces): back action, optional tinted icon, title/subtitle and a single
 * trailing action slot. File mode keeps the existing toolbar + tab strip.
 */
internal class ModeHeaderBar(
    private val activity: MainActivity,
    @StringRes titleRes: Int,
    subtitleText: CharSequence? = null,
    iconRes: Int? = null,
) : LinearLayout(activity) {
    val titleView = TextView(activity).apply {
        setTextColor(C["primary"]!!)
        textSize = 15.5f
        typeface = Typeface.DEFAULT_BOLD
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.END
        text = activity.getString(titleRes)
    }
    val subtitleView = TextView(activity).apply {
        setTextColor(C["tertiary"]!!)
        textSize = 11f
        maxLines = 1
        ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        visibility = if (subtitleText == null) GONE else VISIBLE
        text = subtitleText ?: ""
    }
    private val row = UuActionBar(activity).apply {
        setBackgroundColor(C["surface_raised"]!!)
        setPadding(activity.dp(6), activity.dp(6), activity.dp(8), activity.dp(6))
        minimumHeight = activity.dp(56)
        gravity = Gravity.CENTER_VERTICAL
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(C["surface_raised"]!!)
        row.addView(UuIconButton(activity).apply {
            setImageResource(R.drawable.ic_arrow_back)
            contentDescription = activity.getString(R.string.action_close)
            setOnClickListener { activity.modeHost.hideMode() }
        }, LayoutParams(activity.dp(44), activity.dp(44)))
        if (iconRes != null) {
            val accent = C["accent"]!!
            row.addView(iconView(activity, iconRes, activity.dp(18), accent).apply {
                background = roundedBg(activity.dp(10), withAlpha(accent, 0x28))
                layoutParams = LayoutParams(activity.dp(34), activity.dp(34)).apply {
                    marginStart = activity.dp(4)
                }
            })
        }
        val textCol = LinearLayout(activity).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            val start = if (iconRes == null) activity.dp(6) else activity.dp(10)
            setPadding(start, 0, activity.dp(6), 0)
        }
        textCol.addView(titleView, LayoutParams(MATCH, WRAP))
        textCol.addView(subtitleView, LayoutParams(MATCH, WRAP))
        row.addView(textCol, LayoutParams(0, WRAP, 1f))
        addView(row, LayoutParams(MATCH, WRAP))
        addView(View(activity).apply { setBackgroundColor(C["divider"]!!) },
            LayoutParams(MATCH, activity.dp(1)))
    }

    fun addAction(view: View) {
        row.addView(view, LayoutParams(WRAP, WRAP).apply { marginStart = activity.dp(4) })
    }

    fun setSubtitle(text: CharSequence?) {
        subtitleView.text = text ?: ""
        subtitleView.visibility = if (text.isNullOrBlank()) GONE else VISIBLE
    }
}
