package com.autopiano.engine

import kotlin.math.abs

object JianpuParser {
    private val TOKEN_REGEX = Regex("""[ \t]*(\[[^\]\n]*\]|\||[^ \t\[\]|\n]+)""")
    private val BPM_REGEX = Regex("""^\s*BPM\s*[:=]?\s*(\d+(?:\.\d+)?)\s*$""", RegexOption.IGNORE_CASE)
    private val COMMENT_HASH_REGEX = Regex("""(^|\s)#(?![_^]*[1-7][\^_#b.\-]*(?=\s|\||\]|$)).*$""")
    private val DEGREE_SEMITONE = mapOf(
        '1' to 0, '2' to 2, '3' to 4, '4' to 5, '5' to 7, '6' to 9, '7' to 11
    )

    private sealed class ParsedToken {
        data class Rest(val dur: Double) : ParsedToken()
        data class Tie(val dur: Double) : ParsedToken()
        data class SingleNote(val slot: KeySlot, val dur: Double) : ParsedToken()
    }

    private fun noteNameFromSemitone(semitone: Int): String {
        val oct = 4 + Math.floorDiv(semitone, 12)
        val pc = Math.floorMod(semitone, 12)
        return "${Keymaps.NOTE_NAMES[pc]}$oct"
    }

    private fun foldToPreset(name: String, preset: KeymapPreset): KeySlot? {
        preset.noteToSlot[name]?.let { return it }
        val m = Keymaps.NOTE_NAME_REGEX.matchEntire(name) ?: return null
        val pc = m.groupValues[1]
        val oct = m.groupValues[2].toInt()
        var bestSlot: KeySlot? = null
        var bestDist = Int.MAX_VALUE
        var bestOct = Int.MIN_VALUE
        for ((candName, slot) in preset.noteToSlot) {
            val cm = Keymaps.NOTE_NAME_REGEX.matchEntire(candName) ?: continue
            if (cm.groupValues[1] != pc) continue
            val candOct = cm.groupValues[2].toInt()
            val dist = abs(candOct - oct)
            if (dist < bestDist || (dist == bestDist && candOct > bestOct)) {
                bestDist = dist
                bestOct = candOct
                bestSlot = slot
            }
        }
        return bestSlot
    }

    private fun parseSingleNote(
        tok: String,
        preset: KeymapPreset,
        lineno: Int,
        col: Int = 0
    ): ParsedToken? {
        if (tok.isEmpty()) return null
        if (tok.all { it == '-' }) return ParsedToken.Tie(tok.length.toDouble())
        if (tok.all { it == '0' }) return ParsedToken.Rest(tok.length.toDouble())

        var octShift = 0
        var accident = 0
        var i = 0
        val n = tok.length

        // 前缀 ^ / _ / # / b（支持任意组合顺序）
        while (i < n && (tok[i] == '^' || tok[i] == '_' || tok[i] == '#' || tok[i] == 'b')) {
            when (tok[i]) {
                '^' -> octShift++
                '_' -> octShift--
                '#' -> accident = 1
                'b' -> accident = -1
            }
            i++
        }
        if (i >= n || !tok[i].isDigit()) {
            throw ScoreError(lineno, col, "无法识别的音符 '$tok'")
        }
        val degree = tok[i]
        if (degree != '0' && degree !in DEGREE_SEMITONE) {
            throw ScoreError(lineno, col, "音级只能是 1-7 或 0: '$tok'")
        }
        i++

        if (degree == '0') {
            var zeroCnt = 1
            while (i < n && tok[i] == '0') {
                zeroCnt++
                i++
            }
            var dur = zeroCnt.toDouble()
            var tail = tok.substring(i)
            while (tail.isNotEmpty()) {
                when (tail[0]) {
                    '_' -> dur *= 0.5
                    '.' -> dur *= 1.5
                    '-' -> dur += 1.0
                    else -> throw ScoreError(lineno, col, "未知休止符后缀 '$tail' in '$tok'")
                }
                tail = tail.drop(1)
            }
            return ParsedToken.Rest(dur)
        }

        var semitone = (DEGREE_SEMITONE[degree] ?: 0) + 12 * octShift
        var dur = 1.0
        var tail = tok.substring(i)
        while (tail.isNotEmpty()) {
            when (tail[0]) {
                '^' -> {
                    octShift++
                    semitone = (DEGREE_SEMITONE[degree] ?: 0) + 12 * octShift
                }
                '#' -> accident = 1
                'b' -> accident = -1
                '_' -> dur *= 0.5
                '.' -> dur *= 1.5
                '-' -> dur += 1.0
                else -> throw ScoreError(lineno, col, "未知后缀 '$tail' in '$tok'")
            }
            tail = tail.drop(1)
        }

        var semi = semitone + accident
        if (Math.floorMod(semi, 12) in setOf(1, 3, 6, 8, 10)) {
            semi -= 1
        }
        val name = noteNameFromSemitone(semi)
        val slot = foldToPreset(name, preset)
            ?: throw ScoreError(lineno, col, "音高 $name 超出键位范围")
        return ParsedToken.SingleNote(slot, dur)
    }

    fun parse(
        text: String,
        preset: KeymapPreset = Keymaps.GENSHIN_3ROW,
        baseBpm: Double = EngineConstants.DEFAULT_BPM
    ): Score {
        val score = Score(baseBpm)
        var beat = 0.0
        var lastNotes = mutableListOf<Note>()

        text.lines().forEachIndexed { idx, raw ->
            val lineno = idx + 1
            var line = raw
            val slashIdx = line.indexOf("//")
            if (slashIdx >= 0) line = line.substring(0, slashIdx)
            line = COMMENT_HASH_REGEX.replace(line, "")
            if (line.isBlank()) return@forEachIndexed

            BPM_REGEX.matchEntire(line)?.let { m ->
                m.groupValues[1].toDoubleOrNull()?.let { v ->
                    score.bpm = v.coerceIn(20.0, 400.0)
                }
                return@forEachIndexed
            }

            for (m in TOKEN_REGEX.findAll(line)) {
                val tok = m.groupValues[1].trim()
                val col = m.groups[1]?.range?.first ?: m.range.first
                if (tok.isEmpty() || tok == "|") continue

                if (tok.startsWith("[") && tok.endsWith("]")) {
                    val inner = tok.substring(1, tok.length - 1).trim()
                    if (inner.isEmpty()) continue
                    val parsedNotes = mutableListOf<Pair<KeySlot, Double>>()
                    var maxDur = 0.0
                    for (p in inner.split(Regex("""\s+"""))) {
                        when (val r = parseSingleNote(p, preset, lineno, col)) {
                            is ParsedToken.SingleNote -> {
                                parsedNotes.add(r.slot to r.dur)
                                if (r.dur > maxDur) maxDur = r.dur
                            }
                            is ParsedToken.Rest -> if (r.dur > maxDur) maxDur = r.dur
                            is ParsedToken.Tie -> if (r.dur > maxDur) maxDur = r.dur
                            null -> {}
                        }
                    }
                    val step = if (maxDur > 0.0) maxDur else 1.0
                    if (parsedNotes.isEmpty()) {
                        beat += step
                        lastNotes = mutableListOf()
                    } else {
                        val newNotes = mutableListOf<Note>()
                        for ((slot, dur) in parsedNotes) {
                            val note = Note(
                                slot = slot,
                                start = beat,
                                dur = dur,
                                src = "$lineno:$tok",
                                midi = preset.slotToMidi[slot]
                            )
                            score.notes.add(note)
                            newNotes.add(note)
                        }
                        lastNotes = newNotes
                        beat += step
                    }
                } else {
                    when (val r = parseSingleNote(tok, preset, lineno, col)) {
                        is ParsedToken.Rest -> {
                            beat += r.dur
                            lastNotes = mutableListOf()
                        }
                        is ParsedToken.Tie -> {
                            for (ln in lastNotes) ln.dur += r.dur
                            beat += r.dur
                        }
                        is ParsedToken.SingleNote -> {
                            val note = Note(
                                slot = r.slot,
                                start = beat,
                                dur = r.dur,
                                src = "$lineno:$tok",
                                midi = preset.slotToMidi[r.slot]
                            )
                            score.notes.add(note)
                            lastNotes = mutableListOf(note)
                            beat += r.dur
                        }
                        null -> {}
                    }
                }
            }
        }

        if (score.notes.isEmpty()) {
            throw ScoreError(0, 0, "谱面中没有任何音符")
        }
        return score
    }
}
