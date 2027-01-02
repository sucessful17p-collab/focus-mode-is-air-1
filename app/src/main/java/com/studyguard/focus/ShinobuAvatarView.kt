package com.studyguard.focus

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import kotlin.math.abs
import kotlin.random.Random

/**
 * Layered sprite avatar for Shinobu:
 * base -> mouth (small/med/wide) -> eyes (open/closed blink),
 * with attack/release smoothing, micro-jitter, breathing, and talking bob.
 */
class ShinobuAvatarView(
    context: Context,
    private val scaleType: ImageView.ScaleType = ImageView.ScaleType.FIT_CENTER
) : FrameLayout(context) {
    private val baseView = ImageView(context).apply { this.scaleType = this@ShinobuAvatarView.scaleType }
    private val mouthView = ImageView(context).apply { this.scaleType = this@ShinobuAvatarView.scaleType; visibility = View.GONE }
    private val eyesView = ImageView(context).apply { this.scaleType = this@ShinobuAvatarView.scaleType }

    private val mouthSmall: Bitmap? = loadAsset("shinobu_mouth_small.png")
    private val mouthMed: Bitmap? = loadAsset("shinobu_mouth_med.png")
    private val mouthWide: Bitmap? = loadAsset("shinobu_mouth_wide.png")
    private val eyesOpen: Bitmap? = loadAsset("shinobu_eyes_open.png")
    private val eyesClosed: Bitmap? = loadAsset("shinobu_eyes_closed.png")

    private val handler = Handler(Looper.getMainLooper())
    private var targetMouth = 0f
    private var smoothMouth = 0f
    private var talking = false
    private var blinking = false
    private var phase = 0f
    private var attached = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (!attached) return
            // Attack/release asymmetry: open fast (~30ms), close slower (~70ms)
            val rate = if (targetMouth > smoothMouth) 0.45f else 0.22f
            smoothMouth += (targetMouth - smoothMouth) * rate
            if (abs(targetMouth - smoothMouth) < 0.008f) smoothMouth = targetMouth
            val display = if (talking && smoothMouth > 0.1f) {
                (smoothMouth + (Random.nextFloat() - 0.5f) * 0.06f).coerceIn(0f, 1f)
            } else smoothMouth

            when {
                display < 0.12f -> mouthView.visibility = View.GONE
                display < 0.35f -> {
                    mouthSmall?.let { mouthView.setImageBitmap(it); mouthView.visibility = View.VISIBLE }
                }
                display < 0.65f -> {
                    mouthMed?.let { mouthView.setImageBitmap(it); mouthView.visibility = View.VISIBLE }
                }
                else -> {
                    mouthWide?.let { mouthView.setImageBitmap(it); mouthView.visibility = View.VISIBLE }
                }
            }

            // Gentle breathing + talking head bob
            phase += 0.05f
            val breathe = 1f + kotlin.math.sin(phase.toDouble()).toFloat() * 0.015f
            scaleX = breathe
            scaleY = breathe
            translationY = if (talking) kotlin.math.sin((phase * 1.7f).toDouble()).toFloat() * 4f else 0f

            handler.postDelayed(this, 16L)
        }
    }

    private val blinkRunnable = object : Runnable {
        override fun run() {
            if (!attached) return
            blinking = true
            eyesClosed?.let { eyesView.setImageBitmap(it) }
            handler.postDelayed({
                if (!attached) return@postDelayed
                blinking = false
                eyesOpen?.let { eyesView.setImageBitmap(it) }
                handler.postDelayed(this, Random.nextLong(2200L, 5200L))
            }, 95L)
        }
    }

    init {
        val baseBmp = loadAsset("shinobu_base.png") ?: loadAsset("companion_shinobu.png")
        baseBmp?.let { baseView.setImageBitmap(it) }
        eyesOpen?.let { eyesView.setImageBitmap(it) }

        addView(baseView, LayoutParams(-1, -1))
        addView(mouthView, LayoutParams(-1, -1))
        addView(eyesView, LayoutParams(-1, -1))
    }

    fun setMouthOpenness(value: Float) {
        targetMouth = value.coerceIn(0f, 1f)
    }

    fun setTalking(isTalking: Boolean) {
        talking = isTalking
        if (!isTalking) targetMouth = 0f
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        attached = true
        handler.removeCallbacks(tickRunnable)
        handler.removeCallbacks(blinkRunnable)
        handler.post(tickRunnable)
        handler.postDelayed(blinkRunnable, Random.nextLong(1800L, 4200L))
    }

    override fun onDetachedFromWindow() {
        attached = false
        handler.removeCallbacksAndMessages(null)
        super.onDetachedFromWindow()
    }

    private fun loadAsset(name: String): Bitmap? = try {
        context.assets.open(name).use { BitmapFactory.decodeStream(it) }
    } catch (_: Exception) {
        null
    }
}
