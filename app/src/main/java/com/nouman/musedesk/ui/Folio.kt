package com.nouman.musedesk.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Warm Folio palette (muse-desk DESIGN.md) + small programmatic-UI helpers.
 * The whole UI is built in code so the app needs no appcompat/material
 * dependency — just the platform + AndroidX WebKit.
 */
data class Palette(
    val dark: Boolean,
    val canvas: Int,
    val page: Int,
    val well: Int,
    val hairline: Int,
    val ink: Int,
    val secondary: Int,
    val tertiary: Int,
    val accent: Int,
    val accentSoft: Int,
    val chip: Int,
    val flag: Int,
    val onAccent: Int,
)

object Folio {
    fun palette(context: Context): Palette {
        val night = (context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return if (!night) Palette(
            dark = false,
            canvas = Color.parseColor("#F5EFE1"),
            page = Color.parseColor("#FBF6EC"),
            well = Color.parseColor("#EDE5D3"),
            hairline = Color.parseColor("#E5DDC5"),
            ink = Color.parseColor("#23251D"),
            secondary = Color.parseColor("#5E5A52"),
            tertiary = Color.parseColor("#9A9488"),
            accent = Color.parseColor("#2F5D46"),
            accentSoft = Color.parseColor("#D7E3D2"),
            chip = Color.parseColor("#EEE7D6"),
            flag = Color.parseColor("#C93A3E"),
            onAccent = Color.parseColor("#FBF6EC"),
        ) else Palette(
            dark = true,
            canvas = Color.parseColor("#150E07"),
            page = Color.parseColor("#2B2316"),
            well = Color.parseColor("#362C1D"),
            hairline = Color.parseColor("#3C3322"),
            ink = Color.parseColor("#F2EDE8"),
            secondary = Color.parseColor("#C5BCB0"),
            tertiary = Color.parseColor("#8A7F70"),
            accent = Color.parseColor("#8FBF9F"),
            accentSoft = Color.parseColor("#2C3D31"),
            chip = Color.parseColor("#3A3021"),
            flag = Color.parseColor("#F06A6E"),
            onAccent = Color.parseColor("#150E07"),
        )
    }

    val serif: Typeface = Typeface.create("serif", Typeface.NORMAL)
    val serifBold: Typeface = Typeface.create("serif", Typeface.BOLD)
    val serifItalic: Typeface = Typeface.create("serif", Typeface.ITALIC)
    val sans: Typeface = Typeface.create("sans-serif", Typeface.NORMAL)
    val sansMedium: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    val sansBold: Typeface = Typeface.create("sans-serif", Typeface.BOLD)
}

fun Context.dp(v: Int): Int =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics)
        .toInt()

fun roundedBg(fill: Int, radiusPx: Float, strokeColor: Int? = null, strokePx: Int = 1): GradientDrawable =
    GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fill)
        if (strokeColor != null) setStroke(strokePx, strokeColor)
    }

fun circleBg(fill: Int): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.OVAL
    setColor(fill)
}

fun rippleBg(fill: Int, radiusPx: Float, rippleColor: Int, strokeColor: Int? = null): RippleDrawable =
    RippleDrawable(
        ColorStateList.valueOf(rippleColor),
        roundedBg(fill, radiusPx, strokeColor),
        null,
    )

fun Context.text(
    value: CharSequence,
    sizeSp: Float,
    color: Int,
    typeface: Typeface = Folio.sans,
    gravity: Int = Gravity.START,
): TextView = TextView(this).apply {
    text = value
    setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
    setTextColor(color)
    this.typeface = typeface
    this.gravity = gravity
    includeFontPadding = false
}

fun Context.vBox(): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
}

fun Context.hBox(gravity: Int = Gravity.CENTER_VERTICAL): LinearLayout = LinearLayout(this).apply {
    orientation = LinearLayout.HORIZONTAL
    this.gravity = gravity
}

fun View.setPaddingDp(l: Int, t: Int, r: Int, b: Int) =
    setPadding(context.dp(l), context.dp(t), context.dp(r), context.dp(b))

fun LinearLayout.LayoutParams.margins(
    ctx: Context, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0,
): LinearLayout.LayoutParams = apply {
    setMargins(ctx.dp(l), ctx.dp(t), ctx.dp(r), ctx.dp(b))
}

fun wrapParams(): LinearLayout.LayoutParams =
    LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.WRAP_CONTENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )

fun matchWrapParams(): LinearLayout.LayoutParams =
    LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT,
    )

/** Relative "last opened" label, e.g. "Opened 2 h ago". */
fun lastOpenedLabel(lastOpenedAt: Long, now: Long = System.currentTimeMillis()): String {
    if (lastOpenedAt <= 0L) return "Not opened yet"
    val mins = (now - lastOpenedAt) / 60_000
    return when {
        mins < 1 -> "Opened just now"
        mins < 60 -> "Opened $mins min ago"
        mins < 60 * 24 -> "Opened ${mins / 60} h ago"
        mins < 60 * 24 * 7 -> "Opened ${mins / (60 * 24)} d ago"
        else -> "Opened ${mins / (60 * 24 * 7)} w ago"
    }
}
