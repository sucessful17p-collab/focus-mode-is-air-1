package com.studyguard.focus

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.NumberPicker
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import android.webkit.WebChromeClient
import android.webkit.WebViewClient
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import java.util.Locale
import kotlin.concurrent.thread

class PdfStudyActivity : Activity() {
    companion object {
        const val EXTRA_NAME = "pdf_name"
        const val EXTRA_MINUTES = "study_minutes"
        const val EXTRA_ACTIVE_INTERVALS = "pdf_active_intervals"
        const val EXTRA_URI = "pdf_uri"
        const val EXTRA_VIDEO_ID = "pdf_study_video_id"
        const val EXTRA_VERIFIED_SETUP = "verified_focus_setup"
        const val EXTRA_VERIFY_MINUTES = "verified_focus_minutes"
        const val EXTRA_VERIFIED_SESSION = "verified_session_passed"
        const val EXTRA_UNVERIFIED = "verified_session_skipped"
        private const val BG = 0xFF10131B.toInt()
        private const val PANEL = 0xFF191E29.toInt()
        private const val MINT = 0xFFB5F2D2.toInt()
    }
    private data class Excerpt(val page: Int, val text: String, val paragraph: String = text)
    private data class Question(val prompt: String, val options: List<String>, val answer: String, val source: Excerpt)

    private lateinit var uri: Uri
    private lateinit var pdfTitle: String
    private lateinit var pdfView: ImageView
    private lateinit var pageLabel: TextView
    private lateinit var body: LinearLayout
    private var descriptor: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var pageIndex = 0
    private var pageCount = 0
    private val questions = mutableListOf<Question>()
    private var questionIndex = 0
    private var selectedAnswer: String? = null
    private var accumulatedMs = 0L
    private var resumedAt = 0L
    private val activeIntervals = mutableListOf<Long>()
    private lateinit var quizButton: Button
    private lateinit var quizStatus: TextView
    private var selectedVideoId: String? = null
    private var videoPanel: LinearLayout? = null
    private var videoWeb: WebView? = null
    private var videoToggle: Button? = null
    private var videoAudioHint: TextView? = null
    private val handler = Handler(Looper.getMainLooper())
    private var verifiedSetup = false
    private var verifiedStarted = false
    private var verifyMode = false
    private var pageViewedAt = 0L
    private var verificationDeadline = 0L
    private var verificationTick: Runnable? = null
    private var rereadUntil = 0L
    private var correctAnswers = 0
    private var verificationUiOpen = false
    private val missedQuestions = mutableListOf<Question>()
    private var allExcerpts = mutableListOf<Excerpt>()
    private var pageStartPicker: NumberPicker? = null
    private var pageEndPicker: NumberPicker? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uri = intent.data ?: run { finish(); return }
        pdfTitle = intent.getStringExtra(EXTRA_NAME) ?: "Study PDF"
        selectedVideoId = intent.getStringExtra(EXTRA_VIDEO_ID)?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{6,20}")) }
        verifiedSetup = intent.getBooleanExtra(EXTRA_VERIFIED_SETUP, false)
        verifyMode = verifiedSetup
        resumedAt = System.currentTimeMillis()
        showLoading()
        try {
            descriptor = contentResolver.openFileDescriptor(uri, "r")
            renderer = descriptor?.let(::PdfRenderer)
            pageCount = renderer?.pageCount ?: 0
            if (pageCount == 0) error("This PDF has no pages")
            val focus = getSharedPreferences("focus", MODE_PRIVATE)
            if (focus.getBoolean("session_completion_pending", false) && focus.getBoolean("verified_required", false)) {
                verifiedSetup = true; verifyMode = true; verifiedStarted = true
            }
            showReader()
            renderPage(0)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not open this PDF: ${e.message ?: "unsupported file"}", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        if (getSharedPreferences("focus", MODE_PRIVATE).getBoolean("session_completion_pending", false) &&
            getSharedPreferences("focus", MODE_PRIVATE).getBoolean("verified_required", false)) {
            verifyMode = true
            handler.post { beginVerifiedQuiz() }
        }
        thread(name = "pdf-text-extract") { extractQuizText() }
    }

    private fun showLoading() {
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(24, 24, 24, 24)
            setBackgroundColor(BG)
            addView(TextView(this@PdfStudyActivity).apply { text = "Opening your PDF…"; setTextColor(Color.WHITE); textSize = 18f })
        }
        setContentView(body)
    }

    private fun showReader() {
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(16, 18, 16, 10)
            setBackgroundColor(BG)
        }
        body.addView(TextView(this).apply {
            text = pdfTitle
            textSize = 17f
            setTextColor(Color.WHITE)
            setPadding(4, 4, 4, 10)
            maxLines = 2
        })
        val pages = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL; orientation = LinearLayout.HORIZONTAL }
        val prev = button("‹  Page") { renderPage((pageIndex - 1).coerceAtLeast(0)) }
        pageLabel = TextView(this).apply { setTextColor(MINT); gravity = Gravity.CENTER; textSize = 14f }
        val next = button("Page  ›") { renderPage((pageIndex + 1).coerceAtMost(pageCount - 1)) }
        pages.addView(prev, LinearLayout.LayoutParams(0, 46, 1f))
        pages.addView(pageLabel, LinearLayout.LayoutParams(0, 46, 1f))
        pages.addView(next, LinearLayout.LayoutParams(0, 46, 1f))
        body.addView(pages)
        if (verifiedSetup && !verifiedStarted) {
            body.addView(TextView(this).apply { text = "Choose the pages for this focus session"; setTextColor(MINT); textSize = 14f; setPadding(4, dp(8), 4, dp(4)) })
            val range = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            pageStartPicker = NumberPicker(this).apply { minValue = 1; maxValue = pageCount; value = 1; wrapSelectorWheel = false }
            pageEndPicker = NumberPicker(this).apply { minValue = 1; maxValue = pageCount; value = pageCount; wrapSelectorWheel = false }
            range.addView(pageStartPicker, LinearLayout.LayoutParams(0, dp(54), 1f))
            range.addView(TextView(this).apply { text = "to"; setTextColor(Color.WHITE); gravity = Gravity.CENTER })
            range.addView(pageEndPicker, LinearLayout.LayoutParams(0, dp(54), 1f))
            body.addView(range)
            body.addView(button("Start verified focus session") { startVerifiedPdfSession() }, LinearLayout.LayoutParams(-1, 48))
        } else if (!verifyMode) {
            videoToggle = button("Play study video audio while reading") { togglePdfVideo() }
            body.addView(videoToggle, LinearLayout.LayoutParams(-1, 48).apply { topMargin = dp(8); bottomMargin = dp(6) })
            videoAudioHint = TextView(this).apply {
                text = "The selected lesson opens in a small player above this PDF. Tap YouTube’s Play button to start audible playback."
                setTextColor(0xFF9AA4B5.toInt()); textSize = 12f; setPadding(4, 0, 4, dp(6))
            }
            body.addView(videoAudioHint)
            videoPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK); visibility = ViewGroup.GONE }
            body.addView(videoPanel, LinearLayout.LayoutParams(-1, dp(170)).apply { bottomMargin = dp(8) })
        }
        val scroll = ScrollView(this).apply { setBackgroundColor(Color.WHITE); isFillViewport = true }
        pdfView = ImageView(this).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER; setBackgroundColor(Color.WHITE) }
        scroll.addView(pdfView, ViewGroup.LayoutParams(-1, -2))
        body.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        quizStatus = TextView(this).apply {
            text = "Preparing questions from the PDF text…"
            setTextColor(0xFF9AA4B5.toInt())
            textSize = 12f
            setPadding(4, 9, 4, 6)
        }
        body.addView(quizStatus)
        quizButton = button(if (verifyMode) "Verification appears when the timer ends" else "Done — take quiz") { beginQuiz() }
            .apply { isEnabled = !verifyMode && questions.size >= 3 }
        body.addView(quizButton, LinearLayout.LayoutParams(-1, 52))
        setContentView(body)
        updatePageLabel()
    }

    private fun togglePdfVideo() {
        val id = selectedVideoId
        if (id == null) {
            Toast.makeText(this, "Open a video from your Study video list first, then reopen this PDF.", Toast.LENGTH_LONG).show()
            return
        }
        val panel = videoPanel ?: return
        if (videoWeb != null) {
            videoWeb?.apply { stopLoading(); loadUrl("about:blank"); destroy() }
            videoWeb = null
            panel.removeAllViews()
            panel.visibility = ViewGroup.GONE
            videoToggle?.text = "Play study video audio while reading"
            videoAudioHint?.text = "Video audio is off. Start it again whenever you want while reading this PDF."
            return
        }
        val web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // Keep YouTube's player controls visible and require an explicit tap so playback
            // starts with audible sound instead of autoplay being silently blocked/muted.
            settings.mediaPlaybackRequiresUserGesture = true
            webChromeClient = WebChromeClient()
            webViewClient = WebViewClient()
        }
        videoWeb = web
        panel.addView(web, LinearLayout.LayoutParams(-1, -1))
        panel.visibility = ViewGroup.VISIBLE
        videoToggle?.text = "Stop study video audio"
        videoAudioHint?.text = "Tap Play in the video above; its sound will continue while you read and scroll this PDF."
        val html = """<!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1"></head><body style="margin:0;background:#000"><iframe style="width:100%;height:170px;border:0" src="https://www.youtube-nocookie.com/embed/$id?autoplay=0&controls=1&playsinline=1&rel=0" title="Selected study video audio player" allow="autoplay; encrypted-media; picture-in-picture" allowfullscreen></iframe></body></html>"""
        web.loadDataWithBaseURL("https://www.youtube-nocookie.com/", html, "text/html", "UTF-8", null)
    }

    private fun renderPage(index: Int) {
        val pdf = renderer ?: return
        markCurrentPageRead(System.currentTimeMillis())
        pageIndex = index.coerceIn(0, pdf.pageCount - 1)
        pageViewedAt = System.currentTimeMillis()
        updatePageLabel()
        thread(name = "pdf-page-render") {
            try {
                val page = pdf.openPage(pageIndex)
                val width = (resources.displayMetrics.widthPixels - dp(32)).coerceAtLeast(400)
                val scale = width.toFloat() / page.width
                val bitmap = Bitmap.createBitmap(width, (page.height * scale).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                bitmap.eraseColor(Color.WHITE)
                page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                page.close()
                runOnUiThread { if (!isFinishing) pdfView.setImageBitmap(bitmap) }
            } catch (_: Exception) {
                runOnUiThread { Toast.makeText(this, "Could not render this PDF page", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    private fun updatePageLabel() { pageLabel.text = "${pageIndex + 1} / $pageCount" }

    private fun startVerifiedPdfSession() {
        val startPage = pageStartPicker?.value ?: 1
        val endPage = pageEndPicker?.value ?: pageCount
        if (startPage > endPage) { Toast.makeText(this, "End page must be after the start page.", Toast.LENGTH_SHORT).show(); return }
        val minutes = intent.getIntExtra(EXTRA_VERIFY_MINUTES, 25).coerceIn(5, 180)
        val now = System.currentTimeMillis()
        AttentionCoach.start(getSharedPreferences("attention", MODE_PRIVATE), now, minutes, "pdf")
        val focus = getSharedPreferences("focus", MODE_PRIVATE)
        focus.edit().putBoolean("monitoring", true).putBoolean("verified_required", true)
            .putBoolean("session_completion_pending", false).putLong("session_started_at", now)
            .putLong("session_ends_at", now + minutes * 60_000L).putInt("session_minutes", minutes)
            .putString("verified_source_type", "pdf").putString("verified_source_uri", uri.toString())
            .putString("verified_source_name", pdfTitle).putInt("verified_page_start", startPage)
            .putInt("verified_page_end", endPage).putStringSet("verified_read_pages", emptySet())
            .putLong("completed_session_end", 0L).putLong("session_completed_start", 0L).apply()
        verifiedStarted = true; verifyMode = true
        pageStartPicker = null; pageEndPicker = null
        showReader()
        renderPage(startPage - 1)
        sendBroadcast(android.content.Intent(FocusAccessibilityService.ACTION_SESSION_CHANGED).setPackage(packageName))
        checkVerifiedSessionTask()
        Toast.makeText(this, "Verified session started · read the selected pages. Three questions appear at the end.", Toast.LENGTH_LONG).show()
    }

    private fun markCurrentPageRead(now: Long) {
        if (!verifiedStarted || !verifyMode || pageViewedAt <= 0L) return
        val focus = getSharedPreferences("focus", MODE_PRIVATE)
        if (!focus.getBoolean("verified_required", false)) return
        val startedAt = if (focus.getBoolean("monitoring", false)) focus.getLong("session_started_at", 0L) else focus.getLong("session_completed_start", 0L)
        val rangeStart = focus.getInt("verified_page_start", 1)
        val rangeEnd = focus.getInt("verified_page_end", pageCount)
        if (pageIndex + 1 !in rangeStart..rangeEnd || startedAt <= 0L) return
        val stopAt = if (focus.getBoolean("monitoring", false)) focus.getLong("session_ends_at", now) else focus.getLong("completed_session_end", now)
        val end = minOf(now, stopAt)
        if (end - maxOf(pageViewedAt, startedAt) < 5_000L) return
        val pages = focus.getStringSet("verified_read_pages", emptySet()).orEmpty().toMutableSet()
        pages.add((pageIndex + 1).toString())
        focus.edit().putStringSet("verified_read_pages", pages).apply()
    }

    private fun checkVerifiedSessionTask() {
        verificationTick?.let { handler.removeCallbacks(it) }
        val task = object : Runnable {
            override fun run() {
                val focus = getSharedPreferences("focus", MODE_PRIVATE)
                if (focus.getBoolean("verified_required", false) && focus.getBoolean("session_completion_pending", false)) {
                    markCurrentPageRead(focus.getLong("completed_session_end", System.currentTimeMillis()))
                    beginVerifiedQuiz()
                    verificationTick = null
                } else if (focus.getBoolean("verified_required", false) && !isFinishing) handler.postDelayed(this, 1000L)
                else verificationTick = null
            }
        }
        verificationTick = task
        handler.post(task)
    }

    private fun extractQuizText() {
        val found = mutableListOf<Excerpt>()
        var document: PDDocument? = null
        try {
            PDFBoxResourceLoader.init(applicationContext)
            contentResolver.openInputStream(uri)?.use { document = PDDocument.load(it) }
            val pdf = document
            if (pdf != null) {
                val stripper = PDFTextStripper()
                for (page in 1..pdf.numberOfPages) {
                    stripper.startPage = page
                    stripper.endPage = page
                    val rawText = stripper.getText(pdf).trim()
                    val paragraphs = rawText.split(Regex("\\n\\s*\\n"))
                        .map { it.replace(Regex("\\s+"), " ").trim(' ', '•', '-', '–') }
                        .filter { it.isNotBlank() }
                    paragraphs.forEach { paragraph ->
                        paragraph.split(Regex("(?<=[.!?])\\s+|(?<=;)\\s+"))
                            .map { it.trim(' ', '\t', '\n', '•', '-', '–') }
                            .filter { it.split(Regex("\\s+")).size >= 7 && it.length in 35..260 }
                            .forEach { found += Excerpt(page, it, paragraph) }
                    }
                }
            }
        } catch (_: Exception) {
            // A scanned or encrypted PDF may not expose extractable text; it cannot produce a source-based quiz.
        } finally { try { document?.close() } catch (_: Exception) { } }
        allExcerpts = found
        val normalQuestions = buildQuestions(found)
        questions.clear(); questions.addAll(normalQuestions)
        if (normalQuestions.isNotEmpty()) {
            val pool = org.json.JSONArray()
            val engineItems = ArrayList<org.json.JSONObject>()
            normalQuestions.take(25).forEach { q ->
                val idx = q.options.indexOf(q.answer).coerceAtLeast(0)
                val opts = org.json.JSONArray().apply { q.options.forEach { put(it) } }
                val obj = org.json.JSONObject()
                    .put("pdfName", if (::pdfTitle.isInitialized) pdfTitle else "Recent PDF")
                    .put("page", q.source.page)
                    .put("question", q.prompt)
                    .put("options", opts)
                    .put("correctIndex", idx)
                    .put("snippet", q.source.paragraph.take(320))
                pool.put(obj)
                engineItems.add(obj)
            }
            getSharedPreferences("poneglyph_gate", MODE_PRIVATE).edit().putString("pool", pool.toString()).apply()
            PoneglyphEngine.upsertQuestions(this, engineItems)
        }
        runOnUiThread {
            if (isFinishing || !::quizButton.isInitialized) return@runOnUiThread
            quizTextReady = true
            quizButton.isEnabled = !verifyMode && questions.size >= 3
            quizStatus.text = if (verifyMode) "Verified sessions ask three questions only from selected pages you opened during the timer." else if (questions.size >= 3) "Quiz ready · pass mark 3/3. Wrong answers can be retried; reopen this PDF for a fresh question set." else "This PDF needs selectable text and enough detail for a quiz. Scanned PDFs aren't supported yet."
            val focus = getSharedPreferences("focus", MODE_PRIVATE)
            if (focus.getBoolean("session_completion_pending", false) && focus.getBoolean("verified_required", false)) beginVerifiedQuiz()
        }
    }

    private fun buildQuestions(source: List<Excerpt>): List<Question> {
        val stop = setOf("about", "after", "again", "also", "among", "because", "before", "being", "between", "could", "first", "from", "have", "into", "more", "most", "other", "should", "their", "there", "these", "those", "through", "under", "using", "very", "which", "while", "where", "would", "your", "this", "that", "they", "them", "then", "than", "when", "what", "with", "were", "will", "such", "each", "many", "some", "only")
        val terms = source.flatMap { Regex("[A-Za-z][A-Za-z-]{4,}").findAll(it.text).map { m -> m.value }.toList() }
            .filter { it.lowercase(Locale.ROOT) !in stop }.distinctBy { it.lowercase(Locale.ROOT) }
        if (terms.size < 4 || source.isEmpty()) return emptyList()
        val made = mutableListOf<Question>()
        val used = mutableSetOf<String>()
        for (excerpt in source.shuffled()) {
            if (made.size == 3) break
            val words = Regex("[A-Za-z][A-Za-z-]{4,}").findAll(excerpt.text).toList()
            val target = words.firstOrNull { it.value.lowercase(Locale.ROOT) !in stop && it.value.lowercase(Locale.ROOT) !in used } ?: continue
            val answer = target.value
            used.add(answer.lowercase(Locale.ROOT))
            val blanks = excerpt.text.replaceRange(target.range, "________")
            val options = (terms.filter { it.lowercase(Locale.ROOT) != answer.lowercase(Locale.ROOT) }.shuffled().take(3) + answer).shuffled()
            if (options.size != 4) continue
            made += Question("Which word completes this sentence from page ${excerpt.page}?\n\n$blanks", options, answer, excerpt)
        }
        return made
    }

    private fun beginQuiz() {
        if (verifyMode) {
            val focus = getSharedPreferences("focus", MODE_PRIVATE)
            if (focus.getBoolean("session_completion_pending", false)) beginVerifiedQuiz()
            else Toast.makeText(this, "Your three-question verification appears when the focus timer ends.", Toast.LENGTH_SHORT).show()
            return
        }
        if (videoWeb != null) togglePdfVideo()
        if (questions.size < 3) {
            Toast.makeText(this, "I couldn't make a three-question quiz from this PDF's text. Scanned or image-only PDFs aren't supported yet.", Toast.LENGTH_LONG).show()
            return
        }
        questionIndex = 0
        showQuestion()
    }

    private fun beginVerifiedQuiz() {
        val focus = getSharedPreferences("focus", MODE_PRIVATE)
        if (!focus.getBoolean("verified_required", false) || !focus.getBoolean("session_completion_pending", false)) return
        if (verificationUiOpen) return
        if (!quizTextReady) { Toast.makeText(this, "Preparing questions from your PDF…", Toast.LENGTH_SHORT).show(); return }
        verificationUiOpen = true
        markCurrentPageRead(focus.getLong("completed_session_end", System.currentTimeMillis()))
        verifyMode = true; verifiedSetup = true; verifiedStarted = true
        val rangeStart = focus.getInt("verified_page_start", 1)
        val rangeEnd = focus.getInt("verified_page_end", pageCount)
        val readPages = focus.getStringSet("verified_read_pages", emptySet()).orEmpty().mapNotNull { it.toIntOrNull() }
            .filter { it in rangeStart..rangeEnd }.toSet()
        if (readPages.isEmpty()) { showNoReadPages(); return }
        val grounded = allExcerpts.filter { it.page in readPages }
        val picked = buildQuestions(grounded)
        if (picked.size < 3) { showSummaryCheck(readPages); return }
        questions.clear(); questions.addAll(picked)
        questionIndex = 0; correctAnswers = 0; missedQuestions.clear()
        verificationDeadline = System.currentTimeMillis() + 90_000L
        startVerificationCountdown()
        showVerifiedQuestion()
    }

    private fun startVerificationCountdown() {
        verificationTick?.let { handler.removeCallbacks(it) }
        val task = object : Runnable {
            override fun run() {
                if (verificationDeadline <= 0L || isFinishing) return
                val remaining = verificationDeadline - System.currentTimeMillis()
                if (remaining <= 0L) { verificationDeadline = 0L; showReviewParagraph(missedQuestions.firstOrNull() ?: questions.getOrNull(questionIndex)); return }
                verifiedTimerView?.text = "${(remaining + 999L) / 1000L}s left · 3 questions max"
                handler.postDelayed(this, 500L)
            }
        }
        verificationTick = task
        handler.post(task)
    }

    private var verifiedTimerView: TextView? = null
    @Volatile private var quizTextReady = false

    private fun showVerifiedQuestion() {
        if (questionIndex !in questions.indices) { finishVerifiedQuiz(correctAnswers == 3); return }
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(22), dp(22), dp(16)); setBackgroundColor(BG) }
        body.addView(TextView(this).apply { text = "SHINOBU · VERIFIED FOCUS · ${questionIndex + 1}/3"; setTextColor(MINT); textSize = 14f; setPadding(0, 0, 0, dp(10)) })
        verifiedTimerView = TextView(this).apply { text = "90s · answer from your read pages"; setTextColor(0xFFBAC4D1.toInt()); textSize = 13f; setPadding(0, 0, 0, dp(14)) }
        body.addView(verifiedTimerView)
        val question = questions[questionIndex]
        body.addView(TextView(this).apply { text = question.prompt; setTextColor(Color.WHITE); textSize = 18f; setPadding(0, 0, 0, dp(12)) })
        val choices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var selection: String? = null
        question.options.forEachIndexed { i, option ->
            choices.addView(button("${('A' + i)}   $option") { selection = option; for (j in 0 until choices.childCount) choices.getChildAt(j).alpha = if (i == j) 1f else 0.65f }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(6) })
        }
        body.addView(choices)
        val feedback = TextView(this).apply { setTextColor(MINT); textSize = 14f; setPadding(0, dp(8), 0, dp(8)) }
        body.addView(feedback)
        body.addView(button("Check answer") {
            val answer = selection
            if (answer == null) feedback.text = "Choose one answer."
            else if (answer.equals(question.answer, true)) {
                correctAnswers++
                questionIndex++
                if (questionIndex == 3) { verificationDeadline = 0L; finishVerifiedQuiz(true) }
                else showVerifiedQuestion()
            } else {
                missedQuestions += question
                feedback.text = "Not quite. I’ll show the exact sentence so you can reread it."
                handler.postDelayed({ showReviewParagraph(question) }, 650L)
            }
        }, LinearLayout.LayoutParams(-1, 50))
        body.addView(skipButton(), LinearLayout.LayoutParams(-1, 44).apply { topMargin = dp(5) })
        setContentView(body)
    }

    private fun skipButton(): Button {
        val study = getSharedPreferences("study", MODE_PRIVATE)
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date())
        val available = study.getString("verification_skip_day", "") != today
        return button(if (available) "Skip today · mark unverified (1/day)" else "Skip used today · session stays unverified") {
            if (available) finishVerifiedQuiz(false, skipped = true)
            else Toast.makeText(this, "Today's skip has already been used. You can continue with the review.", Toast.LENGTH_SHORT).show()
        }.apply { isEnabled = available }
    }

    private fun showReviewParagraph(question: Question?) {
        verificationDeadline = 0L
        verificationTick?.let { handler.removeCallbacks(it) }; verificationTick = null
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(24), dp(20), dp(16)); setBackgroundColor(BG) }
        body.addView(TextView(this).apply { text = "A quick reread, then try again"; setTextColor(MINT); textSize = 22f; setPadding(0, 0, 0, dp(12)) })
        body.addView(TextView(this).apply { text = "Here is the exact paragraph from page ${question?.source?.page ?: "in your selected range"}:\n\n${question?.source?.paragraph ?: "Review the pages you selected and read during the session."}"; setTextColor(Color.WHITE); textSize = 16f; setPadding(0, 0, 0, dp(16)) })
        body.addView(button("Open page and reread for five minutes") {
            val page = question?.source?.page ?: getSharedPreferences("focus", MODE_PRIVATE).getInt("verified_page_start", 1)
            rereadUntil = System.currentTimeMillis() + 5 * 60_000L
            verificationUiOpen = false
            showReader(); renderPage(page - 1)
            handler.postDelayed({ if (!isFinishing && rereadUntil > 0L) { rereadUntil = 0L; beginVerifiedQuiz() } }, 5 * 60_000L)
            Toast.makeText(this, "Reread the source page for five minutes. Your three questions will return afterward.", Toast.LENGTH_LONG).show()
        }, LinearLayout.LayoutParams(-1, 52))
        body.addView(skipButton(), LinearLayout.LayoutParams(-1, 48).apply { topMargin = dp(8) })
        body.addView(button("Return to PDF") { showReader(); renderPage(pageIndex) }, LinearLayout.LayoutParams(-1, 48).apply { topMargin = dp(6) })
        setContentView(body)
    }

    private fun showSummaryCheck(readPages: Set<Int>) {
        verificationDeadline = 0L
        verificationTick?.let { handler.removeCallbacks(it) }; verificationTick = null
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(22), dp(24), dp(22), dp(20)); setBackgroundColor(BG) }
        body.addView(TextView(this).apply { text = "One-line recall check"; setTextColor(MINT); textSize = 23f; setPadding(0, 0, 0, dp(12)) })
        body.addView(TextView(this).apply { text = if (allExcerpts.isEmpty()) "This PDF has no clean selectable text. Write one sentence from memory about the pages you read, then confirm your recall." else "There were not enough grounded questions from the pages you read. Summarize those pages in one sentence from memory."; setTextColor(Color.WHITE); textSize = 16f; setPadding(0, 0, 0, dp(12)) })
        val summary = android.widget.EditText(this).apply { hint = "One-line summary"; setSingleLine(true); filters = arrayOf(android.text.InputFilter.LengthFilter(200)) }
        body.addView(summary, LinearLayout.LayoutParams(-1, dp(54)))
        body.addView(button("Confirm one-line recall") {
            if (summary.text.toString().trim().split(Regex("\\s+")).size < 6) Toast.makeText(this, "Add a specific one-line summary first.", Toast.LENGTH_SHORT).show()
            else finishVerifiedQuiz(true, summaryCheck = true)
        }, LinearLayout.LayoutParams(-1, 52).apply { topMargin = dp(10) })
        body.addView(skipButton(), LinearLayout.LayoutParams(-1, 48).apply { topMargin = dp(8) })
        body.addView(TextView(this).apply { text = "Pages opened during this session: ${readPages.sorted().joinToString().ifBlank { "none recorded" }}"; setTextColor(0xFF9AA4B5.toInt()); textSize = 12f; setPadding(0, dp(10), 0, 0) })
        setContentView(body)
    }

    private fun showNoReadPages() {
        verificationDeadline = 0L
        body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(dp(22), dp(24), dp(22), dp(20)); setBackgroundColor(BG) }
        body.addView(TextView(this).apply { text = "No selected pages were read during the session"; setTextColor(MINT); textSize = 22f; gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(14)) })
        body.addView(TextView(this).apply { text = "This session cannot be verified from pages that were not opened. You can leave it labeled unverified; it will earn no XP or streak credit."; setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(18)) })
        body.addView(button("Leave session unverified") { setResult(RESULT_OK, Intent().putExtra(EXTRA_UNVERIFIED, true)); finish() }, LinearLayout.LayoutParams(-1, 52))
        body.addView(skipButton(), LinearLayout.LayoutParams(-1, 46).apply { topMargin = dp(8) })
        setContentView(body)
    }

    private fun finishVerifiedQuiz(passed: Boolean, skipped: Boolean = false, summaryCheck: Boolean = false) {
        verificationDeadline = 0L
        verificationTick?.let { handler.removeCallbacks(it) }; verificationTick = null
        if (passed) {
            val focus = getSharedPreferences("focus", MODE_PRIVATE)
            if (focus.getBoolean("session_completion_pending", false)) {
                val readPages = focus.getStringSet("verified_read_pages", emptySet()).orEmpty()
                if (readPages.isEmpty()) { Toast.makeText(this, "Read at least one page in the selected range before verifying.", Toast.LENGTH_LONG).show(); showReader(); return }
            }
            val result = Intent().putExtra(EXTRA_VERIFIED_SESSION, true).putExtra("summary_check", summaryCheck)
                .putExtra(EXTRA_NAME, pdfTitle).putExtra(EXTRA_URI, uri.toString())
                .putExtra(EXTRA_MINUTES, focus.getInt("completed_session_minutes", focus.getInt("session_minutes", 0)))
            setResult(RESULT_OK, result)
        } else if (skipped) {
            val study = getSharedPreferences("study", MODE_PRIVATE)
            study.edit().putString("verification_skip_day", java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date())).apply()
            setResult(RESULT_OK, intent.putExtra(EXTRA_UNVERIFIED, true))
        }
        finish()
    }

    private fun showQuestion() {
        body.removeAllViews()
        body.addView(TextView(this).apply { text = "PDF CHECK-IN  ·  ${questionIndex + 1} / ${questions.size}"; setTextColor(MINT); textSize = 13f; setPadding(0, 0, 0, 18) })
        body.addView(TextView(this).apply { text = "Pass mark: 3/3 correct. Wrong answers can be retried; reopen this PDF for a fresh set."; setTextColor(0xFF9AA4B5.toInt()); textSize = 12f; setPadding(0, 0, 0, 12) })
        body.addView(TextView(this).apply { text = questions[questionIndex].prompt; setTextColor(Color.WHITE); textSize = 19f; setPadding(0, 8, 0, 20) })
        selectedAnswer = null
        val choices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        questions[questionIndex].options.forEachIndexed { i, option ->
            val radio = Button(this).apply {
                text = "${('A' + i)}   $option"
                isAllCaps = false
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setTextColor(Color.WHITE)
                background = rounded(PANEL)
                setOnClickListener {
                    selectedAnswer = option
                    for (j in 0 until choices.childCount) (choices.getChildAt(j) as Button).alpha = if (j == i) 1f else 0.65f
                }
            }
            choices.addView(radio, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(9) })
        }
        body.addView(choices)
        val feedback = TextView(this).apply { setTextColor(MINT); textSize = 14f; setPadding(0, 8, 0, 10) }
        body.addView(feedback)
        lateinit var checkButton: Button
        checkButton = button("Check answer") {
            val answer = selectedAnswer
            if (answer == null) { feedback.text = "Choose an answer to continue." }
            else if (answer == questions[questionIndex].answer) {
                feedback.text = "Correct — that detail is in your PDF."
                checkButton.text = if (questionIndex == questions.lastIndex) "Finish quiz" else "Next question"
                checkButton.setOnClickListener {
                    if (questionIndex == questions.lastIndex) showQuizComplete() else { questionIndex++; showQuestion() }
                }
            } else feedback.text = "Not quite. Check the sentence on the page and try again."
        }
        body.addView(checkButton, LinearLayout.LayoutParams(-1, 52))
        body.addView(button("Back to PDF") { showReader(); renderPage(pageIndex) }, LinearLayout.LayoutParams(-1, 48))
        setContentView(body)
    }

    private fun showQuizComplete() {
        body.removeAllViews()
        body.gravity = Gravity.CENTER
        body.addView(TextView(this).apply { text = "PDF understood ✓"; setTextColor(MINT); textSize = 27f; gravity = Gravity.CENTER; setPadding(4, 18, 4, 10) })
        body.addView(TextView(this).apply { text = "You got all ${questions.size} questions right. This PDF is complete."; setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER; setPadding(10, 8, 10, 24) })
        body.addView(button("Done") {
            if (verifyMode) {
                setResult(RESULT_OK, intent.putExtra(EXTRA_VERIFIED_SESSION, true))
                finish()
                return@button
            }
            val completedAt = System.currentTimeMillis()
            val elapsed = accumulatedMs + if (resumedAt > 0) completedAt - resumedAt else 0L
            val intervals = activeIntervals.toMutableList()
            if (resumedAt > 0 && completedAt > resumedAt) { intervals += resumedAt; intervals += completedAt }
            setResult(RESULT_OK, intent.putExtra(EXTRA_NAME, pdfTitle)
                .putExtra(EXTRA_MINUTES, (elapsed / 60_000L).toInt())
                .putExtra(EXTRA_URI, uri.toString())
                .putExtra(EXTRA_ACTIVE_INTERVALS, intervals.toLongArray()))
            finish()
        }, LinearLayout.LayoutParams(-1, 54))
        setContentView(body)
    }

    private fun button(label: String, action: () -> Unit): Button = Button(this).apply {
        text = label
        isAllCaps = false
        setTextColor(Color.WHITE)
        background = rounded(PANEL)
        setOnClickListener { action() }
    }
    private fun rounded(color: Int) = android.graphics.drawable.GradientDrawable().apply { setColor(color); cornerRadius = dp(15).toFloat(); setStroke(dp(1), 0xFF3B4352.toInt()) }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onPause() {
        markCurrentPageRead(System.currentTimeMillis())
        pageViewedAt = 0L
        super.onPause()
        getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("study_screen_active", false).apply()
        if (resumedAt > 0) {
            val endedAt = System.currentTimeMillis()
            accumulatedMs += endedAt - resumedAt
            if (endedAt > resumedAt) { activeIntervals += resumedAt; activeIntervals += endedAt }
            resumedAt = 0
        }
    }
    override fun onResume() {
        super.onResume()
        getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("study_screen_active", true).apply()
        if (resumedAt == 0L) resumedAt = System.currentTimeMillis()
        if (pageViewedAt == 0L && !verificationUiOpen) pageViewedAt = System.currentTimeMillis()
        if (verifiedStarted) checkVerifiedSessionTask()
    }
    override fun onDestroy() {
        verificationTick?.let { handler.removeCallbacks(it) }; verificationTick = null
        videoWeb?.apply { stopLoading(); loadUrl("about:blank"); destroy() }; videoWeb = null
        try { renderer?.close() } catch (_: Exception) { }
        try { descriptor?.close() } catch (_: Exception) { }
        super.onDestroy()
    }
}
