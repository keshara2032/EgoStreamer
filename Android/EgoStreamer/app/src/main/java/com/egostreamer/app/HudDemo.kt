package com.egostreamer.app

import android.os.Handler
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.sin
import kotlin.random.Random

/**
 * Scripted CPR scenario for previewing the HUD without a server:
 *   adb shell am start -S -n com.egostreamer.app/.MainActivity --ez hud_demo true
 * Messages go through the same parser as real data-channel messages.
 */
class HudDemo(
    private val handler: Handler,
    private val isActive: () -> Boolean,
    private val deliver: (String) -> Unit
) {
    private val startedAt = SystemClock.uptimeMillis()
    private var step = -1
    private val noise = Random(7)

    private val script = listOf(
        0.0 to feedback(action = "check_responsiveness (0.71)", protocol = "Cardiac Arrest (0.58)"),
        3.0 to feedback(action = "open_airway (0.66)"),
        6.0 to feedback(action = "attach_defib_pads (0.80)", protocol = "Cardiac Arrest (0.91)"),
        9.0 to feedback(action = "Not confident"),
        10.0 to feedback(action = "chest_compressions (0.62)"),
        16.0 to feedback(protocol = "medical - respiratory distress/asthma/copd/croup/reactive airway (0.55)"),
        21.0 to feedback(action = "ventilate_patient (0.70)", protocol = "Cardiac Arrest (0.88)")
    )
    private val loopSeconds = 25.0

    private val tick = object : Runnable {
        override fun run() {
            if (!isActive()) return
            val t = ((SystemClock.uptimeMillis() - startedAt) / 1000.0) % loopSeconds
            val due = script.indexOfLast { it.first <= t }
            if (due != step) {
                step = due
                if (due >= 0) deliver(script[due].second)
            }
            deliver(boxes(t))
            if (t in 10.0..20.0) deliver(cpr(t))
            handler.postDelayed(this, 100)
        }
    }

    fun start() {
        handler.post(tick)
    }

    private fun feedback(action: String? = null, protocol: String? = null): String {
        val body = JSONObject()
        action?.let { body.put("action", it) }
        protocol?.let { body.put("protocol", it) }
        return JSONObject().put("type", "feedback").put("feedback", body).toString()
    }

    private fun cpr(t: Double): String {
        val p = ((t - 10.0) / 10.0).coerceIn(0.0, 1.0)
        val rate = 92 + 22 * p + 2 * sin(t * 3)
        val depth = 4.5 + 1.0 * p + 0.1 * sin(t * 2)
        return JSONObject().put("type", "cpr")
            .put("cpr", JSONObject().put("rate", rate).put("depth", depth)).toString()
    }

    /**
     * Boxes from a real DETR frame (1280x720), made as noisy as live DETR
     * output — jitter, dropouts, duplicate hand boxes, one-off false
     * detections — so the demo shows what the HUD's box tracker smooths out.
     */
    private fun boxes(t: Double): String {
        fun box(label: String, score: Double, x1: Double, y1: Double, x2: Double, y2: Double, wobble: Double): JSONObject {
            val dx = wobble * sin(t * 2.1) + noise.nextDouble(-8.0, 8.0)
            val dy = wobble * sin(t * 1.7 + 1) + noise.nextDouble(-8.0, 8.0)
            return JSONObject()
                .put("x", (x1 + dx) / 1280).put("y", (y1 + dy) / 720)
                .put("w", (x2 - x1) / 1280).put("h", (y2 - y1) / 720)
                .put("label", label).put("score", score)
        }
        val list = JSONArray()
            .put(box("dummy", 0.89, 164.0, 187.0, 879.0, 462.0, 3.0))
        val handWobble = if (t in 10.0..20.0) 10.0 else 4.0
        if (noise.nextDouble() > 0.2) list.put(box("hands", 0.99, 531.0, 199.0, 751.0, 400.0, handWobble))
        if (noise.nextDouble() < 0.15) list.put(box("hands", 0.81, 545.0, 215.0, 740.0, 395.0, handWobble))
        if (noise.nextDouble() < 0.05) list.put(box("bvm", 0.72, 900.0, 80.0, 1010.0, 170.0, 0.0))
        if (t < 10.0 && noise.nextDouble() > 0.25) list.put(box("defib pads", 0.84, 600.0, 240.0, 700.0, 330.0, 2.0))
        return JSONObject().put("type", "bbox").put("boxes", list).toString()
    }
}
