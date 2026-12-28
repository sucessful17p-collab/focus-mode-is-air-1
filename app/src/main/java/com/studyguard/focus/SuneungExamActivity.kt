package com.studyguard.focus

import android.app.Activity
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CountDownTimer
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Suneung Mode: Full-dress Exam-Day Simulator.
 * PDF -> Ollama/local MCQ generator -> DND + Screen Pinning + OMR Sheet -> Error Notebook + SM-2 Spaced Repetition.
 */
class SuneungExamActivity : Activity() {
    data class ExamQuestion(
        val id: String,
        val section: String,
        val page: Int,
        val prompt: String,
        val options: List<String>,
        val correctIndex: Int,
        val explanation: String
    )

    private lateinit var root: LinearLayout
    private var selectedPdfUri: Uri? = null
    private var selectedPdfName = ""
    private var selectedDurationMinutes = 60
    private var selectedQuestionTarget = 15

    private var examActive = false
    private var timer: CountDownTimer? = null
    private var prevInterruptionFilter: Int? = null
    private var dndApplied = false

    private val questions = ArrayList<ExamQuestion>()
    private var chosenAnswers = IntArray(0)
    private var markedReview = BooleanArray(0)
    private var questionSeconds = LongArray(0)
    private var currentIndex = 0
    private var questionEnteredAtMs = 0L
    private var examStartedAtMs = 0L

    private lateinit var timerView: TextView
    private lateinit var sectionView: TextView
    private lateinit var questionHeaderView: TextView
    private lateinit var questionBodyView: TextView
    private lateinit var optionButtons: List<Button>
    private lateinit var reviewBtn: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(18, 16, 26)
        window.navigationBarColor = Color.rgb(18, 16, 26)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF14111D.toInt(), 0xFF281C33.toInt(), 0xFF0E1017.toInt())
            )
        }
        setContentView(root)
        showSetupScreen()
    }

    override fun onBackPressed() {
        if (examActive) {
            Toast.makeText(this, "Exam in progress — use Submit Exam to finish.", Toast.LENGTH_SHORT).show()
            return
        }
        super.onBackPressed()
    }

    override fun onDestroy() {
        timer?.cancel()
        restoreExamEnvironment()
        super.onDestroy()
    }

    private fun showSetupScreen() {
        examActive = false
        root.removeAllViews()
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(box)
        root.addView(scroll, LinearLayout.LayoutParams(-1, -1))

        box.addView(TextView(this).apply {
            text = "Suneung Mode · Exam Simulator"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
        })
        box.addView(TextView(this).apply {
            text = "Full-dress rehearsal from your own PDF: DND, screen pinning, hard countdown, OMR sheet, auto Error Notebook, and SM-2 spaced repetition."
            setTextColor(0xFFD0C3DA.toInt())
            textSize = 13f
            setPadding(0, dp(6), 0, dp(14))
        })

        val pdfStatus = TextView(this).apply {
            text = if (selectedPdfName.isBlank()) "No PDF selected yet." else "Selected PDF: $selectedPdfName"
            setTextColor(0xFFEBD9FF.toInt())
            textSize = 14f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = cardBg(0xFF241E2E.toInt(), 0xFF5D4B6E.toInt())
        }
        box.addView(pdfStatus, lpMarginBottom(10))

        box.addView(actionButton("1. Choose Study PDF") {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "application/pdf"
            }
            startActivityForResult(intent, 9101)
        }, lpMarginBottom(14))

        box.addView(label("2. Exam Pattern & Duration"))
        val presetStatus = TextView(this).apply {
            text = "Current: $selectedDurationMinutes min · $selectedQuestionTarget questions"
            setTextColor(0xFFD0C3DA.toInt())
            textSize = 13f
            setPadding(0, dp(4), 0, dp(8))
        }
        box.addView(presetStatus)

        val presets = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        fun addPreset(title: String, mins: Int, qCount: Int) {
            presets.addView(Button(this).apply {
                text = title
                isAllCaps = false
                textSize = 12f
                setOnClickListener {
                    selectedDurationMinutes = mins
                    selectedQuestionTarget = qCount
                    presetStatus.text = "Current: $mins min · $qCount questions"
                }
            }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(4) })
        }
        addPreset("30m\n10 Qs", 30, 10)
        addPreset("60m\n15 Qs", 60, 15)
        addPreset("180m\n25 Qs", 180, 25)
        box.addView(presets, lpMarginBottom(14))

        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        val dndGranted = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && nm.isNotificationPolicyAccessGranted
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !dndGranted) {
            box.addView(actionButton("Enable Do Not Disturb Access (Recommended)") {
                try {
                    startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(this, "Open Android Settings -> Do Not Disturb access.", Toast.LENGTH_LONG).show()
                }
            }, lpMarginBottom(10))
        }

        val statusBox = TextView(this).apply {
            text = if (getSharedPreferences("companion", MODE_PRIVATE).getBoolean("ollama_enabled", false)) {
                "Question Engine: Ollama on your laptop (falls back to local PDF extractor if unreachable)."
            } else {
                "Question Engine: Local on-device PDF quiz builder (enable Ollama in Shinobu settings for AI-crafted MCQs)."
            }
            setTextColor(0xFFB8A9C6.toInt())
            textSize = 12f
            setPadding(0, dp(4), 0, dp(12))
        }
        box.addView(statusBox)

        val startBtn = actionButton("Start Suneung Exam") {
            val uri = selectedPdfUri
            if (uri == null) {
                Toast.makeText(this, "Choose a PDF first.", Toast.LENGTH_SHORT).show()
            } else {
                prepareAndStartExam(uri, statusBox)
            }
        }
        box.addView(startBtn, lpMarginBottom(14))

        val dueErrors = loadErrorNotebook().filter { it.optLong("nextReviewAt", 0L) <= System.currentTimeMillis() }
        val allErrors = loadErrorNotebook()
        box.addView(label("Error Notebook & Spaced Repetition (SM-2)"))
        box.addView(TextView(this).apply {
            text = "${allErrors.size} saved mistake(s) · ${dueErrors.size} due for review now"
            setTextColor(0xFFD0C3DA.toInt())
            textSize = 13f
            setPadding(0, dp(4), 0, dp(8))
        })
        if (allErrors.isNotEmpty()) {
            box.addView(actionButton(
                if (dueErrors.isNotEmpty()) "Review Due Mistakes (${dueErrors.size})"
                else "Practice All Error Notebook (${allErrors.size})"
            ) {
                showSm2ReviewScreen(if (dueErrors.isNotEmpty()) dueErrors else allErrors)
            }, lpMarginBottom(8))
        }
        box.addView(actionButton("Close") { finish() })
    }

    @Deprecated("Android activity result compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 9101 && resultCode == RESULT_OK && data?.data != null) {
            val uri = data.data!!
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) { }
            selectedPdfUri = uri
            selectedPdfName = resolvePdfName(uri)
            showSetupScreen()
        }
    }

    private fun resolvePdfName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) return c.getString(0) ?: "Study.pdf"
            }
        } catch (_: Exception) { }
        return uri.lastPathSegment ?: "Study.pdf"
    }

    private fun prepareAndStartExam(uri: Uri, statusBox: TextView) {
        statusBox.text = "Extracting PDF pages and generating exam questions…"
        thread(name = "Suneung-Exam-Builder") {
            val pageChunks = extractPages(uri)
            if (pageChunks.isEmpty()) {
                runOnUiThread {
                    statusBox.text = "Could not extract selectable text from this PDF (scanned/image-only PDFs cannot generate questions)."
                }
                return@thread
            }

            val prefs = getSharedPreferences("companion", MODE_PRIVATE)
            val useOllama = prefs.getBoolean("ollama_enabled", false)
            var built = emptyList<ExamQuestion>()
            if (useOllama) {
                built = buildQuestionsWithOllama(
                    prefs.getString("ollama_base_url", "").orEmpty(),
                    prefs.getString("ollama_model", "").orEmpty(),
                    pageChunks,
                    selectedQuestionTarget
                )
            }
            if (built.isEmpty()) {
                built = buildLocalQuestions(pageChunks, selectedQuestionTarget)
            }

            runOnUiThread {
                if (built.isEmpty()) {
                    statusBox.text = "Not enough text in this PDF to build exam questions."
                    return@runOnUiThread
                }
                questions.clear()
                questions.addAll(built)
                chosenAnswers = IntArray(questions.size) { -1 }
                markedReview = BooleanArray(questions.size) { false }
                questionSeconds = LongArray(questions.size) { 0L }
                currentIndex = 0
                startExamSession()
            }
        }
    }

    private fun extractPages(uri: Uri): List<Pair<Int, String>> {
        val result = ArrayList<Pair<Int, String>>()
        var doc: PDDocument? = null
        try {
            PDFBoxResourceLoader.init(applicationContext)
            contentResolver.openInputStream(uri)?.use { doc = PDDocument.load(it) }
            val pdf = doc ?: return emptyList()
            val stripper = PDFTextStripper()
            for (page in 1..pdf.numberOfPages) {
                stripper.startPage = page
                stripper.endPage = page
                val text = stripper.getText(pdf).replace(Regex("\\s+"), " ").trim()
                if (text.length >= 120) result.add(page to text)
            }
        } catch (_: Exception) {
        } finally {
            try { doc?.close() } catch (_: Exception) { }
        }
        return result
    }

    private fun buildQuestionsWithOllama(
        baseUrl: String,
        model: String,
        pages: List<Pair<Int, String>>,
        targetCount: Int
    ): List<ExamQuestion> {
        return try {
            val step = max(1, pages.size / 8)
            val sampled = pages.filterIndexed { idx, _ -> idx % step == 0 }.take(8)
            val material = sampled.joinToString("\n\n") { (p, txt) -> "[Page $p] ${txt.take(900)}" }
            val system = "You are an exam paper setter. Generate $targetCount challenging multiple-choice questions strictly from the provided PDF excerpts. " +
                "Return ONLY a valid JSON array (no markdown fences) where each item is: " +
                "{\"page\":<int>,\"section\":\"Section A|B|C\",\"question\":\"...\",\"options\":[\"opt1\",\"opt2\",\"opt3\",\"opt4\"],\"answer_index\":0,\"explanation\":\"...\"}."
            val raw = OllamaLocal.chat(
                baseUrl,
                model,
                system,
                "Source PDF ($selectedPdfName):\n$material",
                numPredict = 1500,
                numCtx = 8192,
                keepAlive = "30m",
                temperature = 0.2f
            )
            val start = raw.indexOf('[')
            val end = raw.lastIndexOf(']')
            if (start < 0 || end <= start) return emptyList()
            val arr = JSONArray(raw.substring(start, end + 1))
            val out = ArrayList<ExamQuestion>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val optsArr = obj.optJSONArray("options") ?: continue
                if (optsArr.length() < 4) continue
                val opts = (0 until 4).map { optsArr.optString(it).trim() }
                if (opts.any { it.isBlank() }) continue
                val ans = obj.optInt("answer_index", -1)
                if (ans !in 0..3) continue
                val qText = obj.optString("question").trim()
                if (qText.isBlank()) continue
                val sec = obj.optString("section").ifBlank { sectionForIndex(i, arr.length()) }
                out.add(
                    ExamQuestion(
                        id = "${selectedPdfName}_${obj.optInt("page", 1)}_$i",
                        section = sec,
                        page = obj.optInt("page", 1),
                        prompt = qText,
                        options = opts,
                        correctIndex = ans,
                        explanation = obj.optString("explanation").trim()
                    )
                )
            }
            out.take(targetCount)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun buildLocalQuestions(pages: List<Pair<Int, String>>, targetCount: Int): List<ExamQuestion> {
        val candidates = ArrayList<Triple<Int, String, String>>()
        for ((page, txt) in pages) {
            val sentences = txt.split(Regex("(?<=[.!?])\\s+")).filter { it.length in 55..240 }
            for (s in sentences) {
                val words = s.split(Regex("\\s+")).map { it.trim(',', '.', ';', ':', '(', ')') }
                    .filter { it.length >= 6 && it.all { c -> c.isLetter() } }
                val keyword = words.maxByOrNull { it.length } ?: continue
                candidates.add(Triple(page, s, keyword))
            }
        }
        val poolWords = candidates.map { it.third }.distinct()
        if (poolWords.size < 4) return emptyList()

        val out = ArrayList<ExamQuestion>()
        for ((idx, item) in candidates.shuffled().take(targetCount).withIndex()) {
            val (page, sentence, keyword) = item
            val blanked = sentence.replaceFirst(keyword, "______", ignoreCase = true)
            val distractors = poolWords.filter { !it.equals(keyword, true) }.shuffled().take(3)
            if (distractors.size < 3) continue
            val opts = (distractors + keyword).shuffled()
            val correctIdx = opts.indexOfFirst { it.equals(keyword, true) }.coerceAtLeast(0)
            out.add(
                ExamQuestion(
                    id = "${selectedPdfName}_local_${page}_$idx",
                    section = sectionForIndex(idx, targetCount),
                    page = page,
                    prompt = "Fill in the key term from page $page:\n\"$blanked\"",
                    options = opts,
                    correctIndex = correctIdx,
                    explanation = "Exact source sentence (Page $page): $sentence"
                )
            )
        }
        return out
    }

    private fun sectionForIndex(index: Int, total: Int): String {
        val third = max(1, total / 3)
        return when {
            index < third -> "Section A · Core"
            index < third * 2 -> "Section B · Applied"
            else -> "Section C · High-Yield"
        }
    }

    private fun startExamSession() {
        examActive = true
        examStartedAtMs = System.currentTimeMillis()
        questionEnteredAtMs = examStartedAtMs
        applyExamEnvironment()
        buildExamUi()
        showQuestion(0)

        timer?.cancel()
        val totalMs = selectedDurationMinutes * 60_000L
        timer = object : CountDownTimer(totalMs, 1000L) {
            override fun onTick(millisUntilFinished: Long) {
                val secs = millisUntilFinished / 1000L
                val h = secs / 3600L
                val m = (secs % 3600L) / 60L
                val s = secs % 60L
                timerView.text = String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
                if (secs <= 300L) timerView.setTextColor(0xFFFF6B6B.toInt())
            }

            override fun onFinish() {
                timerView.text = "00:00:00"
                finishExam()
            }
        }.start()
    }

    private fun applyExamEnvironment() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                if (nm.isNotificationPolicyAccessGranted) {
                    prevInterruptionFilter = nm.currentInterruptionFilter
                    nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_PRIORITY)
                    dndApplied = true
                }
            }
        } catch (_: Exception) { }
        try {
            startLockTask()
        } catch (_: Exception) { }
    }

    private fun restoreExamEnvironment() {
        try {
            stopLockTask()
        } catch (_: Exception) { }
        try {
            if (dndApplied && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
                prevInterruptionFilter?.let { nm.setInterruptionFilter(it) }
                dndApplied = false
            }
        } catch (_: Exception) { }
    }

    private fun buildExamUi() {
        root.removeAllViews()

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        sectionView = TextView(this).apply {
            setTextColor(0xFFD9B6FF.toInt())
            textSize = 14f
            typeface = Typeface.DEFAULT_BOLD
        }
        timerView = TextView(this).apply {
            text = "--:--:--"
            setTextColor(Color.WHITE)
            textSize = 18f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.END
        }
        val omrBtn = Button(this).apply {
            text = "OMR"
            isAllCaps = false
            setOnClickListener { showOmrSheetDialog() }
        }
        topBar.addView(sectionView, LinearLayout.LayoutParams(0, -2, 1f))
        topBar.addView(timerView, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = dp(8) })
        topBar.addView(omrBtn, LinearLayout.LayoutParams(-2, dp(40)))
        root.addView(topBar)

        val scroll = ScrollView(this).apply { isFillViewport = true }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        questionHeaderView = TextView(this).apply {
            setTextColor(0xFFB8A9C6.toInt())
            textSize = 13f
            setPadding(0, 0, 0, dp(6))
        }
        questionBodyView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = cardBg(0xFF231D2D.toInt(), 0xFF5D4B6E.toInt())
        }
        body.addView(questionHeaderView)
        body.addView(questionBodyView, lpMarginBottom(12))

        val buttons = ArrayList<Button>(4)
        for (optIdx in 0 until 4) {
            val btn = Button(this).apply {
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                textSize = 14f
                setTextColor(Color.WHITE)
                setPadding(dp(14), dp(10), dp(14), dp(10))
                setOnClickListener {
                    chosenAnswers[currentIndex] = optIdx
                    refreshOptionHighlight()
                }
            }
            buttons.add(btn)
            body.addView(btn, lpMarginBottom(8))
        }
        optionButtons = buttons

        val utilRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        utilRow.addView(Button(this).apply {
            text = "Clear"
            isAllCaps = false
            setOnClickListener {
                chosenAnswers[currentIndex] = -1
                refreshOptionHighlight()
            }
        }, LinearLayout.LayoutParams(0, dp(46), 1f).apply { rightMargin = dp(6) })
        reviewBtn = Button(this).apply {
            text = "Mark Review"
            isAllCaps = false
            setOnClickListener {
                markedReview[currentIndex] = !markedReview[currentIndex]
                refreshOptionHighlight()
            }
        }
        utilRow.addView(reviewBtn, LinearLayout.LayoutParams(0, dp(46), 1f))
        root.addView(utilRow, lpMarginBottom(6))

        val navRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        navRow.addView(Button(this).apply {
            text = "Prev"
            isAllCaps = false
            setOnClickListener { if (currentIndex > 0) showQuestion(currentIndex - 1) }
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(4) })
        navRow.addView(Button(this).apply {
            text = "Next"
            isAllCaps = false
            setOnClickListener { if (currentIndex < questions.lastIndex) showQuestion(currentIndex + 1) }
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(4); rightMargin = dp(4) })
        navRow.addView(Button(this).apply {
            text = "Submit"
            isAllCaps = false
            setOnClickListener { confirmSubmit() }
        }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(4) })
        root.addView(navRow)
    }

    private fun recordCurrentQuestionTime() {
        val now = System.currentTimeMillis()
        if (questionEnteredAtMs > 0L && currentIndex in questionSeconds.indices) {
            questionSeconds[currentIndex] += max(0L, (now - questionEnteredAtMs) / 1000L)
        }
        questionEnteredAtMs = now
    }

    private fun showQuestion(index: Int) {
        recordCurrentQuestionTime()
        currentIndex = index.coerceIn(0, questions.lastIndex)
        val q = questions[currentIndex]
        sectionView.text = q.section
        questionHeaderView.text = "Question ${currentIndex + 1} of ${questions.size} · Source Page ${q.page}"
        questionBodyView.text = q.prompt
        val letters = listOf("A", "B", "C", "D")
        for (i in 0 until 4) {
            optionButtons[i].text = "${letters[i]}. ${q.options[i]}"
        }
        refreshOptionHighlight()
    }

    private fun refreshOptionHighlight() {
        val chosen = chosenAnswers[currentIndex]
        for (i in 0 until 4) {
            val selected = chosen == i
            optionButtons[i].background = cardBg(
                if (selected) 0xFF5D3A7A.toInt() else 0xFF282233.toInt(),
                if (selected) 0xFFD9B6FF.toInt() else 0xFF5D4B6E.toInt()
            )
        }
        reviewBtn.text = if (markedReview[currentIndex]) "Marked ★" else "Mark Review"
    }

    private fun showOmrSheetDialog() {
        val grid = GridLayout(this).apply {
            columnCount = 5
            setPadding(dp(12), dp(12), dp(12), dp(12))
        }
        var dialog: AlertDialog? = null
        for (i in questions.indices) {
            val bg = when {
                markedReview[i] -> 0xFFB8860B.toInt()
                chosenAnswers[i] >= 0 -> 0xFF2E7D32.toInt()
                else -> 0xFF3A3446.toInt()
            }
            val cell = Button(this).apply {
                text = "${i + 1}"
                setTextColor(Color.WHITE)
                background = cardBg(bg, 0xFF7B6B8D.toInt())
                setOnClickListener {
                    dialog?.dismiss()
                    showQuestion(i)
                }
            }
            val lp = GridLayout.LayoutParams().apply {
                width = dp(48)
                height = dp(44)
                setMargins(dp(4), dp(4), dp(4), dp(4))
            }
            grid.addView(cell, lp)
        }
        val scroll = ScrollView(this).apply { addView(grid) }
        dialog = AlertDialog.Builder(this)
            .setTitle("OMR Answer Sheet (Green=Answered, Gold=Review)")
            .setView(scroll)
            .setNegativeButton("Close", null)
            .show()
    }

    private fun confirmSubmit() {
        val unanswered = chosenAnswers.count { it < 0 }
        val msg = if (unanswered > 0) "$unanswered question(s) are unanswered. Submit Suneung exam now?"
            else "All questions answered. Submit Suneung exam now?"
        AlertDialog.Builder(this)
            .setTitle("Submit Exam?")
            .setMessage(msg)
            .setNegativeButton("Keep Solving", null)
            .setPositiveButton("Submit") { _, _ -> finishExam() }
            .show()
    }

    private fun finishExam() {
        if (!examActive) return
        recordCurrentQuestionTime()
        timer?.cancel()
        examActive = false
        restoreExamEnvironment()

        var correct = 0
        var wrong = 0
        var skipped = 0
        val wrongItems = ArrayList<Int>()
        for (i in questions.indices) {
            val c = chosenAnswers[i]
            val q = questions[i]
            val optsArr = JSONArray().apply { q.options.forEach { put(it) } }
            val qJson = JSONObject()
                .put("id", q.id)
                .put("pdfName", selectedPdfName)
                .put("page", q.page)
                .put("question", q.prompt)
                .put("options", optsArr)
                .put("correctIndex", q.correctIndex)
                .put("snippet", q.explanation)
            PoneglyphEngine.recordOutcome(this, qJson, c == q.correctIndex)
            when {
                c < 0 -> {
                    skipped++
                    wrongItems.add(i)
                }
                c == q.correctIndex -> correct++
                else -> {
                    wrong++
                    wrongItems.add(i)
                }
            }
        }
        val jeeScore = correct * 4 - wrong
        val maxScore = questions.size * 4
        val totalTimeSec = max(1L, (System.currentTimeMillis() - examStartedAtMs) / 1000L)
        val avgSec = totalTimeSec.toDouble() / max(1, questions.size)

        saveWrongQuestionsToNotebook(wrongItems)
        showResultsScreen(correct, wrong, skipped, jeeScore, maxScore, totalTimeSec, avgSec, wrongItems)
    }

    private fun saveWrongQuestionsToNotebook(wrongIndices: List<Int>) {
        if (wrongIndices.isEmpty()) return
        val existing = loadErrorNotebook().associateBy { it.optString("id") }.toMutableMap()
        val now = System.currentTimeMillis()
        for (idx in wrongIndices) {
            val q = questions[idx]
            val optsArr = JSONArray().apply { q.options.forEach { put(it) } }
            val entry = JSONObject()
                .put("id", q.id)
                .put("pdfName", selectedPdfName)
                .put("page", q.page)
                .put("section", q.section)
                .put("question", q.prompt)
                .put("options", optsArr)
                .put("correctIndex", q.correctIndex)
                .put("chosenIndex", chosenAnswers[idx])
                .put("explanation", q.explanation)
                .put("reps", 0)
                .put("intervalDays", 1)
                .put("easeFactor", 2.5)
                .put("nextReviewAt", now)
                .put("updatedAt", now)
            existing[q.id] = entry
        }
        val out = JSONArray()
        existing.values.toList().takeLast(200).forEach { out.put(it) }
        getSharedPreferences("suneung", MODE_PRIVATE).edit().putString("error_notebook", out.toString()).apply()
    }

    private fun loadErrorNotebook(): List<JSONObject> {
        val raw = getSharedPreferences("suneung", MODE_PRIVATE).getString("error_notebook", "[]").orEmpty()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun showResultsScreen(
        correct: Int,
        wrong: Int,
        skipped: Int,
        jeeScore: Int,
        maxScore: Int,
        totalTimeSec: Long,
        avgSec: Double,
        wrongIndices: List<Int>
    ) {
        root.removeAllViews()
        val scroll = ScrollView(this).apply { isFillViewport = true }
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(box)
        root.addView(scroll, LinearLayout.LayoutParams(-1, -1))

        box.addView(TextView(this).apply {
            text = "Suneung Scorecard"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
        })
        box.addView(TextView(this).apply {
            text = String.format(
                Locale.US,
                "Score: %d / %d (+4 / -1)\nCorrect: %d · Wrong: %d · Unattempted: %d\nTotal Time: %dm %02ds · Avg/Q: %.1fs",
                jeeScore, maxScore, correct, wrong, skipped, totalTimeSec / 60, totalTimeSec % 60, avgSec
            )
            setTextColor(0xFFEBD9FF.toInt())
            textSize = 15f
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = cardBg(0xFF241E2E.toInt(), 0xFF7B6B8D.toInt())
        }, lpMarginBottom(12))

        val slowestIdx = questionSeconds.indices.maxByOrNull { questionSeconds[it] } ?: 0
        box.addView(TextView(this).apply {
            text = "Time Analytics · Slowest: Q${slowestIdx + 1} (${questionSeconds[slowestIdx]}s) · Added ${wrongIndices.size} item(s) to Error Notebook & SM-2 queue."
            setTextColor(0xFFD0C3DA.toInt())
            textSize = 13f
            setPadding(0, 0, 0, dp(12))
        })

        if (wrongIndices.isNotEmpty()) {
            box.addView(label("Auto-Built Error Notebook"))
            val letters = listOf("A", "B", "C", "D")
            for (idx in wrongIndices) {
                val q = questions[idx]
                val chosen = chosenAnswers[idx]
                val chosenLabel = if (chosen in 0..3) letters[chosen] else "Skipped"
                val cardText = "Q${idx + 1} · Page ${q.page} (${questionSeconds[idx]}s)\n" +
                    "${q.prompt}\n\n" +
                    "Your answer: $chosenLabel · Correct: ${letters[q.correctIndex]} (${q.options[q.correctIndex]})\n" +
                    if (q.explanation.isNotBlank()) "Note: ${q.explanation}" else ""
                box.addView(TextView(this).apply {
                    text = cardText
                    setTextColor(Color.WHITE)
                    textSize = 13f
                    setPadding(dp(12), dp(10), dp(12), dp(10))
                    background = cardBg(0xFF2A1D2B.toInt(), 0xFF8C4A5E.toInt())
                }, lpMarginBottom(8))
            }
        }

        val dueNow = loadErrorNotebook().filter { it.optLong("nextReviewAt", 0L) <= System.currentTimeMillis() }
        if (dueNow.isNotEmpty()) {
            box.addView(actionButton("Start SM-2 Spaced-Repetition Review (${dueNow.size})") {
                showSm2ReviewScreen(dueNow)
            }, lpMarginBottom(8))
        }
        box.addView(actionButton("Back to Suneung Setup") { showSetupScreen() }, lpMarginBottom(8))
        box.addView(actionButton("Exit") { finish() })
    }

    private fun showSm2ReviewScreen(cards: List<JSONObject>) {
        if (cards.isEmpty()) {
            showSetupScreen()
            return
        }
        var idx = 0
        var revealed = false

        fun renderCard() {
            root.removeAllViews()
            if (idx >= cards.size) {
                Toast.makeText(this, "SM-2 review session complete!", Toast.LENGTH_LONG).show()
                showSetupScreen()
                return
            }
            val card = cards[idx]
            val scroll = ScrollView(this).apply { isFillViewport = true }
            val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            scroll.addView(box)
            root.addView(scroll, LinearLayout.LayoutParams(-1, -1))

            box.addView(TextView(this).apply {
                text = "SM-2 Error Review · ${idx + 1} / ${cards.size}"
                setTextColor(Color.WHITE)
                textSize = 20f
                typeface = Typeface.DEFAULT_BOLD
            })
            box.addView(TextView(this).apply {
                text = "${card.optString("pdfName")} · Page ${card.optInt("page", 1)} · Interval: ${card.optInt("intervalDays", 1)}d"
                setTextColor(0xFFD0C3DA.toInt())
                textSize = 12f
                setPadding(0, dp(4), 0, dp(10))
            })
            box.addView(TextView(this).apply {
                text = card.optString("question")
                setTextColor(Color.WHITE)
                textSize = 16f
                setPadding(dp(12), dp(12), dp(12), dp(12))
                background = cardBg(0xFF231D2D.toInt(), 0xFF5D4B6E.toInt())
            }, lpMarginBottom(12))

            if (!revealed) {
                box.addView(actionButton("Reveal Answer") {
                    revealed = true
                    renderCard()
                }, lpMarginBottom(10))
            } else {
                val opts = card.optJSONArray("options")
                val cIdx = card.optInt("correctIndex", 0)
                val ansText = opts?.optString(cIdx).orEmpty()
                val expl = card.optString("explanation")
                box.addView(TextView(this).apply {
                    text = "Correct Answer: $ansText\n\n$expl"
                    setTextColor(0xFFC8F7C5.toInt())
                    textSize = 14f
                    setPadding(dp(12), dp(12), dp(12), dp(12))
                    background = cardBg(0xFF1D2C22.toInt(), 0xFF4CAF50.toInt())
                }, lpMarginBottom(12))

                box.addView(label("How well did you recall this? (SM-2)"))
                val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
                fun rateBtn(title: String, quality: Int) {
                    row.addView(Button(this).apply {
                        text = title
                        isAllCaps = false
                        textSize = 12f
                        setOnClickListener {
                            applySm2Update(card, quality)
                            idx++
                            revealed = false
                            renderCard()
                        }
                    }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(4) })
                }
                rateBtn("Again\n(1d)", 1)
                rateBtn("Hard", 3)
                rateBtn("Good", 4)
                rateBtn("Easy", 5)
                box.addView(row, lpMarginBottom(12))
            }
            box.addView(actionButton("Back") { showSetupScreen() })
        }

        renderCard()
    }

    /** Standard SM-2 spaced-repetition update. */
    private fun applySm2Update(card: JSONObject, quality: Int) {
        var reps = card.optInt("reps", 0)
        var interval = card.optInt("intervalDays", 1)
        var ef = card.optDouble("easeFactor", 2.5)
        if (quality < 3) {
            reps = 0
            interval = 1
        } else {
            interval = when (reps) {
                0 -> 1
                1 -> 6
                else -> (interval * ef).roundToInt().coerceAtLeast(1)
            }
            reps++
        }
        ef = max(1.3, ef + (0.1 - (5 - quality) * (0.08 + (5 - quality) * 0.02)))
        val daysLeft = PoneglyphEngine.daysUntilExam(this)
        if (daysLeft != null && daysLeft >= 0) {
            interval = interval.coerceAtMost(PoneglyphEngine.optimalGapDays(daysLeft))
        }
        val nextAt = System.currentTimeMillis() + interval * 86_400_000L

        val all = loadErrorNotebook().toMutableList()
        val id = card.optString("id")
        for (i in all.indices) {
            if (all[i].optString("id") == id) {
                all[i].put("reps", reps)
                    .put("intervalDays", interval)
                    .put("easeFactor", ef)
                    .put("nextReviewAt", nextAt)
                    .put("updatedAt", System.currentTimeMillis())
                break
            }
        }
        val out = JSONArray()
        all.forEach { out.put(it) }
        getSharedPreferences("suneung", MODE_PRIVATE).edit().putString("error_notebook", out.toString()).apply()
        val dateStr = SimpleDateFormat("MMM d", Locale.US).format(Date(nextAt))
        Toast.makeText(this, "Next review in $interval day(s) ($dateStr)", Toast.LENGTH_SHORT).show()
    }

    private fun actionButton(title: String, onClick: () -> Unit) = Button(this).apply {
        text = title
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = cardBg(0xFF47305F.toInt(), 0xFFA27CC9.toInt())
        setPadding(dp(14), dp(12), dp(14), dp(12))
        setOnClickListener { onClick() }
    }

    private fun label(text: String) = TextView(this).apply {
        this.text = text
        setTextColor(0xFFD9B6FF.toInt())
        textSize = 14f
        typeface = Typeface.DEFAULT_BOLD
        setPadding(0, dp(4), 0, dp(6))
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
