package com.studyguard.focus

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.CountDownTimer
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject

/**
 * Poneglyph Gate: Quiz-gated YouTube unlock with a 5-second one-sec pause.
 * Correct -> 5-minute YouTube pass.
 * Wrong -> shows source PDF page snippet + "Read 2 minutes" (no pass).
 * 3rd fail -> Zoro warning + GLOBAL_ACTION_HOME.
 */
class PoneglyphGateActivity : Activity() {
    companion object {
        const val ACTION_GATE_HOME = "com.studyguard.focus.PONEGLYPH_GATE_HOME"
    }

    private lateinit var root: LinearLayout
    private var pauseTimer: CountDownTimer? = null
    private var pauseFinished = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(18, 14, 26)
        window.navigationBarColor = Color.rgb(18, 14, 26)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF14101D.toInt(), 0xFF2B1C3A.toInt(), 0xFF0E1018.toInt())
            )
        }
        setContentView(root)
        renderGate()
    }

    override fun onBackPressed() {
        goHomeAndFinish()
    }

    override fun onDestroy() {
        pauseTimer?.cancel()
        super.onDestroy()
    }

    private fun renderGate() {
        root.removeAllViews()
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(box)
        root.addView(scroll, LinearLayout.LayoutParams(-1, -1))

        val gatePrefs = getSharedPreferences("poneglyph_gate", MODE_PRIVATE)
        val failStreak = gatePrefs.getInt("fail_streak", 0)

        box.addView(TextView(this).apply {
            text = "Poneglyph Gate"
            setTextColor(Color.WHITE)
            textSize = 23f
            typeface = Typeface.DEFAULT_BOLD
        })
        box.addView(TextView(this).apply {
            text = if (failStreak > 0) "Earn a 5-minute YouTube pass · Streak fails: $failStreak / 3"
            else "Answer 1 question from your own study material to unlock a 5-minute YouTube pass."
            setTextColor(if (failStreak >= 2) 0xFFFF8A80.toInt() else 0xFFD9C6EC.toInt())
            textSize = 13f
            setPadding(0, dp(4), 0, dp(12))
        })

        // one-sec 5-second pause + intention check
        val pauseBanner = TextView(this).apply {
            text = "Take a breath (5s) · Why are you opening YouTube?"
            setTextColor(0xFFEBD9FF.toInt())
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardBg(0xFF231B2E.toInt(), 0xFF7B5EA0.toInt())
        }
        box.addView(pauseBanner, lpMarginBottom(10))

        val qObj = pickGateQuestion()
        if (qObj == null) {
            box.addView(TextView(this).apply {
                text = "No PDF questions cached yet. Study a PDF in StudyGuard (or run Suneung Mode) first so the Poneglyph Gate has questions from your material."
                setTextColor(Color.WHITE)
                textSize = 15f
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = cardBg(0xFF251E30.toInt(), 0xFF5D4B6E.toInt())
            }, lpMarginBottom(12))
            box.addView(actionButton("Open StudyGuard to Study a PDF") { openStudyGuard() }, lpMarginBottom(8))
            box.addView(actionButton("Close & Go Home") { goHomeAndFinish() })
            return
        }

        val pdfName = qObj.optString("pdfName", "Your PDF")
        val page = qObj.optInt("page", 1)
        val prompt = qObj.optString("question")
        val optsArr = qObj.optJSONArray("options") ?: JSONArray()
        val correctIdx = qObj.optInt("correctIndex", 0)
        val snippet = qObj.optString("snippet", qObj.optString("explanation", ""))

        box.addView(TextView(this).apply {
            text = "Source: $pdfName · Page $page"
            setTextColor(0xFFB8A9C6.toInt())
            textSize = 12f
            setPadding(0, 0, 0, dp(6))
        })
        box.addView(TextView(this).apply {
            text = prompt
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = cardBg(0xFF231D2D.toInt(), 0xFF5D4B6E.toInt())
        }, lpMarginBottom(12))

        val optionButtons = ArrayList<Button>()
        val feedbackBox = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardBg(0xFF331D24.toInt(), 0xFFD32F2F.toInt())
        }
        val readBtn = actionButton("Read 2 minutes in StudyGuard") {
            gatePrefs.edit().putInt("fail_streak", 0).apply()
            openStudyGuard()
        }.apply { visibility = View.GONE }

        val letters = listOf("A", "B", "C", "D")
        for (i in 0 until minOf(4, optsArr.length())) {
            val btn = Button(this).apply {
                text = "${letters[i]}. ${optsArr.optString(i)}"
                isAllCaps = false
                isEnabled = false
                alpha = 0.55f
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                textSize = 14f
                setTextColor(Color.WHITE)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                background = cardBg(0xFF282233.toInt(), 0xFF5D4B6E.toInt())
                setOnClickListener {
                    if (!pauseFinished) return@setOnClickListener
                    optionButtons.forEach { it.isEnabled = false }
                    if (i == correctIdx) {
                        val passUntil = System.currentTimeMillis() + 5 * 60_000L
                        gatePrefs.edit()
                            .putLong("pass_until", passUntil)
                            .putInt("fail_streak", 0)
                            .apply()
                        Toast.makeText(this@PoneglyphGateActivity, "Correct! 5-minute YouTube pass unlocked.", Toast.LENGTH_LONG).show()
                        finish()
                    } else {
                        val nextFails = gatePrefs.getInt("fail_streak", 0) + 1
                        if (nextFails >= 3) {
                            gatePrefs.edit().putInt("fail_streak", 0).apply()
                            Toast.makeText(this@PoneglyphGateActivity, "Zoro: 3rd miss! Back to Home.", Toast.LENGTH_LONG).show()
                            goHomeAndFinish()
                        } else {
                            gatePrefs.edit().putInt("fail_streak", nextFails).apply()
                            feedbackBox.text = "Not quite (${nextFails}/3).\nCorrect: ${letters[correctIdx]}. ${optsArr.optString(correctIdx)}\n\nSource Page $page:\n${snippet.take(280)}"
                            feedbackBox.visibility = View.VISIBLE
                            readBtn.visibility = View.VISIBLE
                        }
                    }
                }
            }
            optionButtons.add(btn)
            box.addView(btn, lpMarginBottom(8))
        }

        box.addView(feedbackBox, lpMarginBottom(10))
        box.addView(readBtn, lpMarginBottom(10))
        box.addView(actionButton("Read instead · Return to StudyGuard") { openStudyGuard() })

        pauseTimer?.cancel()
        pauseTimer = object : CountDownTimer(5_000L, 1_000L) {
            override fun onTick(ms: Long) {
                val sec = (ms / 1000L) + 1L
                pauseBanner.text = "Pause (${sec}s) · What are you opening YouTube for?"
            }

            override fun onFinish() {
                pauseFinished = true
                pauseBanner.text = "Ready — answer below to unlock 5 min (or tap Read instead)."
                optionButtons.forEach {
                    it.isEnabled = true
                    it.alpha = 1f
                }
            }
        }.start()
    }

    private fun pickGateQuestion(): JSONObject? {
        // 1. Prefer due mistakes from Error Notebook if any exist
        val suneungRaw = getSharedPreferences("suneung", MODE_PRIVATE).getString("error_notebook", "[]").orEmpty()
        try {
            val errArr = JSONArray(suneungRaw)
            val now = System.currentTimeMillis()
            val due = (0 until errArr.length()).mapNotNull { errArr.optJSONObject(it) }
                .filter { it.optLong("nextReviewAt", 0L) <= now && (it.optJSONArray("options")?.length() ?: 0) >= 4 }
            if (due.isNotEmpty()) return due.random()
        } catch (_: Exception) { }

        // 2. Otherwise pick from last studied PDF question pool
        val poolRaw = getSharedPreferences("poneglyph_gate", MODE_PRIVATE).getString("pool", "[]").orEmpty()
        return try {
            val arr = JSONArray(poolRaw)
            val list = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                .filter { (it.optJSONArray("options")?.length() ?: 0) >= 4 }
            if (list.isEmpty()) null else list.random()
        } catch (_: Exception) {
            null
        }
    }

    private fun openStudyGuard() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        )
        finish()
    }

    private fun goHomeAndFinish() {
        sendBroadcast(Intent(ACTION_GATE_HOME).setPackage(packageName))
        finish()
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
