package com.dublor.app

import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

object Mp3Assembler {
    // Standard MPEG-2 Layer 3 silence frame (24kHz, 48kbps, Mono) = 24ms, 144 bytes
    private val SILENCE_FRAME_24MS = ByteArray(144).apply {
        this[0] = 0xFF.toByte()
        this[1] = 0xF3.toByte()
        this[2] = 0x64.toByte()
        this[3] = 0xC4.toByte()
    }
    private const val SILENCE_FRAME_MS = 24.0

    private val BITRATES_V1_L3 = intArrayOf(0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0)
    private val BITRATES_V2_L3 = intArrayOf(0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0)

    private fun getSampleRate(versionId: Int, srIdx: Int): Int {
        return when (versionId) {
            3 -> intArrayOf(44100, 48000, 32000)[srIdx]
            2 -> intArrayOf(22050, 24000, 16000)[srIdx]
            0 -> intArrayOf(11025, 12000, 8000)[srIdx]
            else -> 0
        }
    }

    fun extractMp3Frames(data: ByteArray): Pair<ByteArray, Double> {
        var pos = 0
        val length = data.size

        // Skip ID3v2 header if present
        if (length >= 10 &&
            data[0] == 'I'.code.toByte() &&
            data[1] == 'D'.code.toByte() &&
            data[2] == '3'.code.toByte()
        ) {
            val size = ((data[6].toInt() and 0x7F) shl 21) or
                ((data[7].toInt() and 0x7F) shl 14) or
                ((data[8].toInt() and 0x7F) shl 7) or
                (data[9].toInt() and 0x7F)
            pos = 10 + size
        }

        val out = ByteArrayOutputStream()
        var totalMs = 0.0

        while (pos + 4 <= length) {
            val b0 = data[pos].toInt() and 0xFF
            val b1 = data[pos + 1].toInt() and 0xFF
            if (b0 == 0xFF && (b1 and 0xE0) == 0xE0) {
                val b2 = data[pos + 2].toInt() and 0xFF
                val versionId = (b1 shr 3) and 0x03
                val layerId = (b1 shr 1) and 0x03
                val bitrateIdx = (b2 shr 4) and 0x0F
                val srIdx = (b2 shr 2) and 0x03
                val padding = (b2 shr 1) and 0x01

                if (versionId != 1 && layerId == 1 && bitrateIdx in 1..14 && srIdx in 0..2) {
                    val sr = getSampleRate(versionId, srIdx)
                    val frameLen: Int
                    val samples: Int
                    if (versionId == 3) {
                        val br = BITRATES_V1_L3[bitrateIdx] * 1000
                        samples = 1152
                        frameLen = (144 * br / sr) + padding
                    } else {
                        val br = BITRATES_V2_L3[bitrateIdx] * 1000
                        samples = 576
                        frameLen = (72 * br / sr) + padding
                    }

                    if (frameLen > 0 && pos + frameLen <= length) {
                        out.write(data, pos, frameLen)
                        totalMs += (samples.toDouble() / sr.toDouble()) * 1000.0
                        pos += frameLen
                        continue
                    }
                }
            }
            pos++
        }

        return Pair(out.toByteArray(), totalMs)
    }

    fun makeSilence(durationMs: Double): ByteArray {
        if (durationMs <= 0.0) return ByteArray(0)
        val numFrames = (durationMs / SILENCE_FRAME_MS).roundToInt()
        if (numFrames <= 0) return ByteArray(0)
        val out = ByteArrayOutputStream(numFrames * SILENCE_FRAME_24MS.size)
        repeat(numFrames) {
            out.write(SILENCE_FRAME_24MS)
        }
        return out.toByteArray()
    }

    fun silenceDurationMs(byteCount: Int): Double {
        return (byteCount.toDouble() / SILENCE_FRAME_24MS.size.toDouble()) * SILENCE_FRAME_MS
    }
}
