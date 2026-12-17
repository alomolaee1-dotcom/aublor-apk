package com.dublor.app

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.nio.ByteBuffer

object VideoMuxer {

    /**
     * Converts the dubbed MP3 to AAC (which Android MediaMuxer supports in MP4),
     * then muxes the original video + Persian dubbed AAC + original audio into a dual-audio MP4.
     * No video re-encoding is performed.
     */
    fun muxDualAudio(
        context: Context,
        videoUri: Uri,
        dubMp3File: File,
        outputMp4File: File,
        isCancelled: () -> Boolean = { false },
        onProgress: (String) -> Unit = {}
    ) {
        val tempAacFile = File(context.cacheDir, "temp_dub_aac.m4a")
        try {
            onProgress("تبدیل صدای دوبله به AAC (0%)...")
            transcodeMp3ToAac(dubMp3File, tempAacFile, isCancelled, onProgress)
            if (isCancelled()) throw InterruptedException("عملیات متوقف شد")
            muxTracks(context, videoUri, tempAacFile, outputMp4File, isCancelled, onProgress)
        } finally {
            tempAacFile.delete()
        }
    }

    /**
     * Decodes an MP3 file to PCM using MediaCodec and encodes it to AAC-LC inside an M4A container.
     */
    private fun transcodeMp3ToAac(
        inputMp3: File,
        outputM4a: File,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit
    ) {
        val extractor = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null

        try {
            extractor.setDataSource(inputMp3.absolutePath)
            var audioTrack = -1
            var inputFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("audio/")) {
                    audioTrack = i
                    inputFormat = fmt
                    break
                }
            }
            if (audioTrack == -1 || inputFormat == null) {
                throw RuntimeException("ترک صوتی در فایل MP3 پیدا نشد")
            }
            extractor.selectTrack(audioTrack)

            val inputMime = inputFormat.getString(MediaFormat.KEY_MIME)!!
            val sampleRate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channelCount = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val durationUs = if (inputFormat.containsKey(MediaFormat.KEY_DURATION)) {
                inputFormat.getLong(MediaFormat.KEY_DURATION)
            } else {
                0L
            }

            decoder = MediaCodec.createDecoderByType(inputMime)
            decoder.configure(inputFormat, null, null, 0)
            decoder.start()

            val aacFormat = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, channelCount).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 64000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            encoder.configure(aacFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            muxer = MediaMuxer(outputM4a.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var muxerTrackIndex = -1
            var muxerStarted = false

            val decInfo = MediaCodec.BufferInfo()
            val encInfo = MediaCodec.BufferInfo()
            var extractorDone = false
            var decoderDone = false
            var encoderEosSent = false
            var encoderDone = false
            var totalSamplesEncoded = 0L
            var lastReportedPct = -1
            var decoderIdleAfterEos = 0
            var encoderIdleAfterEos = 0

            while (!encoderDone) {
                if (isCancelled()) throw InterruptedException("عملیات متوقف شد")

                var didWork = false

                // 1. Feed MP3 data to decoder (batch as many as available)
                while (!extractorDone) {
                    val inIdx = decoder.dequeueInputBuffer(0)
                    if (inIdx < 0) break
                    didWork = true
                    val inBuf = decoder.getInputBuffer(inIdx)!!
                    val sampleSize = extractor.readSampleData(inBuf, 0)
                    if (sampleSize < 0) {
                        decoder.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        extractorDone = true
                    } else {
                        val pts = extractor.sampleTime.coerceAtLeast(0L)
                        decoder.queueInputBuffer(inIdx, 0, sampleSize, pts, 0)
                        extractor.advance()
                    }
                }

                // 2. Drain PCM from decoder and feed to AAC encoder
                while (!decoderDone) {
                    val outIdx = decoder.dequeueOutputBuffer(decInfo, 0)
                    if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) {
                        if (extractorDone) {
                            decoderIdleAfterEos++
                            if (decoderIdleAfterEos > 200) {
                                decoderDone = true
                            }
                        }
                        break
                    }
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        didWork = true
                        continue
                    }
                    if (outIdx < 0) break

                    didWork = true
                    decoderIdleAfterEos = 0
                    val outBuf = decoder.getOutputBuffer(outIdx)!!
                    val isEos = (decInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0

                    if (decInfo.size > 0) {
                        val pcmBytes = ByteArray(decInfo.size)
                        outBuf.position(decInfo.offset)
                        outBuf.get(pcmBytes)

                        var offset = 0
                        while (offset < pcmBytes.size) {
                            if (isCancelled()) throw InterruptedException("عملیات متوقف شد")
                            val encInIdx = encoder.dequeueInputBuffer(1_000)
                            if (encInIdx >= 0) {
                                val encInBuf = encoder.getInputBuffer(encInIdx)!!
                                encInBuf.clear()
                                val toWrite = minOf(encInBuf.remaining(), pcmBytes.size - offset)
                                encInBuf.put(pcmBytes, offset, toWrite)
                                val ptsUs = totalSamplesEncoded * 1_000_000L / sampleRate
                                totalSamplesEncoded += toWrite / (2 * channelCount)
                                encoder.queueInputBuffer(encInIdx, 0, toWrite, ptsUs, 0)
                                offset += toWrite

                                if (durationUs > 0) {
                                    val pct = ((ptsUs * 100) / durationUs).toInt().coerceIn(0, 99)
                                    if (pct >= lastReportedPct + 5) {
                                        lastReportedPct = pct
                                        onProgress("تبدیل صدای دوبله به AAC ($pct%)...")
                                    }
                                }
                            } else {
                                val res = drainEncoder(encoder, encInfo, muxer, muxerTrackIndex, muxerStarted)
                                muxerTrackIndex = res.first
                                muxerStarted = res.second
                                if (res.third) {
                                    encoderDone = true
                                    break
                                }
                            }
                        }
                    }

                    decoder.releaseOutputBuffer(outIdx, false)

                    if (isEos) {
                        decoderDone = true
                        break
                    }
                }

                // 3. Signal EOS to encoder once decoder is done
                if (decoderDone && !encoderEosSent && !encoderDone) {
                    val encInIdx = encoder.dequeueInputBuffer(1_000)
                    if (encInIdx >= 0) {
                        val ptsUs = totalSamplesEncoded * 1_000_000L / sampleRate
                        encoder.queueInputBuffer(encInIdx, 0, 0, ptsUs, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        encoderEosSent = true
                        didWork = true
                    }
                }

                // 4. Drain AAC packets from encoder to muxer
                val res = drainEncoder(encoder, encInfo, muxer, muxerTrackIndex, muxerStarted)
                muxerTrackIndex = res.first
                muxerStarted = res.second
                if (res.third) {
                    encoderDone = true
                } else if (encoderEosSent) {
                    encoderIdleAfterEos++
                    if (encoderIdleAfterEos > 200) {
                        encoderDone = true
                    }
                }

                if (!didWork && !encoderDone) {
                    Thread.sleep(2)
                }
            }

            if (muxerStarted) {
                muxer.stop()
                onProgress("تبدیل صدای دوبله به AAC (100%) انجام شد.")
            } else {
                throw RuntimeException("تبدیل صدای دوبله به AAC انجام نشد")
            }
        } finally {
            try { decoder?.stop(); decoder?.release() } catch (_: Exception) {}
            try { encoder?.stop(); encoder?.release() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    private fun drainEncoder(
        encoder: MediaCodec,
        encInfo: MediaCodec.BufferInfo,
        muxer: MediaMuxer,
        currentTrackIndex: Int,
        currentMuxerStarted: Boolean
    ): Triple<Int, Boolean, Boolean> {
        var trackIndex = currentTrackIndex
        var muxerStarted = currentMuxerStarted
        var done = false

        while (true) {
            val outIdx = encoder.dequeueOutputBuffer(encInfo, 0)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                }
                outIdx >= 0 -> {
                    val outBuf = encoder.getOutputBuffer(outIdx)!!
                    if ((encInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && encInfo.size > 0 && muxerStarted) {
                        outBuf.position(encInfo.offset)
                        outBuf.limit(encInfo.offset + encInfo.size)
                        muxer.writeSampleData(trackIndex, outBuf, encInfo)
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if ((encInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        done = true
                        break
                    }
                }
            }
        }
        return Triple(trackIndex, muxerStarted, done)
    }

    private fun muxTracks(
        context: Context,
        videoUri: Uri,
        dubAacFile: File,
        outputMp4File: File,
        isCancelled: () -> Boolean,
        onProgress: (String) -> Unit
    ) {
        val videoExtractor = MediaExtractor()
        val dubExtractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        val pfd = context.contentResolver.openFileDescriptor(videoUri, "r")
            ?: throw RuntimeException("امکان باز کردن فایل ویدئو وجود ندارد")

        try {
            videoExtractor.setDataSource(pfd.fileDescriptor)
            dubExtractor.setDataSource(dubAacFile.absolutePath)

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

            if (videoFormat.containsKey(MediaFormat.KEY_ROTATION)) {
                muxer.setOrientationHint(videoFormat.getInteger(MediaFormat.KEY_ROTATION))
            }

            val outVideoTrack = muxer.addTrack(videoFormat)
            val outDubTrack = muxer.addTrack(dubFormat)
            val outOrigAudioTrack = if (origAudioFormat != null) {
                try {
                    muxer.addTrack(origAudioFormat)
                } catch (_: Exception) {
                    -1
                }
            } else -1

            muxer.start()

            val buffer = ByteBuffer.allocate(1024 * 1024)
            val bufferInfo = MediaCodec.BufferInfo()

            // 1. Copy video track
            onProgress("در حال کپی تصویر ویدئو (بدون افت کیفیت)...")
            copyTrack(videoExtractor, srcVideoTrack, muxer, outVideoTrack, buffer, bufferInfo, isCancelled)

            // 2. Copy Persian dubbed AAC track (Track 1)
            onProgress("در حال افزودن صدای دوبله فارسی...")
            copyTrack(dubExtractor, srcDubTrack, muxer, outDubTrack, buffer, bufferInfo, isCancelled)

            // 3. Copy original audio track (Track 2)
            if (srcOrigAudioTrack != -1 && outOrigAudioTrack != -1) {
                onProgress("در حال افزودن صدای زبان اصلی...")
                videoExtractor.unselectTrack(srcVideoTrack)
                copyTrack(videoExtractor, srcOrigAudioTrack, muxer, outOrigAudioTrack, buffer, bufferInfo, isCancelled)
            }

            onProgress("در حال نهایی‌سازی فایل ویدئو...")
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
        info: MediaCodec.BufferInfo,
        isCancelled: () -> Boolean
    ) {
        extractor.selectTrack(srcTrack)
        extractor.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

        while (true) {
            if (isCancelled()) throw InterruptedException("عملیات متوقف شد")
            info.offset = 0
            info.size = extractor.readSampleData(buffer, 0)
            if (info.size < 0) break
            val pts = extractor.sampleTime
            if (pts < 0) break
            info.presentationTimeUs = pts
            info.flags = extractor.sampleFlags
            muxer.writeSampleData(dstTrack, buffer, info)
            if (!extractor.advance()) break
        }
    }
}
