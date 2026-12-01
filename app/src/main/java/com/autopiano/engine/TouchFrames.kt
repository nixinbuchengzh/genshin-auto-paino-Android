package com.autopiano.engine

import kotlin.math.roundToLong

internal data class TouchPart(val slot: KeySlot, val delay: Long, val hold: Long,
                             val continued: Boolean, val continues: Boolean)
internal data class TouchFrame(val time: Double, val parts: List<TouchPart>)

/** Android counts strokes per gesture, including fingers held over from the previous gesture. */
internal fun touchFrames(events: List<PlayEvent>, from: Double, limit: Int): List<TouchFrame> {
    data class Finger(val slot: KeySlot, val start: Long, val end: Long)
    val downs = events.filter { it.action == 0 && it.t >= from }
        .sortedWith(compareBy<PlayEvent> { (it.t * 1000).roundToLong() }.thenByDescending { it.priority })
    val frames = mutableListOf<TouchFrame>()
    val fingers = mutableListOf<Finger>()
    var i = 0
    var start = 0L
    while (i < downs.size || fingers.isNotEmpty()) {
        if (fingers.isEmpty()) start = (downs[i].t * 1000).roundToLong()
        var boundary = start + 180
        while (i < downs.size) {
            val event = downs[i]
            val t = (event.t * 1000).roundToLong()
            if (t >= boundary) break
            if (fingers.size == limit) {
                if (t > start) {
                    boundary = t
                    break
                }
                // All physical stroke slots are occupied at this millisecond.
                i++
                continue
            }
            fingers += Finger(event.slot, t, ((event.t + event.hold) * 1000).roundToLong().coerceAtLeast(t + 1))
            i++
        }
        val end = minOf(boundary, fingers.maxOf { it.end })
        frames += TouchFrame(start / 1000.0, fingers.map {
            val onset = maxOf(it.start, start)
            TouchPart(it.slot, onset - start, minOf(it.end, end) - onset,
                continued = it.start < start, continues = it.end > end)
        })
        fingers.removeAll { it.end <= end }
        start = end
    }
    return frames
}
