package com.autopiano.engine

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class EngineSyncTest {

    private fun vlq(v: Int): ByteArray {
        var value = v
        val bytes = mutableListOf((value and 0x7F).toByte())
        value = value ushr 7
        while (value > 0) {
            bytes.add(((value and 0x7F) or 0x80).toByte())
            value = value ushr 7
        }
        return bytes.reversed().toByteArray()
    }

    private fun buildMidi(tracks: List<ByteArray>, division: Int = 480, fmt: Int = 1): ByteArray {
        val out = ByteArrayOutputStream()
        out.write("MThd".toByteArray(Charsets.US_ASCII))
        out.write(ByteBuffer.allocate(10).putInt(6).putShort(fmt.toShort()).putShort(tracks.size.toShort()).putShort(division.toShort()).array())
        for (trk in tracks) {
            out.write("MTrk".toByteArray(Charsets.US_ASCII))
            out.write(ByteBuffer.allocate(4).putInt(trk.size).array())
            out.write(trk)
        }
        return out.toByteArray()
    }

    @Test
    fun jianpuSupportsTightBarlinesTiesAndFlexibleModifiers() {
        val s = JianpuParser.parse("1 2|3 4| 5 - - - | [1 3] -")
        assertEquals(7, s.notes.size)
        assertEquals(4.0, s.notes[4].dur, 1e-6)
        assertEquals(2.0, s.notes[5].dur, 1e-6)
        assertEquals(2.0, s.notes[6].dur, 1e-6)
        assertEquals(10.0, s.lengthBeats, 1e-6)

        val mod = JianpuParser.parse("#1=C 调号注释\n#^1_ ^#1_ 1._ 1_. 1_^ [1 #4 6] // 行尾")
        assertEquals(8, mod.notes.size)
        assertEquals(mod.notes[0].slot, mod.notes[1].slot)
        assertEquals(0.75, mod.notes[2].dur, 1e-6)
        assertEquals(0.75, mod.notes[3].dur, 1e-6)
        assertEquals(0.5, mod.notes[4].dur, 1e-6)
    }

    @Test
    fun jianpuRejectsInvalidRestSuffixWithColumn() {
        try {
            JianpuParser.parse("1 2 0xyz 3")
            fail("Expected ScoreError for 0xyz")
        } catch (e: ScoreError) {
            assertEquals(1, e.line)
            assertTrue(e.col > 0)
        }
    }

    @Test
    fun jianpuExtremeOctaveFoldingWorksAcrossAllPresets() {
        for (preset in Keymaps.PRESETS) {
            val s = JianpuParser.parse("____1 ^^^^^^1 2^^^", preset = preset)
            assertEquals(3, s.notes.size)
        }
    }

    @Test
    fun eventBuilderSameKeyChordDoesNotAnnihilateAndKeepsMaxDur() {
        val s2Row = JianpuParser.parse("[1^ 1^^]", preset = Keymaps.GENSHIN_2ROW)
        val evs2Row = EventBuilder.build(s2Row, preset = Keymaps.GENSHIN_2ROW, longPress = true)
        val downs2Row = evs2Row.filter { it.action == 0 }
        assertEquals(1, downs2Row.size)

        val sMerge = JianpuParser.parse("[1_ 1-]", preset = Keymaps.GENSHIN_3ROW)
        val evsMerge = EventBuilder.build(sMerge, bpm = 60.0, preset = Keymaps.GENSHIN_3ROW, longPress = true)
        val downsMerge = evsMerge.filter { it.action == 0 }
        assertEquals(1, downsMerge.size)
        assertTrue(downsMerge[0].hold > 1.5)
    }

    @Test
    fun eventBuilderStaccatoChordPreservedAndChordRollOrdersLowToHigh() {
        val s = Score(bpm = 120.0)
        val c4 = Keymaps.GENSHIN_3ROW.slotForMidi(60)!!
        val e4 = Keymaps.GENSHIN_3ROW.slotForMidi(64)!!
        val g4 = Keymaps.GENSHIN_3ROW.slotForMidi(67)!!
        val c5 = Keymaps.GENSHIN_3ROW.slotForMidi(72)!!
        s.notes.add(Note(c4, 0.0, 0.06, "midi", "harmony", 60))
        s.notes.add(Note(e4, 0.0, 0.06, "midi", "harmony", 64))
        s.notes.add(Note(g4, 0.0, 0.06, "midi", "melody", 67))
        s.notes.add(Note(c5, 8.0, 1.0, "midi", "melody", 72))

        val evs = EventBuilder.build(s, preset = Keymaps.GENSHIN_3ROW, chordRoll = true)
        val firstChord = evs.filter { it.action == 0 && it.t < 1.0 }
        assertEquals(3, firstChord.size)
        assertEquals(listOf(c4, e4, g4), firstChord.map { it.slot })
        assertTrue(firstChord[0].t < firstChord[1].t && firstChord[1].t < firstChord[2].t)

        // 验证光遇 (row 0 = 低音, row 2 = 高音) 微琶音同样从低音到高音排列
        val skyChord = JianpuParser.parse("[1 5 1^] 0-", preset = Keymaps.SKY_3X5)
        val skyEvs = EventBuilder.build(skyChord, preset = Keymaps.SKY_3X5, chordRoll = true).filter { it.action == 0 }
        assertEquals(3, skyEvs.size)
        val skyPitches = skyEvs.map { Keymaps.SKY_3X5.slotToMidi[it.slot]!! }
        assertEquals(listOf(60, 67, 72), skyPitches)
    }

    @Test
    fun midiChromaticApproachAndTriadConsonanceNoStutter() {
        // E5(64) -> G#5(68) -> A5(69) => G5(67) 不提前撞上 69
        assertEquals(67, MidiParser.naturalizeInContext(68, listOf(68), prevPitch = 64, nextPitch = 69, isMelody = true))
        // C5(72) -> D#5(75) -> E5(76) => D5(74)
        assertEquals(74, MidiParser.naturalizeInContext(75, listOf(75), prevPitch = 72, nextPitch = 76, isMelody = true))
        // C6(84) -> Bb5(82) -> A5(81) => B5(83)
        assertEquals(83, MidiParser.naturalizeInContext(82, listOf(82), prevPitch = 84, nextPitch = 81, isMelody = true))
        // E3(52) + G#4(68) + B4(71) => G4(67) E小三和弦
        assertEquals(67, MidiParser.naturalizeInContext(68, listOf(52, 68, 71), isMelody = true))
    }

    @Test
    fun midiRealtimeBytesClimaxAndChorusModulation() {
        // 1. 构造含 0xF8 实时字节与 Running Status 的二进制 MIDI
        val trk = ByteArrayOutputStream()
        trk.write(byteArrayOf(0x00, 0xFF.toByte(), 0x51, 0x03, 0x07, 0xA1.toByte(), 0x20)) // 120 BPM
        val scale = intArrayOf(60, 62, 64, 65, 67, 69, 71, 72)
        // 前半段 32 音 C 大调
        for (i in 0 until 32) {
            val p = scale[i % scale.size] + 12
            trk.write(byteArrayOf(0x00, 0x90.toByte(), p.toByte(), 0x5A))
            trk.write(byteArrayOf(0x00, 0xF8.toByte())) // 系统实时时钟
            trk.write(vlq(240))
            trk.write(byteArrayOf(p.toByte(), 0x00))    // Running Status Note Off
        }
        // 2 拍休止后转 Db 大调 (32 音)
        trk.write(vlq(960))
        trk.write(byteArrayOf(0x90.toByte(), 73, 0x60))
        trk.write(vlq(240))
        trk.write(byteArrayOf(0x80.toByte(), 73, 0x00))
        for (i in 1 until 32) {
            val p = scale[i % scale.size] + 13
            trk.write(byteArrayOf(0x00, 0x90.toByte(), p.toByte(), 0x60))
            trk.write(vlq(240))
            trk.write(byteArrayOf(0x80.toByte(), p.toByte(), 0x00))
        }
        trk.write(byteArrayOf(0x00, 0xFF.toByte(), 0x2F, 0x00))

        val score = MidiParser.parse(buildMidi(listOf(trk.toByteArray()), fmt = 0), Keymaps.GENSHIN_3ROW)
        assertEquals(1, score.meta.midiModulations)
        assertEquals(64, score.notes.count { it.voice == "melody" })

        // 2. 验证 2 排高潮上行 [67, 72, 76, 79, 81, 83, 84] 在大跳处换八度，末尾连续上行不跳水
        val trkClimax = ByteArrayOutputStream()
        for (p in intArrayOf(67, 72, 76, 79, 81, 83, 84)) {
            trkClimax.write(byteArrayOf(0x00, 0x90.toByte(), p.toByte(), 0x5A))
            trkClimax.write(vlq(240))
            trkClimax.write(byteArrayOf(0x80.toByte(), p.toByte(), 0x00))
        }
        trkClimax.write(byteArrayOf(0x00, 0xFF.toByte(), 0x2F, 0x00))
        val scClimax = MidiParser.parse(buildMidi(listOf(trkClimax.toByteArray()), fmt = 0), Keymaps.GENSHIN_2ROW, melodyOnly = true)
        val outPitches = scClimax.notes.map { it.midi!! }
        assertEquals(listOf(67, 60, 64, 67, 69, 71, 72), outPitches)
    }
}
