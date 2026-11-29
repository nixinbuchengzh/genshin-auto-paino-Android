package com.autopiano.engine

import java.nio.charset.Charset
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

object MidiParser {
    private data class RawTickNote(
        val start: Int,
        val end: Int,
        val pitch: Int,
        val vel: Int,
        val ch: Int,
        val track: Int,
        val prog: Int = 0
    )

    internal data class BeatNote(
        var start: Double,
        var dur: Double,
        var pitch: Int,
        val vel: Int,
        val ch: Int,
        val track: Int,
        val prog: Int = 0
    )

    private val MAJOR_PROFILE = doubleArrayOf(6.35, 2.23, 3.48, 2.33, 4.38, 4.09, 2.52, 5.19, 2.39, 3.66, 2.29, 2.88)
    private val MINOR_PROFILE = doubleArrayOf(6.33, 2.68, 3.52, 5.38, 2.60, 3.53, 2.54, 4.75, 3.98, 2.69, 3.34, 3.17)
    private val WHITE_MAJOR_MODES = intArrayOf(0, 5, 7)
    private val WHITE_MINOR_MODES = intArrayOf(2, 4, 9, 11)
    private val MELODY_TRACK_WORDS = arrayOf(
        "melody", "vocal", "voice", "lead", "main", "right", "solo",
        "主旋律", "人声", "唱", "右手"
    )
    private val HARMONY_TRACK_WORDS = arrayOf(
        "bass", "accomp", "chord", "pad", "drum", "perc", "left", "arp",
        "伴奏", "左手", "贝斯", "和弦"
    )

    private fun readVlq(buf: ByteArray, startPos: Int): Pair<Int, Int> {
        var pos = startPos
        var value = 0
        while (true) {
            if (pos >= buf.size) throw IllegalStateException("MIDI 数据意外截断")
            val b = buf[pos++].toInt() and 0xFF
            value = (value shl 7) or (b and 0x7F)
            if ((b and 0x80) == 0) return value to pos
        }
    }

    private fun readBeInt(buf: ByteArray, pos: Int, len: Int): Int {
        var v = 0
        for (i in 0 until len) {
            v = (v shl 8) or (buf[pos + i].toInt() and 0xFF)
        }
        return v
    }

    private fun decodeText(payload: ByteArray): String {
        for (cs in listOf(Charsets.UTF_8, Charset.forName("GB18030"), Charsets.ISO_8859_1)) {
            try {
                return String(payload, cs).trim()
            } catch (_: Exception) {
            }
        }
        return ""
    }

    private fun applySustainPedal(
        raw: List<RawTickNote>,
        pedals: List<Triple<Int, Int, Int>>,
        division: Int,
        endTick: Int
    ): List<RawTickNote> {
        if (pedals.isEmpty() || raw.isEmpty()) return raw
        val byCh = pedals.groupBy { it.second }
        val chIntervals = HashMap<Int, List<Pair<Int, Int>>>()
        for ((ch, evs) in byCh) {
            val sorted = evs.sortedBy { it.first }
            val intervals = mutableListOf<Pair<Int, Int>>()
            var downT: Int? = null
            for ((t, _, v) in sorted) {
                if (v >= 64 && downT == null) {
                    downT = t
                } else if (v < 64 && downT != null) {
                    if (t > downT) intervals.add(downT to t)
                    downT = null
                }
            }
            if (downT != null && endTick > downT) {
                intervals.add(downT to endTick)
            }
            if (intervals.isNotEmpty()) chIntervals[ch] = intervals
        }
        if (chIntervals.isEmpty()) return raw

        val nextOnset = HashMap<Int, Int>()
        val indexed = raw.withIndex().sortedWith(compareBy({ it.value.start }, { it.index }))
        val lastOn = HashMap<Pair<Int, Int>, Int>()
        for ((idx, n) in indexed.asReversed()) {
            val sig = n.ch to n.pitch
            lastOn[sig]?.let { nextOnset[idx] = it }
            lastOn[sig] = n.start
        }

        val maxHold = max(1, division) * 4
        return raw.mapIndexed { idx, n ->
            val intervals = chIntervals[n.ch]
            var newEnd = n.end
            if (intervals != null) {
                for ((ps, pe) in intervals) {
                    if (n.end in ps..pe) {
                        var limit = min(pe, n.start + maxHold)
                        val nxt = nextOnset[idx]
                        if (nxt != null && nxt > n.end) {
                            limit = min(limit, nxt)
                        }
                        newEnd = limit
                        break
                    }
                }
            }
            n.copy(end = max(n.end, newEnd))
        }
    }

    private fun buildTempoMap(tempos: List<Pair<Int, Int>>, division: Int): List<Pair<Int, Double>> {
        val div = if (division > 0) division.toDouble() else 480.0
        val sorted = tempos.filter { it.second > 0 }.sortedBy { it.first }.toMutableList()
        if (sorted.isEmpty()) sorted.add(0 to 500000)
        if (sorted[0].first > 0) sorted.add(0, 0 to sorted[0].second)
        val merged = mutableListOf<Pair<Int, Int>>()
        for ((t, u) in sorted) {
            if (merged.isNotEmpty() && merged.last().first == t) {
                merged[merged.lastIndex] = t to u
            } else {
                merged.add(t to u)
            }
        }
        return merged.map { (t, u) -> t to (u / 1_000_000.0 / div) }
    }

    private fun tickToSec(tmap: List<Pair<Int, Double>>, tick: Int): Double {
        var sec = 0.0
        for (i in tmap.indices) {
            val (t, spt) = tmap[i]
            if (i + 1 < tmap.size && tick >= tmap[i + 1].first) {
                sec += (tmap[i + 1].first - t) * spt
                continue
            }
            if (tick > t) sec += (tick - t) * spt
            break
        }
        return sec
    }

    fun parse(
        data: ByteArray,
        preset: KeymapPreset = Keymaps.GENSHIN_3ROW,
        melodyOnly: Boolean = false
    ): Score {
        if (data.size < 14 || String(data, 0, 4, Charsets.US_ASCII) != "MThd") {
            throw ScoreError(0, 0, "无效的 MIDI 文件头")
        }
        val hlen = readBeInt(data, 4, 4)
        if (data.size < 8 + hlen) throw ScoreError(0, 0, "MIDI 文件头损坏")
        val division = readBeInt(data, 12, 2)
        if ((division and 0x8000) != 0 || division <= 0) {
            throw ScoreError(0, 0, "暂不支持的 MIDI 时间格式")
        }

        var pos = 8 + hlen
        val tracks = mutableListOf<ByteArray>()
        while (pos + 8 <= data.size) {
            val cid = String(data, pos, 4, Charsets.US_ASCII)
            val clen = readBeInt(data, pos + 4, 4)
            val endPos = min(data.size, pos + 8 + clen)
            if (cid == "MTrk") {
                tracks.add(data.copyOfRange(pos + 8, endPos))
            }
            pos += 8 + clen
        }
        if (tracks.isEmpty()) throw ScoreError(0, 0, "MIDI 中未找到音轨")

        val allRaw = mutableListOf<RawTickNote>()
        val tempos = mutableListOf<Pair<Int, Int>>()
        val trackNames = mutableMapOf<Int, String>()

        tracks.forEachIndexed { ti, chunk ->
            var tick = 0
            var p = 0
            var status = 0
            val active = HashMap<Pair<Int, Int>, Triple<Int, Int, Int>>() // (ch, pitch) -> (tick, vel, prog)
            val chanProg = HashMap<Int, Int>()
            val trackNotes = mutableListOf<RawTickNote>()
            val pedals = mutableListOf<Triple<Int, Int, Int>>()
            val nameParts = mutableListOf<String>()

            while (p < chunk.size) {
                val (delta, np) = try { readVlq(chunk, p) } catch (_: Exception) { break }
                p = np
                tick += delta
                if (p >= chunk.size) break
                val b = chunk[p].toInt() and 0xFF
                // 系统实时消息 (0xF8~0xFE)：0 字节数据且不改变 Running Status
                if (b in 0xF8..0xFE) {
                    p++
                    continue
                }
                if ((b and 0x80) != 0) {
                    status = b
                    p++
                }
                if (status == 0xFF) {
                    if (p >= chunk.size) break
                    val mtype = chunk[p++].toInt() and 0xFF
                    val (ln, np2) = try { readVlq(chunk, p) } catch (_: Exception) { break }
                    p = np2
                    val payloadEnd = min(chunk.size, p + ln)
                    val payload = chunk.copyOfRange(p, payloadEnd)
                    p = payloadEnd
                    if (mtype == 0x03) {
                        nameParts.add(decodeText(payload))
                    } else if (mtype == 0x51 && payload.size >= 3) {
                        tempos.add(tick to readBeInt(payload, 0, 3))
                    } else if (mtype == 0x2F) {
                        break
                    }
                    status = 0
                    continue
                }
                if (status == 0xF0 || status == 0xF7) {
                    val (ln, np2) = try { readVlq(chunk, p) } catch (_: Exception) { break }
                    p = min(chunk.size, np2 + ln)
                    status = 0
                    continue
                }
                if (status in 0xF1..0xF6) {
                    when (status) {
                        0xF2 -> p = min(chunk.size, p + 2)
                        0xF1, 0xF3 -> p = min(chunk.size, p + 1)
                    }
                    status = 0
                    continue
                }
                if (status !in 0x80..0xEF) {
                    break
                }
                val hi = status and 0xF0
                val ch = status and 0x0F
                if (hi == 0xC0 || hi == 0xD0) {
                    if (p >= chunk.size) break
                    val d1 = chunk[p++].toInt() and 0xFF
                    if (hi == 0xC0) chanProg[ch] = d1
                    continue
                }
                if (p + 1 >= chunk.size) break
                val d1 = chunk[p].toInt() and 0xFF
                val d2 = chunk[p + 1].toInt() and 0xFF
                p += 2

                if (hi == 0xB0 && d1 == 64 && ch != 9) {
                    pedals.add(Triple(tick, ch, d2))
                } else if (hi == 0x90 && d2 > 0 && ch != 9) {
                    val sig = ch to d1
                    active[sig]?.let { (st, vel, prg) ->
                        trackNotes.add(RawTickNote(st, tick, d1, vel, ch, ti, prg))
                    }
                    active[sig] = Triple(tick, d2, chanProg[ch] ?: 0)
                } else if (hi == 0x80 || (hi == 0x90 && d2 == 0)) {
                    active.remove(ch to d1)?.let { (st, vel, prg) ->
                        trackNotes.add(RawTickNote(st, tick, d1, vel, ch, ti, prg))
                    }
                }
            }
            for ((sig, stVelProg) in active) {
                trackNotes.add(
                    RawTickNote(
                        stVelProg.first, tick, sig.second,
                        stVelProg.second, sig.first, ti, stVelProg.third
                    )
                )
            }
            allRaw.addAll(applySustainPedal(trackNotes, pedals, division, tick))
            val joined = nameParts.filter { it.isNotEmpty() }.joinToString(" ").trim()
            if (joined.isNotEmpty()) trackNames[ti] = joined
        }

        if (allRaw.isEmpty()) throw ScoreError(0, 0, "MIDI 文件中没有任何有效音符")

        val tmap = buildTempoMap(tempos, division)
        val virtualBpm = 120.0
        val scale = virtualBpm / 60.0
        val minDur = 0.02 * scale
        val beatNotes = allRaw.map { n ->
            val s0 = tickToSec(tmap, n.start)
            val s1 = tickToSec(tmap, n.end)
            BeatNote(s0 * scale, max((s1 - s0) * scale, minDur), n.pitch, n.vel, n.ch, n.track, n.prog)
        }.sortedWith(compareBy<BeatNote> { it.start }.thenBy { it.pitch })

        return scoreFromBeatNotes(beatNotes, preset, virtualBpm, melodyOnly, trackNames)
    }

    private fun foldMidiToRange(p: Int, lo: Int, hi: Int): Int {
        if (p in lo..hi) return p
        return if (p < lo) p + 12 * ((lo - p + 11) / 12)
        else p - 12 * ((p - hi + 11) / 12)
    }

    private fun foldBelow(p: Int, lo: Int, hi: Int, ceiling: Int?, preferLow: Boolean): Int? {
        val cands = (-5..5).map { p + 12 * it }.filter { it in lo..hi }
        if (cands.isEmpty()) {
            val folded = foldMidiToRange(p, lo, hi)
            return if (ceiling == null || folded < ceiling) folded else null
        }
        val below = if (ceiling != null) cands.filter { it < ceiling } else cands
        if (below.isEmpty()) return null
        return if (preferLow) below.min() else below.minBy { abs(it - p) }
    }

    private fun hasMinorSecondClash(pitch: Int, existing: Set<Int>): Boolean =
        existing.any { abs(pitch - it) == 1 }

    private fun noteWeight(n: BeatNote): Double =
        1.0 + n.dur.coerceIn(0.0, 2.0) * 0.5 + (n.vel / 128.0) * 0.5

    private fun groupByOnset(items: List<BeatNote>, bpm: Double): List<List<BeatNote>> {
        if (items.isEmpty()) return emptyList()
        val tol = (EngineConstants.MIDI_CHORD_WINDOW_SEC * bpm / 60.0).coerceIn(0.006, 0.03)
        val groups = mutableListOf<MutableList<BeatNote>>()
        var anchor: Double? = null
        for (it in items) {
            if (anchor == null || it.start - anchor > tol) {
                groups.add(mutableListOf(it))
                anchor = it.start
            } else {
                groups.last().add(it)
            }
        }
        return groups
    }

    private fun splitSingleTrackChannels(notes: List<BeatNote>): Pair<List<BeatNote>, Map<Int, Int>> {
        val usable = notes.filter { (it.ch and 0x0F) != 9 }
        val tracks = usable.map { it.track }.toSet()
        val channels = usable.map { it.ch and 0x0F }.toSet()
        if (tracks.size == 1 && channels.size > 1) {
            val origTi = max(0, tracks.first())
            val vtrackMap = HashMap<Int, Int>()
            val out = notes.map { n ->
                val ch = n.ch and 0x0F
                val vt = origTi * 16 + ch
                vtrackMap[vt] = origTi
                n.copy(track = vt)
            }
            return out to vtrackMap
        }
        return notes to emptyMap()
    }

    private fun guessMelodyTrack(
        items: List<BeatNote>,
        trackNames: Map<Int, String> = emptyMap(),
        vtrackToReal: Map<Int, Int> = emptyMap()
    ): Int? {
        val groups = items.groupBy { (it.start * 1_000_000.0).roundToInt() }
        val stats = mutableMapOf<Int, DoubleArray>() // cnt, pitchSum, durSum, onsets
        val byTrack = mutableMapOf<Int, MutableList<BeatNote>>()
        for (g in groups.values) {
            val present = mutableSetOf<Int>()
            for (it in g) {
                if (it.track < 0) continue
                present.add(it.track)
                val s = stats.getOrPut(it.track) { DoubleArray(4) }
                s[0] += 1.0
                s[1] += it.pitch.toDouble()
                s[2] += it.dur
                byTrack.getOrPut(it.track) { mutableListOf() }.add(it)
            }
            for (tr in present) stats[tr]!![3] += 1.0
        }
        val maxCnt = stats.values.maxOfOrNull { it[0].toInt() } ?: 0
        val totalOnsets = max(1, groups.size).toDouble()
        var bestScore = Double.NEGATIVE_INFINITY
        var bestTrack: Int? = null
        var bestStrongScore = Double.NEGATIVE_INFINITY
        var bestStrongTrack: Int? = null

        for ((tr, s) in stats) {
            val cnt = s[0].toInt()
            if (cnt < max(6, (maxCnt * 0.04).toInt())) continue
            val tItems = byTrack[tr]!!
            val tg = tItems.groupBy { (it.start * 1_000_000.0).roundToInt() }.toSortedMap()
            val tops = tg.values.map { list -> list.maxBy { it.pitch }.pitch }
            if (tops.toSet().size < 3) continue
            var stepCnt = 0
            for (i in 1 until tops.size) {
                if (abs(tops[i] - tops[i - 1]) <= 7) stepCnt++
            }
            val stepRatio = stepCnt.toDouble() / max(1, tops.size - 1)
            val meanPitch = s[1] / cnt
            val meanDur = s[2] / cnt
            val poly = cnt / max(1.0, s[3])
            val coverage = s[3] / totalOnsets
            var score = meanPitch * 0.55 + stepRatio * 20.0 + min(meanDur, 1.5) * 4.0 - poly * 3.5 + coverage * 26.0

            val realTr = vtrackToReal[tr] ?: tr
            val tname = (trackNames[realTr] ?: "").lowercase()
            if (MELODY_TRACK_WORDS.any { it in tname }) score += 18.0
            if (HARMONY_TRACK_WORDS.any { it in tname }) score -= 20.0

            val progCounts = tItems.groupingBy { it.prog }.eachCount()
            val domProg = progCounts.maxByOrNull { it.value }?.key ?: 0
            if (domProg in 32..39) score -= 22.0
            else if (domProg in 88..103 || domProg in 112..127) score -= 12.0

            if (score > bestScore) {
                bestScore = score
                bestTrack = tr
            }
            if (coverage >= 0.22 && score > bestStrongScore) {
                bestStrongScore = score
                bestStrongTrack = tr
            }
        }
        return bestStrongTrack ?: bestTrack
    }

    private fun melodyNoteOf(group: List<BeatNote>, melodyTrack: Int?): BeatNote? {
        if (group.isEmpty()) return null
        val cand = if (melodyTrack == null) group else group.filter { it.track == melodyTrack }
        if (cand.isEmpty()) return null
        return cand.maxWith(compareBy<BeatNote> { it.pitch }.thenBy { it.vel })
    }

    private fun extractGroupMelodies(
        groups: List<List<BeatNote>>,
        melodyTrack: Int?,
        secPerBeat: Double
    ): List<BeatNote?> {
        if (groups.isEmpty()) return emptyList()
        if (melodyTrack == null) {
            return groups.map { g -> g.maxWithOrNull(compareBy<BeatNote> { it.pitch }.thenBy { it.vel }) }
        }
        val spans = mutableListOf<DoubleArray>()
        for (g in groups) {
            for (it in g) {
                if (it.track == melodyTrack) {
                    val s0 = it.start * secPerBeat - 1.5
                    val s1 = (it.start + it.dur) * secPerBeat + 1.5
                    if (spans.isEmpty() || s0 > spans.last()[1]) {
                        spans.add(doubleArrayOf(s0, s1))
                    } else {
                        spans.last()[1] = max(spans.last()[1], s1)
                    }
                }
            }
        }
        fun inMelPhrase(tSec: Double): Boolean {
            if (spans.isEmpty()) return false
            var lo = 0
            var hi = spans.size
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (spans[mid][0] <= tSec) lo = mid + 1 else hi = mid
            }
            val idx = lo - 1
            return idx >= 0 && tSec <= spans[idx][1]
        }

        return groups.map { g ->
            val cand = g.filter { it.track == melodyTrack }
            if (cand.isNotEmpty()) {
                cand.maxWith(compareBy<BeatNote> { it.pitch }.thenBy { it.vel })
            } else if (!inMelPhrase(g[0].start * secPerBeat)) {
                g.maxWithOrNull(compareBy<BeatNote> { it.pitch }.thenBy { it.vel })
            } else {
                null
            }
        }
    }

    private fun bestTranspose(
        usable: List<BeatNote>,
        preset: KeymapPreset,
        bpm: Double,
        trackNames: Map<Int, String> = emptyMap(),
        vtrackToReal: Map<Int, Int> = emptyMap()
    ): Int {
        val (lo, hi) = preset.midiBounds
        if (usable.isEmpty()) return 0
        val rawGroups = groupByOnset(usable, bpm)
        val melodyTrack = guessMelodyTrack(usable, trackNames, vtrackToReal)
        val melody = rawGroups.mapNotNull { melodyNoteOf(it, melodyTrack) }
            .ifEmpty { rawGroups.mapNotNull { g -> g.maxWithOrNull(compareBy<BeatNote> { it.pitch }.thenBy { it.vel }) } }
        if (melody.isEmpty()) return 0

        val pcWeights = DoubleArray(12)
        var totalAllW = 0.0
        for (n in usable) {
            val w = noteWeight(n)
            pcWeights[Math.floorMod(n.pitch, 12)] += w * 0.4
            totalAllW += w
        }
        var totalMelW = 0.0
        for (n in melody) {
            val w = noteWeight(n)
            pcWeights[Math.floorMod(n.pitch, 12)] += w * 2.5
            totalMelW += w
        }
        val pcSum = pcWeights.sum() + 1e-6

        var bestPcShift = 0
        var bestCost = Double.POSITIVE_INFINITY
        for (pcShift in -6..5) {
            val melBlack = melody.filter { Keymaps.isBlackKey(it.pitch + pcShift) }.sumOf { noteWeight(it) }
            val allBlack = usable.filter { Keymaps.isBlackKey(it.pitch + pcShift) }.sumOf { noteWeight(it) }
            val blackCost = (melBlack / max(1e-6, totalMelW)) * 1.0 + (allBlack / max(1e-6, totalAllW)) * 0.22

            var majBest = 0.0
            for (tonic in WHITE_MAJOR_MODES) {
                var s = 0.0
                for (i in 0 until 12) {
                    val w = pcWeights[Math.floorMod(i + tonic - pcShift, 12)]
                    s += w * MAJOR_PROFILE[i]
                }
                if (s > majBest) majBest = s
            }
            var minBest = 0.0
            for (tonic in WHITE_MINOR_MODES) {
                var s = 0.0
                for (i in 0 until 12) {
                    val w = pcWeights[Math.floorMod(i + tonic - pcShift, 12)]
                    s += w * MINOR_PROFILE[i]
                }
                if (s > minBest) minBest = s
            }
            val tonalBonus = min(0.015, max(majBest, minBest) / pcSum * 0.0025)
            val origBonus = if (pcShift == 0 && blackCost <= 0.005) 0.008 else 0.0
            val cost = blackCost - tonalBonus - origBonus

            if (cost < bestCost - 1e-9 || (abs(cost - bestCost) <= 1e-9 && abs(pcShift) < abs(bestPcShift))) {
                bestCost = cost
                bestPcShift = pcShift
            }
        }

        val hasAccomp = usable.size > melody.size * 1.18
        val bassZoneTop = min(lo + 10, (lo + hi) / 2)
        var bestOct = 0
        var bestOctCost = Double.POSITIVE_INFINITY
        for (oct in intArrayOf(-36, -24, -12, 0, 12, 24, 36)) {
            var foldCost = 0.0
            for (it in melody) {
                val w = noteWeight(it)
                val q = it.pitch + bestPcShift + oct
                val f = foldMidiToRange(q, lo, hi)
                if (f != q) {
                    foldCost += abs(f - q) * w * 4.0
                } else if (hasAccomp && q < bassZoneTop) {
                    foldCost += (bassZoneTop - q) * w * 0.35
                }
            }
            foldCost += abs(oct / 12) * totalMelW * 0.05
            if (foldCost < bestOctCost - 1e-6 || (abs(foldCost - bestOctCost) <= 1e-6 && abs(oct) < abs(bestOct))) {
                bestOctCost = foldCost
                bestOct = oct
            }
        }
        return bestPcShift + bestOct
    }

    private data class ShiftResult(
        val items: List<BeatNote>,
        val baseShift: Int,
        val melodyTrack: Int?,
        val modCount: Int
    )

    private fun resolvePieceShifts(
        rawNotes: List<BeatNote>,
        preset: KeymapPreset,
        bpm: Double,
        trackNames: Map<Int, String>,
        vtrackToReal: Map<Int, Int>
    ): ShiftResult {
        val usable = rawNotes.filter { (it.ch and 0x0F) != 9 && it.vel >= EngineConstants.MIDI_MIN_VELOCITY }
        if (usable.isEmpty()) return ShiftResult(emptyList(), 0, null, 0)

        val baseShift = bestTranspose(usable, preset, bpm, trackNames, vtrackToReal)
        val items = usable.map { it.copy(dur = max(it.dur, 0.05), pitch = it.pitch + baseShift) }
            .sortedWith(compareBy<BeatNote> { it.start }.thenBy { it.pitch })

        val melodyTrack = guessMelodyTrack(items, trackNames, vtrackToReal)
        val groups = groupByOnset(items, bpm)
        val secPerBeat = 60.0 / max(1.0, bpm)
        val groupMels = extractGroupMelodies(groups, melodyTrack, secPerBeat)

        data class Segment(
            val groups: MutableList<List<BeatNote>>,
            val mels: MutableList<BeatNote>,
            val harms: MutableList<BeatNote>
        )

        val segments = mutableListOf<Segment>()
        var curGroups = mutableListOf<List<BeatNote>>()
        var curMels = mutableListOf<BeatNote>()
        var curHarms = mutableListOf<BeatNote>()
        var segStartBeat: Double? = null
        var lastMelBeat: Double? = null

        for (i in groups.indices) {
            val g = groups[i]
            val m = groupMels[i]
            val gBeat = g[0].start
            if (segStartBeat == null) segStartBeat = gBeat
            if (curGroups.isNotEmpty() && curMels.size >= 10) {
                val dtSec = if (lastMelBeat != null) (gBeat - lastMelBeat) * secPerBeat else 0.0
                if (dtSec >= EngineConstants.MIDI_PHRASE_GAP_SEC || (gBeat - segStartBeat) >= 16.0) {
                    segments.add(Segment(curGroups, curMels, curHarms))
                    curGroups = mutableListOf()
                    curMels = mutableListOf()
                    curHarms = mutableListOf()
                    segStartBeat = gBeat
                }
            }
            curGroups.add(g)
            for (it in g) {
                if (m != null && it === m) {
                    curMels.add(it)
                    lastMelBeat = gBeat
                } else {
                    curHarms.add(it)
                }
            }
        }
        if (curGroups.isNotEmpty()) {
            if (curMels.size < 10 && segments.isNotEmpty()) {
                val prev = segments.last()
                prev.groups.addAll(curGroups)
                prev.mels.addAll(curMels)
                prev.harms.addAll(curHarms)
            } else {
                segments.add(Segment(curGroups, curMels, curHarms))
            }
        }

        if (segments.size <= 1) {
            return ShiftResult(items, baseShift, melodyTrack, 0)
        }

        val hasHighBlackSeg = segments.any { seg ->
            val mw = seg.mels.sumOf { noteWeight(it) }
            val mb = seg.mels.filter { Keymaps.isBlackKey(it.pitch) }.sumOf { noteWeight(it) }
            (mb / max(1e-6, mw)) >= 0.18
        }
        if (!hasHighBlackSeg) {
            return ShiftResult(items, baseShift, melodyTrack, 0)
        }

        val deltas = (-6..6).toList()
        val costs = mutableListOf<DoubleArray>()
        val backs = mutableListOf<IntArray>()
        for (si in segments.indices) {
            val seg = segments[si]
            val curC = DoubleArray(deltas.size)
            val curB = IntArray(deltas.size)
            for (di in deltas.indices) {
                val d = deltas[di]
                val melBw = seg.mels.filter { Keymaps.isBlackKey(it.pitch + d) }.sumOf { noteWeight(it) }
                val harmBw = seg.harms.filter { Keymaps.isBlackKey(it.pitch + d) }.sumOf { noteWeight(it) }
                val emit = melBw * 3.2 + harmBw * 0.35 + if (d != 0) 0.4 else 0.0
                if (si == 0) {
                    curC[di] = emit + if (d != 0) 2.0 else 0.0
                    curB[di] = -1
                } else {
                    var bestC = Double.POSITIVE_INFINITY
                    var bestPj = 0
                    for (pj in deltas.indices) {
                        val pd = deltas[pj]
                        val trans = if (d == pd) 0.0 else (16.0 + 0.35 * abs(d - pd))
                        val c = costs[si - 1][pj] + trans + emit
                        if (c < bestC) {
                            bestC = c
                            bestPj = pj
                        }
                    }
                    curC[di] = bestC
                    curB[di] = bestPj
                }
            }
            costs.add(curC)
            backs.add(curB)
        }

        var j = costs.last().indices.minBy { costs.last()[it] }
        val chosen = IntArray(segments.size)
        for (si in segments.indices.reversed()) {
            chosen[si] = deltas[j]
            j = backs[si][j]
        }

        for (si in segments.indices) {
            val d = chosen[si]
            if (d != 0) {
                for (g in segments[si].groups) {
                    for (it in g) it.pitch += d
                }
            }
        }
        var modCount = 0
        for (i in 1 until chosen.size) {
            if (chosen[i] != chosen[i - 1]) modCount++
        }
        val sortedItems = items.sortedWith(compareBy<BeatNote> { it.start }.thenBy { it.pitch })
        return ShiftResult(sortedItems, baseShift, melodyTrack, modCount)
    }

    private fun optimizeMelodyOctaves(
        groups: List<List<BeatNote>>,
        lo: Int,
        hi: Int,
        bpm: Double,
        groupMelodies: List<BeatNote?>,
        totalItemCount: Int
    ) {
        val melInfo = mutableListOf<Triple<Int, Int, Double>>()
        groups.forEachIndexed { gi, g ->
            groupMelodies[gi]?.let { melInfo.add(Triple(gi, it.pitch, g[0].start)) }
        }
        if (melInfo.isEmpty()) return

        val secPerBeat = 60.0 / max(1.0, bpm)
        val hasAccomp = totalItemCount > melInfo.size * 1.18
        val tops = melInfo.map { it.second }
        val times = melInfo.map { it.third }
        val steps = tops.map { top ->
            val offs = (-6..6).map { it * 12 }.filter { top + it in lo..hi }
            offs.ifEmpty { listOf((((lo + hi) * 0.5 - top) / 12.0).roundToInt() * 12) }
        }

        val costs = mutableListOf<DoubleArray>()
        val backs = mutableListOf<IntArray>()
        for (i in steps.indices) {
            val offs = steps[i]
            if (i == 0) {
                costs.add(DoubleArray(offs.size) { oi ->
                    val played = tops[0] + offs[oi]
                    val lowPen = if (hasAccomp && played < lo + 7) 0.25 else 0.0
                    0.15 * abs(offs[oi] / 12) + lowPen
                })
                backs.add(IntArray(offs.size) { -1 })
            } else {
                val dtSec = (times[i] - times[i - 1]) * secPerBeat
                val gapW = when {
                    dtSec >= EngineConstants.MIDI_PHRASE_GAP_SEC -> 0.18
                    dtSec >= 0.55 -> 0.55
                    else -> 1.0
                }
                val origIv = tops[i] - tops[i - 1]
                val absIv = abs(origIv)
                val ivW = when {
                    absIv <= 2 -> 2.4
                    absIv <= 4 -> 1.4
                    absIv >= 7 -> 0.55
                    else -> 1.0
                }

                val curCost = DoubleArray(offs.size)
                val curBack = IntArray(offs.size)
                val prevOffs = steps[i - 1]
                for (oi in offs.indices) {
                    val off = offs[oi]
                    val played = tops[i] + off
                    val lowPen = if (hasAccomp && played < lo + 7) 0.25 else 0.0
                    val staticPen = 0.15 * abs(off / 12) + lowPen
                    var bestC = Double.POSITIVE_INFINITY
                    var bestJ = 0
                    for (j in prevOffs.indices) {
                        val prevOff = prevOffs[j]
                        val prevPlayed = tops[i - 1] + prevOff
                        val trans = if (off == prevOff) {
                            0.0
                        } else {
                            val playIv = played - prevPlayed
                            val baseJump = 36.0 * (abs(off - prevOff) / 12.0).pow(2.0)
                            val revPen = if (origIv * playIv < 0) 18.0 else 0.0
                            baseJump * gapW * ivW + revPen
                        }
                        val c = costs[i - 1][j] + trans + staticPen
                        if (c < bestC) {
                            bestC = c
                            bestJ = j
                        }
                    }
                    curCost[oi] = bestC
                    curBack[oi] = bestJ
                }
                costs.add(curCost)
                backs.add(curBack)
            }
        }

        var j = costs.last().indices.minBy { costs.last()[it] }
        val offByGroup = mutableMapOf<Int, Int>()
        val melPitchByGroup = mutableMapOf<Int, Int>()
        for (i in melInfo.indices.reversed()) {
            val gi = melInfo[i].first
            offByGroup[gi] = steps[i][j]
            melPitchByGroup[gi] = melInfo[i].second
            j = backs[i][j]
        }
        val keys = offByGroup.keys.sorted()
        for (gi in groups.indices) {
            if (gi !in offByGroup && keys.isNotEmpty()) {
                val ref = keys.lastOrNull { it < gi } ?: keys.first()
                offByGroup[gi] = offByGroup[ref] ?: 0
                melPitchByGroup[gi] = melPitchByGroup[ref] ?: 60
            }
        }
        for (gi in groups.indices) {
            val off = offByGroup[gi] ?: 0
            if (off == 0) continue
            val refMel = melPitchByGroup[gi]
            val melNote = groupMelodies[gi]
            for (it in groups[gi]) {
                val isMelNote = melNote != null && it === melNote
                if (isMelNote || refMel == null || it.pitch >= refMel - 12) {
                    it.pitch += off
                }
            }
        }
    }

    internal fun naturalizeInContext(
        p: Int,
        peers: List<Int>,
        prevPitch: Int? = null,
        nextPitch: Int? = null,
        isMelody: Boolean = false
    ): Int {
        if (!Keymaps.isBlackKey(p)) return p
        val low = p - 1
        val high = p + 1
        val whitePeers = peers.filter { !Keymaps.isBlackKey(it) && it != p }
        val bassP = whitePeers.minOrNull()

        if (isMelody) {
            fun melScore(c: Int): Double {
                var s = 0.0
                if (nextPitch != null) {
                    if (c == nextPitch) s -= 4.0
                    else if ((nextPitch > p && c == high) || (nextPitch < p && c == low)) s += 0.5
                }
                if (prevPitch != null) {
                    if (c == prevPitch) s -= 2.2
                    else if ((prevPitch < p && c == high) || (prevPitch > p && c == low)) s += 0.9
                }
                if (whitePeers.isNotEmpty()) {
                    if (whitePeers.any { abs(c - it) == 1 }) s -= 2.2
                    if (bassP != null && bassP < c && Math.floorMod(c - bassP, 12) in setOf(3, 4, 7, 8, 9)) {
                        s += 0.8
                    }
                }
                return s
            }
            val sl = melScore(low)
            val sh = melScore(high)
            return if (abs(sl - sh) > 1e-6) {
                if (sl > sh) low else high
            } else low
        }

        if (peers.isEmpty()) return low
        val pcs = whitePeers.map { Math.floorMod(it, 12) }.toSet()
        val center = peers.sorted()[peers.size / 2].toDouble()
        fun harmScore(c: Int): Double {
            var s = 0.0
            if (Math.floorMod(c, 12) in pcs) s -= 1.0
            if (whitePeers.any { abs(c - it) == 1 }) s -= 2.8
            if (bassP != null && bassP < c && Math.floorMod(c - bassP, 12) in setOf(3, 4, 7, 8, 9)) {
                s += 0.8
            }
            s -= abs(c - center) * 0.05
            return s
        }
        return if (harmScore(low) >= harmScore(high)) low else high
    }

    private fun clusterKeep(
        group: List<BeatNote>,
        lo: Int,
        hi: Int,
        maxPoly: Int,
        melodyOnly: Boolean,
        melodyNote: BeatNote?,
        duckAccomp: Boolean,
        melPlayed: Int
    ): List<Pair<BeatNote, Int>> {
        val sorted = group.sortedWith(compareBy<BeatNote> { it.pitch }.thenBy { it.vel })
        val melody = melodyNote ?: sorted.last()
        if (melodyOnly || maxPoly <= 1) return listOf(melody to melPlayed)

        val effectivePoly = if (duckAccomp) min(2, maxPoly) else maxPoly
        val peers = sorted.map { it.pitch }
        val keep = mutableListOf(melody to melPlayed)
        val keepSet: MutableSet<BeatNote> = Collections.newSetFromMap(IdentityHashMap())
        keepSet.add(melody)
        val slots = hashSetOf(melPlayed)
        val keptPcs = hashSetOf(Math.floorMod(melPlayed, 12))

        fun harmonySlot(it: BeatNote, preferLow: Boolean): Int? {
            val nat = naturalizeInContext(it.pitch, peers, isMelody = false)
            return foldBelow(nat, lo, hi, melPlayed, preferLow)
        }

        var bassPicked = false
        for (candBass in sorted) {
            if (candBass in keepSet || Keymaps.isBlackKey(candBass.pitch)) continue
            val bslot = harmonySlot(candBass, true) ?: continue
            if (bslot in slots || hasMinorSecondClash(bslot, slots)) continue
            keep.add(candBass to bslot)
            keepSet.add(candBass)
            slots.add(bslot)
            keptPcs.add(Math.floorMod(bslot, 12))
            bassPicked = true
            break
        }

        if (!bassPicked && sorted.isNotEmpty() && sorted[0] !in keepSet) {
            val lowest = sorted[0]
            if (Keymaps.isBlackKey(lowest.pitch) && lowest.pitch <= melody.pitch - 5) {
                val bslot = harmonySlot(lowest, true)
                if (bslot != null && bslot !in slots && !hasMinorSecondClash(bslot, slots)) {
                    keep.add(lowest to bslot)
                    keepSet.add(lowest)
                    slots.add(bslot)
                    keptPcs.add(Math.floorMod(bslot, 12))
                }
            }
        }

        if (keep.size >= effectivePoly) return keep.take(effectivePoly)

        data class HarmCand(val imp: Double, val pitch: Int, val note: BeatNote, val slot: Int)
        val cand = mutableListOf<HarmCand>()
        for (it in sorted) {
            if (it in keepSet) continue
            if (it.pitch < melody.pitch - 32) continue
            if (Keymaps.isBlackKey(it.pitch)) continue
            val slot = harmonySlot(it, false) ?: continue
            if (slot in slots || hasMinorSecondClash(slot, slots)) continue
            var imp = (it.vel / 128.0) * 0.7 + min(it.dur, 2.0) / 2.0 * 0.5
            if (it.pitch in lo..hi) imp += 0.35
            val iv = Math.floorMod(abs(melPlayed - slot), 12)
            if (iv in setOf(3, 4, 5, 7, 8, 9)) imp += 0.30
            cand.add(HarmCand(imp, it.pitch, it, slot))
        }

        while (cand.isNotEmpty() && keep.size < effectivePoly) {
            var bestIdx = -1
            var bestScore = Double.NEGATIVE_INFINITY
            var bestPitch = Int.MIN_VALUE
            for (ci in cand.indices) {
                val c = cand[ci]
                if (c.slot in slots || hasMinorSecondClash(c.slot, slots)) continue
                val bonus = if (Math.floorMod(c.slot, 12) !in keptPcs) 0.9 else 0.0
                val sc = c.imp + bonus
                if (sc > bestScore || (abs(sc - bestScore) <= 1e-9 && c.pitch > bestPitch)) {
                    bestScore = sc
                    bestPitch = c.pitch
                    bestIdx = ci
                }
            }
            if (bestIdx < 0) break
            val chosen = cand.removeAt(bestIdx)
            keep.add(chosen.note to chosen.slot)
            keepSet.add(chosen.note)
            slots.add(chosen.slot)
            keptPcs.add(Math.floorMod(chosen.slot, 12))
        }
        return keep.take(effectivePoly)
    }

    internal fun scoreFromBeatNotes(
        rawNotes: List<BeatNote>,
        preset: KeymapPreset,
        bpm: Double,
        melodyOnly: Boolean,
        trackNames: Map<Int, String> = emptyMap()
    ): Score {
        val (lo, hi) = preset.midiBounds
        val (splitNotes, vtrackToReal) = splitSingleTrackChannels(rawNotes)
        val res = resolvePieceShifts(splitNotes, preset, bpm, trackNames, vtrackToReal)
        if (res.items.isEmpty()) throw ScoreError(0, 0, "MIDI 中没有可用音符")

        val secPerBeat = 60.0 / bpm
        val initGroups = groupByOnset(res.items, bpm)
        val initMelodies = extractGroupMelodies(initGroups, res.melodyTrack, secPerBeat)
        optimizeMelodyOctaves(initGroups, lo, hi, bpm, initMelodies, res.items.size)

        val groups = initGroups
        val groupMelodies = initMelodies

        val score = Score(bpm)
        val realMelTrack = res.melodyTrack?.let { vtrackToReal[it] ?: it }
        score.meta.isMidi = true
        score.meta.midiShift = res.baseShift
        score.meta.midiModulations = res.modCount
        score.meta.midiMelodyTrack = realMelTrack
        score.meta.midiMelodyTrackName = realMelTrack?.let { trackNames[it] ?: "" } ?: ""

        val melVels = groupMelodies.mapNotNull { it?.vel?.takeIf { v -> v > 0 } }.sorted()
        val velP25: Int
        val velP85: Int
        val velDynamic: Boolean
        if (melVels.size >= 8) {
            velP25 = melVels[melVels.size / 4]
            velP85 = melVels[(melVels.size * 0.85).toInt().coerceAtMost(melVels.lastIndex)]
            velDynamic = (velP85 - velP25) >= 15
        } else {
            velP25 = 0
            velP85 = 128
            velDynamic = false
        }
        val is3Row = preset.rows >= 3 && (hi - lo) >= 30
        var prevMelRaw: Int? = null
        var melodyCount = 0

        groups.forEachIndexed { gi, group ->
            val start = group[0].start
            val peers = group.map { it.pitch }
            val melodyNote = groupMelodies[gi]

            var duckAccomp = false
            var nextMelRaw: Int? = null
            if (melodyNote != null) {
                var prevDt = 999.0
                var nextDt = 999.0
                for (pj in gi - 1 downTo 0) {
                    if (groupMelodies[pj] != null) {
                        prevDt = (start - groups[pj][0].start) * secPerBeat
                        break
                    }
                }
                for (nj in gi + 1 until groups.size) {
                    if (groupMelodies[nj] != null) {
                        nextDt = (groups[nj][0].start - start) * secPerBeat
                        nextMelRaw = groupMelodies[nj]!!.pitch
                        break
                    }
                }
                if (min(prevDt, nextDt) < EngineConstants.MIDI_FAST_MELODY_SEC) {
                    duckAccomp = true
                }
            }

            val targetMel = melodyNote ?: group.maxWith(compareBy<BeatNote> { it.pitch }.thenBy { it.vel })
            val mp = naturalizeInContext(
                targetMel.pitch, peers,
                prevPitch = prevMelRaw,
                nextPitch = nextMelRaw,
                isMelody = true
            )
            val melPlayed = foldMidiToRange(mp, lo, hi)
            if (melodyNote != null) {
                prevMelRaw = melodyNote.pitch
            }

            var curPoly = EngineConstants.MIDI_MAX_POLYPHONY
            if (velDynamic && !melodyOnly && curPoly > 1) {
                if (targetMel.vel in 1..velP25) {
                    curPoly = max(if (duckAccomp) 1 else 2, curPoly - 1)
                }
            }

            val keep = clusterKeep(
                group, lo, hi, curPoly,
                melodyOnly, melodyNote, duckAccomp, melPlayed
            )
            val used = HashSet<String>()
            val usedPitches = HashSet<Int>()
            for ((it, slotPitch) in keep) {
                val slot = preset.slotForMidi(slotPitch) ?: continue
                if (!used.add(slot.id)) continue
                usedPitches.add(slotPitch)
                val isMelody = melodyNote != null && it === melodyNote
                if (isMelody) melodyCount++
                score.notes.add(
                    Note(
                        slot = slot,
                        start = start,
                        dur = max(it.dur, 0.05),
                        src = "midi",
                        voice = if (isMelody) "melody" else "harmony",
                        midi = slotPitch,
                        vel = it.vel.takeIf { v -> v > 0 } ?: 80
                    )
                )
            }

            if (velDynamic && is3Row && !melodyOnly && !duckAccomp &&
                melodyNote != null && melodyNote.vel >= velP85 &&
                used.size < EngineConstants.MIDI_MAX_POLYPHONY + 1
            ) {
                val octP = melPlayed - 12
                if (octP in lo..hi && octP !in usedPitches && !hasMinorSecondClash(octP, usedPitches)) {
                    val octSlot = preset.slotForMidi(octP)
                    if (octSlot != null && used.add(octSlot.id)) {
                        score.notes.add(
                            Note(
                                slot = octSlot,
                                start = start,
                                dur = max(melodyNote.dur, 0.05),
                                src = "midi",
                                voice = "harmony",
                                midi = octP,
                                vel = melodyNote.vel.takeIf { v -> v > 0 } ?: 100
                            )
                        )
                    }
                }
            }
        }

        if (score.notes.isEmpty()) throw ScoreError(0, 0, "MIDI 映射后无有效按键")
        score.meta.midiMelodyNotes = melodyCount
        score.meta.midiTotalNotes = score.notes.size
        return score
    }
}
