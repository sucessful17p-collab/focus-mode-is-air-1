package com.studyguard.focus

import android.Manifest
import android.app.Activity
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
    private lateinit var transcript: LinearLayout
    private lateinit var input: EditText
    private lateinit var status: TextView
    private lateinit var mouth: View
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var listening = false
    private val voiceRequest = 781
    private val micPermissionRequest = 782
    private val lipHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var lipTask: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(25, 20, 35)
        window.navigationBarColor = Color.rgb(25, 20, 35)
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
        addMessage("Shinobu", "Hello! Ask me about your timetable, focus progress, or a study question. You can type, or tap Talk to use Android speech recognition. I only listen after you ask me to.")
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

        val avatar = FrameLayout(this).apply {
            background = rounded(0xFF251D31.toInt(), 22, 0xFFD5A7F3.toInt())
            clipToOutline = true
        }
        val portrait = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = "Shinobu, your AI study companion" }
        try { assets.open("companion_shinobu.png").use { portrait.setImageBitmap(BitmapFactory.decodeStream(it)) } } catch (_: Exception) { }
        avatar.addView(portrait, FrameLayout.LayoutParams(-1, -1))
        mouth = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFFC45C85.toInt()) }
            alpha = 0.2f
        }
        avatar.addView(mouth, FrameLayout.LayoutParams(dp(12), dp(4), Gravity.CENTER).apply { leftMargin = dp(60); topMargin = dp(4) })
        root.addView(avatar, LinearLayout.LayoutParams(-1, 0, 4f).apply { bottomMargin = dp(12) })

        val scroll = ScrollView(this).apply { isFillViewport = true; background = rounded(0xCC17141E.toInt(), 18, 0x665C4967) }
        transcript = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(10), dp(12), dp(10)) }
        scroll.addView(transcript)
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 3f).apply { bottomMargin = dp(8) })

        status = TextView(this).apply { text = "Voice starts only when you tap Talk. Android speech recognition converts it to text; that text is sent to your configured HTTPS backend."; setTextColor(0xFFD8C9DF.toInt()); textSize = 12f; gravity = Gravity.CENTER; setPadding(dp(4), dp(4), dp(4), dp(6)) }
        root.addView(status, LinearLayout.LayoutParams(-1, -2))
        input = EditText(this).apply {
            hint = "Ask Shinobu a question"; setTextColor(Color.WHITE); setHintTextColor(0xFFB8A9BE.toInt())
            textSize = 16f; setPadding(dp(14), dp(10), dp(14), dp(10)); minHeight = dp(52)
            background = rounded(0xFF2A2432.toInt(), 15, 0xFF745F80.toInt())
        }
        root.addView(input, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
        val actions = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actions.addView(Button(this).apply { text = "Talk"; isAllCaps = false; setOnClickListener { startVoiceInput() } }, LinearLayout.LayoutParams(0, dp(50), 1f).apply { rightMargin = dp(5) })
        actions.addView(Button(this).apply { text = "Send"; isAllCaps = false; setOnClickListener { sendQuestion() } }, LinearLayout.LayoutParams(0, dp(50), 1f).apply { leftMargin = dp(5) })
        root.addView(actions, LinearLayout.LayoutParams(-1, dp(50)))
        root.addView(Button(this).apply {
            text = "Close · return to my study app"; isAllCaps = false
            setOnClickListener { tts?.stop(); finish() }
        }, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(6) })
        setContentView(root)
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

    private fun sendQuestion() {
        val question = input.text.toString().trim().take(1200)
        if (question.isBlank()) { input.error = "Write a question first"; return }
        input.text.clear()
        addMessage("You", question)
        status.text = "Shinobu is thinking…"
        statusText = "Could not reach your AI backend. Check the HTTPS URL and connection, then try again."
        Thread {
            var answer: String? = null
            var connection: HttpURLConnection? = null
            try {
                val prefs = getSharedPreferences("companion", MODE_PRIVATE)
                val endpoint = prefs.getString("endpoint", "").orEmpty().trim()
                if (!endpoint.startsWith("https://", true)) throw IllegalStateException("Save your HTTPS AI backend URL in Shinobu settings first.")
                val focus = getSharedPreferences("focus", MODE_PRIVATE)
                val context = JSONObject().put("task", currentTask(prefs.getString("schedule", "").orEmpty()))
                    .put("timetable", prefs.getString("schedule", "").orEmpty())
                    .put("stats", companionStats())
                    .put("focus_active", focus.getBoolean("monitoring", false))
                    .put("in_study_screen", focus.getBoolean("study_screen_active", false))
                    .put("self_report", "User explicitly asked Shinobu: ${question.take(800)}")
                val body = JSONObject().put("message", "You are Shinobu, a warm, concise study companion. Answer the user's question directly and accurately. For study questions, explain the key reasoning clearly. Use timetable and stats only as supplied; never claim to observe attention or device behavior. If uncertain, say so. Keep the answer under 180 words.")
                    .put("context", context)
                val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 12_000; readTimeout = 20_000; doOutput = true
                    instanceFollowRedirects = false
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                connection = conn
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                if (conn.responseCode in 200..299) {
                    answer = JSONObject(conn.inputStream.bufferedReader().use { it.readText().take(100_000) }).optString("reply").take(1600).ifBlank { null }
                } else throw IllegalStateException("AI backend returned HTTP ${conn.responseCode}.")
            } catch (e: Exception) { statusText = e.message ?: "Could not reach your AI backend." }
            finally { connection?.disconnect() }
            runOnUiThread {
                val reply = answer
                if (reply != null) {
                    addMessage("Shinobu", reply)
                    status.text = "Answered by your configured backend · voice is spoken on this phone."
                    speak(reply)
                } else status.text = statusText
            }
        }.apply { name = "StudyGuard-Shinobu-Chat"; isDaemon = true; start() }
    }

    @Volatile private var statusText = "Could not reach your AI backend. Check the HTTPS URL and connection, then try again."

    private fun speak(text: String) {
        if (ttsReady) {
            tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "shinobu-reply")
        } else status.text = "Answer ready. Text-to-speech is unavailable on this device."
    }

    private fun animateLips() {
        lipTask?.let { lipHandler.removeCallbacks(it) }
        val pulse = object : Runnable {
            var open = false
            override fun run() {
                if (isFinishing || tts?.isSpeaking != true) { stopLips(); return }
                open = !open
                mouth.scaleY = if (open) 2.0f else 0.6f
                mouth.alpha = if (open) 0.95f else 0.35f
                lipHandler.postDelayed(this, if (open) 120L else 170L)
            }
        }
        lipTask = pulse
        lipHandler.post(pulse)
    }

    private fun stopLips() {
        lipTask?.let { lipHandler.removeCallbacks(it) }
        lipTask = null
        if (::mouth.isInitialized) { mouth.scaleY = 0.5f; mouth.alpha = 0.2f }
    }

    private fun addMessage(who: String, text: String) {
        val bubble = TextView(this).apply {
            this.text = "$who\n$text"; setTextColor(Color.WHITE); textSize = 15f
            setPadding(dp(12), dp(9), dp(12), dp(9)); background = rounded(if (who == "You") 0xFF463553.toInt() else 0xFF2A2432.toInt(), 14, 0xFF695578.toInt())
        }
        transcript.addView(bubble, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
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
        tts?.stop(); tts?.shutdown(); lipTask?.let { lipHandler.removeCallbacks(it) }
        super.onDestroy()
    }
}
