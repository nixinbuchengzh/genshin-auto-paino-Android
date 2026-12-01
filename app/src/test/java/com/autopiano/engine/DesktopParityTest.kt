package com.autopiano.engine
import org.junit.Test
import org.junit.Assert.assertEquals
import java.security.MessageDigest
class DesktopParityTest {
    private fun checkSong(preset: KeymapPreset, solo: Boolean, expected: String) {
        val bytes = javaClass.getResourceAsStream("/phrasing.mid")!!.use { it.readBytes() }
        val score = MidiParser.parse(bytes, preset, solo)
        val events = EventBuilder.build(score, bpm = score.bpm * 1.5, preset = preset, sustain = true)
        val lines = events.map {
            "${kotlin.math.round(it.t * 1_000_000).toLong()}|${it.action}|${preset.slotToMidi[it.slot]}|${it.priority}"
        }.sorted().joinToString("\n", postfix = "\n")
        val digest = MessageDigest.getInstance("SHA-256").digest(lines.toByteArray())
        assertEquals(expected, digest.joinToString("") { "%02x".format(it) })
    }

    // Reference: desktop engine.build_events, 1.5x, timings rounded to microseconds.
    @Test fun overlappingPedalTempoAndMelodyRest() {
        checkSong(Keymaps.GENSHIN_3ROW, false, "6c8d99900afb9b286a7dca2c26f8ff2b409e443ca126e12281190a531f820214")
        checkSong(Keymaps.GENSHIN_3ROW, true, "6cd9d8ab39f9232c79d121188aa592bd820f83999eb588c88919f40f765e42c5")
        checkSong(Keymaps.GENSHIN_2ROW, false, "277d9537b3a7663b04bb10c03c6906f7a07ff1ab59d708881927172220445ae5")
        checkSong(Keymaps.GENSHIN_2ROW, true, "3df320f786e7b895fd3e9beb451f1a249b2cc10ea504d210b4da85ff8cb5f71e")
    }

    @Test fun touchFramesPreserveOverlappingHolds() {
        val bass = KeySlot(2, 0)
        val notes = listOf(PlayEvent(0.0, 0, bass, 0.7),
            PlayEvent(0.15, 0, KeySlot(0, 1), 0.08), PlayEvent(0.25, 0, KeySlot(0, 2), 0.11))
        val frames = touchFrames(notes, 0.0, 2)
        val held = frames.flatMap { it.parts }.filter { it.slot == bass }
        assertEquals(700L, held.sumOf { it.hold })
        assertEquals(1, held.count { !it.continued })
        assertEquals(1, held.count { !it.continues })
        assertEquals(3, frames.sumOf { f -> f.parts.count { !it.continued } })
    }

    @Test fun pcmToneAndSilenceBecomeMidi() {
        val melody = MelodyTranscriber(16000)
        repeat(16000) { i ->
            melody.sample(if (i < 3200) 0 else (10000 * kotlin.math.sin(i * 2 * Math.PI * 440 / 16000)).toInt())
        }
        val score = MidiParser.parse(melody.finish())
        assertEquals(1, score.notes.size)
        assertEquals(69, score.notes.single().midi)
        assertEquals(0.4, score.notes.single().start, 0.001)
    }
}
