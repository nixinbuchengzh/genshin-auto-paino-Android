package com.autopiano.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.PointF
import android.view.accessibility.AccessibilityEvent
import com.autopiano.engine.KeySlot
import com.autopiano.engine.TouchPart
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

class AutoPianoAccessibilityService : AccessibilityService() {
    internal data class Finger(val part: TouchPart, val point: PointF)
    private data class Held(val stroke: GestureDescription.StrokeDescription, val path: Path)
    private val held = mutableMapOf<KeySlot, Held>()
    private var revision = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
    }

    var foreground: String? = null
        private set
    private val consumed = mutableSetOf<Int>()

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val app = event.packageName?.toString() ?: return
        if (app == packageName && event.className?.toString()?.endsWith("Activity") != true) return
        foreground = app
        foregroundChanged?.invoke(app)
    }

    override fun onKeyEvent(event: android.view.KeyEvent): Boolean {
        val code = event.keyCode
        if (event.action == android.view.KeyEvent.ACTION_UP) return consumed.remove(code)
        if (event.action != android.view.KeyEvent.ACTION_DOWN) return false
        if (event.repeatCount > 0) return code in consumed
        if (shortcut?.invoke(code) != true) return false
        consumed.add(code)
        return true
    }
    override fun onInterrupt() = releaseTouches()

    override fun onDestroy() {
        releaseTouches()
        if (instance === this) instance = null
        super.onDestroy()
    }

    internal fun releaseTouches() {
        revision++
        if (held.isEmpty()) return
        val end = GestureDescription.Builder()
        for ((_, previous) in held) {
            end.addStroke(previous.stroke.continueStroke(previous.path, 0, 1, false))
        }
        held.clear()
        dispatchGesture(end.build(), null, null)
    }

    internal suspend fun play(fingers: List<Finger>): Boolean {
        val token = revision
        val builder = GestureDescription.Builder()
        val next = mutableMapOf<KeySlot, Held>()
        for ((part, point) in fingers) {
            val path = Path().apply { moveTo(point.x, point.y) }
            val stroke = if (part.continued) {
                val previous = held[part.slot] ?: return false
                previous.stroke.continueStroke(previous.path, 0, part.hold, part.continues)
            } else {
                GestureDescription.StrokeDescription(path, part.delay, part.hold, part.continues)
            }
            builder.addStroke(stroke)
            if (part.continues) next[part.slot] = Held(stroke, path)
        }
        held.clear()
        held.putAll(next)
        return suspendCancellableCoroutine { result ->
            fun finish(ok: Boolean) {
                if (!ok && token == revision) held.clear()
                if (result.isActive) result.resume(ok || token != revision)
            }
            val callback = object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) = finish(true)
                override fun onCancelled(gestureDescription: GestureDescription?) = finish(false)
            }
            if (!dispatchGesture(builder.build(), callback, null)) finish(false)
        }
    }

    companion object {
        internal var shortcut: ((Int) -> Boolean)? = null
        internal var foregroundChanged: ((String) -> Unit)? = null
        @Volatile var instance: AutoPianoAccessibilityService? = null
            private set
    }
}
