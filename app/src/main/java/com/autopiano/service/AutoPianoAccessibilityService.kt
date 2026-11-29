package com.autopiano.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PointF
import android.view.accessibility.AccessibilityEvent

class AutoPianoAccessibilityService : AccessibilityService() {

    data class GestureStroke(
        val point: PointF,
        val startDelayMs: Long,
        val holdMs: Long
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // 不需要监听界面文字，只用 dispatchGesture 注入点击
    }

    override fun onInterrupt() {
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance === this) instance = null
    }

    fun tapStrokes(strokes: List<GestureStroke>) {
        if (strokes.isEmpty()) return
        val builder = GestureDescription.Builder()
        for (s in strokes.take(10)) {
            val path = Path().apply {
                moveTo(s.point.x, s.point.y)
                lineTo(s.point.x + 0.5f, s.point.y + 0.5f)
            }
            val safeStart = s.startDelayMs.coerceIn(0L, 1000L)
            val safeHold = s.holdMs.coerceIn(20L, 6000L)
            builder.addStroke(GestureDescription.StrokeDescription(path, safeStart, safeHold))
        }
        dispatchGesture(builder.build(), null, null)
    }

    fun tapChord(points: List<PointF>, holdMs: Long) {
        if (points.isEmpty()) return
        tapStrokes(points.map { GestureStroke(it, 0L, holdMs.coerceIn(20L, 120L)) })
    }

    companion object {
        @Volatile
        var instance: AutoPianoAccessibilityService? = null
            private set
    }
}
