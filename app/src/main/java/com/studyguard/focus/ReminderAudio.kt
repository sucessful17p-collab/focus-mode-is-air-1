package com.studyguard.focus

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** Encodes a TTS WAV track to AAC and combines it with the generated video. */
object ReminderAudio {
    private data class Sample(val bytes: ByteArray, val time: Long, val flags: Int)

    fun durationSeconds(wav: File): Double {
        val source = MediaExtractor()
        try {
            source.setDataSource(wav.absolutePath)
            val format = (0 until source.trackCount).map { source.getTrackFormat(it) }
                .firstOrNull { it.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
                ?: error("The speech engine produced no audio track.")
            require(format.containsKey(MediaFormat.KEY_DURATION)) { "Speech duration is unavailable." }
            return format.getLong(MediaFormat.KEY_DURATION) / 1_000_000.0
        } finally { source.release() }
    }

    fun combine(video: File, wav: File, output: File, cancelled: AtomicBoolean) {
        val audioSource = MediaExtractor()
        val videoSource = MediaExtractor()
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var encoderStarted = false
        var muxerStarted = false
        try {
            audioSource.setDataSource(wav.absolutePath)
            val audioTrack = (0 until audioSource.trackCount).firstOrNull {
                audioSource.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: error("No speech audio track.")
            val inputFormat = audioSource.getTrackFormat(audioTrack)
            require(inputFormat.getString(MediaFormat.KEY_MIME) == "audio/raw") { "Speech engine must produce PCM audio." }
            val rate = inputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            val channels = inputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            require(channels in 1..2 && rate in 8000..48000) { "Unsupported speech audio format." }
            if (android.os.Build.VERSION.SDK_INT >= 24 && inputFormat.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                require(inputFormat.getInteger(MediaFormat.KEY_PCM_ENCODING) == android.media.AudioFormat.ENCODING_PCM_16BIT) { "Speech audio must be 16-bit PCM." }
            }
            audioSource.selectTrack(audioTrack)
            val codec = MediaCodec.createEncoderByType("audio/mp4a-latm")
            encoder = codec
            codec.configure(MediaFormat.createAudioFormat("audio/mp4a-latm", rate, channels).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, 96_000)
            }, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start(); encoderStarted = true
            val samples = ArrayList<Sample>()
            val info = MediaCodec.BufferInfo()
            var encodedFormat: MediaFormat? = null
            var inputDone = false
            var outputDone = false
            var lastTime = -1L
            var bytesTotal = 0
            val deadline = System.currentTimeMillis() + 30_000
            while (!outputDone && System.currentTimeMillis() < deadline) {
                check(!cancelled.get()) { "Generation cancelled." }
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(5_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index) ?: error("No audio input buffer.")
                        buffer.clear()
                        val size = audioSource.readSampleData(buffer, 0)
                        if (size < 0) {
                            codec.queueInputBuffer(index, 0, 0, (lastTime + 1).coerceAtLeast(0), MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val time = audioSource.sampleTime.coerceAtLeast(0)
                            codec.queueInputBuffer(index, 0, size, time, 0)
                            lastTime = time; audioSource.advance()
                        }
                    }
                }
                val index = codec.dequeueOutputBuffer(info, 5_000)
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) encodedFormat = codec.outputFormat
                else if (index >= 0) {
                    val buffer = codec.getOutputBuffer(index)
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && buffer != null) {
                        bytesTotal += info.size
                        require(bytesTotal <= 4_000_000) { "Speech audio is too long." }
                        val data = ByteArray(info.size)
                        buffer.position(info.offset); buffer.get(data)
                        samples.add(Sample(data, info.presentationTimeUs.coerceAtLeast(0), 0))
                    }
                    outputDone = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                    codec.releaseOutputBuffer(index, false)
                }
            }
            check(outputDone && encodedFormat != null && samples.isNotEmpty()) { "Speech encoding failed." }
            videoSource.setDataSource(video.absolutePath)
            val videoTrack = (0 until videoSource.trackCount).firstOrNull {
                videoSource.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true
            } ?: error("No video track.")
            val videoFormat = videoSource.getTrackFormat(videoTrack)
            videoSource.selectTrack(videoTrack)
            val out = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = out
            val vTrack = out.addTrack(videoFormat)
            val aTrack = out.addTrack(encodedFormat!!)
            out.start(); muxerStarted = true
            val capacity = if (videoFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) videoFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE) else 1_048_576
            val buffer = ByteBuffer.allocateDirect(maxOf(1_048_576, capacity))
            val sampleInfo = MediaCodec.BufferInfo()
            while (true) {
                check(!cancelled.get()) { "Generation cancelled." }
                buffer.clear()
                val size = videoSource.readSampleData(buffer, 0)
                if (size < 0) break
                val flags = if (videoSource.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                sampleInfo.set(0, size, videoSource.sampleTime, flags)
                out.writeSampleData(vTrack, buffer, sampleInfo)
                videoSource.advance()
            }
            var previous = -1L
            for (sample in samples) {
                val time = maxOf(sample.time, previous + 1); previous = time
                sampleInfo.set(0, sample.bytes.size, time, sample.flags)
                out.writeSampleData(aTrack, ByteBuffer.wrap(sample.bytes), sampleInfo)
            }
            out.stop(); muxerStarted = false
        } finally {
            if (encoderStarted) try { encoder?.stop() } catch (_: Exception) { }
            encoder?.release()
            if (muxerStarted) try { muxer?.stop() } catch (_: Exception) { }
            muxer?.release(); audioSource.release(); videoSource.release()
        }
    }
}
