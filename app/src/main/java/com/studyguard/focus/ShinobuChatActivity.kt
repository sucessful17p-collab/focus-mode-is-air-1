package com.studyguard.focus

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.speech.RecognizerIntent
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.RelativeSizeSpan
import android.text.style.StyleSpan
import android.text.style.TypefaceSpan
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** User-started conversational study guide. Microphone is used only after an explicit tap. */
class ShinobuChatActivity : Activity() {
    companion object {
        const val EXTRA_VIDEO_TRANSCRIPT = "com.studyguard.focus.VIDEO_TRANSCRIPT"
        const val EXTRA_VIDEO_TITLE = "com.studyguard.focus.VIDEO_TITLE"
    }
    private lateinit var scroll: ScrollView
    private lateinit var transcript: LinearLayout
    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var mouth: View
    private lateinit var portrait: ImageView
    private lateinit var avatar: FrameLayout
    private lateinit var sendButton: Button
    private lateinit var stopButton: Button
    private lateinit var muteButton: Button
    private lateinit var regenButton: Button
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var listening = false
    private var voiceMuted = false
    @Volatile private var inFlight = false
    @Volatile private var cancelledByUser = false
    @Volatile private var activeConnection: HttpURLConnection? = null
    private val chatHistory = ArrayList<Pair<String, String>>()
    private var lastQuestion = ""
    private var lastReplyBubble: TextView? = null
    private var videoTranscript = ""
    private val voiceRequest = 781
    private val micPermissionRequest = 782
    private val lipHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var lipTask: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(25, 20, 35)
        window.navigationBarColor = Color.rgb(25, 20, 35)
        videoTranscript = intent.getStringExtra(EXTRA_VIDEO_TRANSCRIPT).orEmpty().take(24_000)
        tts = TextToSpeech(this) { result ->
            ttsReady = result == TextToSpeech.SUCCESS
            if (ttsReady) tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) { if (utteranceId == "shinobu-reply") runOnUiThread { animateLips() } }
                override fun onDone(utteranceId: String?) { if (utteranceId == "shinobu-reply") runOnUiThread { stopLips() } }
                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) { if (utteranceId == "shinobu-reply") runOnUiThread { stopLips() } }
                override fun onError(utteranceId: String?, errorCode: Int) { if (utteranceId == "shinobu-reply") runOnUiThread { stopLips() } }
            })
        }
        buildScreen()
        if (videoTranscript.isNotBlank()) {
            val title = intent.getStringExtra(EXTRA_VIDEO_TITLE).orEmpty().ifBlank { "your selected video" }
            addMessage("Shinobu", "I’ve loaded captions from $title. I’ll summarize what they say, then you can ask me follow-up questions about the video.")
            input.post {
                input.setText("Summarize this video in five concise bullet points. Then list key terms and one review question. Use the transcript timestamps when useful, and do not add facts that the captions do not support.")
                sendQuestion()
            }
        } else {
            addMessage("Shinobu", "Hello! Ask me about your timetable, focus progress, or a study question. You can type, or tap Talk to use Android speech recognition. I only listen after you ask me to.")
        }
        val companionPrefs = getSharedPreferences("companion", MODE_PRIVATE)
        if (companionPrefs.getBoolean("ollama_enabled", false) && OllamaLocal.isWifiConnected(this)) {
            val base = companionPrefs.getString("ollama_base_url", "").orEmpty()
            val model = companionPrefs.getString("ollama_model", "").orEmpty()
            Thread { OllamaLocal.prewarm(base, model) }.apply { name = "StudyGuard-Ollama-Prewarm"; isDaemon = true; start() }
        }
    }

    private fun buildScreen() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(12))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xFF17121F.toInt(), 0xFF35213C.toInt(), 0xFF11131B.toInt()))
        }
        root.addView(TextView(this).apply {
            text = "Shinobu · study companion"; setTextColor(Color.WHITE); textSize = 21f
            typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, dp(46)))

        avatar = FrameLayout(this).apply {
            background = rounded(0xFF251D31.toInt(), 22, 0xFFD5A7F3.toInt())
            clipToOutline = true
        }
        portrait = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = "Shinobu, your study companion" }
        try { assets.open("companion_shinobu.png").use { portrait.setImageBitmap(BitmapFactory.decodeStream(it)) } } catch (_: Exception) { }
        avatar.addView(portrait, FrameLayout.LayoutParams(-1, -1))
        mouth = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFFC45C85.toInt()) }
            alpha = 0.12f
        }
        avatar.addView(mouth, FrameLayout.LayoutParams(dp(18), dp(5), Gravity.TOP or Gravity.LEFT))
        avatar.post { positionMouth() }
        root.addView(avatar, LinearLayout.LayoutParams(-1, 0, 4f).apply { bottomMargin = dp(12) })

        scroll = ScrollView(this).apply { isFillViewport = true; background = rounded(0xCC17141E.toInt(), 18, 0x665C4967) }
        transcript = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10)) }
        scroll.addView(transcript)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 3f).apply { bottomMargin = dp(8) })

        status = TextView(this).apply { text = if (videoTranscript.isNotBlank()) "Video captions are included in Shinobu’s Ollama request. You can ask follow-up questions below." else "Tap Talk to dictate. Timetable and progress help work offline; open-ended answers use your configured model or HTTPS backend."; setTextColor(0xFFD8C9DF.toInt()); textSize = 12f; gravity = Gravity.CENTER; setPadding(dp(4), dp(4), dp(4), dp(6)) }
        root.addView(status, LinearLayout.LayoutParams(-1, -2))
        input = EditText(this).apply {
            hint = "Ask Shinobu a question"; setTextColor(Color.WHITE); setHintTextColor(0xFFB8A9BE.toInt())
            textSize = 16f; setPadding(dp(14), dp(10), dp(14), dp(10)); minHeight = dp(52)
            background = rounded(0xFF2A2432.toInt(), 15, 0xFF745F80.toInt())
        }
        root.addView(input, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(Button(this).apply { text = "Talk"; isAllCaps = false; setOnClickListener { startVoiceInput() } }, LinearLayout.LayoutParams(0, dp(50), 1f).apply { rightMargin = dp(4) })
        sendButton = Button(this).apply { text = "Send"; isAllCaps = false; setOnClickListener { sendQuestion() } }
        actions.addView(sendButton, LinearLayout.LayoutParams(0, dp(50), 1f).apply { leftMargin = dp(4); rightMargin = dp(4) })
        stopButton = Button(this).apply { text = "Stop"; isAllCaps = false; visibility = View.GONE; setOnClickListener { stopGeneration() } }
        actions.addView(stopButton, LinearLayout.LayoutParams(0, dp(50), 1f).apply { leftMargin = dp(4); rightMargin = dp(4) })
        muteButton = Button(this).apply { text = "Voice on"; isAllCaps = false; setOnClickListener { toggleMute() } }
        actions.addView(muteButton, LinearLayout.LayoutParams(0, dp(50), 1f).apply { leftMargin = dp(4); rightMargin = dp(4) })
        regenButton = Button(this).apply { text = "Regen"; isAllCaps = false; visibility = View.GONE; setOnClickListener { regenerateOrRetry() } }
        actions.addView(regenButton, LinearLayout.LayoutParams(0, dp(50), 1f).apply { leftMargin = dp(4) })
        root.addView(actions, LinearLayout.LayoutParams(-1, dp(50)))
        root.addView(Button(this).apply {
            text = "Close · return to my study app"; isAllCaps = false
            setOnClickListener { tts?.stop(); finish() }
        }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(6) })
        setContentView(root)
        // Gentle breathing motion keeps the portrait alive without covering study controls.
        avatar.animate().translationY(dp(3).toFloat()).setDuration(1100).withEndAction {
            if (!isFinishing) avatar.animate().translationY(0f).setDuration(1100).withEndAction {
                if (!isFinishing) startIdleMotion()
            }.start()
        }.start()
    }

    private fun startIdleMotion() {
        if (isFinishing) return
        avatar.animate().translationY(dp(3).toFloat()).setDuration(1100).withEndAction {
            if (!isFinishing) avatar.animate().translationY(0f).setDuration(1100).withEndAction { startIdleMotion() }.start()
        }.start()
    }

    /** Position the talking mouth over the portrait's lips after FIT_CENTER has laid out the image. */
    private fun positionMouth() {
        val drawable = portrait.drawable ?: return
        if (avatar.width <= 0 || avatar.height <= 0 || drawable.intrinsicWidth <= 0 || drawable.intrinsicHeight <= 0) return
        val fit = minOf(avatar.width.toFloat() / drawable.intrinsicWidth, avatar.height.toFloat() / drawable.intrinsicHeight)
        val left = (avatar.width - drawable.intrinsicWidth * fit) / 2f
        val top = (avatar.height - drawable.intrinsicHeight * fit) / 2f
        val mouthWidth = (30f * fit).toInt().coerceAtLeast(dp(12))
        val mouthHeight = (11f * fit).toInt().coerceAtLeast(dp(4))
        val params = mouth.layoutParams as FrameLayout.LayoutParams
        params.width = mouthWidth; params.height = mouthHeight
        mouth.layoutParams = params
        // Lips in the supplied 600x667 portrait are centered near (370, 237).
        mouth.x = left + 370f * fit - mouthWidth / 2f
        mouth.y = top + 237f * fit - mouthHeight / 2f
    }

    private fun startVoiceInput() {
        if (listening) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), micPermissionRequest)
            return
        }
        launchRecognizer()
    }

    private fun launchRecognizer() {
        try {
            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
                putExtra(RecognizerIntent.EXTRA_PROMPT, "Ask Shinobu a study question")
            }
            listening = true
            status.text = "Listening now · tap stop on the system voice screen when finished."
            startActivityForResult(intent, voiceRequest)
        } catch (_: Exception) {
            listening = false
            status.text = "Voice input is not available on this device. You can type instead."
        }
    }

    @Deprecated("Uses the system speech recognizer result API for compatibility with older Android versions.")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == voiceRequest) {
            listening = false
            val spoken = data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
            if (resultCode == RESULT_OK && spoken.isNotBlank()) { input.setText(spoken); sendQuestion() }
            else status.text = "No speech captured. Type your question or tap Talk again."
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == micPermissionRequest) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) launchRecognizer()
            else status.text = "Microphone permission was declined. Typed chat still works."
        }
    }

    private fun setSending(sending: Boolean) {
        inFlight = sending
        sendButton.isEnabled = !sending
        stopButton.visibility = if (sending) View.VISIBLE else View.GONE
        if (sending) regenButton.visibility = View.GONE
    }

    private fun isNearBottom(): Boolean {
        if (!::scroll.isInitialized || scroll.childCount == 0) return true
        val contentBottom = scroll.getChildAt(0).bottom
        return contentBottom - (scroll.scrollY + scroll.height) <= dp(80)
    }

    private fun scrollToBottomIfNear(force: Boolean = false) {
        if (!::scroll.isInitialized) return
        if (force || isNearBottom()) scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    private fun regenerateOrRetry() {
        if (inFlight || lastQuestion.isBlank()) return
        val isRetry = regenButton.text.toString() == "Retry"
        if (!isRetry) {
            synchronized(chatHistory) {
                if (chatHistory.size >= 2 && chatHistory.last().first == "assistant") {
                    chatHistory.removeAt(chatHistory.lastIndex)
                    chatHistory.removeAt(chatHistory.lastIndex)
                }
            }
        }
        sendQuestionText(lastQuestion, addUserBubble = false, temperature = if (isRetry) 0.3f else 0.6f, reuseBubble = lastReplyBubble)
    }

    private fun stopGeneration() {
        cancelledByUser = true
        val conn = activeConnection
        activeConnection = null
        Thread { try { conn?.disconnect() } catch (_: Exception) { } }.apply { isDaemon = true; start() }
        tts?.stop()
        stopLips()
        status.text = "Stopped."
    }

    private fun toggleMute() {
        voiceMuted = !voiceMuted
        if (voiceMuted) {
            tts?.stop()
            stopLips()
        }
        muteButton.text = if (voiceMuted) "Muted" else "Voice on"
    }

    private fun trimHistory() {
        while (chatHistory.size > 12) chatHistory.removeAt(0)
        while (chatHistory.isNotEmpty() && chatHistory.first().first != "user") chatHistory.removeAt(0)
    }

    private fun sendQuestion() {
        if (inFlight) return
        val question = input.text.toString().trim().take(1200)
        if (question.isBlank()) { input.error = "Write a question first"; return }
        input.text.clear()
        sendQuestionText(question, addUserBubble = true, temperature = 0.3f, reuseBubble = null)
    }

    private fun sendQuestionText(question: String, addUserBubble: Boolean, temperature: Float, reuseBubble: TextView?) {
        if (inFlight) return
        lastQuestion = question
        if (addUserBubble) addMessage("You", question)
        cancelledByUser = false
        setSending(true)
        status.text = "Shinobu is thinking…"
        statusText = "Could not reach your AI backend. Check the HTTPS URL and connection, then try again."
        val historySnapshot = synchronized(chatHistory) { chatHistory.toList() }
        val streamText = StringBuilder()
        Thread {
            var answer: String? = null
            var offlineAnswer = false
            var connection: HttpURLConnection? = null
            var streamBubble: TextView? = reuseBubble
            var stats: OllamaLocal.OllamaStats? = null
            var lastUiUpdate = 0L
            try {
                val prefs = getSharedPreferences("companion", MODE_PRIVATE)
                val endpoint = prefs.getString("endpoint", "").orEmpty().trim()
                val useOllama = prefs.getBoolean("ollama_enabled", false)
                if (videoTranscript.isNotBlank() && !useOllama) {
                    throw IllegalStateException("Enable Ollama in Shinobu study guide settings to summarize or ask questions about this video transcript.")
                }
                if (useOllama) {
                    val focus = getSharedPreferences("focus", MODE_PRIVATE)
                    val context = JSONObject().put("task", currentTask(prefs.getString("schedule", "").orEmpty()))
                        .put("timetable", prefs.getString("schedule", "").orEmpty())
                        .put("stats", companionStats())
                        .put("focus_active", focus.getBoolean("monitoring", false))
                        .put("in_study_screen", focus.getBoolean("study_screen_active", false))
                    val videoInstruction = if (videoTranscript.isNotBlank()) " A timestamped video transcript is provided below. For video questions, answer only from that transcript, cite timestamps where possible, say when it does not contain the answer, and do not invent details." else ""
                    val transcriptNote = if (videoTranscript.isNotBlank()) "\nTIMESTAMPED VIDEO TRANSCRIPT:\n${videoTranscript.take(4000)}" else ""
                    val systemPrompt = "You are Shinobu, a warm, concise study companion. Answer directly and accurately, explain study reasoning clearly, and use only the supplied timetable and study stats. Never claim to observe attention or device behavior. If uncertain, say so. Keep the answer under 600 words.$videoInstruction Supplied app context: $context$transcriptNote"
                    val userPrompt = if (videoTranscript.isNotBlank() && historySnapshot.isEmpty()) "$question\n\nTIMESTAMPED VIDEO TRANSCRIPT (caption source):\n$videoTranscript" else question
                    val ctxSize = if (videoTranscript.isNotBlank() || historySnapshot.isNotEmpty()) 8192 else 2048
                    answer = OllamaLocal.chatStream(
                        prefs.getString("ollama_base_url", "").orEmpty(),
                        prefs.getString("ollama_model", "").orEmpty(),
                        systemPrompt,
                        userPrompt,
                        numPredict = 900,
                        numCtx = ctxSize,
                        keepAlive = "30m",
                        temperature = temperature,
                        history = historySnapshot,
                        onConnection = { conn -> activeConnection = conn; connection = conn },
                        onStats = { stats = it }
                    ) { partial ->
                        streamText.setLength(0)
                        streamText.append(partial)
                        val now = System.currentTimeMillis()
                        if (now - lastUiUpdate >= 100L) {
                            lastUiUpdate = now
                            runOnUiThread {
                                val bubble = streamBubble ?: addMessage("Shinobu", partial).also { streamBubble = it; lastReplyBubble = it }
                                bubble.text = renderBubbleText("Shinobu", partial)
                                scrollToBottomIfNear()
                            }
                        }
                    }
                } else if (endpoint.isBlank()) {
                    answer = localCompanionReply(question)
                    offlineAnswer = answer != null
                    if (answer == null) throw IllegalStateException("Offline Shinobu can answer timetable and progress questions. Configure an AI backend for open-ended study questions.")
                } else {
                    if (!endpoint.startsWith("https://", true)) throw IllegalStateException("Save your HTTPS AI backend URL in Shinobu settings first.")
                    val focus = getSharedPreferences("focus", MODE_PRIVATE)
                    val context = JSONObject().put("task", currentTask(prefs.getString("schedule", "").orEmpty()))
                        .put("timetable", prefs.getString("schedule", "").orEmpty())
                        .put("stats", companionStats())
                        .put("focus_active", focus.getBoolean("monitoring", false))
                        .put("in_study_screen", focus.getBoolean("study_screen_active", false))
                        .put("self_report", "User explicitly asked Shinobu: ${question.take(800)}")
                    val body = JSONObject().put("message", "You are Shinobu, a warm, concise study companion. Answer the user's question directly and accurately. For study questions, explain the key reasoning clearly. Use timetable and stats only as supplied; never claim to observe attention or device behavior. If uncertain, say so. Keep the answer under 600 words.")
                        .put("context", context)
                    val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"; connectTimeout = 12_000; readTimeout = 20_000; doOutput = true
                        instanceFollowRedirects = false
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    }
                    connection = conn
                    activeConnection = conn
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    if (conn.responseCode in 200..299) {
                        answer = JSONObject(conn.inputStream.bufferedReader().use { it.readText().take(100_000) }).optString("reply").take(5000).ifBlank { null }
                    } else throw IllegalStateException("AI backend returned HTTP ${conn.responseCode}.")
                }
            } catch (e: Exception) {
                if (!cancelledByUser) {
                    statusText = if (getSharedPreferences("companion", MODE_PRIVATE).getBoolean("ollama_enabled", false))
                        e.message ?: "Could not reach Ollama. Check Wi-Fi, Ollama, and firewall."
                    else e.message ?: "Could not reach your AI backend."
                }
            }
            finally {
                activeConnection = null
                try { connection?.disconnect() } catch (_: Exception) { }
            }
            runOnUiThread {
                setSending(false)
                val reply = answer
                if (cancelledByUser) {
                    val partial = streamText.toString().trim()
                    if (partial.isNotEmpty()) {
                        synchronized(chatHistory) {
                            chatHistory.add("user" to question)
                            chatHistory.add("assistant" to partial)
                            trimHistory()
                        }
                        val bubble = streamBubble
                        if (bubble != null) {
                            bubble.text = renderBubbleText("Shinobu", "$partial\n\n[stopped]")
                            lastReplyBubble = bubble
                        }
                    }
                    regenButton.text = "Retry"
                    regenButton.visibility = View.VISIBLE
                    status.text = "Generation stopped."
                } else if (reply != null) {
                    synchronized(chatHistory) {
                        chatHistory.add("user" to question)
                        chatHistory.add("assistant" to reply)
                        trimHistory()
                    }
                    val bubble = streamBubble
                    if (bubble != null) {
                        bubble.text = renderBubbleText("Shinobu", reply)
                        lastReplyBubble = bubble
                    } else {
                        lastReplyBubble = addMessage("Shinobu", reply)
                    }
                    scrollToBottomIfNear()
                    val statSuffix = stats?.let { String.format(Locale.US, " · %d tok · %.1f tok/s", it.evalCount, it.tokensPerSec) }.orEmpty()
                    status.text = when {
                        offlineAnswer -> "Offline study guide · no AI backend request was made."
                        getSharedPreferences("companion", MODE_PRIVATE).getBoolean("ollama_enabled", false) -> "Answered by Ollama$statSuffix · voice on phone."
                        else -> "Answered by your configured backend · voice is spoken on this phone."
                    }
                    regenButton.text = "Regen"
                    regenButton.visibility = if (offlineAnswer) View.GONE else View.VISIBLE
                    speak(reply)
                } else {
                    val partial = streamText.toString().trim()
                    val bubble = streamBubble
                    if (partial.isNotEmpty() && bubble != null) {
                        bubble.text = renderBubbleText("Shinobu", "$partial\n\n[interrupted]")
                        lastReplyBubble = bubble
                    }
                    regenButton.text = "Retry"
                    regenButton.visibility = View.VISIBLE
                    status.text = statusText
                }
            }
        }.apply { name = "StudyGuard-Shinobu-Chat"; isDaemon = true; start() }
    }

    @Volatile private var statusText = "Could not reach your AI backend. Check the HTTPS URL and connection, then try again."

    /** Small, honest offline help for app-owned study data; this is not a language model. */
    private fun localCompanionReply(question: String): String? {
        val q = question.lowercase(Locale.ROOT)
        val prefs = getSharedPreferences("companion", MODE_PRIVATE)
        val schedule = prefs.getString("schedule", "").orEmpty()
        val task = currentTask(schedule)
        if (q.matches(Regex(".*\\b(hi|hello|hey)\\b.*")))
            return "Hi! I’m here to help you stay with your plan. Your next task is: $task."
        if (listOf("progress", "stats", "minutes", "streak", "xp", "how much").any { q.contains(it) }) {
            val study = getSharedPreferences("study", MODE_PRIVATE)
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val minutes = try { JSONObject(study.getString("daily_minutes", "{}")) } catch (_: Exception) { JSONObject() }
            val sessions = try { JSONObject(study.getString("daily_sessions", "{}")) } catch (_: Exception) { JSONObject() }
            return "Today you have ${minutes.optInt(date, 0)} study minutes and ${sessions.optInt(date, 0)} sessions. You have ${study.getInt("xp", 0)} XP and ${study.getInt("finished_sessions", 0)} finished sessions. Your next task is: $task."
        }
        if (listOf("timetable", "next task", "what should", "what do i", "schedule", "plan").any { q.contains(it) }) {
            val upcoming = schedule.lineSequence().mapNotNull { line ->
                val parts = line.split('|', limit = 2)
                if (parts.size == 2 && parts[0].trim().matches(Regex("(?:[01]\\d|2[0-3]):[0-5]\\d")) && parts[1].isNotBlank()) "${parts[0].trim()} · ${parts[1].trim()}" else null
            }.take(5).joinToString("\n")
            return if (upcoming.isBlank()) "Your timetable is empty. Add tasks in Shinobu study guide settings. For now, choose one subject and work on it for 10 minutes."
                else "Your next task is: $task. Here is the timetable you saved:\n$upcoming"
        }
        if (listOf("start", "stuck", "distract", "motivat", "catch up", "focus").any { q.contains(it) })
            return "Make the start small: open $task and work on one problem or one page for five minutes. After that, decide on the next step."
        return null
    }

    private fun speak(text: String) {
        if (voiceMuted) return
        if (ttsReady) {
            val maxLen = TextToSpeech.getMaxSpeechInputLength().coerceAtLeast(1000)
            val clean = formatMathUnicode(text)
                .replace(Regex("[*`#_>]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
                .take(maxLen)
            val sentences = clean.split(Regex("(?<=[.!?])\\s+")).filter { it.isNotBlank() }
            if (sentences.isEmpty()) return
            sentences.forEachIndexed { idx, sentence ->
                val mode = if (idx == 0) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD
                tts?.speak(sentence, mode, null, "shinobu-reply")
            }
        } else status.text = "Answer ready. Text-to-speech is unavailable on this device."
    }

    private fun animateLips() {
        positionMouth()
        avatar.animate().cancel()
        avatar.scaleX = 1f; avatar.scaleY = 1f
        lipTask?.let { lipHandler.removeCallbacks(it) }
        val pulse = object : Runnable {
            var open = false
            override fun run() {
                if (isFinishing || tts?.isSpeaking != true) { stopLips(); return }
                open = !open
                mouth.scaleY = if (open) 1.65f else 0.62f
                mouth.scaleX = if (open) 1.12f else 0.92f
                mouth.alpha = if (open) 0.9f else 0.28f
                avatar.scaleY = if (open) 1.004f else 0.998f
                lipHandler.postDelayed(this, if (open) 105L else 145L)
            }
        }
        lipTask = pulse
        lipHandler.post(pulse)
    }

    private fun stopLips() {
        lipTask?.let { lipHandler.removeCallbacks(it) }
        lipTask = null
        if (::mouth.isInitialized) { mouth.scaleY = 0.5f; mouth.scaleX = 1f; mouth.alpha = 0.12f; avatar.scaleY = 1f }
    }

    private fun addMessage(who: String, text: String): TextView {
        val bubble = TextView(this).apply {
            this.text = renderBubbleText(who, text); setTextColor(Color.WHITE); textSize = 15f
            setTextIsSelectable(true)
            setPadding(dp(12), dp(9), dp(12), dp(9)); background = rounded(if (who == "You") 0xFF463553.toInt() else 0xFF2A2432.toInt(), 14, 0xFF695578.toInt())
            setOnLongClickListener {
                val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText(who, this.text.toString()))
                Toast.makeText(this@ShinobuChatActivity, "Copied to clipboard", Toast.LENGTH_SHORT).show()
                true
            }
        }
        transcript.addView(bubble, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        scrollToBottomIfNear(force = true)
        return bubble
    }

    private fun formatMathUnicode(src: String): String {
        var s = src
        s = s.replace(Regex("\\\\frac\\{([^}]+)\\}\\{([^}]+)\\}"), "($1)/($2)")
        s = s.replace(Regex("\\\\sqrt\\{([^}]+)\\}"), "√($1)")
        s = s.replace("^2", "²").replace("^3", "³").replace("^0", "⁰").replace("^1", "¹")
        val replacements = arrayOf(
            "\\times" to "×", "\\cdot" to "·", "\\pm" to "±",
            "\\leq" to "≤", "\\le" to "≤", "\\geq" to "≥", "\\ge" to "≥",
            "\\neq" to "≠", "\\approx" to "≈", "\\infty" to "∞",
            "\\rightarrow" to "→", "\\to" to "→", "\\implies" to "⇒",
            "\\Delta" to "Δ", "\\pi" to "π", "\\theta" to "θ",
            "\\alpha" to "α", "\\beta" to "β", "\\gamma" to "γ", "\\lambda" to "λ", "\\omega" to "ω"
        )
        for ((k, v) in replacements) s = s.replace(k, v)
        return s.replace("$$", "").replace("$", "")
    }

    private fun renderBubbleText(who: String, body: String): CharSequence {
        val out = SpannableStringBuilder()
        val headerStart = 0
        out.append(who).append('\n')
        out.setSpan(StyleSpan(Typeface.BOLD), headerStart, who.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        if (who == "You") {
            out.append(body)
            return out
        }
        var inCode = false
        val lines = formatMathUnicode(body).split('\n')
        for ((idx, raw) in lines.withIndex()) {
            val line = raw.trimEnd()
            val trimmed = line.trimStart()
            if (trimmed.startsWith("```")) {
                inCode = !inCode
                continue
            }
            if (inCode) {
                val start = out.length
                out.append(line)
                out.setSpan(TypefaceSpan("monospace"), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                out.setSpan(RelativeSizeSpan(0.92f), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            } else {
                when {
                    trimmed.startsWith("### ") -> appendInlineMarkdown(out, trimmed.removePrefix("### "), 1.08f, true)
                    trimmed.startsWith("## ") -> appendInlineMarkdown(out, trimmed.removePrefix("## "), 1.15f, true)
                    trimmed.startsWith("# ") -> appendInlineMarkdown(out, trimmed.removePrefix("# "), 1.22f, true)
                    trimmed.startsWith("- ") || trimmed.startsWith("* ") || trimmed.startsWith("• ") -> {
                        out.append("  • ")
                        appendInlineMarkdown(out, trimmed.drop(2), 1f, false)
                    }
                    else -> appendInlineMarkdown(out, line, 1f, false)
                }
            }
            if (idx != lines.lastIndex) out.append('\n')
        }
        return out
    }

    private fun appendInlineMarkdown(out: SpannableStringBuilder, text: String, scale: Float, heading: Boolean) {
        val start = out.length
        var i = 0
        val n = text.length
        while (i < n) {
            when {
                text.startsWith("**", i) -> {
                    val end = text.indexOf("**", i + 2)
                    if (end > i + 1) {
                        val s = out.length
                        out.append(text, i + 2, end)
                        out.setSpan(StyleSpan(Typeface.BOLD), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 2
                    } else { out.append("**"); i += 2 }
                }
                text[i] == '`' -> {
                    val end = text.indexOf('`', i + 1)
                    if (end > i) {
                        val s = out.length
                        out.append(text, i + 1, end)
                        out.setSpan(TypefaceSpan("monospace"), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 1
                    } else { out.append('`'); i++ }
                }
                text[i] == '*' && i + 1 < n && text[i + 1] != ' ' -> {
                    val end = text.indexOf('*', i + 1)
                    if (end > i) {
                        val s = out.length
                        out.append(text, i + 1, end)
                        out.setSpan(StyleSpan(Typeface.ITALIC), s, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                        i = end + 1
                    } else { out.append('*'); i++ }
                }
                else -> {
                    var j = i
                    while (j < n && text[j] != '*' && text[j] != '`') j++
                    out.append(text, i, j)
                    i = j
                }
            }
        }
        if (heading && out.length > start) {
            out.setSpan(RelativeSizeSpan(scale), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            out.setSpan(StyleSpan(Typeface.BOLD), start, out.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        }
    }

    private fun companionStats(): JSONObject {
        val study = getSharedPreferences("study", MODE_PRIVATE)
        val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val minutes = try { JSONObject(study.getString("daily_minutes", "{}")) } catch (_: Exception) { JSONObject() }
        val sessions = try { JSONObject(study.getString("daily_sessions", "{}")) } catch (_: Exception) { JSONObject() }
        return JSONObject().put("today_minutes", minutes.optInt(date, 0)).put("today_sessions", sessions.optInt(date, 0))
            .put("total_xp", study.getInt("xp", 0)).put("finished_sessions", study.getInt("finished_sessions", 0))
    }

    private fun currentTask(schedule: String): String {
        val now = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        val entries = schedule.lineSequence().mapNotNull { line ->
            val parts = line.split('|', limit = 2)
            if (parts.size == 2 && parts[0].trim().matches(Regex("(?:[01]\\d|2[0-3]):[0-5]\\d")) && parts[1].isNotBlank()) parts[0].trim() to parts[1].trim() else null
        }.toList()
        return entries.lastOrNull { it.first <= now }?.second ?: entries.firstOrNull()?.second ?: "No timetable task set"
    }

    private fun rounded(color: Int, radius: Int, stroke: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat(); setStroke(dp(1), stroke)
    }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        val conn = activeConnection
        activeConnection = null
        if (conn != null) Thread { try { conn.disconnect() } catch (_: Exception) { } }.apply { isDaemon = true; start() }
        tts?.stop(); tts?.shutdown(); lipTask?.let { lipHandler.removeCallbacks(it) }
        super.onDestroy()
    }
}
