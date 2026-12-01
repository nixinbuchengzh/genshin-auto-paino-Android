package com.autopiano.engine

import android.accessibilityservice.GestureDescription
import kotlinx.coroutines.*
import kotlin.coroutines.coroutineContext
import kotlin.math.max
import kotlin.math.min

internal class PianoPlayer(
    var score: Score,
    var preset: KeymapPreset,
    @Volatile var calibration: CalibrationProfile,
    var bpm: Double = score.bpm,
    var loop: Boolean = false,
    var sustain: Boolean = false,
    var chordRoll: Boolean = true,
    var longPress: Boolean = true,
    private val dispatchFrame: suspend (TouchFrame) -> Unit,
    private val releaseTouches: () -> Unit,
    private val onProgress: (curSec: Double, totalSec: Double) -> Unit,
    private val onState: (state: String) -> Unit
) {
    @Volatile var state: String = "idle"
        private set

    @Volatile private var events: List<PlayEvent> = emptyList()
    @Volatile private var pausedPosSec: Double = 0.0
    @Volatile private var currentPosSec: Double = 0.0
    @Volatile private var seekReqSec: Double? = null
    @Volatile private var paused: Boolean = false

    private var job: Job? = null
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())

    val durationSec: Double
        get() {
            val base = score.lengthBeats * 60.0 / max(1.0, bpm)
            val evMax = events.maxOfOrNull { it.t } ?: 0.0
            return max(base, evMax)
        }

    fun rebuild() {
        events = EventBuilder.build(
            score = score,
            bpm = bpm,
            preset = preset,
            sustain = sustain,
            chordRoll = chordRoll,
            longPress = longPress
        )
    }

    fun refreshArticulation() {
        releaseTouches()
        rebuild()
        if (state == "playing") seekReqSec = currentPosSec
    }

    fun start(fromSec: Double = 0.0) {
        if (job?.isActive == true) {
            resume()
            return
        }
        rebuild()
        paused = false
        seekReqSec = null
        pausedPosSec = max(0.0, fromSec)
        setState("playing")
        job = scope.launch { runLoop() }
    }

    fun pause() {
        if (job?.isActive == true) {
            releaseTouches()
            paused = true
            setState("paused")
        }
    }

    fun resume() {
        if (job?.isActive == true) {
            paused = false
            setState("playing")
        }
    }

    fun dispose() {
        stop()
        scope.cancel()
    }

    fun stop() {
        releaseTouches()
        job?.cancel()
        job = null
        paused = false
        seekReqSec = null
        pausedPosSec = 0.0
        currentPosSec = 0.0
        setState("idle")
    }

    fun seek(sec: Double): Double {
        releaseTouches()
        val clamped = sec.coerceIn(0.0, max(0.0, durationSec))
        when (state) {
            "playing" -> seekReqSec = clamped
            "paused" -> {
                pausedPosSec = clamped
                currentPosSec = clamped
                seekReqSec = clamped
            }
            else -> {
                pausedPosSec = clamped
                currentPosSec = clamped
            }
        }
        return clamped
    }

    fun setTempo(newBpm: Double): Double {
        releaseTouches()
        val safeBpm = max(1.0, newBpm)
        val atSec = if (state == "playing") currentPosSec else pausedPosSec
        val beat = atSec * bpm / 60.0
        bpm = safeBpm
        rebuild()
        val newSec = (beat * 60.0 / safeBpm).coerceIn(0.0, max(0.0, durationSec))
        when (state) {
            "playing" -> seekReqSec = newSec
            "paused" -> {
                pausedPosSec = newSec
                currentPosSec = newSec
                seekReqSec = newSec
            }
            else -> {
                pausedPosSec = newSec
                currentPosSec = newSec
            }
        }
        return newSec
    }

    private fun setState(s: String) {
        if (state != s) {
            state = s
            onState(s)
        }
    }

    private suspend fun runLoop() {
        try {
            do {
                if (!runOnce()) break
            } while (loop && coroutineContext.isActive)
            if (coroutineContext.isActive) {
                setState("finished")
            }
        } catch (_: CancellationException) {
            // stop() 已同步切换到 idle。旧协程不得覆盖紧接着启动的新播放状态。
        }
    }

    private suspend fun runOnce(): Boolean {
        var startSec = pausedPosSec
        val limit = GestureDescription.getMaxStrokeCount()
        var frames = touchFrames(events, startSec, limit)
        var dur = durationSec
        var idx = 0
        var t0Ns = System.nanoTime() - (startSec * 1_000_000_000.0).toLong()
        var lastProgress = -1.0

        while (coroutineContext.isActive) {
            if (paused) {
                val initReq = seekReqSec
                if (initReq != null) {
                    seekReqSec = null
                    pausedPosSec = initReq
                } else {
                    pausedPosSec = (System.nanoTime() - t0Ns) / 1_000_000_000.0
                }
                currentPosSec = pausedPosSec
                while (paused && coroutineContext.isActive) {
                    val pReq = seekReqSec
                    if (pReq != null) {
                        seekReqSec = null
                        pausedPosSec = pReq
                        currentPosSec = pReq
                    }
                    delay(20)
                }
                dur = durationSec
                startSec = pausedPosSec
                frames = touchFrames(events, startSec, limit)
                idx = 0
                t0Ns = System.nanoTime() - (startSec * 1_000_000_000.0).toLong()
                lastProgress = -1.0
                continue
            }

            val req = seekReqSec
            if (req != null) {
                seekReqSec = null
                dur = durationSec
                startSec = req
                pausedPosSec = req
                currentPosSec = req
                frames = touchFrames(events, startSec, limit)
                idx = 0
                t0Ns = System.nanoTime() - (startSec * 1_000_000_000.0).toLong()
                lastProgress = -1.0
                continue
            }

            val now = (System.nanoTime() - t0Ns) / 1_000_000_000.0
            currentPosSec = now
            if (idx >= frames.size && now >= dur) break

            val nextT = if (idx < frames.size) frames[idx].time else dur
            val wait = nextT - now
            if (wait > 0.002) {
                if (now - lastProgress >= 0.05) {
                    lastProgress = now
                    onProgress(now.coerceIn(0.0, dur), dur)
                }
                delay(min(10L, (wait * 1000.0).toLong() - 1L).coerceAtLeast(1L))
                continue
            } else if (wait > 0) {
                continue
            }

            if (idx < frames.size) {
                val frame = frames[idx++]
                val anchorT = frame.time
                coroutineContext.ensureActive()
                if (paused || seekReqSec != null) continue
                // Recover callback latency against the song clock at every frame boundary.
                val lateMs = ((now - anchorT) * 1000).toLong().coerceAtLeast(0)
                val adjusted = if (lateMs == 0L) frame else frame.copy(parts = frame.parts.map { part ->
                    val delay = (part.delay - lateMs).coerceAtLeast(0L)
                    val end = (part.delay + part.hold - lateMs).coerceAtLeast(delay + 1)
                    part.copy(delay = delay, hold = end - delay)
                })
                dispatchFrame(adjusted)
                if (anchorT - lastProgress >= 0.05) {
                    lastProgress = anchorT
                    onProgress(anchorT.coerceIn(0.0, dur), dur)
                }
            }
        }

        coroutineContext.ensureActive() // 停止导致循环退出时，不得再回写末尾进度。
        pausedPosSec = 0.0
        currentPosSec = dur
        onProgress(dur, dur)
        return true
    }
}
