package inc.`fun`.joyride.art

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.text.LineBreaker
import android.view.Gravity
import android.view.animation.OvershootInterpolator
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView
import inc.`fun`.joyride.R
import kotlin.math.roundToInt

/** Shared Joyride / nOS setup palette. Dialog and menu panels use [panel]. */
internal val ink = 0xffe6e6e6.toInt()
internal val muted = 0xffa1a1a6.toInt()
internal val panel = 0xff222225.toInt()
internal val secondaryFill = 0xff262626.toInt()
internal val accent = 0xff459dff.toInt()
internal val link = 0xff67b3ff.toInt()
internal val placeholder = 0xff7d7d88.toInt()
internal val success = 0xff28c76f.toInt()
internal val danger = 0xffff6b6b.toInt()

internal fun Context.dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()

internal fun roundedFill(fill: Int, radiusPx: Int, strokeColor: Int? = null, strokePx: Int = 1): GradientDrawable =
    GradientDrawable().apply {
        cornerRadius = radiusPx.toFloat()
        setColor(fill)
        if (strokeColor != null) setStroke(strokePx, strokeColor)
    }

internal fun Context.panelSurface(radiusDp: Int = 18) = roundedFill(panel, dp(radiusDp))

internal fun Context.fieldSurface() = roundedFill(secondaryFill, dp(18))

internal fun Context.joyrideLabel(
    words: CharSequence,
    size: Int = 15,
    color: Int = muted,
    weight: Int = 500,
    gravity: Int = Gravity.CENTER,
) = TextView(this).apply {
    text = words
    textSize = size.toFloat()
    this.gravity = gravity
    includeFontPadding = false
    setTextColor(color)
    setLineSpacing(dp(2).toFloat(), 1f)
    typeface = Typeface.create(Typeface.DEFAULT, weight, false)
    breakStrategy = LineBreaker.BREAK_STRATEGY_BALANCED
}

internal fun Context.joyrideTitle(words: CharSequence) = joyrideLabel(words, 24, ink).apply {
    letterSpacing = -.008f
    isAccessibilityHeading = true
    minimumHeight = lineHeight
}

internal fun Context.joyridePill(words: String, primary: Boolean = true, tap: () -> Unit) =
    object : Button(this) {
        override fun setPressed(pressed: Boolean) {
            super.setPressed(pressed)
            val scale = if (pressed) .97f else 1f
            animate().scaleX(scale).scaleY(scale).alpha(if (pressed) .85f else 1f)
                .setInterpolator(if (pressed) null else OvershootInterpolator())
                .setDuration(if (pressed) 80 else 200).start()
        }
    }.apply {
        text = words
        isAllCaps = false
        textSize = 17f
        letterSpacing = 0f
        includeFontPadding = false
        gravity = Gravity.CENTER
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        minimumHeight = dp(60)
        setPadding(dp(16), dp(12), dp(16), dp(12))
        filterTouchesWhenObscured = true
        stateListAnimator = null
        setTextColor(if (primary) Color.BLACK else ink)
        background = roundedFill(if (primary) Color.WHITE else secondaryFill, dp(100))
        setOnClickListener { tap() }
    }

internal fun Context.joyrideCompactPill(
    words: String,
    primary: Boolean = false,
    tap: (() -> Unit)? = null,
) = TextView(this).apply {
    text = words
    textSize = 13f
    includeFontPadding = false
    gravity = Gravity.CENTER
    typeface = Typeface.create(Typeface.DEFAULT, 600, false)
    setTextColor(if (primary) Color.BLACK else ink)
    setPadding(dp(14), dp(8), dp(14), dp(8))
    background = roundedFill(if (primary) Color.WHITE else secondaryFill, dp(100))
    if (tap != null) setOnClickListener { tap() }
}

internal fun Context.joyrideChip(words: String, selected: Boolean = false, tap: () -> Unit) =
    TextView(this).apply {
        text = words
        textSize = 13f
        includeFontPadding = false
        typeface = Typeface.create(Typeface.DEFAULT, 600, false)
        setTextColor(if (selected) Color.BLACK else ink)
        setPadding(dp(12), dp(8), dp(12), dp(8))
        background = roundedFill(if (selected) Color.WHITE else secondaryFill, dp(100))
        setOnClickListener { tap() }
    }

internal fun Context.joyrideField(initialText: String, hintText: String, password: Boolean = false) =
    EditText(this).apply {
        setText(initialText)
        hint = hintText
        setTextColor(ink)
        setHintTextColor(placeholder)
        textSize = 15f
        isSingleLine = true
        includeFontPadding = false
        setPadding(dp(14), dp(12), dp(14), dp(12))
        background = fieldSurface()
        if (password) {
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
    }

internal fun Context.joyrideBack(description: String, tap: () -> Unit) = ImageButton(this).apply {
    setImageResource(R.drawable.back)
    contentDescription = description
    background = null
    setOnClickListener { tap() }
}
