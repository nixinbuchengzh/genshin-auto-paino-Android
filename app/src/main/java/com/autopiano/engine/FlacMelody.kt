package com.autopiano.engine

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.ByteOrder
import kotlin.math.*

/** Streaming FLAC decode and monophonic transcription, entirely on-device. */
internal object FlacMelody {
    fun convert(context: Context, uri: Uri, checkCancelled: () -> Unit): ByteArray {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(context, uri, null)
            val track = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == "audio/flac"
            } ?: error("文件没有 FLAC 音轨")
            extractor.selectTrack(track)
            val format = extractor.getTrackFormat(track)
            val codec = MediaCodec.createDecoderByType("audio/flac")
            try {
                format.setInteger(MediaFormat.KEY_PCM_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                codec.configure(format, null, null, 0)
                codec.start()
                val info = MediaCodec.BufferInfo()
                var ended = false
                var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                val melody = MelodyTranscriber(rate)
                while (true) {
                    checkCancelled()
                    val input = if (ended) -1 else codec.dequeueInputBuffer(5000)
                    if (input >= 0) {
                        val size = extractor.readSampleData(codec.getInputBuffer(input)!!, 0)
                        ended = size < 0
                        codec.queueInputBuffer(input, 0, max(0, size), if (ended) 0 else extractor.sampleTime,
                            if (ended) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                        if (!ended) extractor.advance()
                    }
                    val output = codec.dequeueOutputBuffer(info, 5000)
                    if (output == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        val pcm = codec.outputFormat
                        channels = pcm.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        require(channels > 0 && pcm.getInteger(MediaFormat.KEY_SAMPLE_RATE) == rate)
                        require(!pcm.containsKey(MediaFormat.KEY_PCM_ENCODING) ||
                            pcm.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT) { "设备无法解码为 16 位 PCM" }
                    }
                    if (output < 0) continue
                    val buf = codec.getOutputBuffer(output)!!.order(ByteOrder.LITTLE_ENDIAN)
                    buf.position(info.offset)
                    buf.limit(info.offset + info.size)
                    while (buf.remaining() >= channels * 2) {
                        var sum = 0
                        repeat(channels) { sum += buf.short.toInt() }
                        melody.sample(sum / channels)
                    }
                    codec.releaseOutputBuffer(output, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                return melody.finish()
            } finally { codec.release() }
        } finally { extractor.release() }
    }
}

internal class MelodyTranscriber(private val rate: Int) {
    init { require(rate >= 8000) { "采样率过低" } }
    private val stride = max(1, rate / 8000)
    private val window = DoubleArray((rate.toDouble() / stride * 0.04).roundToInt())
    private val track = ByteArrayOutputStream()
    private var samples = 0L
    private var sum = 0.0
    private var pos = 0
    private var pitch = -1
    private var lastEvent = 0
    private var noteCount = 0

    fun sample(value: Int) {
        samples++
        require(samples <= rate.toLong() * 1800) { "音频超过 30 分钟" }
        sum += value
        if (samples % stride != 0L) return
        window[pos++] = sum / stride
        sum = 0.0
        if (pos == window.size) {
            val start = ((samples - pos * stride) * 1000 / rate).toInt()
            change(estimatePitch(), start)
            pos = 0
        }
    }

    // YIN cumulative mean normalized difference; refine the first periodic minimum.
    private fun estimatePitch(): Int {
        if (window.sumOf { it * it } / window.size < 10000) return -1
        val half = window.size / 2
        val difference = DoubleArray(half)
        var cumulative = 0.0
        for (lag in 1 until half) {
            var energy = 0.0
            for (i in 0 until half) {
                val delta = window[i] - window[i + lag]
                energy += delta * delta
            }
            cumulative += energy
            difference[lag] = if (cumulative > 0) energy * lag / cumulative else 1.0
            val best = lag - 1
            if (best >= 3 && difference[best] < 0.15 && difference[best] <= difference[lag]) {
                val left = difference[best - 1]
                val right = difference[lag]
                val curvature = left + right - 2 * difference[best]
                val shift = if (curvature > 0) ((left - right) / (2 * curvature)).coerceIn(-0.5, 0.5) else 0.0
                val hz = rate / (stride * (best + shift))
                return (69 + 12 * log2(hz / 440)).roundToInt().coerceIn(0, 127)
            }
        }
        return -1
    }

    private fun change(next: Int, ms: Int) {
        if (next == pitch) return
        fun event(status: Int, key: Int, vel: Int) {
            var delta = ms - lastEvent
            val groups = mutableListOf(delta and 127)
            while (delta >= 128) {
                delta = delta ushr 7
                groups.add((delta and 127) or 128)
            }
            groups.asReversed().forEach(track::write)
            track.write(status); track.write(key); track.write(vel)
            lastEvent = ms
        }
        if (pitch >= 0) event(0x80, pitch, 0)
        if (next >= 0) { event(0x90, next, 80); noteCount++ }
        pitch = next
    }

    fun finish(): ByteArray {
        change(-1, (samples * 1000 / rate).toInt())
        require(noteCount > 0) { "未识别到清晰的旋律音高" }
        track.write(byteArrayOf(0, -1, 47, 0))
        val bytes = ByteArrayOutputStream()
        DataOutputStream(bytes).use {
            it.writeBytes("MThd"); it.writeInt(6); it.writeShort(0); it.writeShort(1)
            it.writeShort(500) // Default tempo gives one millisecond per tick.
            it.writeBytes("MTrk"); it.writeInt(track.size()); track.writeTo(it)
        }
        return bytes.toByteArray()
    }
}
