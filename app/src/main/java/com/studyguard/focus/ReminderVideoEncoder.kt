package com.studyguard.focus

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sin
import kotlin.math.cos

/** Renders a portrait motion clip from a still image using the device's AVC encoder. */
object ReminderVideoEncoder {
    private const val W = 480
    private const val H = 848
    private const val FPS = 20

    fun generate(image: Bitmap, name: String, message: String, seconds: Int, motion: Int, accent: Int, output: File, cancelled: AtomicBoolean, progress: (Int) -> Unit) {
        val color = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
        val codecInfo = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
            info.isEncoder && info.supportedTypes.any { it.equals("video/avc", true) } &&
                try { info.getCapabilitiesForType("video/avc").colorFormats.contains(color) } catch (_: Exception) { false }
        } ?: error("This phone has no compatible video encoder.")
        val codec = MediaCodec.createByCodecName(codecInfo.name)
        var muxer: MediaMuxer? = null
        var started = false
        val frame = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
        val pixels = IntArray(W * H)
        val canvas = Canvas(frame)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.WHITE; textSize = 27f; typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL) }
        val layout = StaticLayout.Builder.obtain(message, 0, message.length, textPaint, W - 64)
            .setAlignment(Layout.Alignment.ALIGN_CENTER).setMaxLines(5).setEllipsize(TextUtils.TruncateAt.END).build()
        val shade = Paint().apply { shader = LinearGradient(0f, H * .34f, 0f, H.toFloat(), intArrayOf(0x00000000, 0xDD10131B.toInt(), 0xFF10131B.toInt()), floatArrayOf(0f, .72f, 1f), Shader.TileMode.CLAMP) }
        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = Color.WHITE; textSize = 23f; typeface = Typeface.DEFAULT_BOLD; textAlign = Paint.Align.CENTER; setShadowLayer(5f, 0f, 2f, Color.BLACK) }
        val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = accent }
        val fade = Paint()
        val info = MediaCodec.BufferInfo()
        var track = -1
        var muxStarted = false
        var eos = false
        fun drain(wait: Boolean) {
            while (true) {
                val index = codec.dequeueOutputBuffer(info, if (wait) 10_000 else 0)
                when {
                    index == MediaCodec.INFO_TRY_AGAIN_LATER -> return
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        check(!muxStarted) { "Video format changed twice." }
                        track = muxer!!.addTrack(codec.outputFormat); muxer!!.start(); muxStarted = true
                    }
                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index)
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) info.size = 0
                        if (info.size > 0 && buffer != null && muxStarted) {
                            buffer.position(info.offset); buffer.limit(info.offset + info.size)
                            muxer!!.writeSampleData(track, buffer, info)
                        }
                        eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        codec.releaseOutputBuffer(index, false)
                        if (eos) return
                    }
                }
            }
        }
        try {
            val format = MediaFormat.createVideoFormat("video/avc", W, H).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, color)
                setInteger(MediaFormat.KEY_BIT_RATE, 1_500_000)
                setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            codec.start(); started = true
            muxer = MediaMuxer(output.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val count = seconds.coerceIn(4, 20) * FPS
            var frameIndex = 0
            var lastProgress = System.currentTimeMillis()
            while (frameIndex <= count) {
                check(!cancelled.get()) { "Generation cancelled." }
                val input = codec.dequeueInputBuffer(10_000)
                if (input < 0) {
                    drain(false)
                    check(System.currentTimeMillis() - lastProgress < 30_000) { "Video encoder stopped responding." }
                    continue
                }
                lastProgress = System.currentTimeMillis()
                if (frameIndex == count) {
                    codec.queueInputBuffer(input, 0, 0, frameIndex * 1_000_000L / FPS, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    frameIndex++; break
                }
                val phase = frameIndex.toFloat() / count
                val eased = (1f - cos(phase * Math.PI).toFloat()) / 2f
                val strength = when (motion) { 0 -> .06f; 2 -> .24f; else -> .14f }
                val scale = maxOf(W.toFloat() / image.width, H.toFloat() / image.height) * (1.06f + strength * eased)
                val width = image.width * scale; val height = image.height * scale
                val pan = when (motion) { 0 -> 3f; 2 -> 15f; else -> 8f }
                val left = (W - width) / 2 + (sin(phase * Math.PI * 2).toFloat() * pan).coerceIn(-(width - W) / 2, (width - W) / 2)
                val top = (H - height) / 2
                canvas.drawColor(Color.BLACK)
                canvas.drawBitmap(image, null, RectF(left, top, left + width, top + height), paint)
                canvas.drawRect(0f, H * .34f, W.toFloat(), H.toFloat(), shade)
                canvas.drawText(name, W / 2f, 44f, titlePaint)
                canvas.drawRoundRect(RectF(W * .35f, 57f, W * .65f, 61f), 2f, 2f, accentPaint)
                // Reveal captions across each line as the clip plays.
                val reveal = ((phase - .10f) / .72f).coerceIn(0f, 1f)
                val end = (message.length * reveal).toInt().coerceIn(0, message.length)
                canvas.save(); canvas.translate(32f, H * .55f)
                textPaint.alpha = 155; layout.draw(canvas); textPaint.alpha = 255
                for (line in 0 until layout.lineCount) {
                    val start = layout.getLineStart(line); val lineEnd = layout.getLineEnd(line)
                    if (end <= start) break
                    val leftEdge = layout.getLineLeft(line); val rightEdge = layout.getLineRight(line)
                    val boundary = if (end >= lineEnd) {
                        if (layout.getParagraphDirection(line) < 0) leftEdge else rightEdge
                    } else layout.getPrimaryHorizontal(end).coerceIn(leftEdge, rightEdge)
                    canvas.save()
                    if (layout.getParagraphDirection(line) < 0) canvas.clipRect(boundary, layout.getLineTop(line).toFloat(), rightEdge, layout.getLineBottom(line).toFloat())
                    else canvas.clipRect(leftEdge, layout.getLineTop(line).toFloat(), boundary, layout.getLineBottom(line).toFloat())
                    layout.draw(canvas); canvas.restore()
                }
                canvas.restore()
                val barY = H * .89f
                accentPaint.alpha = 90; canvas.drawRoundRect(RectF(48f, barY, W - 48f, barY + 4f), 2f, 2f, accentPaint)
                accentPaint.alpha = 255; canvas.drawRoundRect(RectF(48f, barY, 48f + (W - 96f) * phase, barY + 4f), 2f, 2f, accentPaint)
                val edge = minOf(phase / .07f, (1f - phase) / .07f, 1f).coerceIn(0f, 1f)
                fade.color = Color.argb(((1f - edge) * 110).toInt(), 16, 19, 27)
                canvas.drawRect(0f, 0f, W.toFloat(), H.toFloat(), fade)
                frame.getPixels(pixels, 0, W, 0, 0, W, H)
                val inputImage = codec.getInputImage(input) ?: error("The video encoder cannot accept image frames.")
                fillYuv(inputImage, pixels)
                codec.queueInputBuffer(input, 0, W * H * 3 / 2, frameIndex * 1_000_000L / FPS, 0)
                frameIndex++; progress(frameIndex * 100 / count)
                drain(false)
            }
            val deadline = System.currentTimeMillis() + 30_000
            while (!eos && System.currentTimeMillis() < deadline) { check(!cancelled.get()); drain(true) }
            check(eos && muxStarted) { "The video encoder did not finish." }
        } finally {
            if (started) try { codec.stop() } catch (_: Exception) { }
            codec.release()
            if (muxStarted) try { muxer?.stop() } catch (_: Exception) { }
            muxer?.release(); frame.recycle()
        }
    }

    private fun fillYuv(image: Image, pixels: IntArray) {
        val planes = image.planes
        val y = planes[0].buffer; val u = planes[1].buffer; val v = planes[2].buffer
        val yBase = y.position(); val uBase = u.position(); val vBase = v.position()
        val ys = planes[0].rowStride; val us = planes[1].rowStride; val vs = planes[2].rowStride
        val yp = planes[0].pixelStride; val up = planes[1].pixelStride; val vp = planes[2].pixelStride
        for (row in 0 until H step 2) for (col in 0 until W step 2) {
            var rs = 0; var gs = 0; var bs = 0
            for (dy in 0..1) for (dx in 0..1) {
                val p = pixels[(row + dy) * W + col + dx]
                val r = p shr 16 and 255; val g = p shr 8 and 255; val b = p and 255
                val lum = ((66 * r + 129 * g + 25 * b + 128 shr 8) + 16).coerceIn(0, 255)
                y.put(yBase + (row + dy) * ys + (col + dx) * yp, lum.toByte())
                rs += r; gs += g; bs += b
            }
            val r = rs / 4; val g = gs / 4; val b = bs / 4
            val cb = ((-38 * r - 74 * g + 112 * b + 128 shr 8) + 128).coerceIn(0, 255)
            val cr = ((112 * r - 94 * g - 18 * b + 128 shr 8) + 128).coerceIn(0, 255)
            u.put(uBase + row / 2 * us + col / 2 * up, cb.toByte())
            v.put(vBase + row / 2 * vs + col / 2 * vp, cr.toByte())
        }
    }
}
