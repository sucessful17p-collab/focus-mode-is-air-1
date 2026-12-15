package com.studyguard.focus

import android.app.Activity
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
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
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
        private const val BG = 0xFF10131B.toInt()
        private const val PANEL = 0xFF191E29.toInt()
        private const val MINT = 0xFFB5F2D2.toInt()
    }
    private data class Excerpt(val page: Int, val text: String)
    private data class Question(val prompt: String, val options: List<String>, val answer: String)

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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        uri = intent.data ?: run { finish(); return }
        pdfTitle = intent.getStringExtra(EXTRA_NAME) ?: "Study PDF"
        selectedVideoId = intent.getStringExtra(EXTRA_VIDEO_ID)?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{6,20}")) }
        resumedAt = System.currentTimeMillis()
        showLoading()
        try {
            descriptor = contentResolver.openFileDescriptor(uri, "r")
            renderer = descriptor?.let(::PdfRenderer)
            pageCount = renderer?.pageCount ?: 0
            if (pageCount == 0) error("This PDF has no pages")
            showReader()
            renderPage(0)
        } catch (e: Exception) {
            Toast.makeText(this, "Could not open this PDF: ${e.message ?: "unsupported file"}", Toast.LENGTH_LONG).show()
            finish()
            return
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
        videoToggle = button("Play study video audio while reading") { togglePdfVideo() }
        body.addView(videoToggle, LinearLayout.LayoutParams(-1, 48).apply { topMargin = dp(8); bottomMargin = dp(6) })
        videoAudioHint = TextView(this).apply {
            text = "The selected lesson opens in a small player above this PDF. Tap YouTube’s Play button to start audible playback."
            setTextColor(0xFF9AA4B5.toInt()); textSize = 12f; setPadding(4, 0, 4, dp(6))
        }
        body.addView(videoAudioHint)
        videoPanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.BLACK); visibility = ViewGroup.GONE }
        body.addView(videoPanel, LinearLayout.LayoutParams(-1, dp(170)).apply { bottomMargin = dp(8) })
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
        quizButton = button("Done — take quiz") { beginQuiz() }.apply { isEnabled = false }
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
        pageIndex = index.coerceIn(0, pdf.pageCount - 1)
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
                    val text = stripper.getText(pdf).replace(Regex("\\s+"), " ").trim()
                    val sentences = text.split(Regex("(?<=[.!?])\\s+|(?<=;)\\s+"))
                        .map { it.trim(' ', '\t', '\n', '•', '-', '–') }
                        .filter { it.split(Regex("\\s+")).size >= 7 && it.length in 35..260 }
                    sentences.forEach { found += Excerpt(page, it) }
                }
            }
        } catch (_: Exception) {
            // A scanned or encrypted PDF may not expose extractable text; it cannot produce a source-based quiz.
        } finally { try { document?.close() } catch (_: Exception) { } }
        val stop = setOf("about", "after", "again", "also", "among", "because", "before", "being", "between", "could", "first", "from", "have", "into", "more", "most", "other", "should", "their", "there", "these", "those", "through", "under", "using", "very", "which", "while", "where", "would", "your", "this", "that", "they", "them", "then", "than", "when", "what", "with", "were", "will", "into", "such", "each", "many", "some", "only")
        val terms = found.flatMap { Regex("[A-Za-z][A-Za-z-]{4,}").findAll(it.text).map { m -> m.value }.toList() }
            .filter { it.lowercase(Locale.ROOT) !in stop }.distinctBy { it.lowercase(Locale.ROOT) }
        if (terms.size < 4 || found.isEmpty()) return
        val random = found.shuffled().iterator()
        val used = mutableSetOf<String>()
        while (random.hasNext() && questions.size < 3) {
            val excerpt = random.next()
            val words = Regex("[A-Za-z][A-Za-z-]{4,}").findAll(excerpt.text).toList()
            val target = words.firstOrNull { it.value.lowercase(Locale.ROOT) !in stop } ?: continue
            val answer = target.value
            if (!used.add(answer.lowercase(Locale.ROOT))) continue
            val blanks = excerpt.text.replaceRange(target.range, "________")
            val options = (terms.filter { it.lowercase(Locale.ROOT) != answer.lowercase(Locale.ROOT) }.shuffled().take(3) + answer).shuffled()
            questions += Question("Which word completes this sentence from page ${excerpt.page}?\n\n$blanks", options, answer)
        }
        runOnUiThread {
            if (isFinishing || !::quizButton.isInitialized) return@runOnUiThread
            quizButton.isEnabled = true
            quizStatus.text = if (questions.size >= 3) "Quiz ready · pass mark 3/3. Wrong answers can be retried; reopen this PDF for a fresh question set." else "This PDF needs selectable text and enough detail for a quiz. Scanned PDFs aren't supported yet."
        }
    }

    private fun beginQuiz() {
        if (videoWeb != null) togglePdfVideo()
        if (questions.size < 3) {
            Toast.makeText(this, "I couldn't make a three-question quiz from this PDF's text. Scanned or image-only PDFs aren't supported yet.", Toast.LENGTH_LONG).show()
            return
        }
        questionIndex = 0
        showQuestion()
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
        super.onPause()
        getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("study_screen_active", false).apply()
        if (resumedAt > 0) {
            val endedAt = System.currentTimeMillis()
            accumulatedMs += endedAt - resumedAt
            if (endedAt > resumedAt) { activeIntervals += resumedAt; activeIntervals += endedAt }
            resumedAt = 0
        }
    }
    override fun onResume() { super.onResume(); getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("study_screen_active", true).apply(); if (resumedAt == 0L) resumedAt = System.currentTimeMillis() }
    override fun onDestroy() {
        videoWeb?.apply { stopLoading(); loadUrl("about:blank"); destroy() }; videoWeb = null
        try { renderer?.close() } catch (_: Exception) { }
        try { descriptor?.close() } catch (_: Exception) { }
        super.onDestroy()
    }
}
