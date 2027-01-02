package com.studyguard.focus

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Synthesizes TTS to a local WAV, extracts a 20ms RMS envelope, and plays via AudioTrack
 * while reading playbackHeadPosition at ~60fps for zero-drift lip sync.
 */
object LipSyncEngine {
    data class Envelope(
        val dataStart: Int,
        val dataLen: Int,
        val samplesPerFrame: Int,
        val sampleRate: Int,
        val channels: Int,
        val rms: FloatArray
    )

    private val cancelled = AtomicBoolean(false)
    @Volatile private var activeTrack: AudioTrack? = null

    fun stop() {
        cancelled.set(true)
        try {
            activeTrack?.pause()
            activeTrack?.flush()
            activeTrack?.release()
        } catch (_: Exception) { }
        activeTrack = null
    }

    fun buildEnvelope(wav: File, frameMs: Int = 20): Envelope? {
        val bytes = wav.readBytes()
        if (bytes.size < 44) return null
        var off = 12
        var dataStart = 0
        var dataLen = 0
        var sampleRate = 16000
        var channels = 1
        while (off + 8 <= bytes.size) {
            val id = String(bytes, off, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(bytes, off + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            if (size < 0 || off + 8 + size > bytes.size) break
            when (id) {
                "fmt " -> if (size >= 16) {
                    channels = ByteBuffer.wrap(bytes, off + 10, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt().coerceAtLeast(1)
                    sampleRate = ByteBuffer.wrap(bytes, off + 12, 4).order(ByteOrder.LITTLE_ENDIAN).int.coerceIn(8000, 48000)
                }
                "data" -> {
                    dataStart = off + 8
                    dataLen = size
                    break
                }
            }
            off += 8 + size + (size % 2)
        }
        if (dataStart <= 0 || dataLen <= 0 || dataStart + dataLen > bytes.size) return null

        val samplesPerFrame = (sampleRate * frameMs / 1000).coerceAtLeast(1)
        val totalSamples = (dataLen / 2) / channels
        val pcm = ByteBuffer.wrap(bytes, dataStart, dataLen).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val frames = totalSamples / samplesPerFrame
        if (frames <= 0) return null

        val rms = FloatArray(frames) { f ->
            var sum = 0.0
            val base = f * samplesPerFrame * channels
            for (j in 0 until samplesPerFrame) {
                val s = pcm.get(base + j * channels).toDouble() / 32768.0
                sum += s * s
            }
            sqrt(sum / samplesPerFrame).toFloat()
        }
        val peak = (rms.maxOrNull() ?: 1e-4f).coerceAtLeast(1e-4f)
        for (i in rms.indices) rms[i] = (rms[i] / peak).coerceIn(0f, 1f)
        return Envelope(dataStart, dataLen, samplesPerFrame, sampleRate, channels, rms)
    }

    fun speakWithLipSync(
        context: Context,
        tts: TextToSpeech,
        text: String,
        onMouth: (Float) -> Unit,
        onState: (Boolean) -> Unit
    ) {
        stop()
        cancelled.set(false)
        val sentences = text.split(Regex("(?<=[.!?])\\s+")).map { it.trim() }.filter { it.isNotBlank() }.take(20)
        if (sentences.isEmpty()) return

        Thread({
            onState(true)
            try {
                for ((idx, sentence) in sentences.withIndex()) {
                    if (cancelled.get()) break
                    val wav = File(context.cacheDir, "shinobu_tts_$idx.wav")
                    wav.delete()
                    val latch = CountDownLatch(1)
                    var ok = false
                    val uttId = UUID.randomUUID().toString()
                    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(utteranceId: String?) {}
                        override fun onDone(utteranceId: String?) {
                            if (utteranceId == uttId) { ok = true; latch.countDown() }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(utteranceId: String?) {
                            if (utteranceId == uttId) latch.countDown()
                        }
                        override fun onError(utteranceId: String?, errorCode: Int) {
                            if (utteranceId == uttId) latch.countDown()
                        }
                    })
                    val res = tts.synthesizeToFile(sentence, null, wav, uttId)
                    if (res != TextToSpeech.SUCCESS) break
                    latch.await(12, TimeUnit.SECONDS)
                    if (!ok || cancelled.get() || !wav.exists()) {
                        wav.delete()
                        continue
                    }

                    val env = buildEnvelope(wav)
                    if (env != null && !cancelled.get()) {
                        playWavWithEnvelope(wav, env, onMouth)
                    }
                    wav.delete()
                }
            } catch (_: Exception) {
            } finally {
                onMouth(0f)
                onState(false)
            }
        }, "StudyGuard-LipSync").apply { isDaemon = true; start() }
    }

    private fun playWavWithEnvelope(wav: File, env: Envelope, onMouth: (Float) -> Unit) {
        val bytes = wav.readBytes()
        if (env.dataStart + env.dataLen > bytes.size) return
        val pcm = bytes.copyOfRange(env.dataStart, env.dataStart + env.dataLen)
        val channelMask = if (env.channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO

        val track = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(env.sampleRate)
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(pcm.size)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
        } else {
            @Suppress("DEPRECATION")
            AudioTrack(
                android.media.AudioManager.STREAM_MUSIC,
                env.sampleRate,
                channelMask,
                AudioFormat.ENCODING_PCM_16BIT,
                pcm.size,
                AudioTrack.MODE_STATIC
            )
        }

        activeTrack = track
        try {
            track.write(pcm, 0, pcm.size)
            track.play()
            val totalFramesInPcm = (pcm.size / 2) / env.channels
            while (!cancelled.get() && track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                val head = track.playbackHeadPosition
                if (head >= totalFramesInPcm) break
                val frame = (head / env.samplesPerFrame).coerceIn(0, env.rms.lastIndex)
                val curr = env.rms[frame]
                val next = env.rms.getOrElse(frame + 1) { 0f }
                // Coarticulation: blend 70% current + 30% lookahead
                onMouth(0.7f * curr + 0.3f * next)
                Thread.sleep(16L)
            }
        } finally {
            activeTrack = null
            try { track.stop() } catch (_: Exception) { }
            try { track.release() } catch (_: Exception) { }
        }
    }
}
