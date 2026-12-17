package com.dublor.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer

object VideoMuxer {

    /**
     * Muxes the original video (video track + original audio track if present)
     * together with the generated Persian dubbed MP3 into a dual-audio MP4 file.
     * No video re-encoding is performed, so muxing takes only a few seconds.
     */
    fun muxDualAudio(
        context: Context,
        videoUri: Uri,
        dubMp3File: File,
        outputMp4File: File
    ) {
        val videoExtractor = MediaExtractor()
        val dubExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        val pfd = context.contentResolver.openFileDescriptor(videoUri, "r")
            ?: throw RuntimeException("امکان باز کردن فایل ویدئو وجود ندارد")

        try {
            videoExtractor.setDataSource(pfd.fileDescriptor)
            dubExtractor.setDataSource(dubMp3File.absolutePath)

            var srcVideoTrack = -1
            var srcOrigAudioTrack = -1
            var videoFormat: MediaFormat? = null
            var origAudioFormat: MediaFormat? = null

            for (i in 0 until videoExtractor.trackCount) {
                val format = videoExtractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && srcVideoTrack == -1) {
                    srcVideoTrack = i
                    videoFormat = format
                } else if (mime.startsWith("audio/") && srcOrigAudioTrack == -1) {
                    srcOrigAudioTrack = i
                    origAudioFormat = format
                }
            }

            if (srcVideoTrack == -1 || videoFormat == null) {
                throw RuntimeException("ترک ویدئو در فایل انتخابی پیدا نشد")
            }

            var srcDubTrack = -1
            var dubFormat: MediaFormat? = null
            for (i in 0 until dubExtractor.trackCount) {
                val format = dubExtractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    srcDubTrack = i
                    dubFormat = format
                    break
                }
            }

            if (srcDubTrack == -1 || dubFormat == null) {
                throw RuntimeException("ترک صوتی دوبله فارسی پیدا نشد")
            }

            // Label languages for dual-audio players (VLC, MX Player, etc.)
            dubFormat.setString(MediaFormat.KEY_LANGUAGE, "fas")
            if (origAudioFormat != null && !origAudioFormat.containsKey(MediaFormat.KEY_LANGUAGE)) {
                origAudioFormat.setString(MediaFormat.KEY_LANGUAGE, "eng")
            }

            muxer = MediaMuxer(outputMp4File.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

            val outVideoTrack = muxer.addTrack(videoFormat)
            val outDubTrack = muxer.addTrack(dubFormat)
            val outOrigAudioTrack = if (origAudioFormat != null) muxer.addTrack(origAudioFormat) else -1

            muxer.start()

            val buffer = ByteBuffer.allocate(1024 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()

            // 1. Copy video track
            copyTrack(videoExtractor, srcVideoTrack, muxer, outVideoTrack, buffer, bufferInfo)

            // 2. Copy Persian dubbed audio track (Track 1 - default Persian)
            copyTrack(dubExtractor, srcDubTrack, muxer, outDubTrack, buffer, bufferInfo)

            // 3. Copy original audio track (Track 2 - original language)
            if (srcOrigAudioTrack != -1 && outOrigAudioTrack != -1) {
                videoExtractor.unselectTrack(srcVideoTrack)
                copyTrack(videoExtractor, srcOrigAudioTrack, muxer, outOrigAudioTrack, buffer, bufferInfo)
            }

            muxer.stop()
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
            try { videoExtractor.release() } catch (_: Exception) {}
            try { dubExtractor.release() } catch (_: Exception) {}
            try { pfd.close() } catch (_: Exception) {}
        }
    }

    private fun copyTrack(
        extractor: MediaExtractor,
        srcTrack: Int,
        muxer: MediaMuxer,
        dstTrack: Int,
        buffer: ByteBuffer,
        info: MediaCodec.BufferInfo
    ) {
        extractor.selectTrack(srcTrack)
        extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

        while (true) {
            info.offset = 0
            info.size = extractor.readSampleData(buffer, 0)
            if (info.size < 0) break
            info.presentationTimeUs = extractor.sampleTime
            info.flags = extractor.sampleFlags
            muxer.writeSampleData(dstTrack, buffer, info)
            extractor.advance()
        }
    }
}
