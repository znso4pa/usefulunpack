package com.usefulunpacker

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * UI 小构件库（UI 架构评价 P4）。
 *
 * 原先这些 helper 全是 `browse/HomeHub.kt` 里的 `private fun homeXxx`，而且每个函数里都
 * 复制了一遍 `fun d(v: Int) = (v * density).toInt()`（**8 份**）。这里把它们形式化成
 * 通用构件：**HomeHub 先迁**，`PreviewFlow` / `TerminalPanel` / `AppSettings` 三个大文件
 * 渐进 adopt（它们体量大，一次全迁风险不成比例）。
 *
 * 命名：`textView` / `iconView` 带后缀，避开调用处常见的局部变量名（`text` / `icon`）。
 */

/** dp → px。收敛原先散在 8 个函数里的 `fun d(v: Int)`。 */
internal fun Context.dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

/** 圆角实底 + 可选发丝描边（[strokePx] 为 0 时不描边）。 */
/** Replace a color's alpha channel while preserving RGB. */
internal fun withAlpha(color: Int, alpha: Int): Int =
    (color and 0x00FFFFFF) or ((alpha.coerceIn(0, 255)) shl 24)

internal fun roundedBg(cornerPx: Int, fill: Int, strokePx: Int = 0, stroke: Int = 0): GradientDrawable =
    GradientDrawable().apply {
        cornerRadius = cornerPx.toFloat()
        setColor(fill)
        if (strokePx > 0) setStroke(strokePx, stroke)
    }

/** Keep press feedback small and clipped even on full-width rows. */
internal fun ripple(ctx: Context, color: Int, compact: Boolean = false): RippleDrawable {
    val mask = roundedBg(UuMetrics.px(ctx, R.dimen.corner_input), android.graphics.Color.WHITE)
    return RippleDrawable(ColorStateList.valueOf(color), null, mask).apply {
        radius = UuMetrics.px(ctx, if (compact) R.dimen.press_radius_icon else R.dimen.press_radius)
    }
}

/** Small press-scale feedback for cards; click/ripple handling is untouched. */
@android.annotation.SuppressLint("ClickableViewAccessibility")
internal fun View.attachPressScale(restScale: Float = 0.965f) {
    if (!android.animation.ValueAnimator.areAnimatorsEnabled()) return
    setOnTouchListener { v, event ->
        when (event.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                v.animate().cancel()
                v.animate().scaleX(restScale).scaleY(restScale).setDuration(90L)
                    .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            }
            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL -> {
                v.animate().cancel()
                v.animate().scaleX(1f).scaleY(1f).setDuration(160L)
                    .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
            }
        }
        false
    }
}

/** Fade + short vertical rise for cards and whole mode surfaces. */
internal fun View.playRiseIn(distancePx: Int, delayMs: Long = 0L, duration: Long = 210L) {
    if (!android.animation.ValueAnimator.areAnimatorsEnabled()) {
        alpha = 1f
        translationY = 0f
        return
    }
    animate().cancel()
    alpha = 0f
    translationY = distancePx.toFloat()
    animate().alpha(1f).translationY(0f)
        .setStartDelay(delayMs).setDuration(duration)
        .setInterpolator(android.view.animation.DecelerateInterpolator()).start()
}

/** Cancel running motion and restore the resting transform before hiding a view. */
internal fun View.resetMotion() {
    animate().cancel()
    alpha = 1f
    translationX = 0f
    translationY = 0f
    scaleX = 1f
    scaleY = 1f
}

/** 文本。[bold] 走 `Typeface.BOLD`。 */
internal fun textView(ctx: Context, s: CharSequence, sp: Float, color: Int, bold: Boolean = false): TextView =
    TextView(ctx).apply {
        text = s
        textSize = sp
        setTextColor(color)
        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
    }

/** 主文字（token `primary`）。 */
internal fun primaryText(ctx: Context, s: CharSequence, sp: Float, bold: Boolean = false): TextView =
    textView(ctx, s, sp, C["primary"]!!, bold)

/** 次文字（token `secondary`）。 */
internal fun secondaryText(ctx: Context, s: CharSequence, sp: Float): TextView =
    textView(ctx, s, sp, C["secondary"]!!)

/**
 * 装饰性图标：意义由旁边的文字（或所在卡片的整体描述，见 [mergeIntoA11yNode]）承担，
 * 所以标 `importantForAccessibility = NO` —— 别让 TalkBack 单独停在它上面。
 */
internal fun iconView(ctx: Context, res: Int, sizePx: Int, tint: Int): ImageView =
    ImageView(ctx).apply {
        setImageResource(res)
        setColorFilter(tint)
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        layoutParams = ViewGroup.LayoutParams(sizePx, sizePx)
    }

/**
 * 一行 n 个等重子项（最后一个不加间距）。
 *
 * [gapDp] 是 **dp 值**（和其它 kit 构件一致），内部换算成像素 —— 参数名带 `Dp` 后缀，
 * 就是为了让「这里要传 18，不是 `dp(18)`」在调用处一眼可见。
 *
 * 历史：旧 `HomeHub.homeRow` 的调用处传的是 `act.dp(18)`（已是像素），函数内又 `ctx.dp(gap)`
 * 一次 → 实际间距被放大到「设计值 × density」（≈49dp，取决于屏幕），不是 18dp。
 * P4 纯重构时原样保留，v6.5.0 按原意图修正：间距回到调用处写的 18 / 14 / 9 dp。
 */
internal fun equalRow(ctx: Context, vararg cells: View, gapDp: Int): LinearLayout {
    val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
    cells.forEachIndexed { i, v ->
        val lp = LinearLayout.LayoutParams(0, MATCH, 1f)
        if (i < cells.size - 1) lp.marginEnd = ctx.dp(gapDp)
        row.addView(v, lp)
    }
    return row
}

/**
 * 把一棵子树收成**一个** TalkBack 节点：根设 [desc]，所有后代标为「对无障碍不重要」。
 *
 * 卡片是「图标盒 + 标题 + 描述（+ 角标）」拼出来的、整体是一个可点区域 —— 逐个子 View 读
 * 会变成一串碎片（「浏览」「打开文件浏览器」「文件夹图标」…）。整卡只做一件事，就该被读成一句。
 */
internal fun View.mergeIntoA11yNode(desc: CharSequence) {
    contentDescription = desc
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
    fun mark(v: View) {
        if (v is ViewGroup) for (i in 0 until v.childCount) mark(v.getChildAt(i))
        if (v !== this) v.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }
    mark(this)
}

/**
 * 「标题 …… 尾注」的区块头。字号由调用处给（宽屏 / 手机两套骨架不一样，别写死在里面）。
 *
 * ⚠️ 这里**不放纵向 margin**：`LinearLayout` 第一遍测量不计子项的 `marginBottom`，权重卡片会把
 * 那 10dp 也吃掉、自己长高 10dp 并被裁。标题与卡片的间距改由**卡片自己的 `topMargin`** 出
 * （权重子项的 margin 是计入的）。
 */
internal fun sectionCap(
    ctx: Context,
    title: String,
    tail: String?,
    titleSp: Float,
    tailSp: Float,
): LinearLayout {
    val cap = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL or Gravity.BOTTOM
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
            .apply { setMargins(ctx.dp(2), 0, ctx.dp(2), 0) }
    }
    cap.addView(textView(ctx, title, titleSp, C["tertiary"]!!).apply { letterSpacing = 0.12f })
    if (tail != null) {
        cap.addView(textView(ctx, tail, tailSp, C["tertiary"]!!).apply {
            layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = ctx.dp(10) }
            gravity = Gravity.END
        })
    }
    return cap
}

/**
 * hero 卡：**横向内容** —— 图标盒在左、标题+描述居中、角标在右。
 *
 * 两张卡并排时单卡在宽屏约 560dp、手机竖屏约 380dp，纵向内容（图标在上）会让右侧空掉一大片，
 * 所以统一横向。卡高由外部决定：宽屏 `weight=1` 撑满、手机竖屏 `wrap_content`。
 */
internal fun heroCard(
    ctx: Context,
    iconRes: Int,
    title: String,
    desc: String,
    tag: String?,
    teal: Boolean,
    fallbackBg: Int,
    roomy: Boolean,
    onClick: () -> Unit,
): View {
    fun d(v: Int) = ctx.dp(v)
    val bg = GradientDrawable(
        GradientDrawable.Orientation.TL_BR,
        if (teal) intArrayOf(C["hero_grad_teal"]!!, fallbackBg)
        else intArrayOf(C["hero_grad_plain"]!!, fallbackBg),
    ).apply {
        cornerRadius = d(if (roomy) 20 else 17).toFloat()
    }
    val spacious = roomy && ctx.resources.configuration.screenHeightDp >= 520
    val box = if (spacious) d(62) else d(46)
    val glyph = if (spacious) d(32) else d(24)

    val row = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (spacious) setPadding(d(26), d(10), d(24), d(10)) else setPadding(d(14), d(8), d(12), d(8))
    }
    row.addView(iconView(ctx, iconRes, glyph, C["accent"]!!).apply {
        background = GradientDrawable().apply {
            cornerRadius = d(if (spacious) 17 else 13).toFloat(); setColor(C["accent_soft"]!!)
        }
        layoutParams = LinearLayout.LayoutParams(box, box)
    })
    val textCol = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = d(if (spacious) 20 else 14) }
    }
    textCol.addView(primaryText(ctx, title, if (spacious) 19f else 16f, bold = true))
    textCol.addView(secondaryText(ctx, desc, if (spacious) 13f else 11.5f).apply {
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = d(if (spacious) 7 else 4) }
        // 保险：极端窄屏也不让描述把卡片撑成 5 行（横向内容通常 1–2 行）。
        maxLines = 2
        ellipsize = android.text.TextUtils.TruncateAt.END
    })
    row.addView(textCol)
    if (tag != null) {
        row.addView(textView(ctx, tag, if (spacious) 11f else 10f, C["accent"]!!).apply {
            background = GradientDrawable().apply {
                cornerRadius = d(99).toFloat(); setColor(C["accent_soft"]!!)
            }
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            maxWidth = ctx.resources.getDimensionPixelSize(if (roomy) R.dimen.home_tag_max_width_wide else R.dimen.home_tag_max_width)
            setPadding(d(if (spacious) 11 else 9), d(5), d(if (spacious) 11 else 9), d(5))
            layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = d(12) }
        })
    }

    return FrameLayout(ctx).apply {
        background = bg
        foreground = ripple(ctx, C["ripple"]!!)
        isClickable = true
        isFocusable = true
        minimumHeight = d(if (spacious) 78 else 58)
        layoutParams = FrameLayout.LayoutParams(MATCH, WRAP)
        addView(row, FrameLayout.LayoutParams(MATCH, MATCH, Gravity.CENTER_VERTICAL))
        // 整卡 = 一个 a11y 单元（图标 / 标题 / 描述 / 角标合成一句）。
        mergeIntoA11yNode(if (tag != null) "$title，$desc，$tag" else "$title，$desc")
        setOnClickListener { onClick() }
    }
}

/** 快捷入口小卡：图标盒 + 标题 / 一行说明。 */
internal fun miniCard(
    ctx: Context,
    iconRes: Int,
    title: String,
    sub: String,
    bg: Int,
    roomy: Boolean,
    onClick: () -> Unit,
): LinearLayout {
    fun d(v: Int) = ctx.dp(v)
    val spacious = roomy && ctx.resources.configuration.screenHeightDp >= 520
    return LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        if (spacious) setPadding(d(15), d(14), d(15), d(14)) else setPadding(d(11), d(8), d(11), d(8))
        background = roundedBg(d(if (spacious) 16 else 14), bg, d(1), C["hairline"]!!)
        foreground = ripple(ctx, C["ripple"]!!)
        isClickable = true
        isFocusable = true
        // 返回的就是 LinearLayout，布局参数必须是同一族 —— 原先给的是
        // FrameLayout.LayoutParams（调用处都会覆盖，所以从没出过事）。
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
        addView(iconView(ctx, iconRes, d(if (spacious) 21 else 18), C["accent"]!!).apply {
            background = GradientDrawable().apply {
                cornerRadius = d(if (spacious) 12 else 11).toFloat(); setColor(C["accent_soft"]!!)
            }
            layoutParams = LinearLayout.LayoutParams(d(if (spacious) 42 else 36), d(if (spacious) 42 else 36))
                .apply { gravity = Gravity.CENTER }
        })
        val names = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        names.addView(primaryText(ctx, title, if (spacious) 14f else 13f, bold = true).apply {
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        })
        names.addView(textView(ctx, sub, if (spacious) 11f else 10f, C["tertiary"]!!).apply {
            layoutParams = LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = d(2) }
            setSingleLine(true); ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
        })
        addView(names, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = d(if (spacious) 13 else 11) })
        // 整卡 = 一个 a11y 单元（图标 / 标题 / 说明合成一句）。
        mergeIntoA11yNode("$title，$sub")
        setOnClickListener { onClick() }
    }
}
