package com.egostreamer.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.util.AttributeSet
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The heads-up display drawn over the camera view.
 *
 * Built for the Vuzix M4000 optical see-through display (854x480): black is
 * transparent there and only lit pixels are visible, so everything is bright
 * text and thin strokes, with dark scrims that only help on a phone's camera
 * preview.
 *
 * Sizing: everything is laid out on a reference canvas 480 units tall (the
 * M4000's native height) and scaled to the real view height, so the HUD looks
 * the same on the glasses and on a phone, whatever the screen density. The
 * width follows the screen's aspect ratio; elements are anchored to the edges.
 */
class HudView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    enum class Link { IDLE, CONNECTING, LIVE, UNSTABLE, LOST }

    /** Normalized (0..1) box in the streamed video frame. */
    data class Box(
        val x: Float,
        val y: Float,
        val w: Float,
        val h: Float,
        val label: String,
        val score: Float
    )

    /** CPR quality from the smartwatch. Rate in compressions/min, depth in cm. */
    data class Cpr(
        val rate: Float?,
        val depth: Float?,
        val rateMin: Float = 100f,
        val rateMax: Float = 120f,
        val depthMin: Float = 5f,
        val depthMax: Float = 6f
    )

    private class Field(
        var text: String,
        var confidence: Float?,
        var updatedAt: Long,
        var changedAt: Long
    ) {
        var cachedLayout: StaticLayout? = null
        var cachedKey: String? = null
    }

    private class HistoryEntry(val time: String, val action: String)

    companion object {
        const val REF_HEIGHT = 480f

        /** Redraw interval while boxes glide (30 fps: smooth, easy on the glasses' battery). */
        private const val BOX_GLIDE_FRAME_MS = 33L
        /** The action dims if no confident action arrives for this long. */
        private const val ACTION_STALE_MS = 30_000L
        /** The CPR panel hides when the smartwatch stops reporting. */
        private const val CPR_TTL_MS = 3_000L
        private const val CHANGE_ANIM_MS = 450L
        private const val HISTORY_SIZE = 4

        // Layout (reference units)
        private const val EDGE = 24f
        private const val TEXT_LEFT = 40f
        /** Bottom-right corner kept free for the Stop button. */
        const val STOP_BUTTON_RESERVE_H = 44f + 16f
        /** Right side kept clear of the lower third: Stop, or Stop + CPR panel. */
        private const val RIGHT_RESERVE_W = 210f
        private const val RIGHT_RESERVE_CPR_W = 310f

        private const val ORANGE = 0xFFFF8A1E.toInt()
        private const val CYAN = 0xFF7FE3FF.toInt()
        private const val GREEN = 0xFF5CFF8A.toInt()
        private const val AMBER = 0xFFFFC24A.toInt()
        private const val RED = 0xFFFF6B6B.toInt()
        private const val WHITE = 0xFFFFFFFF.toInt()
        private const val SOFT_WHITE = 0xFFE6ECF2.toInt()
        private const val GREY = 0xFFA8B2BE.toInt()
        private const val BLACK = 0xFF000000.toInt()

        private val CLASS_COLORS = mapOf(
            "hands" to 0xFFFFB347.toInt(),
            "dummy" to CYAN,
            "bp monitor" to 0xFFC9A7FF.toInt(),
            "defib pads" to GREEN,
            "bvm" to 0xFFFF8FB1.toInt(),
            "iv needle" to 0xFFFFE066.toInt()
        )
        private val FALLBACK_COLORS = intArrayOf(
            0xFF8FD3FF.toInt(), 0xFFB8F27C.toInt(), 0xFFFFA8D9.toInt(), 0xFFFFD27F.toInt()
        )

        private fun withAlpha(color: Int, alpha: Float): Int {
            val a = (((color ushr 24) and 0xFF) * alpha.coerceIn(0f, 1f)).roundToInt()
            return (a shl 24) or (color and 0x00FFFFFF)
        }

        private fun ease(t: Float): Float {
            val c = t.coerceIn(0f, 1f)
            return 1f - (1f - c) * (1f - c) * (1f - c)
        }
    }

    // ---- state ---------------------------------------------------------------
    private var u = 1f
    private var refW = 854f
    private val videoRect = RectF()

    var streaming = false
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    private var link = Link.IDLE
    /** Steadies boxes between detection results (see BoxTracker). */
    private val tracker = BoxTracker()
    private var protocol: Field? = null
    private var action: Field? = null
    private val history = ArrayDeque<HistoryEntry>()
    private var cpr: Cpr? = null
    private var cprAt = 0L
    private val clock = SimpleDateFormat("HH:mm", Locale.US)

    // ---- paints (reused; nothing is allocated per frame in the hot paths) --
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val tfBold = Typeface.create("sans-serif", Typeface.BOLD)
    private val tfMedium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val tfRegular = Typeface.create("sans-serif", Typeface.NORMAL)
    private val tfMono = Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
    private val rect = RectF()
    private val lines = FloatArray(32)

    init {
        // Paints are configured per element; text is drawn under a canvas
        // scale, which HWUI rasterizes at the final size (stays sharp).
        isFocusable = false
        isClickable = false
    }

    // ---- public API (UI thread) ---------------------------------------------
    fun setLink(newLink: Link) {
        if (link != newLink) {
            link = newLink
            invalidate()
        }
    }

    /** Where the streamed video is shown, in this view's coordinates. */
    fun setVideoRect(left: Int, top: Int, right: Int, bottom: Int) {
        videoRect.set(left.toFloat(), top.toFloat(), right.toFloat(), bottom.toFloat())
        invalidate()
    }

    fun setBoxes(newBoxes: List<Box>) {
        tracker.update(
            newBoxes.map { BoxTracker.Measurement(it.label, it.score, it.x, it.y, it.x + it.w, it.y + it.h) },
            SystemClock.uptimeMillis()
        )
        invalidate()
    }

    /**
     * Merge a feedback update. A null field means "not in this message" and
     * keeps the current value; low-confidence actions ("Not confident") never
     * replace the last confident one.
     */
    fun updateFeedback(rawAction: String?, rawProtocol: String?) {
        val now = SystemClock.uptimeMillis()
        if (rawProtocol != null) {
            val parsed = HudText.parse(rawProtocol)
            if (parsed.text.isNotBlank()) {
                protocol = merge(protocol, HudText.prettyProtocol(parsed.text), parsed.confidence, now)
            }
        }
        if (rawAction != null) {
            val parsed = HudText.parse(rawAction)
            if (!HudText.isNonAction(parsed.text)) {
                val name = HudText.prettyAction(parsed.text)
                action = merge(action, name, parsed.confidence, now)
                if (history.lastOrNull()?.action != name) {
                    history.addLast(HistoryEntry(clock.format(Date()), name))
                    while (history.size > HISTORY_SIZE) history.removeFirst()
                }
            }
        }
        invalidate()
    }

    fun updateCpr(newCpr: Cpr) {
        cpr = newCpr
        cprAt = SystemClock.uptimeMillis()
        invalidate()
    }

    fun clearSession() {
        tracker.clear()
        protocol = null
        action = null
        history.clear()
        cpr = null
        invalidate()
    }

    private fun merge(current: Field?, value: String, confidence: Float?, now: Long): Field {
        if (current == null) return Field(value, confidence, now, now)
        if (current.text != value) {
            current.text = value
            current.changedAt = now
        }
        current.confidence = confidence
        current.updatedAt = now
        return current
    }

    // ---- drawing --------------------------------------------------------------
    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        u = if (h > 0) h / REF_HEIGHT else 1f
        refW = if (u > 0f) w / u else 854f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val now = SystemClock.uptimeMillis()

        canvas.save()
        canvas.scale(u, u)
        drawLinkChip(canvas)
        var boxesMoving = false
        if (streaming) {
            boxesMoving = tracker.step(now)
            drawBoxes(canvas)
            drawHistory(canvas)
            drawFeedback(canvas, now)
            drawCpr(canvas, now)
        }
        canvas.restore()

        scheduleNextFrame(now, boxesMoving)
    }

    private fun scheduleNextFrame(now: Long, boxesMoving: Boolean) {
        if (!streaming) return
        val animating = listOfNotNull(protocol, action).any { now - it.changedAt < CHANGE_ANIM_MS }
        if (animating) {
            postInvalidateOnAnimation()
            return
        }
        if (boxesMoving) {
            postInvalidateDelayed(BOX_GLIDE_FRAME_MS)
            return
        }
        // Wake up exactly when something expires (boxes, CPR) or goes stale.
        var next = Long.MAX_VALUE
        tracker.expiresAt()?.let { if (it > now) next = min(next, it) }
        if (cpr != null && cprAt + CPR_TTL_MS > now) next = min(next, cprAt + CPR_TTL_MS)
        action?.let { if (it.updatedAt + ACTION_STALE_MS > now) next = min(next, it.updatedAt + ACTION_STALE_MS) }
        if (next != Long.MAX_VALUE) postInvalidateDelayed(next - now + 16)
    }

    private fun setText(size: Float, color: Int, typeface: Typeface, spacingEm: Float = 0f) {
        text.textSize = size
        text.color = color
        text.typeface = typeface
        text.letterSpacing = spacingEm
        text.textAlign = Paint.Align.LEFT
    }

    private fun drawLinkChip(canvas: Canvas) {
        val (label, color) = when (link) {
            Link.IDLE -> "Not connected" to AMBER
            Link.CONNECTING -> "Connecting…" to AMBER
            Link.LIVE -> "LIVE" to GREEN
            Link.UNSTABLE -> "Weak connection" to AMBER
            Link.LOST -> "Connection lost" to RED
        }
        drawChip(canvas, EDGE, 20f, label, color)
    }

    private fun drawChip(canvas: Canvas, x: Float, y: Float, label: String, color: Int) {
        setText(17f, color, tfBold)
        val w = text.measureText(label) + 36f
        rect.set(x, y, x + w, y + 32f)
        fill.color = withAlpha(BLACK, 0.45f)
        canvas.drawRoundRect(rect, 16f, 16f, fill)
        stroke.color = color
        stroke.strokeWidth = 2f
        canvas.drawRoundRect(rect, 16f, 16f, stroke)
        fill.color = color
        canvas.drawCircle(x + 17f, y + 16f, 5f, fill)
        canvas.drawText(label, x + 28f, baselineFor(y + 16f), text)
    }

    /** Baseline that vertically centres the current text paint on [centerY]. */
    private fun baselineFor(centerY: Float): Float {
        val fm = text.fontMetrics
        return centerY - (fm.ascent + fm.descent) / 2f
    }

    // ---- detections -----------------------------------------------------------
    private fun drawBoxes(canvas: Canvas) {
        val vl: Float
        val vt: Float
        val vw: Float
        val vh: Float
        if (videoRect.width() > 0f && videoRect.height() > 0f) {
            vl = videoRect.left / u; vt = videoRect.top / u
            vw = videoRect.width() / u; vh = videoRect.height() / u
        } else {
            vl = 0f; vt = 0f; vw = refW; vh = REF_HEIGHT
        }
        for (track in tracker.visible()) {
            val b = track.shown
            val x1 = vl + b[0].coerceIn(0f, 1f) * vw
            val y1 = vt + b[1].coerceIn(0f, 1f) * vh
            val x2 = vl + b[2].coerceIn(0f, 1f) * vw
            val y2 = vt + b[3].coerceIn(0f, 1f) * vh
            if (x2 - x1 < 6f || y2 - y1 < 6f) continue
            val color = classColor(track.label)
            drawBrackets(canvas, x1, y1, x2, y2, color, track.alpha)
            drawBoxLabel(canvas, x1, y1, track.label, track.score, color, track.alpha)
        }
    }

    /**
     * Corner brackets instead of a full rectangle: marks the object without
     * caging it, so large boxes (the manikin) don't clutter the view.
     */
    private fun drawBrackets(canvas: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int, alpha: Float) {
        val len = (0.22f * min(x2 - x1, y2 - y1)).coerceIn(10f, 28f)
        var i = 0
        fun seg(ax: Float, ay: Float, bx: Float, by: Float) {
            lines[i++] = ax; lines[i++] = ay; lines[i++] = bx; lines[i++] = by
        }
        seg(x1, y1, x1 + len, y1); seg(x1, y1, x1, y1 + len)
        seg(x2, y1, x2 - len, y1); seg(x2, y1, x2, y1 + len)
        seg(x1, y2, x1 + len, y2); seg(x1, y2, x1, y2 - len)
        seg(x2, y2, x2 - len, y2); seg(x2, y2, x2, y2 - len)
        stroke.color = withAlpha(BLACK, 0.35f * alpha)
        stroke.strokeWidth = 6f
        canvas.drawLines(lines, 0, i, stroke)
        stroke.color = withAlpha(color, alpha)
        stroke.strokeWidth = 3f
        canvas.drawLines(lines, 0, i, stroke)
    }

    private fun drawBoxLabel(canvas: Canvas, x1: Float, y1: Float, rawLabel: String, score: Float, color: Int, alpha: Float) {
        val name = HudText.prettyObject(rawLabel)
        val percent = (score * 100).roundToInt().coerceIn(0, 100)
        val label = if (name.isEmpty()) "$percent%" else "$name  $percent%"
        setText(14f, withAlpha(color, alpha), tfBold)
        val w = text.measureText(label) + 18f
        val h = 22f
        val left = x1.coerceAtMost(refW - w - 4f).coerceAtLeast(4f)
        // Above the box; inside it when the box touches the top edge.
        val top = if (y1 - h - 4f >= 2f) y1 - h - 4f else y1 + 4f
        rect.set(left, top, left + w, top + h)
        fill.color = withAlpha(BLACK, 0.55f * alpha)
        canvas.drawRoundRect(rect, h / 2f, h / 2f, fill)
        stroke.color = withAlpha(color, alpha)
        stroke.strokeWidth = 1.5f
        canvas.drawRoundRect(rect, h / 2f, h / 2f, stroke)
        canvas.drawText(label, left + 9f, baselineFor(top + h / 2f), text)
    }

    private fun classColor(label: String): Int {
        val key = label.trim().lowercase(Locale.US).replace('_', ' ')
        return CLASS_COLORS[key] ?: FALLBACK_COLORS[(key.hashCode() and 0x7FFFFFFF) % FALLBACK_COLORS.size]
    }

    // ---- recent actions (top right) -------------------------------------------
    private fun drawHistory(canvas: Canvas) {
        if (history.isEmpty()) return
        val w = 250f
        val x = refW - 16f - w
        val y = 22f
        val rowH = 26f
        val n = history.size
        scrim(canvas, x - 40f, y - 10f, refW, y + 30f + rowH * n, fromLeft = false, strength = 0.5f)

        setText(13f, GREY, tfBold, 0.15f)
        canvas.drawText("RECENT ACTIONS", x, baselineFor(y + 9f), text)

        history.forEachIndexed { i, entry ->
            val newest = i == n - 1
            // Older lines fade; the newest is bright and marked.
            val alpha = if (newest) 1f else 0.35f + 0.5f * i / max(1, n - 2)
            val rowCenter = y + 26f + i * rowH + 12f
            setText(15f, withAlpha(GREY, alpha), tfMono)
            canvas.drawText(entry.time, x, baselineFor(rowCenter), text)
            setText(17f, withAlpha(WHITE, alpha), if (newest) tfBold else tfRegular)
            val shown = TextUtils.ellipsize(entry.action, text, w - 60f, TextUtils.TruncateAt.END)
            canvas.drawText(shown, 0, shown.length, x + 60f, baselineFor(rowCenter), text)
            if (newest) {
                fill.color = ORANGE
                canvas.drawCircle(x - 12f, rowCenter, 4f, fill)
            }
        }
    }

    // ---- protocol / action (lower third) --------------------------------------
    private class Section(
        val label: String,
        val labelColor: Int,
        val field: Field,
        val maxSize: Float,
        val minSize: Float,
        val textColor: Int,
        val typeface: Typeface,
        val twoLines: Boolean,
        val alpha: Float
    ) {
        var size = 0f
        var textBaseline = 0f
        var labelBaseline = 0f
        var layout: StaticLayout? = null
    }

    private fun drawFeedback(canvas: Canvas, now: Long) {
        val sections = ArrayList<Section>(2)
        // Bottom-up: the protocol is the main line, the current action sits above it.
        protocol?.let {
            sections.add(Section("PROTOCOL", CYAN, it, 38f, 26f, WHITE, tfBold, twoLines = true, alpha = 1f))
        }
        action?.let {
            val stale = now - it.updatedAt > ACTION_STALE_MS
            sections.add(Section("ACTION", ORANGE, it, 28f, 20f, SOFT_WHITE, tfMedium, twoLines = false, alpha = if (stale) 0.45f else 1f))
        }
        if (sections.isEmpty()) return

        val maxW = feedbackMaxWidth(now)

        // Layout pass (bottom-up), then scrim, then draw.
        var baseline = REF_HEIGHT - 24f
        for (s in sections) {
            fitSection(s, maxW)
            val extra = s.layout?.let { it.height - s.size * 1.17f } ?: 0f
            s.textBaseline = baseline
            s.labelBaseline = baseline - s.size * 0.95f - 6f - extra
            baseline = s.labelBaseline - 13f - 14f - 0.22f * (sections.getOrNull(sections.indexOf(s) + 1)?.maxSize ?: 0f)
        }
        val blockTop = sections.last().labelBaseline - 30f
        scrim(canvas, 0f, blockTop, TEXT_LEFT + maxW + 80f, REF_HEIGHT, fromLeft = true, strength = 0.6f)

        for (s in sections) drawSection(canvas, s, now)
    }

    private fun cprVisible(now: Long) = cpr != null && now - cprAt <= CPR_TTL_MS

    private fun feedbackMaxWidth(now: Long): Float {
        val reserve = if (cprVisible(now)) RIGHT_RESERVE_CPR_W else RIGHT_RESERVE_W
        return min(refW - reserve - TEXT_LEFT, 600f)
    }

    private fun fitSection(s: Section, maxW: Float) {
        val value = s.field.text
        setText(s.maxSize, s.textColor, s.typeface)
        val full = text.measureText(value)
        s.size = if (full <= maxW) s.maxSize else (s.maxSize * maxW / full).coerceAtLeast(s.minSize)
        s.layout = null
        if (s.twoLines) {
            text.textSize = s.size
            if (text.measureText(value) > maxW) {
                // Long protocol names: two lines at the minimum size.
                s.size = s.minSize
                val key = "$value|${s.size}|$maxW"
                if (s.field.cachedKey != key) {
                    text.textSize = s.size
                    s.field.cachedLayout = StaticLayout.Builder
                        .obtain(value, 0, value.length, TextPaint(text), maxW.toInt())
                        .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                        .setMaxLines(2)
                        .setEllipsize(TextUtils.TruncateAt.END)
                        .setIncludePad(false)
                        .build()
                    s.field.cachedKey = key
                }
                s.layout = s.field.cachedLayout
            }
        }
    }

    private fun drawSection(canvas: Canvas, s: Section, now: Long) {
        val t = ease((now - s.field.changedAt) / CHANGE_ANIM_MS.toFloat())
        val alpha = s.alpha * (0.25f + 0.75f * t)
        val slide = (1f - t) * 10f
        val textTop = s.labelBaseline + 6f

        // Accent bar; glows briefly when the value changes.
        val barTop = s.labelBaseline - 12f
        val barBottom = s.textBaseline + 4f
        if (t < 1f) {
            fill.color = withAlpha(s.labelColor, 0.45f * (1f - t))
            rect.set(EDGE - 3f, barTop - 2f, EDGE + 8f, barBottom + 2f)
            canvas.drawRoundRect(rect, 4f, 4f, fill)
        }
        fill.color = withAlpha(s.labelColor, s.alpha)
        rect.set(EDGE, barTop, EDGE + 5f, barBottom)
        canvas.drawRoundRect(rect, 2.5f, 2.5f, fill)

        setText(14f, withAlpha(s.labelColor, s.alpha), tfBold, 0.14f)
        canvas.drawText(s.label, TEXT_LEFT, s.labelBaseline, text)
        val labelW = text.measureText(s.label)
        s.field.confidence?.let { drawConfidence(canvas, TEXT_LEFT + labelW + 12f, s.labelBaseline - 8f, it, s.labelColor, s.alpha) }

        setText(s.size, withAlpha(s.textColor, alpha), s.typeface)
        val layout = s.layout
        if (layout != null) {
            canvas.save()
            canvas.translate(TEXT_LEFT + slide, textTop)
            layout.paint.color = withAlpha(s.textColor, alpha)
            layout.draw(canvas)
            canvas.restore()
        } else {
            val maxW = feedbackMaxWidth(now)
            val shown = TextUtils.ellipsize(s.field.text, text, maxW, TextUtils.TruncateAt.END)
            canvas.drawText(shown, 0, shown.length, TEXT_LEFT + slide, s.textBaseline, text)
        }
    }

    private fun drawConfidence(canvas: Canvas, x: Float, y: Float, value: Float, color: Int, alpha: Float) {
        val segments = 5
        val lit = (value * segments).roundToInt()
        for (i in 0 until segments) {
            fill.color = withAlpha(color, alpha * if (i < lit) 1f else 0.25f)
            rect.set(x + i * 14f, y, x + i * 14f + 10f, y + 6f)
            canvas.drawRoundRect(rect, 2f, 2f, fill)
        }
    }

    // ---- CPR quality (bottom right, above Stop) -------------------------------
    private fun drawCpr(canvas: Canvas, now: Long) {
        val data = cpr ?: return
        if (!cprVisible(now)) return
        val rows = ArrayList<Triple<String, String, Pair<String, Int>>>(2)
        data.rate?.let { rate ->
            val (hint, color) = when {
                rate < data.rateMin -> "▲ FASTER" to AMBER
                rate > data.rateMax -> "▼ SLOWER" to AMBER
                else -> "✓ GOOD" to GREEN
            }
            rows.add(Triple("RATE", "${rate.roundToInt()}|/min", hint to color))
        }
        data.depth?.let { depth ->
            val (hint, color) = when {
                depth < data.depthMin -> "▲ HARDER" to AMBER
                depth > data.depthMax -> "▼ SOFTER" to AMBER
                else -> "✓ GOOD" to GREEN
            }
            rows.add(Triple("DEPTH", "${String.format(Locale.US, "%.1f", depth)}|cm", hint to color))
        }
        if (rows.isEmpty()) return

        val w = 260f
        val rowH = 40f
        val right = refW - 16f
        val left = right - w
        val bottom = REF_HEIGHT - STOP_BUTTON_RESERVE_H - 12f
        val top = bottom - rowH * rows.size - 22f
        scrim(canvas, left - 40f, top - 12f, refW, bottom + 6f, fromLeft = false, strength = 0.55f)

        setText(13f, ORANGE, tfBold, 0.15f)
        canvas.drawText("CPR QUALITY", left, top + 12f, text)

        rows.forEachIndexed { i, (label, valueUnit, hintColor) ->
            val (value, unit) = valueUnit.split('|').let { it[0] to it[1] }
            val (hint, color) = hintColor
            val base = top + 22f + rowH * (i + 1) - 8f
            setText(13f, GREY, tfBold, 0.12f)
            canvas.drawText(label, left, base - 6f, text)
            setText(32f, color, tfBold)
            val vx = left + 64f
            canvas.drawText(value, vx, base, text)
            val vw = text.measureText(value)
            setText(15f, GREY, tfRegular)
            canvas.drawText(unit, vx + vw + 5f, base, text)
            setText(14f, color, tfBold, 0.08f)
            text.textAlign = Paint.Align.RIGHT
            canvas.drawText(hint, right, base - 6f, text)
            text.textAlign = Paint.Align.LEFT
        }
    }

    // ---- helpers --------------------------------------------------------------
    /**
     * Dark gradient behind text: helps legibility over the phone's camera
     * preview and renders as nothing on see-through glasses.
     */
    private fun scrim(canvas: Canvas, l: Float, t: Float, r: Float, b: Float, fromLeft: Boolean, strength: Float) {
        val dark = withAlpha(BLACK, strength)
        val clear = withAlpha(BLACK, 0f)
        fill.shader = if (fromLeft) LinearGradient(l, 0f, r, 0f, dark, clear, Shader.TileMode.CLAMP)
        else LinearGradient(r, 0f, l, 0f, dark, clear, Shader.TileMode.CLAMP)
        canvas.drawRect(l, t, r, b, fill)
        fill.shader = null
    }
}
