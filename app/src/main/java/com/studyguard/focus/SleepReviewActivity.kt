package com.studyguard.focus

import android.app.Activity
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.RingtoneManager
import android.os.Bundle
import android.os.CountDownTimer
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Sleep-consolidation loop & Power Nap timer:
 * - "bedtime": 3-min, 3-question review of today's weakest concepts before sleep.
 * - "morning": 3-question wake recall (same concepts/PDFs, different items) to lock in consolidation.
 * - "nap": 10-min reset timer with sleep-inertia warning (>20 min).
 */
class SleepReviewActivity : Activity() {
    companion object {
        const val EXTRA_MODE = "com.studyguard.focus.SLEEP_MODE"
        const val MODE_BEDTIME = "bedtime"
        const val MODE_MORNING = "morning"
        const val MODE_NAP = "nap"
    }

    private lateinit var root: LinearLayout
    private var timer: CountDownTimer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(16, 15, 28)
        window.navigationBarColor = Color.rgb(16, 15, 28)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF121120.toInt(), 0xFF231D38.toInt(), 0xFF0E1018.toInt())
            )
        }
        setContentView(root)

        when (intent.getStringExtra(EXTRA_MODE) ?: MODE_BEDTIME) {
            MODE_MORNING -> startReviewSession(isMorning = true)
            MODE_NAP -> startNapTimer()
            else -> startReviewSession(isMorning = false)
        }
    }

    override fun onDestroy() {
        timer?.cancel()
        super.onDestroy()
    }

    private fun startNapTimer() {
        root.removeAllViews()
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        scroll.addView(box)
        root.addView(scroll, LinearLayout.LayoutParams(-1, -1))

        box.addView(TextView(this).apply {
            text = "10-Min Power Nap"
            setTextColor(Color.WHITE)
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
        })
        box.addView(TextView(this).apply {
            text = "Short 10-minute reset between study blocks boosts alertness.\nWarning: Napping longer than 20 minutes causes sleep inertia."
            setTextColor(0xFFFFD580.toInt())
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardBg(0xFF2C2318.toInt(), 0xFFB8860B.toInt())
        }, lpMarginBottom(18))

        val clock = TextView(this).apply {
            text = "10:00"
            setTextColor(Color.WHITE)
            textSize = 48f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, dp(24), 0, dp(24))
        }
        box.addView(clock)

        val status = TextView(this).apply {
            text = "Put your phone down and close your eyes."
            setTextColor(0xFFD0C3DA.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(20))
        }
        box.addView(status)

        timer?.cancel()
        timer = object : CountDownTimer(10 * 60_000L, 1000L) {
            override fun onTick(ms: Long) {
                val secs = ms / 1000L
                clock.text = String.format(Locale.US, "%02d:%02d", secs / 60L, secs % 60L)
            }

            override fun onFinish() {
                clock.text = "00:00"
                status.text = "Nap complete! Ready for your next focus block."
                try {
                    val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                    RingtoneManager.getRingtone(applicationContext, uri)?.play()
                } catch (_: Exception) { }
            }
        }.start()

        box.addView(actionButton("End Nap Early") { finish() })
    }

    private fun startReviewSession(isMorning: Boolean) {
        val sleepPrefs = getSharedPreferences("sleep_loop", MODE_PRIVATE)
        val excludeIds = if (isMorning) {
            sleepPrefs.getString("bedtime_ids", "").orEmpty().split(',').filter { it.isNotBlank() }.toSet()
        } else emptySet()
        val preferPdfs = if (isMorning) {
            sleepPrefs.getString("bedtime_pdfs", "").orEmpty().split('|').filter { it.isNotBlank() }.toSet()
        } else emptySet()

        val items = PoneglyphEngine.pickWeakestQuestions(
            this,
            count = 3,
            excludeIds = excludeIds,
            preferPdfs = preferPdfs
        )
        if (items.isEmpty()) {
            root.removeAllViews()
            root.addView(TextView(this).apply {
                text = "No PDF questions tracked yet. Study a PDF or run Suneung Mode first!"
                setTextColor(Color.WHITE)
                textSize = 16f
                setPadding(0, 0, 0, dp(16))
            })
            root.addView(actionButton("Close") { finish() })
            return
        }

        var idx = 0
        var correctCount = 0
        val seenIds = ArrayList<String>()
        val seenPdfs = ArrayList<String>()

        fun renderStep() {
            root.removeAllViews()
            val scroll = ScrollView(this).apply { isFillViewport = true }
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            scroll.addView(box)
            root.addView(scroll, LinearLayout.LayoutParams(-1, -1))

            if (idx >= items.size) {
                if (!isMorning) {
                    sleepPrefs.edit()
                        .putBoolean("morning_pending", true)
                        .putLong("bedtime_done_at", System.currentTimeMillis())
                        .putString("bedtime_ids", seenIds.joinToString(","))
                        .putString("bedtime_pdfs", seenPdfs.distinct().joinToString("|"))
                        .apply()
                    box.addView(TextView(this).apply {
                        text = "Bedtime Review Complete ($correctCount / ${items.size})"
                        setTextColor(Color.WHITE)
                        textSize = 22f
                        typeface = Typeface.DEFAULT_BOLD
                    })
                    box.addView(TextView(this).apply {
                        text = "Put your phone down and sleep now. Morning Recall will test 3 fresh items from these concepts when you wake up to lock in consolidation."
                        setTextColor(0xFFC8F7C5.toInt())
                        textSize = 15f
                        setPadding(dp(12), dp(12), dp(12), dp(12))
                        background = cardBg(0xFF1D2C22.toInt(), 0xFF4CAF50.toInt())
                    }, lpMarginBottom(16))
                } else {
                    sleepPrefs.edit().putBoolean("morning_pending", false).apply()
                    box.addView(TextView(this).apply {
                        text = "Morning Recall Complete ($correctCount / ${items.size})"
                        setTextColor(Color.WHITE)
                        textSize = 22f
                        typeface = Typeface.DEFAULT_BOLD
                    })
                    box.addView(TextView(this).apply {
                        text = "Overnight consolidation locked in! PoneglyphEngine updated your half-life intervals."
                        setTextColor(0xFFEBD9FF.toInt())
                        textSize = 15f
                        setPadding(dp(12), dp(12), dp(12), dp(12))
                        background = cardBg(0xFF241E2E.toInt(), 0xFF7B6B8D.toInt())
                    }, lpMarginBottom(16))
                }
                box.addView(actionButton("Done") { finish() })
                return
            }

            val q = items[idx]
            seenIds.add(q.optString("id"))
            seenPdfs.add(q.optString("pdfName", "PDF"))
            val recallPct = (PoneglyphEngine.recallProbability(q) * 100.0).toInt().coerceIn(1, 100)

            box.addView(TextView(this).apply {
                text = if (isMorning) "Morning Recall · ${idx + 1} / ${items.size}"
                else "Bedtime Review · ${idx + 1} / ${items.size}"
                setTextColor(Color.WHITE)
                textSize = 21f
                typeface = Typeface.DEFAULT_BOLD
            })
            box.addView(TextView(this).apply {
                text = "${q.optString("pdfName", "PDF")} · Page ${q.optInt("page", 1)} · Recall $recallPct%"
                setTextColor(0xFFB8A9C6.toInt())
                textSize = 12f
                setPadding(0, dp(4), 0, dp(10))
            })
            box.addView(TextView(this).apply {
                text = q.optString("question")
                setTextColor(Color.WHITE)
                textSize = 16f
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = cardBg(0xFF231D2D.toInt(), 0xFF5D4B6E.toInt())
            }, lpMarginBottom(12))

            val opts = q.optJSONArray("options") ?: JSONArray()
            val correctIdx = q.optInt("correctIndex", 0)
            val letters = listOf("A", "B", "C", "D")
            for (i in 0 until minOf(4, opts.length())) {
                box.addView(Button(this).apply {
                    text = "${letters[i]}. ${opts.optString(i)}"
                    isAllCaps = false
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    setPadding(dp(14), dp(10), dp(14), dp(10))
                    background = cardBg(0xFF282233.toInt(), 0xFF5D4B6E.toInt())
                    setOnClickListener {
                        val isCorrect = i == correctIdx
                        if (isCorrect) correctCount++
                        PoneglyphEngine.recordOutcome(this@SleepReviewActivity, q, isCorrect)
                        Toast.makeText(
                            this@SleepReviewActivity,
                            if (isCorrect) "Correct!" else "Correct was: ${letters[correctIdx]}",
                            Toast.LENGTH_SHORT
                        ).show()
                        idx++
                        renderStep()
                    }
                }, lpMarginBottom(8))
            }
            box.addView(actionButton("Close") { finish() })
        }

        renderStep()
    }

    private fun actionButton(title: String, onClick: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = cardBg(0xFF47305F.toInt(), 0xFFA27CC9.toInt())
        setPadding(dp(14), dp(12), dp(14), dp(12))
        setOnClickListener { onClick() }
    }

    private fun cardBg(fill: Int, stroke: Int) = GradientDrawable().apply {
        setColor(fill)
        cornerRadius = dp(12).toFloat()
        setStroke(dp(1), stroke)
    }

    private fun lpMarginBottom(dpBottom: Int) =
        LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(dpBottom) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
