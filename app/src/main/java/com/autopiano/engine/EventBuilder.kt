package com.autopiano.engine

import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.round

object EventBuilder {
    private fun hasOnsetNear(onsets: List<Double>, beatPos: Double, radiusBeats: Double): Boolean {
        if (onsets.isEmpty()) return false
        var lo = 0
        var hi = onsets.size
        val target = beatPos - radiusBeats
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (onsets[mid] < target) lo = mid + 1 else hi = mid
        }
        return lo < onsets.size && onsets[lo] <= beatPos + radiusBeats
    }

    private fun nextOnsetAfter(onsets: List<Double>, beatPos: Double): Double? {
        var lo = 0
        var hi = onsets.size
        val target = beatPos + 1e-6
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (onsets[mid] <= target) lo = mid + 1 else hi = mid
        }
        return if (lo < onsets.size) onsets[lo] else null
    }

    private fun normalizeKeyEvents(
        events: List<PlayEvent>,
        maxHold: Double,
        keyGap: Double,
        maxPoly: Int?
    ): List<PlayEvent> {
        val byKey = events.filter { it.action == 0 }.groupBy { it.slot.id }
        val retriggerGap = EngineConstants.MIN_FAST_GATE + EngineConstants.MIN_KEY_GAP_SEC
        val prefGap = max(EngineConstants.MIN_KEY_GAP_SEC, keyGap)

        class Interval(var start: Double, var end: Double, val slot: KeySlot, val priority: Int)
        val intervals = mutableListOf<Interval>()

        for ((_, seqRaw) in byKey) {
            val seq = seqRaw.sortedWith(compareBy<PlayEvent> { it.t }.thenByDescending { it.priority })
            val selected = mutableListOf<PlayEvent>()
            for (ev in seq) {
                if (selected.isEmpty()) {
                    selected.add(ev)
                } else {
                    val prev = selected.last()
                    val gap = ev.t - prev.t
                    if (gap >= retriggerGap) {
                        selected.add(ev)
                    } else if (ev.priority >= prev.priority) {
                        selected[selected.lastIndex] = ev
                    }
                }
            }
            for (i in selected.indices) {
                val ev = selected[i]
                var hold = max(EngineConstants.MIN_FAST_GATE, min(ev.hold, maxHold))
                if (i + 1 < selected.size) {
                    val gap = selected[i + 1].t - ev.t
                    val effGap = if (gap >= EngineConstants.MIN_FAST_GATE + prefGap) prefGap else EngineConstants.MIN_KEY_GAP_SEC
                    val limit = gap - effGap
                    hold = max(EngineConstants.MIN_FAST_GATE, min(hold, limit))
                }
                intervals.add(Interval(ev.t, ev.t + hold, ev.slot, ev.priority))
            }
        }

        if (maxPoly != null && maxPoly > 0) {
            intervals.sortWith(compareBy<Interval> { it.start }.thenByDescending { it.priority })
            val protectWindow = max(0.055, EngineConstants.MIN_FAST_GATE + EngineConstants.MIN_KEY_GAP_SEC)
            val active = mutableListOf<Interval>()
            for (iv in intervals) {
                val curStart = iv.start
                active.removeAll { it.end <= curStart }
                while (active.size >= maxPoly) {
                    val cands = active.filter { it.start < curStart - protectWindow }
                    if (cands.isEmpty()) break
                    val victim = cands.minWith(compareBy<Interval> { it.priority }.thenBy { it.start })
                    victim.end = max(victim.start + EngineConstants.MIN_FAST_GATE, curStart - EngineConstants.MIN_KEY_GAP_SEC)
                    active.remove(victim)
                }
                active.add(iv)
            }
        }

        val out = mutableListOf<PlayEvent>()
        for (iv in intervals) {
            val hold = max(EngineConstants.MIN_FAST_GATE, iv.end - iv.start)
            out.add(PlayEvent(iv.start, 0, iv.slot, hold, iv.priority))
            out.add(PlayEvent(iv.start + hold, 1, iv.slot, hold, iv.priority))
        }
        return out.sortedWith(compareBy<PlayEvent> { it.t }.thenByDescending { it.action })
    }

    fun build(
        score: Score,
        bpm: Double = score.bpm,
        preset: KeymapPreset? = null,
        sustain: Boolean = false,
        sustainMin: Double = EngineConstants.SUSTAIN_MIN_SEC,
        sustainInterval: Double = EngineConstants.SUSTAIN_INTERVAL_SEC,
        minGap: Double = EngineConstants.MIN_NOTE_GAP_SEC,
        chordRoll: Boolean = true,
        longPress: Boolean = true
    ): List<PlayEvent> {
        val playBpm = max(1.0, bpm)
        val baseBpm = max(1.0, score.bpm)
        val beatSec = 60.0 / playBpm
        val baseBeatSec = 60.0 / baseBpm
        val maxHold = if (longPress) EngineConstants.MAX_LONG_HOLD_SEC else EngineConstants.MAX_HOLD_SEC
        val keyGap = if (longPress) EngineConstants.LONG_PRESS_KEY_GAP_SEC else EngineConstants.MIN_KEY_GAP_SEC
        val gateSec = max(EngineConstants.MIN_FAST_GATE, EngineConstants.MIN_GATE * min(1.0, baseBpm / playBpm))

        fun pitchRank(n: Note): Int =
            n.midi ?: preset?.slotToMidi?.get(n.slot) ?: ((10 - n.slot.row) * 12 + n.slot.col)

        var ns = score.sortedNotes()
        if (minGap > 0) {
            val onsetBeats = ns.map { round(it.start * 1_000_000.0) / 1_000_000.0 }.distinct().sorted()
            val kept = mutableListOf<Note>()
            for (n in ns) {
                val isMidiHarmony = n.src == "midi" && n.voice != "melody"
                if (isMidiHarmony) {
                    val nextOnset = nextOnsetAfter(onsetBeats, round(n.start * 1_000_000.0) / 1_000_000.0)
                    if (nextOnset != null) {
                        val durSec = n.dur * baseBeatSec
                        val gapSec = (nextOnset - (n.start + n.dur)) * baseBeatSec
                        if (durSec < minGap && gapSec < minGap) continue
                    }
                }
                kept.add(n)
            }
            ns = kept
        }

        val melodyTimes = HashMap<String, MutableList<Double>>()
        for (n in ns) {
            if (n.voice == "melody") {
                melodyTimes.getOrPut(n.slot.id) { mutableListOf() }.add(n.start * baseBeatSec)
            }
        }

        fun nearMelody(n: Note): Boolean {
            if (n.voice != "harmony") return false
            val t = n.start * baseBeatSec
            val times = melodyTimes[n.slot.id] ?: return false
            val index = times.binarySearch(t - 0.042)
            val pos = if (index >= 0) index + 1 else -index - 1
            return pos < times.size && times[pos] < t + 0.042
        }

        ns = ns.filter { !nearMelody(it) }

        val rawGroups = mutableListOf<MutableList<Note>>()
        for (n in ns) {
            if (rawGroups.isNotEmpty() && abs(n.start - rawGroups.last()[0].start) < 1e-6) {
                rawGroups.last().add(n)
            } else {
                rawGroups.add(mutableListOf(n))
            }
        }

        // 先完成同组同键合并去重（保留最高声部优先级与最长时值），再计算 nextSame
        val groups = mutableListOf<List<Note>>()
        val dedupedNs = mutableListOf<Note>()
        for (rawGroup in rawGroups) {
            class KeyAcc(var chosen: Note, var maxDur: Double, var prio: Int)
            val byKey = LinkedHashMap<String, KeyAcc>()
            for (n in rawGroup) {
                val prio = if (n.voice == "melody") 1 else 0
                val cur = byKey[n.slot.id]
                if (cur == null) {
                    byKey[n.slot.id] = KeyAcc(n, n.dur, prio)
                } else {
                    cur.maxDur = max(cur.maxDur, n.dur)
                    if (prio > cur.prio) {
                        cur.chosen = n
                        cur.prio = prio
                    }
                }
            }
            val merged = byKey.values.map { acc ->
                if (acc.maxDur > acc.chosen.dur) acc.chosen.copy(dur = acc.maxDur) else acc.chosen
            }.sortedWith(
                compareBy<Note> { pitchRank(it) }.thenBy { if (it.voice == "melody") 1 else 0 }
            )
            groups.add(merged)
            dedupedNs.addAll(merged)
        }

        val nextSame = IdentityHashMap<Note, Double>()
        val lastStart = HashMap<String, Double>()
        for (n in dedupedNs.asReversed()) {
            lastStart[n.slot.id]?.let { nextSame[n] = it }
            lastStart[n.slot.id] = n.start
        }

        val melodyOnsetsBeats = dedupedNs.filter { it.voice == "melody" }.map { it.start }.sorted()
        var sustainStepBeats = 2.0
        if (sustain && sustainInterval > 0) {
            val idealBeats = sustainInterval / max(0.05, baseBeatSec)
            sustainStepBeats = max(1.0, round(idealBeats))
            if (sustainStepBeats >= 3.0) {
                sustainStepBeats = if (idealBeats >= 3.2) 4.0 else 2.0
            }
        }

        data class SustainItem(val beat: Double, val slot: KeySlot, val rank: Int, val remSec: Double)
        val sustainBuckets = sortedMapOf<Double, MutableList<SustainItem>>()
        val events = mutableListOf<PlayEvent>()
        val retriggerGap = EngineConstants.MIN_FAST_GATE + EngineConstants.MIN_KEY_GAP_SEC

        for (gi in groups.indices) {
            val group = groups[gi]
            val startSec = group[0].start * beatSec
            var rollStep = 0.0
            if (chordRoll && group.size >= 2) {
                val nextGapSec = if (gi + 1 < groups.size) {
                    (groups[gi + 1][0].start - group[0].start) * beatSec
                } else 999.0
                if (nextGapSec >= EngineConstants.CHORD_ROLL_MIN_GAP_SEC) {
                    val maxSpread = min(EngineConstants.CHORD_ROLL_MAX_SPREAD, nextGapSec * 0.22)
                    rollStep = min(EngineConstants.CHORD_ROLL_SEC, maxSpread / (group.size - 1))
                }
            }

            val anchor = group.indexOfFirst { it.voice == "melody" }.coerceAtLeast(0)
            if (anchor > 0 && rollStep > 0.0) {
                val available = if (gi == 0) startSec else min(startSec,
                    (group[0].start - groups[gi - 1][0].start) * beatSec * 0.22)
                rollStep = min(rollStep, available / anchor)
            }
            group.forEachIndexed { idx, n ->
                val prio = if (n.voice == "melody") 2 else 1
                val noteT = startSec + (idx - anchor) * rollStep
                val isMidiHarmony = n.src == "midi" && n.voice != "melody"
                val durSec = n.dur * beatSec

                val noteMaxHold = if (longPress) {
                    if (isMidiHarmony) EngineConstants.LONG_PRESS_HARMONY_MAX_HOLD_SEC
                    else EngineConstants.MAX_LONG_HOLD_SEC
                } else EngineConstants.MAX_HOLD_SEC
                val rawHold = if (longPress) {
                    max(durSec * EngineConstants.GATE_RATIO, durSec - EngineConstants.LONG_PRESS_RELEASE_GAP_SEC)
                } else {
                    durSec * EngineConstants.GATE_RATIO
                }
                var hold = max(gateSec, min(rawHold, noteMaxHold))

                val nxtStart = nextSame[n]
                if (nxtStart != null) {
                    val gapBeats = nxtStart - n.start
                    val gapSec = gapBeats * baseBeatSec
                    if (gapSec < retriggerGap && prio < 2) return@forEachIndexed
                    val nxtT = nxtStart * beatSec
                    val effGap = if ((nxtT - noteT) >= EngineConstants.MIN_FAST_GATE + keyGap) keyGap
                    else EngineConstants.MIN_KEY_GAP_SEC
                    val playLimit = nxtT - noteT - effGap
                    hold = min(hold, max(EngineConstants.MIN_FAST_GATE, playLimit))
                }

                events.add(PlayEvent(noteT, 0, n.slot, hold, prio))

                if (sustain && n.dur * baseBeatSec >= sustainMin && sustainInterval > 0) {
                    val tailBeats = max(0.5, EngineConstants.SUSTAIN_TAIL_SEC / max(0.05, beatSec))
                    val endBeat = n.start + n.dur * EngineConstants.GATE_RATIO
                    val nxtLimit = if (nxtStart != null) nxtStart - tailBeats else Double.POSITIVE_INFINITY
                    val maxBeat = min(endBeat - tailBeats, nxtLimit)

                    var b = n.start + sustainStepBeats
                    while (b <= maxBeat) {
                        if (!(isMidiHarmony && hasOnsetNear(melodyOnsetsBeats, b, 0.6))) {
                            val key = round(b * 10000.0) / 10000.0
                            val remBeats = min(sustainStepBeats, max(0.0, endBeat - b))
                            sustainBuckets.getOrPut(key) { mutableListOf() }
                                .add(SustainItem(b, n.slot, pitchRank(n), remBeats * beatSec))
                        }
                        b += sustainStepBeats
                    }
                }
            }
        }

        for ((_, items) in sustainBuckets) {
            items.sortBy { it.rank }
            items.take(3).forEachIndexed { idx, item ->
                val t = item.beat * beatSec + idx * EngineConstants.SUSTAIN_ROLL_SEC
                val sustainHold = if (longPress) {
                    max(
                        gateSec,
                        min(
                            max(item.remSec * EngineConstants.GATE_RATIO, item.remSec - EngineConstants.LONG_PRESS_RELEASE_GAP_SEC),
                            EngineConstants.LONG_PRESS_HARMONY_MAX_HOLD_SEC
                        )
                    )
                } else max(gateSec, 0.032)
                events.add(PlayEvent(t, 0, item.slot, sustainHold, 0))
            }
        }

        return normalizeKeyEvents(
            events,
            maxHold = maxHold,
            keyGap = keyGap,
            maxPoly = if (longPress) EngineConstants.LONG_PRESS_MAX_POLY else null
        )
    }
}
