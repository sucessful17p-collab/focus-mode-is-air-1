package com.studyguard.focus

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.CountDownTimer
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlin.concurrent.thread

/**
 * Active Learning Loops powered by PoneglyphEngine + Ollama:
 * - MODE_SCAFFOLD: Adaptive fading (Worked -> Faded -> Problem) + self-explanation check
 * - MODE_SKETCH: 30s Sketch-it canvas saved locally as PNG + visual retrieval review
 * - MODE_LUFFY: "Teach Luffy" voice/text Feynman loop with coverage + gap scoring
 */
class ActiveLearningActivity : Activity() {
    companion object {
        const val EXTRA_MODE = "com.studyguard.focus.ACTIVE_MODE"
        const val MODE_SCAFFOLD = "scaffold"
        const val MODE_SKETCH = "sketch"
        const val MODE_LUFFY = "luffy"
    }

    enum class Scaffold { WORKED, FADED, PROBLEM }

    private fun scaffoldFor(mastery: Float): Scaffold = when {
        mastery < 0.5f -> Scaffold.WORKED
        mastery < 0.8f -> Scaffold.FADED
        else -> Scaffold.PROBLEM
    }

    private lateinit var root: LinearLayout
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var sketchTimer: CountDownTimer? = null
    private var luffyInputRef: EditText? = null
    private val voiceReq = 9201
    private val micReq = 9202

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(18, 15, 28)
        window.navigationBarColor = Color.rgb(18, 15, 28)
        tts = TextToSpeech(this) { status -> ttsReady = status == TextToSpeech.SUCCESS }
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF14111F.toInt(), 0xFF281C36.toInt(), 0xFF0E1018.toInt())
            )
        }
        setContentView(root)

        when (intent.getStringExtra(EXTRA_MODE) ?: MODE_SCAFFOLD) {
            MODE_SKETCH -> showSketchLoop()
            MODE_LUFFY -> showTeachLuffy()
            else -> showScaffoldLoop()
        }
    }

    override fun onDestroy() {
        sketchTimer?.cancel()
        tts?.stop()
        tts?.shutdown()
        super.onDestroy()
    }

    // ==================== 1. ADAPTIVE FADING SCAFFOLD ====================

    private fun showScaffoldLoop() {
        root.removeAllViews()
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(box)
        root.addView(scroll, LinearLayout.LayoutParams(-1, -1))

        val q = PoneglyphEngine.pickNextQuestion(this)
        if (q == null) {
            showEmptyPrompt(box, "Study a PDF or run Suneung Mode first so PoneglyphEngine has concepts to scaffold.")
            return
        }

        val mastery = q.optDouble("mastery", 0.35).toFloat()
        val stage = scaffoldFor(mastery)
        val stageLabel = when (stage) {
            Scaffold.WORKED -> "Worked Example (Mastery ${(mastery * 100).toInt()}% < 50%)"
            Scaffold.FADED -> "Faded Steps (Mastery ${(mastery * 100).toInt()}% · 50–79%)"
            Scaffold.PROBLEM -> "Independent Problem (Mastery ${(mastery * 100).toInt()}% ≥ 80%)"
        }

        box.addView(titleText("Adaptive Fading Scaffold"))
        box.addView(subtitleText("${q.optString("pdfName", "PDF")} p.${q.optInt("page", 1)} · $stageLabel"))

        val contentCard = TextView(this).apply {
            text = "Building 3-step scaffold…"
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = cardBg(0xFF231D2D.toInt(), 0xFF5D4B6E.toInt())
        }
        box.addView(contentCard, lpMarginBottom(12))

        val promptLabel = TextView(this).apply {
            text = when (stage) {
                Scaffold.WORKED -> "Self-explanation: Why did Step 2 work?"
                Scaffold.FADED -> "Complete the faded final step:"
                Scaffold.PROBLEM -> "Solve from memory:"
            }
            setTextColor(0xFFD9B6FF.toInt())
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(0, 0, 0, dp(6))
        }
        box.addView(promptLabel)

        val answerBox = EditText(this).apply {
            hint = "Write your reasoning or final step…"
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF9F91AD.toInt())
            minLines = 3
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardBg(0xFF2A2433.toInt(), 0xFF745F80.toInt())
        }
        box.addView(answerBox, lpMarginBottom(10))

        val feedback = TextView(this).apply {
            visibility = View.GONE
            setTextColor(0xFFC8F7C5.toInt())
            textSize = 14f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardBg(0xFF1D2C22.toInt(), 0xFF4CAF50.toInt())
        }
        box.addView(feedback, lpMarginBottom(10))

        val snippet = q.optString("snippet", "")
        val questionText = q.optString("question")
        val opts = q.optJSONArray("options")
        val correctAns = opts?.optString(q.optInt("correctIndex", 0)).orEmpty()

        // Generate 3-step ladder via Ollama if enabled, else local breakdown
        thread(name = "Scaffold-Gen") {
            val prefs = getSharedPreferences("companion", MODE_PRIVATE)
            val useOllama = prefs.getBoolean("ollama_enabled", false)
            var step1 = "Step 1: Identify the core concept from Page ${q.optInt("page", 1)}: ${snippet.take(120)}"
            var step2 = "Step 2: Apply the relationship stated in the source to isolate the key term."
            var step3 = "Step 3: Therefore the answer is \"$correctAns\"."
            if (useOllama) {
                try {
                    val raw = OllamaLocal.chat(
                        prefs.getString("ollama_base_url", "").orEmpty(),
                        prefs.getString("ollama_model", "").orEmpty(),
                        "Return ONLY 3 short lines labeled 'Step 1:', 'Step 2:', 'Step 3:' solving this question from the source.",
                        "Question: $questionText\nCorrect answer: $correctAns\nSource: $snippet",
                        numPredict = 260,
                        numCtx = 2048,
                        temperature = 0.2f
                    )
                    val lines = raw.lineSequence().map { it.trim() }.filter { it.isNotBlank() }.toList()
                    if (lines.size >= 3) {
                        step1 = lines[0]
                        step2 = lines[1]
                        step3 = lines[2]
                    }
                } catch (_: Exception) { }
            }
            val display = when (stage) {
                Scaffold.WORKED -> "$questionText\n\n$step1\n\n$step2\n\n$step3"
                Scaffold.FADED -> "$questionText\n\n$step1\n\n$step2\n\nStep 3: [ ______ — fill this in ]"
                Scaffold.PROBLEM -> "$questionText\n\n(No hints — Mastery ≥ 80%)"
            }
            runOnUiThread { contentCard.text = display }
        }

        box.addView(actionButton("Check Explanation") {
            val userAns = answerBox.text.toString().trim()
            if (userAns.split(Regex("\\s+")).size < 3) {
                Toast.makeText(this, "Write at least a short sentence.", Toast.LENGTH_SHORT).show()
                return@actionButton
            }
            val keywords = (snippet + " " + correctAns).lowercase(Locale.ROOT)
                .split(Regex("\\W+")).filter { it.length >= 4 }.distinct()
            val hits = keywords.count { userAns.lowercase(Locale.ROOT).contains(it) }
            val passed = hits >= 2 || userAns.lowercase(Locale.ROOT).contains(correctAns.lowercase(Locale.ROOT))
            PoneglyphEngine.recordOutcome(this, q, passed)
            feedback.text = if (passed) {
                "Solid reasoning! Mastery increased.\nReference: $correctAns"
            } else {
                "Review the key idea (Mastery adjusted):\n$snippet"
            }
            feedback.visibility = View.VISIBLE
        }, lpMarginBottom(8))

        box.addView(actionButton("Next Concept") { showScaffoldLoop() }, lpMarginBottom(8))
        box.addView(actionButton("Close") { finish() })
    }

    // ==================== 2. THE SKETCH LOOP ====================

    private fun showSketchLoop() {
        root.removeAllViews()
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(box)
        root.addView(scroll, LinearLayout.LayoutParams(-1, -1))

        val q = PoneglyphEngine.pickNextQuestion(this)
        val conceptTitle = q?.optString("snippet")?.take(110)?.ifBlank { null }
            ?: q?.optString("question")?.take(110)
            ?: "First Law of Thermodynamics (or your current study concept)"
        val pdfName = q?.optString("pdfName", "Study Note") ?: "Study Note"
        val page = q?.optInt("page", 1) ?: 1

        box.addView(titleText("The Sketch Loop (30s)"))
        box.addView(subtitleText("Drawing beats passive reading. Sketch: $conceptTitle ($pdfName p.$page)"))

        val timerLabel = TextView(this).apply {
            text = "30s"
            setTextColor(0xFFFFD580.toInt())
            textSize = 18f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, dp(6))
        }
        box.addView(timerLabel)

        val canvasView = SketchCanvasView(this)
        box.addView(canvasView, LinearLayout.LayoutParams(-1, dp(260)).apply { bottomMargin = dp(10) })

        sketchTimer?.cancel()
        sketchTimer = object : CountDownTimer(30_000L, 1000L) {
            override fun onTick(ms: Long) { timerLabel.text = "${ms / 1000L}s" }
            override fun onFinish() { timerLabel.text = "Time's up! Save or refine." }
        }.start()

        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(Button(this).apply {
            text = "Clear"
            isAllCaps = false
            setOnClickListener { canvasView.clear() }
        }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { rightMargin = dp(6) })
        row.addView(Button(this).apply {
            text = "Save Sketch PNG"
            isAllCaps = false
            setOnClickListener {
                val dir = File(filesDir, "sketches").apply { mkdirs() }
                val file = File(dir, "sketch_${System.currentTimeMillis()}.png")
                val bmp = canvasView.exportBitmap()
                FileOutputStream(file).use { bmp.compress(Bitmap.CompressFormat.PNG, 95, it) }
                val arr = loadSketchesArray()
                arr.put(
                    JSONObject()
                        .put("path", file.absolutePath)
                        .put("concept", conceptTitle)
                        .put("pdfName", pdfName)
                        .put("page", page)
                        .put("createdAt", System.currentTimeMillis())
                )
                getSharedPreferences("sketches", MODE_PRIVATE).edit().putString("items", arr.toString()).apply()
                Toast.makeText(this@ActiveLearningActivity, "Sketch saved locally!", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(0, dp(46), 1f))
        box.addView(row, lpMarginBottom(10))

        val savedCount = loadSketchesArray().length()
        if (savedCount > 0) {
            box.addView(actionButton("Review Saved Sketches ($savedCount)") { showSketchReview() }, lpMarginBottom(8))
        }
        box.addView(actionButton("Close") { finish() })
    }

    private fun showSketchReview() {
        val arr = loadSketchesArray()
        if (arr.length() == 0) { showSketchLoop(); return }
        var idx = arr.length() - 1

        fun render() {
            root.removeAllViews()
            val scroll = ScrollView(this).apply { isFillViewport = true }
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            scroll.addView(box)
            root.addView(scroll, LinearLayout.LayoutParams(-1, -1))

            val item = arr.optJSONObject(idx) ?: return
            box.addView(titleText("Sketch Retrieval · ${idx + 1} / ${arr.length()}"))
            box.addView(subtitleText("What concept does your drawing represent? (${item.optString("pdfName")} p.${item.optInt("page", 1)})"))

            val img = ImageView(this).apply {
                scaleType = ImageView.ScaleType.FIT_CENTER
                background = cardBg(0xFF1B1724.toInt(), 0xFF5D4B6E.toInt())
                setImageBitmap(BitmapFactory.decodeFile(item.optString("path")))
            }
            box.addView(img, LinearLayout.LayoutParams(-1, dp(240)).apply { bottomMargin = dp(10) })

            val answerView = TextView(this).apply {
                text = "Concept: ${item.optString("concept")}"
                visibility = View.GONE
                setTextColor(0xFFC8F7C5.toInt())
                textSize = 14f
                setPadding(dp(12), dp(10), dp(12), dp(10))
                background = cardBg(0xFF1D2C22.toInt(), 0xFF4CAF50.toInt())
            }
            box.addView(answerView, lpMarginBottom(10))

            box.addView(actionButton("Reveal Concept") { answerView.visibility = View.VISIBLE }, lpMarginBottom(8))
            if (idx > 0) {
                box.addView(actionButton("Previous Sketch") { idx--; render() }, lpMarginBottom(8))
            }
            box.addView(actionButton("Draw New Sketch") { showSketchLoop() }, lpMarginBottom(8))
            box.addView(actionButton("Close") { finish() })
        }
        render()
    }

    private fun loadSketchesArray(): JSONArray {
        val raw = getSharedPreferences("sketches", MODE_PRIVATE).getString("items", "[]").orEmpty()
        return try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
    }

    // ==================== 3. TEACH LUFFY (VOICE LOOP) ====================

    private fun showTeachLuffy() {
        root.removeAllViews()
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(box)
        root.addView(scroll, LinearLayout.LayoutParams(-1, -1))

        val q = PoneglyphEngine.pickNextQuestion(this)
        if (q == null) {
            showEmptyPrompt(box, "Study a PDF first so Luffy has a concept to ask you about!")
            return
        }

        val topic = q.optString("question")
        val snippet = q.optString("snippet", "")
        box.addView(titleText("Teach Luffy (Voice Feynman)"))
        box.addView(subtitleText("Explain it simply out loud — Luffy will tell you what he got and what's missing."))

        val luffyCard = TextView(this).apply {
            text = "Luffy: \"Hey! Explain this to me like I'm five:\n$topic\""
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = cardBg(0xFF231D2D.toInt(), 0xFF8C6BB1.toInt())
        }
        box.addView(luffyCard, lpMarginBottom(10))

        box.addView(actionButton("Hear Luffy Ask (TTS)") {
            if (ttsReady) tts?.speak("Hey! Explain this to me simply: $topic", TextToSpeech.QUEUE_FLUSH, null, "luffy-ask")
            else Toast.makeText(this, "TTS unavailable on this device.", Toast.LENGTH_SHORT).show()
        }, lpMarginBottom(8))

        val spokenInput = EditText(this).apply {
            hint = "Tap Speak Explanation or type your explanation…"
            setTextColor(Color.WHITE)
            setHintTextColor(0xFF9F91AD.toInt())
            minLines = 3
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardBg(0xFF2A2433.toInt(), 0xFF745F80.toInt())
        }
        luffyInputRef = spokenInput
        box.addView(spokenInput, lpMarginBottom(8))

        box.addView(actionButton("Speak Explanation (Mic)") { startLuffyVoice() }, lpMarginBottom(8))

        val feedback = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.WHITE)
            textSize = 14f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardBg(0xFF1D2433.toInt(), 0xFF6B8CB8.toInt())
        }
        box.addView(feedback, lpMarginBottom(10))

        box.addView(actionButton("Check What Luffy Understood") {
            val exp = spokenInput.text.toString().trim()
            if (exp.split(Regex("\\s+")).size < 4) {
                Toast.makeText(this, "Speak or type a short explanation first.", Toast.LENGTH_SHORT).show()
                return@actionButton
            }
            feedback.visibility = View.VISIBLE
            feedback.text = "Luffy is thinking…"
            thread(name = "Teach-Luffy") {
                val prefs = getSharedPreferences("companion", MODE_PRIVATE)
                val useOllama = prefs.getBoolean("ollama_enabled", false)
                var reply: String? = null
                if (useOllama) {
                    try {
                        reply = OllamaLocal.chat(
                            prefs.getString("ollama_base_url", "").orEmpty(),
                            prefs.getString("ollama_model", "").orEmpty(),
                            "You are Luffy listening to a student explain a concept. Compare their explanation to the source. " +
                                "Give a coverage % (0-100%) and 1-2 short bullet points on what they missed. If <60%, say 'Luffy didn't get it — try simpler!'",
                            "Question: $topic\nSource truth: $snippet\nStudent explanation: $exp",
                            numPredict = 220,
                            numCtx = 2048,
                            temperature = 0.3f
                        )
                    } catch (_: Exception) { }
                }
                val keywords = snippet.lowercase(Locale.ROOT).split(Regex("\\W+"))
                    .filter { it.length >= 5 }.distinct().take(8)
                val matched = keywords.count { exp.lowercase(Locale.ROOT).contains(it) }
                val pct = if (keywords.isEmpty()) 70 else ((matched * 100) / keywords.size).coerceIn(10, 100)
                val missing = keywords.filter { !exp.lowercase(Locale.ROOT).contains(it) }.take(3)
                val finalReply = reply ?: if (pct >= 60) {
                    "Luffy got it! (Coverage ~$pct%)\nSource check: ${snippet.take(180)}"
                } else {
                    "Luffy didn't get it — try simpler! (Coverage ~$pct%)\nYou missed: ${missing.joinToString(", ")}"
                }
                PoneglyphEngine.recordOutcome(this, q, pct >= 60)
                runOnUiThread {
                    feedback.text = finalReply
                    if (ttsReady) tts?.speak(finalReply.take(300), TextToSpeech.QUEUE_FLUSH, null, "luffy-reply")
                }
            }
        }, lpMarginBottom(8))

        box.addView(actionButton("Next Topic") { showTeachLuffy() }, lpMarginBottom(8))
        box.addView(actionButton("Close") { finish() })
    }

    private fun startLuffyVoice() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), micReq)
            return
        }
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Explain it simply to Luffy")
            }
            startActivityForResult(intent, voiceReq)
        } catch (_: Exception) {
            Toast.makeText(this, "Speech recognition unavailable — type instead.", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Uses system speech recognizer result API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == voiceReq && resultCode == RESULT_OK) {
            val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
            if (spoken.isNotBlank()) luffyInputRef?.setText(spoken)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == micReq && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            startLuffyVoice()
        }
    }

    // ==================== HELPERS & CANVAS ====================

    private class SketchCanvasView(context: Context) : View(context) {
        private val path = Path()
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 7f
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        init {
            setBackgroundColor(0xFF1A1526.toInt())
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.action) {
                MotionEvent.ACTION_DOWN -> { path.moveTo(event.x, event.y); invalidate() }
                MotionEvent.ACTION_MOVE -> { path.lineTo(event.x, event.y); invalidate() }
            }
            return true
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawPath(path, paint)
        }

        fun clear() {
            path.reset()
            invalidate()
        }

        fun exportBitmap(): Bitmap {
            val bmp = Bitmap.createBitmap(width.coerceAtLeast(1), height.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            draw(c)
            return bmp
        }
    }

    private fun showEmptyPrompt(box: LinearLayout, msg: String) {
        box.addView(TextView(this).apply {
            text = msg
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(0, 0, 0, dp(16))
        })
        box.addView(actionButton("Close") { finish() })
    }

    private fun titleText(t: String) = TextView(this).apply {
        text = t; setTextColor(Color.WHITE); textSize = 22f; typeface = Typeface.DEFAULT_BOLD
    }

    private fun subtitleText(t: String) = TextView(this).apply {
        text = t; setTextColor(0xFFD0C3DA.toInt()); textSize = 13f; setPadding(0, dp(4), 0, dp(10))
    }

    private fun actionButton(title: String, onClick: () -> Unit) = Button(this).apply {
        text = title; isAllCaps = false; setTextColor(Color.WHITE)
        background = cardBg(0xFF47305F.toInt(), 0xFFA27CC9.toInt())
        setPadding(dp(14), dp(12), dp(14), dp(12))
        setOnClickListener { onClick() }
    }

    private fun cardBg(fill: Int, stroke: Int) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(12).toFloat(); setStroke(dp(1), stroke)
    }

    private fun lpMarginBottom(dpBottom: Int) =
        LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(dpBottom) }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()
}
