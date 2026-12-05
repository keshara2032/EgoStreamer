package com.egostreamer.app

import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * Screen-size independence for the XML controls.
 *
 * Layouts that are overlaid on the HUD are written with dp values that mean
 * "reference pixels on a 480-unit-tall screen" (the Vuzix M4000's native
 * height). [apply] rescales a view tree so one reference unit becomes
 * viewHeight / 480 real pixels — the same rule [HudView] uses — so controls
 * and HUD keep their proportions on the glasses, a phone, or any density.
 */
object HudScale {

    private class Original(
        val textSize: Float,
        val padding: IntArray,
        val width: Int,
        val height: Int,
        val margins: IntArray?,
        val minWidth: Int
    )

    /** Factor that turns XML dp into "reference units" for a root of [heightPx]. */
    fun factorFor(view: View, heightPx: Int): Float {
        val density = view.resources.displayMetrics.density
        return (heightPx / HudView.REF_HEIGHT) / density
    }

    /** Idempotent: always scales from the values the XML first produced. */
    fun apply(view: View, factor: Float) {
        val original = (view.getTag(R.id.hud_scale_original) as? Original)
            ?: capture(view).also { view.setTag(R.id.hud_scale_original, it) }

        if (view is TextView) {
            view.setTextSize(TypedValue.COMPLEX_UNIT_PX, original.textSize * factor)
            if (original.minWidth > 0) view.minWidth = s(original.minWidth, factor)
        }
        val p = original.padding
        view.setPaddingRelative(s(p[0], factor), s(p[1], factor), s(p[2], factor), s(p[3], factor))

        view.layoutParams?.let { lp ->
            if (original.width > 0) lp.width = s(original.width, factor)
            if (original.height > 0) lp.height = s(original.height, factor)
            val m = original.margins
            if (lp is ViewGroup.MarginLayoutParams && m != null) {
                lp.marginStart = s(m[0], factor)
                lp.topMargin = s(m[1], factor)
                lp.marginEnd = s(m[2], factor)
                lp.bottomMargin = s(m[3], factor)
                lp.leftMargin = lp.marginStart
                lp.rightMargin = lp.marginEnd
            }
            view.layoutParams = lp
        }

        if (view is ViewGroup) {
            for (i in 0 until view.childCount) apply(view.getChildAt(i), factor)
        }
    }

    private fun s(value: Int, factor: Float) = (value * factor).roundToInt()

    private fun capture(view: View): Original {
        val lp = view.layoutParams
        val margins = (lp as? ViewGroup.MarginLayoutParams)?.let {
            intArrayOf(it.marginStart, it.topMargin, it.marginEnd, it.bottomMargin)
        }
        return Original(
            textSize = (view as? TextView)?.textSize ?: 0f,
            padding = intArrayOf(view.paddingStart, view.paddingTop, view.paddingEnd, view.paddingBottom),
            width = lp?.width ?: 0,
            height = lp?.height ?: 0,
            margins = margins,
            minWidth = (view as? TextView)?.minWidth ?: 0
        )
    }
}

/**
 * HUD button looks, built in code so stroke widths and radii follow the same
 * reference scale. Designed for a see-through display: outlines and bright
 * text, no solid light fills (dark text on a bright fill turns see-through).
 */
object HudStyle {

    enum class Kind { PRIMARY, STOP }

    private const val GREEN = 0xFF5CFF8A.toInt()
    private const val WHITE = 0xFFFFFFFF.toInt()
    private const val RED = 0xFFFF6B6B.toInt()

    fun applyButton(view: TextView, factor: Float, kind: Kind) {
        val density = view.resources.displayMetrics.density
        fun px(ref: Float) = ref * factor * density
        val radius = px(if (kind == Kind.STOP) 12f else 16f)

        fun shape(fill: Int, strokeColor: Int, strokeRef: Float, r: Float = radius) = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = r
            setColor(fill)
            setStroke(px(strokeRef).roundToInt().coerceAtLeast(1), strokeColor)
        }

        fun glowing(color: Int, fillAlpha: Float): Drawable {
            val glowW = px(4f).roundToInt()
            val glow = shape(0x00000000, alpha(color, 0.35f), 8f, radius + glowW)
            val core = shape(alpha(color, fillAlpha), color, 3f)
            return LayerDrawable(arrayOf(glow, core)).apply {
                setLayerInset(1, glowW, glowW, glowW, glowW)
            }
        }

        val states = StateListDrawable()
        when (kind) {
            Kind.PRIMARY -> {
                states.addState(intArrayOf(-android.R.attr.state_enabled), shape(alpha(0xFF000000.toInt(), 0.35f), alpha(WHITE, 0.22f), 2f))
                states.addState(intArrayOf(android.R.attr.state_pressed), glowing(GREEN, 0.30f))
                states.addState(intArrayOf(android.R.attr.state_focused), glowing(GREEN, 0.16f))
                states.addState(intArrayOf(), shape(alpha(0xFF000000.toInt(), 0.35f), alpha(WHITE, 0.6f), 2f))
                view.setTextColor(
                    ColorStateList(
                        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
                        intArrayOf(alpha(WHITE, 0.4f), WHITE)
                    )
                )
            }
            Kind.STOP -> {
                // Always focused while streaming on the glasses, so the resting
                // look stays quiet; "armed" (first tap) is loud.
                states.addState(intArrayOf(android.R.attr.state_activated), shape(alpha(RED, 0.55f), RED, 3f))
                states.addState(intArrayOf(android.R.attr.state_pressed), shape(alpha(RED, 0.35f), RED, 2f))
                states.addState(intArrayOf(android.R.attr.state_focused), shape(alpha(0xFF000000.toInt(), 0.45f), alpha(WHITE, 0.75f), 2f))
                states.addState(intArrayOf(), shape(alpha(0xFF000000.toInt(), 0.45f), alpha(WHITE, 0.45f), 2f))
                view.setTextColor(
                    ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_activated), intArrayOf()),
                        intArrayOf(WHITE, alpha(WHITE, 0.8f))
                    )
                )
            }
        }
        view.background = states
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) view.defaultFocusHighlightEnabled = false
    }

    private fun alpha(color: Int, a: Float): Int {
        val value = (((color ushr 24) and 0xFF) * a).roundToInt().coerceIn(0, 255)
        return (value shl 24) or (color and 0x00FFFFFF)
    }
}

/** Tells see-through smart glasses apart from phones. */
object DeviceProfile {
    fun isSeeThroughGlasses(forceGlasses: Boolean): Boolean {
        if (forceGlasses) return true
        val manufacturer = Build.MANUFACTURER.orEmpty().lowercase()
        val model = Build.MODEL.orEmpty().lowercase()
        return "vuzix" in manufacturer || "vuzix" in model || model.startsWith("m4000") || model.startsWith("m400")
    }
}
