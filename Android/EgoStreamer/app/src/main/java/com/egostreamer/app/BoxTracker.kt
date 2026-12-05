package com.egostreamer.app

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Steadies detection boxes between DETR results (~10 Hz).
 *
 * Raw detections flicker (a box shows for one result, vanishes, comes back)
 * and jump a few pixels every update. Each box is matched to the box of the
 * same label it overlaps most in the previous result, and:
 *  - a box is shown only after [confirmHits] results in a row (one-off and
 *    sporadic false detections never appear),
 *  - a shown box survives up to [maxMisses] results without a match, fading
 *    out (short dropouts don't make it blink),
 *  - its position is smoothed ([smoothing] = weight of each new result) and
 *    the drawn box glides to it at display frame rate instead of jumping.
 *
 * Tuned on real DETR output of a CPR scenario: box appear/vanish events
 * dropped from 187 to 45 over 26 s and frame-to-frame jitter from ~26 px to
 * ~6 px (at 854 px wide), for ~0.1 s extra delay before a new box appears.
 *
 * Plain Kotlin (no Android types), coordinates normalized to the frame.
 */
class BoxTracker(
    private val confirmHits: Int = 2,
    private val maxMisses: Int = 3,
    private val smoothing: Float = 0.5f,
    private val matchIou: Float = 0.3f,
    /** Two shown boxes of one label overlapping more than this are one object. */
    private val mergeIou: Float = 0.6f,
    private val glideMs: Float = 70f,
    private val fadeInMs: Float = 150f,
    /** Drop everything if no update arrives for this long (stream stopped). */
    private val ttlMs: Long = 1_500L
) {

    data class Measurement(
        val label: String,
        val score: Float,
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float
    )

    class Track internal constructor(val id: Int, val label: String) {
        /** Smoothed measurement: x1, y1, x2, y2. */
        val target = FloatArray(4)
        /** Drawn position, gliding toward [target]. */
        val shown = FloatArray(4)
        var score = 0f
            internal set
        var hits = 0
            internal set
        var misses = 0
            internal set
        var confirmed = false
            internal set
        internal var confirmedAt = 0L
        internal var lastSeenAt = 0L
        /** 0..1 opacity: fades in when first shown and out while unmatched. */
        var alpha = 0f
            internal set
    }

    private val tracks = ArrayList<Track>()
    private var nextId = 0
    private var lastStepAt = 0L
    private var lastUpdateAt = 0L

    fun clear() {
        tracks.clear()
    }

    /** Feed one detection result. */
    fun update(measurements: List<Measurement>, now: Long) {
        lastUpdateAt = now
        val valid = measurements.filter { it.x2 > it.x1 && it.y2 > it.y1 }

        // Greedy matching per label, best overlap first.
        val pairs = ArrayList<Triple<Float, Int, Int>>()
        for ((ti, t) in tracks.withIndex()) {
            for ((mi, m) in valid.withIndex()) {
                if (t.label != m.label) continue
                val v = iou(t.target[0], t.target[1], t.target[2], t.target[3], m.x1, m.y1, m.x2, m.y2)
                if (v >= matchIou) pairs.add(Triple(v, ti, mi))
            }
        }
        pairs.sortByDescending { it.first }
        val matchedTracks = HashSet<Int>()
        val matchedMeasurements = HashSet<Int>()
        for ((_, ti, mi) in pairs) {
            if (ti in matchedTracks || mi in matchedMeasurements) continue
            matchedTracks.add(ti)
            matchedMeasurements.add(mi)
            val t = tracks[ti]
            val m = valid[mi]
            val a = smoothing
            t.target[0] = a * m.x1 + (1 - a) * t.target[0]
            t.target[1] = a * m.y1 + (1 - a) * t.target[1]
            t.target[2] = a * m.x2 + (1 - a) * t.target[2]
            t.target[3] = a * m.y2 + (1 - a) * t.target[3]
            t.score = 0.3f * m.score + 0.7f * t.score
            t.hits++
            t.misses = 0
            t.lastSeenAt = now
            if (!t.confirmed && t.hits >= confirmHits) {
                t.confirmed = true
                t.confirmedAt = now
            }
        }
        for ((ti, t) in tracks.withIndex()) {
            if (ti !in matchedTracks) t.misses++
        }
        for ((mi, m) in valid.withIndex()) {
            if (mi in matchedMeasurements) continue
            val t = Track(nextId++, m.label)
            t.target[0] = m.x1; t.target[1] = m.y1; t.target[2] = m.x2; t.target[3] = m.y2
            t.target.copyInto(t.shown)
            t.score = m.score
            t.hits = 1
            t.lastSeenAt = now
            if (confirmHits <= 1) {
                t.confirmed = true
                t.confirmedAt = now
            }
            tracks.add(t)
        }
        // Unconfirmed boxes must be matched in consecutive results; confirmed
        // ones may coast through up to maxMisses gaps.
        tracks.removeAll { it.misses > maxMisses || (!it.confirmed && it.misses > 0) }
        mergeOverlappingTracks()
    }

    /**
     * Advance gliding and fading to [now]. Returns true while anything is
     * still moving, i.e. the caller should draw another frame.
     */
    fun step(now: Long): Boolean {
        if (now - lastUpdateAt > ttlMs) tracks.clear()
        val dt = if (lastStepAt == 0L) 16f else min(100f, max(0f, (now - lastStepAt).toFloat()))
        lastStepAt = now
        val k = 1f - exp(-dt / glideMs)
        var moving = false
        for (t in tracks) {
            if (!t.confirmed) continue
            for (i in 0..3) {
                val d = t.target[i] - t.shown[i]
                if (abs(d) > 0.0005f) {
                    t.shown[i] += d * k
                    moving = true
                } else {
                    t.shown[i] = t.target[i]
                }
            }
            val fadeIn = min(1f, (now - t.confirmedAt) / fadeInMs)
            if (fadeIn < 1f) moving = true
            val missFade = 1f - t.misses.toFloat() / (maxMisses + 1)
            t.alpha = fadeIn * missFade
        }
        return moving
    }

    /** Tracks to draw (confirmed ones), after [step]. */
    fun visible(): List<Track> = tracks.filter { it.confirmed && it.alpha > 0f }

    /** When the tracker will clear itself if no update arrives (for scheduling a redraw). */
    fun expiresAt(): Long? = if (tracks.isEmpty()) null else lastUpdateAt + ttlMs

    private fun mergeOverlappingTracks() {
        val shown = tracks.filter { it.confirmed }
        val drop = HashSet<Track>()
        for (i in shown.indices) {
            for (j in i + 1 until shown.size) {
                val a = shown[i]
                val b = shown[j]
                if (a.label != b.label || a in drop || b in drop) continue
                val v = iou(a.target[0], a.target[1], a.target[2], a.target[3], b.target[0], b.target[1], b.target[2], b.target[3])
                // Keep the longer-lived one: it is the steadier of the two.
                if (v > mergeIou) drop.add(if (a.hits >= b.hits) b else a)
            }
        }
        if (drop.isNotEmpty()) tracks.removeAll(drop)
    }

    private fun iou(ax1: Float, ay1: Float, ax2: Float, ay2: Float, bx1: Float, by1: Float, bx2: Float, by2: Float): Float {
        val ix = max(0f, min(ax2, bx2) - max(ax1, bx1))
        val iy = max(0f, min(ay2, by2) - max(ay1, by1))
        val inter = ix * iy
        if (inter <= 0f) return 0f
        val union = (ax2 - ax1) * (ay2 - ay1) + (bx2 - bx1) * (by2 - by1) - inter
        return if (union > 0f) inter / union else 0f
    }
}
