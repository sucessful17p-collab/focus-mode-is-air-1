package com.studyguard.focus

import android.accessibilityservice.AccessibilityService
import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.app.KeyguardManager
import android.os.Build
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.media.AudioManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.net.URL
import java.net.HttpURLConnection

class FocusAccessibilityService : AccessibilityService() {
    companion object {
        const val ACTION_SESSION_CHANGED = "com.studyguard.focus.SESSION_CHANGED"
        const val ACTION_COMPANION_SETTINGS = "com.studyguard.focus.COMPANION_SETTINGS"
        const val ACTION_COMPANION_CALL = "com.studyguard.focus.COMPANION_CALL"
        const val ACTION_CALL_SCREEN_CHANGED = "com.studyguard.focus.CALL_SCREEN_CHANGED"
    }
    private data class Reminder(val name: String, val message: String, val imageUrl: String, val emoji: String, val tint: Int)
    private val handler = Handler(Looper.getMainLooper())
    private var card: View? = null
    private val activeCardOverlays = mutableListOf<View>()
    private var lastPackage = ""
    private var lastGateLaunchAt = 0L
    private var lastReminder = ""
    private var lastShownAt = 0L
    private var currentWho: String? = null
    private var personalReminderSpeaking = false
    private var expiryRunnable: Runnable? = null
    private var receiverRegistered = false
    private var pairAfterCurrentCard = false
    private var closeTaskAfterPair = false
    private var cardTimeout: Runnable? = null
    private var speech: TextToSpeech? = null
    private var speechReady = false
    private var pendingSpeech: String? = null
    private var trackedPackage: String? = null
    private var trackedSince = 0L
    private var usageFlush: Runnable? = null
    private var foregroundWatchdog: Runnable? = null
    private var parentControlPollTask: Runnable? = null
    @Volatile private var parentControlPollInFlight = false
    private var pendingUserAppClickUntil = 0L
    private var companionScheduleTask: Runnable? = null
    private var companionPlayer: MediaPlayer? = null
    private var companionAdvice = ""
    private var companionAudioFinished = false
    private var companionReplyReady = false
    private var companionLipTask: Runnable? = null
    private var companionAdviceView: TextView? = null
    private var guideBubble: View? = null
    private var guidePanel: View? = null
    private var guidePanelStatus: TextView? = null
    private var guideLips: View? = null
    private var guideBubbleParams: WindowManager.LayoutParams? = null
    private var lastGuideAudioAttemptAt = 0L
    private var guideLipTask: Runnable? = null
    private val launcherPackage: String? by lazy {
        try { packageManager.resolveActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName }
        catch (_: Exception) { null }
    }
    private val cooldownMs = 15_000L
    private val whatsapp = setOf("com.whatsapp", "com.whatsapp.w4b")
    private val ignored = setOf(
        "com.studyguard.focus", "com.android.systemui", "com.android.settings",
        "com.android.permissioncontroller", "com.google.android.permissioncontroller",
        "com.android.packageinstaller", "com.android.documentsui", "com.google.android.documentsui",
        "com.android.inputmethod.latin", "com.google.android.inputmethod.latin",
        "com.google.android.dialer", "com.android.dialer", "com.android.phone"
    )
    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF, Intent.ACTION_SHUTDOWN -> {
                    closeTrackedApp()
                    pairAfterCurrentCard = false
                    closeTaskAfterPair = false
                    dismissCard()
                    removeGuideViews()
                    val prefs = getSharedPreferences("focus", MODE_PRIVATE)
                    if (prefs.getBoolean("monitoring", false)) {
                        ParentControlClient.finishParentSession(this@FocusAccessibilityService, false)
                        recordInterruptedFocus(prefs.getLong("session_started_at", 0L), System.currentTimeMillis(), "screen_locked")
                        val edit = prefs.edit().putBoolean("pending_lock_reminder", true).putBoolean("monitoring", false).putBoolean("verified_required", false)
                            .putLong("session_ends_at", 0L).putLong("session_started_at", 0L).remove("verified_source_uri").remove("verified_source_type")
                        edit.commit()
                        scheduleSessionExpiry()
                    }
                }
                Intent.ACTION_USER_PRESENT -> {
                    DistractionDetector.recordUnlock(this@FocusAccessibilityService)
                    showPendingLockReminder()
                }
                ACTION_SESSION_CHANGED -> {
                    closeTrackedApp()
                    scheduleSessionExpiry()
                    scheduleParentControlPoll()
                    val prefs = getSharedPreferences("focus", MODE_PRIVATE)
                    val foreground = rootInActiveWindow?.packageName?.toString()
                    if (prefs.getBoolean("monitoring", false) && foreground != null) trackApp(foreground, System.currentTimeMillis(), false)
                    val sleepPrefs = getSharedPreferences("sleep_loop", MODE_PRIVATE)
                    if (sleepPrefs.getBoolean("auto_morning", true) && sleepPrefs.getBoolean("morning_pending", false)) {
                        val doneAt = sleepPrefs.getLong("bedtime_done_at", 0L)
                        if (System.currentTimeMillis() - doneAt >= 4 * 3_600_000L) {
                            sleepPrefs.edit().putBoolean("morning_pending", false).apply()
                            try {
                                startActivity(
                                    Intent(this@FocusAccessibilityService, SleepReviewActivity::class.java)
                                        .putExtra(SleepReviewActivity.EXTRA_MODE, SleepReviewActivity.MODE_MORNING)
                                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                )
                            } catch (_: Exception) { }
                        }
                    }
                    scheduleCompanionCheck()
                }
                ACTION_COMPANION_SETTINGS -> {
                    if (!getSharedPreferences("companion", MODE_PRIVATE).getBoolean("enabled", false) && currentWho == "companion") dismissCard()
                    if (!getSharedPreferences("companion", MODE_PRIVATE).getBoolean("enabled", false)) removeGuideViews()
                    scheduleCompanionCheck()
                }
                ACTION_COMPANION_CALL -> {
                    if (getSharedPreferences("focus", MODE_PRIVATE).getBoolean("parent_call_screen_active", false)) return
                    val task = intent.getStringExtra("task")?.take(160)?.takeIf { it.isNotBlank() } ?: currentTimetableTask()
                    showCompanionCall(task, true)
                }
                ACTION_CALL_SCREEN_CHANGED -> {
                    if (getSharedPreferences("focus", MODE_PRIVATE).getBoolean("parent_call_screen_active", false)) {
                        dismissCard(); removeGuideViews()
                    } else {
                        val foreground = try { rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
                        if (foreground != null) updateGuideForForeground(foreground)
                        scheduleCompanionCheck()
                    }
                }
                PoneglyphGateActivity.ACTION_GATE_HOME -> {
                    performGlobalAction(GLOBAL_ACTION_HOME)
                }
            }
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        speech = TextToSpeech(applicationContext) { status ->
            speechReady = status == TextToSpeech.SUCCESS
            pendingSpeech?.let { speak(it) }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_USER_PRESENT)
            addAction(Intent.ACTION_SHUTDOWN)
            addAction(ACTION_SESSION_CHANGED)
            addAction(ACTION_COMPANION_SETTINGS)
            addAction(ACTION_COMPANION_CALL)
            addAction(ACTION_CALL_SCREEN_CHANGED)
            addAction(PoneglyphGateActivity.ACTION_GATE_HOME)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(systemReceiver, filter)
        }
        receiverRegistered = true
        val companionPrefs = getSharedPreferences("companion", MODE_PRIVATE)
        if (companionPrefs.getBoolean("enabled", false) && !companionPrefs.contains("welcome_pending") && !companionPrefs.getBoolean("welcome_played", false)) {
            companionPrefs.edit().putBoolean("welcome_pending", true).apply()
        }
        scheduleSessionExpiry()
        ParentControlClient.flushStops(this)
        scheduleParentControlPoll()
        scheduleCompanionCheck()
        if (!(getSystemService(KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked) showPendingLockReminder()
    }

    private fun scheduleCompanionCheck() {
        companionScheduleTask?.let { handler.removeCallbacks(it) }
        companionScheduleTask = null
        if (!getSharedPreferences("companion", MODE_PRIVATE).getBoolean("enabled", false) ||
            getSharedPreferences("focus", MODE_PRIVATE).getBoolean("parent_call_screen_active", false)) return
        val task = object : Runnable {
            override fun run() {
                val prefs = getSharedPreferences("companion", MODE_PRIVATE)
                if (!prefs.getBoolean("enabled", false)) { companionScheduleTask = null; return }
                if (getSharedPreferences("focus", MODE_PRIVATE).getBoolean("parent_call_screen_active", false)) {
                    companionScheduleTask = this; handler.postDelayed(this, 15_000L); return
                }
                val foreground = try { rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
                val safeForeground = foreground != null && foreground != packageName && foreground != "com.google.android.youtube" &&
                    foreground != "com.google.android.youtube.tv" && foreground !in ignored && foreground !in whatsapp
                if (safeForeground && !(getSystemService(KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked && card == null) {
                    showGuideBubble()
                    val nowMs = System.currentTimeMillis()
                    val focus = getSharedPreferences("focus", MODE_PRIVATE)
                    val attentionPrefs = getSharedPreferences("attention", MODE_PRIVATE)
                    val personalAttention = if (focus.getBoolean("monitoring", false))
                        AttentionCoach.nudge(attentionPrefs, focus.getLong("session_started_at", 0L), nowMs) else null
                    val adaptive = if (prefs.getBoolean("adaptive_nudges", true)) {
                        if (focus.getBoolean("monitoring", false)) {
                            AdaptiveCompanion.slipNudge(prefs, focus.getLong("session_started_at", 0L), nowMs)
                        } else AdaptiveCompanion.startNudge(prefs, nowMs)
                    } else null
                    if (personalAttention != null) {
                        attentionPrefs.edit().putBoolean(personalAttention.key, true).apply()
                        showAdaptiveNudge(personalAttention.message)
                    } else if (adaptive != null) {
                        prefs.edit().putBoolean(adaptive.onceKey, true).apply()
                        showAdaptiveNudge(adaptive.message)
                    } else {
                        val now = Date(nowMs)
                        val time = SimpleDateFormat("HH:mm", Locale.US).format(now)
                        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(now)
                        val rows = prefs.getString("schedule", "").orEmpty().lineSequence().mapNotNull { line ->
                            val parts = line.split('|', limit = 2)
                            if (parts.size == 2 && parts[0].trim().matches(Regex("(?:[01]\\d|2[0-3]):[0-5]\\d")) && parts[1].isNotBlank()) parts[0].trim() to parts[1].trim() else null
                        }
                        val due = rows.firstOrNull { it.first == time }
                        if (due != null && prefs.getString("last_call_${due.first}", "") != day) {
                            prefs.edit().putString("last_call_${due.first}", day).apply()
                            showCompanionCall(due.second, false)
                        }
                    }
                }
                companionScheduleTask = this
                handler.postDelayed(this, 15_000L)
            }
        }
        companionScheduleTask = task
        handler.post(task)
    }

    private fun showAdaptiveNudge(message: String) {
        Toast.makeText(this, "Shinobu · $message", Toast.LENGTH_LONG).show()
        speak(message)
    }

    private fun currentTimetableTask(): String {
        val rows = getSharedPreferences("companion", MODE_PRIVATE).getString("schedule", "").orEmpty().lineSequence().mapNotNull { line ->
            val parts = line.split('|', limit = 2)
            if (parts.size == 2 && parts[0].trim().matches(Regex("(?:[01]\\d|2[0-3]):[0-5]\\d")) && parts[1].isNotBlank()) parts[0].trim() to parts[1].trim() else null
        }.toList()
        val now = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        return rows.lastOrNull { it.first <= now }?.second ?: rows.firstOrNull()?.second ?: "Choose the next study task on your timetable"
    }

    private fun showCompanionCall(taskText: String, manual: Boolean) {
        if (getSharedPreferences("focus", MODE_PRIVATE).getBoolean("parent_call_screen_active", false)) return
        if (!manual && !getSharedPreferences("companion", MODE_PRIVATE).getBoolean("enabled", false)) return
        val foreground = try { rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
        val studyScreenOpen = getSharedPreferences("focus", MODE_PRIVATE).getBoolean("study_screen_active", false)
        val onMainStudyGuard = manual && foreground == packageName && !studyScreenOpen
        if (card != null || foreground == null || (foreground == packageName && !onMainStudyGuard) || foreground == "com.google.android.youtube" ||
            foreground == "com.google.android.youtube.tv" || foreground in whatsapp || (foreground in ignored && !onMainStudyGuard) || studyScreenOpen ||
            (getSystemService(KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked) return
        removeGuideViews()
        currentWho = "companion"
        companionAdvice = "Your next timetable task: $taskText. Are you following your plan?"
        companionAudioFinished = false
        companionReplyReady = false
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(22), dp(24), dp(22), dp(48))
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR, intArrayOf(0xFF17121F.toInt(), 0xFF35213C.toInt(), 0xFF11131B.toInt()))
        }
        root.addView(TextView(this).apply {
            text = "INCOMING STUDY CALL"
            setTextColor(0xFFF5D9FF.toInt()); textSize = 13f; letterSpacing = 0.12f
            gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(-1, dp(42)))
        val portraitFrame = FrameLayout(this).apply { background = rounded(0xFF251D31.toInt(), 200, 0xFFD5A7F3.toInt()) }
        val portrait = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_CENTER; contentDescription = "Shinobu study companion" }
        try { assets.open("companion_shinobu.png").use { portrait.setImageBitmap(BitmapFactory.decodeStream(it)) } } catch (_: Exception) { }
        val screenHeightDp = (resources.displayMetrics.heightPixels / resources.displayMetrics.density).toInt()
        val imageHeight = dp(386).coerceAtMost(dp((screenHeightDp * 0.39f).toInt())).coerceAtLeast(dp(220))
        val imageWidth = (imageHeight * 0.756f).toInt().coerceAtMost(resources.displayMetrics.widthPixels - dp(44))
        portraitFrame.addView(portrait, FrameLayout.LayoutParams(imageWidth, imageHeight, Gravity.CENTER))
        val lips = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFFC45C85.toInt()); setStroke(dp(1), 0xFF582C47.toInt()) }
            alpha = 0.35f
        }
        portraitFrame.addView(lips, FrameLayout.LayoutParams(dp(15), dp(5), Gravity.TOP or Gravity.LEFT).apply { leftMargin = (imageWidth * 0.565f).toInt(); topMargin = (imageHeight * 0.366f).toInt() })
        root.addView(portraitFrame, LinearLayout.LayoutParams(imageWidth, imageHeight).apply { topMargin = dp(8) })
        root.addView(TextView(this).apply {
            text = "Shinobu"
            setTextColor(Color.WHITE); textSize = 24f; gravity = Gravity.CENTER; typeface = Typeface.DEFAULT_BOLD
        }, LinearLayout.LayoutParams(-1, dp(42)))
        root.addView(TextView(this).apply {
            text = "Next: $taskText"
            setTextColor(0xFFF2EAF6.toInt()); textSize = 17f; gravity = Gravity.CENTER; setPadding(dp(6), dp(4), dp(6), dp(8))
        }, LinearLayout.LayoutParams(-1, -2))
        val checkIn = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(0, dp(4), 0, dp(4)) }
        val onTrack = Button(this).apply { text = "I'm on track"; isAllCaps = false; textSize = 13f }
        val behind = Button(this).apply { text = "I need to catch up"; isAllCaps = false; textSize = 13f }
        checkIn.addView(onTrack, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(5) })
        checkIn.addView(behind, LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(5) })
        root.addView(checkIn, LinearLayout.LayoutParams(-1, dp(56)))
        val advice = TextView(this).apply {
            text = "Playing your message… checking your timetable."
            setTextColor(0xFFE8D9EF.toInt()); textSize = 14f; gravity = Gravity.CENTER; setPadding(dp(8), dp(4), dp(8), dp(8))
        }
        companionAdviceView = advice
        root.addView(advice, LinearLayout.LayoutParams(-1, -2))
        onTrack.setOnClickListener {
            onTrack.isEnabled = false; behind.isEnabled = false
            requestCompanionAdvice(taskText, "The student says they are on track")
        }
        behind.setOnClickListener {
            onTrack.isEnabled = false; behind.isEnabled = false
            requestCompanionAdvice(taskText, "The student says they need to catch up")
        }
        root.addView(Button(this).apply {
            text = "End call · return to my app"; isAllCaps = false; textSize = 17f
            setTextColor(Color.WHITE); background = rounded(0xFF7C315C.toInt(), 18, 0xFFE6B9F3.toInt())
            setOnClickListener { dismissCard() }
        }, LinearLayout.LayoutParams(-1, dp(56)).apply { topMargin = dp(10) })
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_FULLSCREEN,
            android.graphics.PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START }
        try {
            attachCardOverlay(root, params)
            val pulse = object : Runnable {
                var open = false
                override fun run() {
                    if (card !== root || currentWho != "companion") { companionLipTask = null; return }
                    if (companionPlayer?.isPlaying != true) {
                        companionLipTask = this
                        handler.postDelayed(this, 200L)
                        return
                    }
                    open = !open
                    lips.layoutParams = FrameLayout.LayoutParams(dp(15), dp(if (open) 11 else 5), Gravity.TOP or Gravity.LEFT).apply { leftMargin = (imageWidth * 0.565f).toInt(); topMargin = (imageHeight * 0.366f).toInt() }
                    lips.alpha = if (open) 0.95f else 0.45f
                    companionLipTask = this
                    handler.postDelayed(this, if (open) 110L else 150L)
                }
            }
            companionLipTask = pulse
            handler.post(pulse)
            cardTimeout = Runnable { dismissCard() }.also { handler.postDelayed(it, 90_000L) }
            playCompanionAudio()
            requestCompanionAdvice(taskText)
        } catch (_: Exception) { card = null; currentWho = null; companionAdviceView = null }
    }

    private fun playCompanionAudio() {
        try {
            val audio = java.io.File(cacheDir, "companion_call.mp3")
            if (!audio.exists() || audio.length() < 1000) assets.open("companion_call.mp3").use { input -> audio.outputStream().use { output -> input.copyTo(output) } }
            try { companionPlayer?.release() } catch (_: Exception) { }
            val media = MediaPlayer()
            companionPlayer = media
            if (Build.VERSION.SDK_INT >= 26) media.setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            else media.setAudioStreamType(AudioManager.STREAM_MUSIC)
            media.setVolume(1f, 1f)
            media.apply {
                setDataSource(audio.absolutePath)
                setOnPreparedListener { player ->
                    if (card == null || currentWho != "companion") {
                        try { player.release() } catch (_: Exception) { }
                        if (companionPlayer === player) companionPlayer = null
                        companionAudioFinished = true
                        return@setOnPreparedListener
                    }
                    player.start()
                }
                setOnCompletionListener { player ->
                    companionAudioFinished = true
                    try { player.release() } catch (_: Exception) { }
                    if (companionPlayer === player) companionPlayer = null
                    companionLipTask?.let { handler.removeCallbacks(it) }; companionLipTask = null
                    if (companionReplyReady && companionAdvice.isNotBlank()) speak(companionAdvice)
                }
                setOnErrorListener { player, _, _ ->
                    companionAudioFinished = true
                    try { player.release() } catch (_: Exception) { }
                    if (companionPlayer === player) companionPlayer = null
                    if (companionReplyReady && companionAdvice.isNotBlank()) speak(companionAdvice)
                    true
                }
                prepareAsync()
            }
        } catch (_: Exception) {
            companionAudioFinished = true
            try { companionPlayer?.release() } catch (_: Exception) { }
            companionPlayer = null
            if (companionReplyReady) speak(companionAdvice)
        }
    }

    private fun requestCompanionAdvice(taskText: String, selfReport: String? = null) {
        val prefs = getSharedPreferences("companion", MODE_PRIVATE)
        val endpoint = prefs.getString("endpoint", "").orEmpty().trim()
        val useOllama = prefs.getBoolean("ollama_enabled", false)
        if (endpoint.isBlank() && !useOllama) {
            companionAdvice = if (selfReport == null) "Your next task is: $taskText. Are you following your timetable?" else "$selfReport. Focus on the next small step for: $taskText."
            companionReplyReady = true
            companionAdviceView?.text = companionAdvice
            guidePanelStatus?.text = companionAdvice
            if (companionAudioFinished || guidePanel != null) speak(companionAdvice)
            return
        }
        Thread {
            var reply: String? = null
            var connection: HttpURLConnection? = null
            try {
                val context = JSONObject().put("task", taskText).put("timetable", prefs.getString("schedule", "").orEmpty())
                    .put("stats", companionStatsData())
                    .put("focus_active", getSharedPreferences("focus", MODE_PRIVATE).getBoolean("monitoring", false)).put("in_study_screen", false)
                if (selfReport != null) context.put("self_report", selfReport)
                val prompt = if (selfReport == null) "As my study companion, use the supplied timetable and study stats to give one useful progress check and next action. Ask whether I am following the plan; do not claim you can observe behavior. Keep it to two short sentences."
                    else "Respond supportively to this self report and suggest one concrete next step for the task. Do not claim to observe behavior. Keep it to two short sentences."
                if (useOllama) {
                    val system = "You are Shinobu, a concise study guide. $prompt Use only this app data and never claim to observe the student: $context"
                    reply = OllamaLocal.chat(prefs.getString("ollama_base_url", "").orEmpty(), prefs.getString("ollama_model", "").orEmpty(), system,
                        selfReport ?: "Check in with me about my current study task: $taskText",
                        numPredict = 100,
                        temperature = 0.7f).take(300)
                } else {
                    val url = URL(endpoint)
                    if (url.protocol != "https") throw IllegalArgumentException("HTTPS required")
                    val conn = (url.openConnection() as HttpURLConnection).apply { requestMethod = "POST"; connectTimeout = 7000; readTimeout = 7000; doOutput = true; setRequestProperty("Content-Type", "application/json; charset=utf-8") }
                    conn.instanceFollowRedirects = false
                    connection = conn
                    val body = JSONObject().put("message", prompt).put("context", context)
                    conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                    if (conn.responseCode in 200..299) {
                        val json = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                        reply = json.optString("reply").take(300).ifBlank { null }
                    }
                }
            } catch (_: Exception) { }
            finally { connection?.disconnect() }
            val answer = reply ?: if (selfReport == null) "Your next task is: $taskText. Are you following your timetable?" else "$selfReport. Focus on the next small step for: $taskText."
            handler.post {
                if (currentWho == "companion" || guidePanel != null) {
                    companionAdvice = answer
                    companionReplyReady = true
                    companionAdviceView?.text = answer
                    guidePanelStatus?.text = answer
                    if (companionAudioFinished || guidePanel != null) speak(answer)
                }
            }
        }.apply { name = "StudyGuard-Companion-AI"; isDaemon = true; start() }
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun updateGuideForForeground(pkg: String) {
        if (getSharedPreferences("focus", MODE_PRIVATE).getBoolean("parent_call_screen_active", false)) { removeGuideViews(); return }
        val enabled = getSharedPreferences("companion", MODE_PRIVATE).getBoolean("enabled", false)
        if (!enabled) { removeGuideViews(); return }
        val focus = getSharedPreferences("focus", MODE_PRIVATE)
        val keyguardLocked = (getSystemService(KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
        if (pkg == packageName) {
            if (focus.getBoolean("main_activity_visible", false) || focus.getBoolean("study_screen_active", false)) removeGuideViews()
            else if (guideBubble != null || guidePanel != null || card != null) return // The event belongs to one of our own accessibility overlays.
            else removeGuideViews()
            return
        }
        if (pkg == "com.android.systemui" || pkg == "com.google.android.inputmethod.latin" || pkg == "com.android.inputmethod.latin") {
            if (keyguardLocked) removeGuideViews()
            return
        }
        val youtube = pkg == "com.google.android.youtube" || pkg == "com.google.android.youtube.tv"
        val excluded = youtube || pkg in ignored || focus.getBoolean("study_screen_active", false) || keyguardLocked
        if (excluded) { removeGuideViews(); return }
        if (System.currentTimeMillis() < getSharedPreferences("companion", MODE_PRIVATE).getLong("guide_hidden_until", 0L)) return
        showGuideBubble()
    }

    private fun showGuideBubble() {
        if (guideBubble != null) {
            val prefs = getSharedPreferences("companion", MODE_PRIVATE)
            if (guidePanel == null && card == null && prefs.getBoolean("welcome_pending", false) && companionPlayer == null &&
                System.currentTimeMillis() - lastGuideAudioAttemptAt >= 15_000L) guideLips?.let { playGuideWelcomeAudio(it, guideBubble!!) }
            return
        }
        if (guidePanel != null || card != null) return
        if (System.currentTimeMillis() < getSharedPreferences("companion", MODE_PRIVATE).getLong("guide_hidden_until", 0L)) return
        val imageSize = dp(76)
        val bubble = FrameLayout(this).apply {
            background = rounded(0xFF21172C.toInt(), 100, 0xFFE5B7FF.toInt())
            clipToOutline = true
            elevation = dp(8).toFloat()
            contentDescription = "Shinobu study guide. Tap to see your study stats and options."
        }
        val portrait = ImageView(this).apply { scaleType = ImageView.ScaleType.CENTER_CROP; contentDescription = "Shinobu" }
        try { assets.open("companion_shinobu_guide.png").use { portrait.setImageBitmap(BitmapFactory.decodeStream(it)) } } catch (_: Exception) { }
        portrait.clipToOutline = true
        bubble.addView(portrait, FrameLayout.LayoutParams(imageSize, imageSize))
        val lips = View(this).apply {
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFFC45C85.toInt()) }
            alpha = 0.4f
        }
        bubble.addView(lips, FrameLayout.LayoutParams(dp(5), dp(2), Gravity.TOP or Gravity.LEFT).apply { leftMargin = dp(43); topMargin = dp(28) })
        val params = WindowManager.LayoutParams(imageSize, imageSize, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT).apply { gravity = Gravity.BOTTOM or Gravity.END; x = dp(16); y = dp(120) }
        val manager = getSystemService(WINDOW_SERVICE) as WindowManager
        try {
            manager.addView(bubble, params)
            guideBubble = bubble
            guideLips = lips
            guideBubbleParams = params
            val touch = object : View.OnTouchListener {
                var downX = 0f; var downY = 0f; var startX = 0; var startY = 0; var dragged = false
                override fun onTouch(view: View, event: MotionEvent): Boolean {
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> { downX = event.rawX; downY = event.rawY; startX = params.x; startY = params.y; dragged = false; return true }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = event.rawX - downX; val dy = event.rawY - downY
                            if (kotlin.math.abs(dx) > dp(7) || kotlin.math.abs(dy) > dp(7)) dragged = true
                            if (dragged) {
                                params.x = (startX - dx.toInt()).coerceAtLeast(0)
                                params.y = (startY - dy.toInt()).coerceAtLeast(dp(12))
                                try { manager.updateViewLayout(bubble, params) } catch (_: Exception) { }
                            }
                            return true
                        }
                        MotionEvent.ACTION_UP -> { if (!dragged) showGuidePanel(); return true }
                        MotionEvent.ACTION_CANCEL -> return true
                    }
                    return false
                }
            }
            bubble.setOnTouchListener(touch)
            val companionPrefs = getSharedPreferences("companion", MODE_PRIVATE)
            if (companionPrefs.getBoolean("welcome_pending", false)) {
                playGuideWelcomeAudio(lips, bubble)
            }
        } catch (_: Exception) { guideBubble = null }
    }

    private fun playGuideWelcomeAudio(lips: View, bubble: View) {
        if (companionPlayer?.isPlaying == true) return
        lastGuideAudioAttemptAt = System.currentTimeMillis()
        try {
            val audio = java.io.File(cacheDir, "companion_call.mp3")
            if (!audio.exists() || audio.length() < 1000) assets.open("companion_call.mp3").use { input -> audio.outputStream().use { output -> input.copyTo(output) } }
            val media = MediaPlayer()
            companionPlayer = media
            if (Build.VERSION.SDK_INT >= 26) media.setAudioAttributes(android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH).build())
            else media.setAudioStreamType(AudioManager.STREAM_MUSIC)
            media.setVolume(1f, 1f)
            media.setDataSource(audio.absolutePath)
            media.setOnPreparedListener { player ->
                if (guideBubble !== bubble || !getSharedPreferences("companion", MODE_PRIVATE).getBoolean("enabled", false)) {
                    try { player.release() } catch (_: Exception) { }
                    if (companionPlayer === player) companionPlayer = null
                    return@setOnPreparedListener
                }
                player.start()
                getSharedPreferences("companion", MODE_PRIVATE).edit().putBoolean("welcome_pending", false).putBoolean("welcome_played", true).apply()
                startGuideLipPulse(lips, bubble)
            }
            media.setOnCompletionListener { player ->
                try { player.release() } catch (_: Exception) { }
                if (companionPlayer === player) companionPlayer = null
                guideLipTask?.let { handler.removeCallbacks(it) }; guideLipTask = null; lips.alpha = 0.4f
            }
            media.setOnErrorListener { player, _, _ ->
                try { player.release() } catch (_: Exception) { }
                if (companionPlayer === player) companionPlayer = null
                getSharedPreferences("companion", MODE_PRIVATE).edit().putBoolean("welcome_pending", true).apply()
                true
            }
            media.prepareAsync()
        } catch (_: Exception) {
            try { companionPlayer?.release() } catch (_: Exception) { }; companionPlayer = null
            getSharedPreferences("companion", MODE_PRIVATE).edit().putBoolean("welcome_pending", true).apply()
        }
    }

    private fun startGuideLipPulse(lips: View, bubble: View) {
        val pulse = object : Runnable {
            var open = false
            override fun run() {
                if (guideBubble !== bubble || companionPlayer?.isPlaying != true) { guideLipTask = null; return }
                open = !open
                lips.layoutParams = FrameLayout.LayoutParams(dp(5), dp(if (open) 4 else 2), Gravity.TOP or Gravity.LEFT).apply { leftMargin = dp(43); topMargin = dp(28) }
                lips.alpha = if (open) 0.95f else 0.4f
                guideLipTask = this; handler.postDelayed(this, 150L)
            }
        }
        guideLipTask = pulse
        handler.post(pulse)
    }

    private fun showGuidePanel() {
        if (guideBubble == null || guidePanel != null || card != null) return
        removeGuideBubbleOnly()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(dp(20), dp(18), dp(20), dp(16))
            background = rounded(0xFF191722.toInt(), 26, 0xFFDDB2F2.toInt()); elevation = dp(16).toFloat()
        }
        panel.addView(TextView(this).apply { text = "Shinobu · your study guide"; setTextColor(Color.WHITE); textSize = 21f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER; setPadding(0, 0, 0, dp(8)) })
        panel.addView(Button(this).apply { text = "Close · return to app"; isAllCaps = false; setOnClickListener { closeGuidePanel() } }, LinearLayout.LayoutParams(-1, dp(44)))
        val stats = TextView(this).apply { text = companionStatsSummary(); setTextColor(0xFFE6DCEB.toInt()); textSize = 15f; gravity = Gravity.CENTER; setPadding(dp(4), dp(6), dp(4), dp(10)) }
        guidePanelStatus = stats
        panel.addView(stats, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply { text = "Next task: ${currentTimetableTask()}\nAre you following your timetable?"; setTextColor(0xFFF3E8F6.toInt()); textSize = 15f; gravity = Gravity.CENTER; setPadding(dp(4), dp(2), dp(4), dp(10)) })
        panel.addView(Button(this).apply {
            text = "Chat with Shinobu · ask by text or voice"; isAllCaps = false
            setOnClickListener {
                guidePanel = null; guidePanelStatus = null
                try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(panel) } catch (_: Exception) { }
                try { startActivity(Intent(this@FocusAccessibilityService, ShinobuChatActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                catch (_: Exception) { Toast.makeText(this@FocusAccessibilityService, "Could not open Shinobu chat.", Toast.LENGTH_SHORT).show() }
            }
        }, LinearLayout.LayoutParams(-1, dp(48)))
        val reports = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        reports.addView(Button(this).apply { text = "On track"; isAllCaps = false; setOnClickListener { requestCompanionAdvice(currentTimetableTask(), "The student says they are on track") } }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { rightMargin = dp(4) })
        reports.addView(Button(this).apply { text = "Need to catch up"; isAllCaps = false; setOnClickListener { requestCompanionAdvice(currentTimetableTask(), "The student says they need to catch up") } }, LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(4) })
        panel.addView(reports, LinearLayout.LayoutParams(-1, dp(52)))
        panel.addView(Button(this).apply { text = "Call me · play voice"; isAllCaps = false; setOnClickListener { guidePanel = null; guidePanelStatus = null; try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(panel) } catch (_: Exception) { }; showCompanionCall(currentTimetableTask(), true) } }, LinearLayout.LayoutParams(-1, dp(48)))
        panel.addView(Button(this).apply { text = "Hide guide for 30 minutes"; isAllCaps = false; setOnClickListener { getSharedPreferences("companion", MODE_PRIVATE).edit().putLong("guide_hidden_until", System.currentTimeMillis() + 30 * 60_000L).apply(); removeGuideViews() } }, LinearLayout.LayoutParams(-1, dp(44)))
        panel.addView(Button(this).apply { text = "Turn off companion"; isAllCaps = false; setOnClickListener { getSharedPreferences("companion", MODE_PRIVATE).edit().putBoolean("enabled", false).apply(); removeGuideViews(); scheduleCompanionCheck() } }, LinearLayout.LayoutParams(-1, dp(44)))
        val panelWidth = (resources.displayMetrics.widthPixels - dp(48)).coerceAtLeast(dp(280))
        val params = WindowManager.LayoutParams(panelWidth, WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT).apply { gravity = Gravity.CENTER }
        try { (getSystemService(WINDOW_SERVICE) as WindowManager).addView(panel, params); guidePanel = panel }
        catch (_: Exception) { guidePanel = null; guidePanelStatus = null }
    }

    private fun companionStatsSummary(): String {
        val study = getSharedPreferences("study", MODE_PRIVATE)
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val minutes = try { JSONObject(study.getString("daily_minutes", "{}")) } catch (_: Exception) { JSONObject() }
        val sessions = try { JSONObject(study.getString("daily_sessions", "{}")) } catch (_: Exception) { JSONObject() }
        val active = study.getStringSet("active_study_days", emptySet()).orEmpty()
        val streak = currentStudyStreak(active, today)
        return "Today: ${minutes.optInt(today, 0)} study min · ${sessions.optInt(today, 0)} sessions\n${study.getInt("xp", 0)} XP · $streak study-day streak\nFinished sessions: ${study.getInt("finished_sessions", 0)}"
    }

    private fun currentStudyStreak(active: Set<String>, today: String): Int {
        var streak = 0
        val cursor = java.util.Calendar.getInstance()
        val dateFmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        if (!active.contains(today)) cursor.add(java.util.Calendar.DAY_OF_YEAR, -1)
        val freezes = mutableSetOf<String>()
        while (streak < 3660) {
            val day = dateFmt.format(cursor.time)
            if (active.contains(day)) streak++ else {
                if (active.none { it < day }) break
                val monday = cursor.clone() as java.util.Calendar
                val daysFromMonday = (monday.get(java.util.Calendar.DAY_OF_WEEK) + 5) % 7
                monday.add(java.util.Calendar.DAY_OF_YEAR, -daysFromMonday)
                if (!freezes.add(dateFmt.format(monday.time))) break
            }
            cursor.add(java.util.Calendar.DAY_OF_YEAR, -1)
        }
        return streak
    }

    private fun companionStatsData(): JSONObject {
        val study = getSharedPreferences("study", MODE_PRIVATE)
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val minutes = try { JSONObject(study.getString("daily_minutes", "{}")) } catch (_: Exception) { JSONObject() }
        val sessions = try { JSONObject(study.getString("daily_sessions", "{}")) } catch (_: Exception) { JSONObject() }
        val active = study.getStringSet("active_study_days", emptySet()).orEmpty()
        return JSONObject().put("today_minutes", minutes.optInt(today, 0)).put("today_sessions", sessions.optInt(today, 0))
            .put("total_xp", study.getInt("xp", 0)).put("finished_sessions", study.getInt("finished_sessions", 0))
            .put("study_day_streak", currentStudyStreak(active, today))
    }

    private fun removeGuideBubbleOnly() {
        guideLipTask?.let { handler.removeCallbacks(it) }; guideLipTask = null
        try { companionPlayer?.stop(); companionPlayer?.release() } catch (_: Exception) { }
        companionPlayer = null
        guideBubble?.let { try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } catch (_: Exception) { } }
        guideBubble = null; guideLips = null; guideBubbleParams = null
    }

    private fun closeGuidePanel() {
        guidePanel?.let { try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } catch (_: Exception) { } }
        guidePanel = null; guidePanelStatus = null
        val foreground = try { rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
        if (foreground != null) updateGuideForForeground(foreground)
    }

    private fun removeGuideViews() {
        removeGuideBubbleOnly()
        guidePanel?.let { try { (getSystemService(WINDOW_SERVICE) as WindowManager).removeView(it) } catch (_: Exception) { } }
        guidePanel = null; guidePanelStatus = null
    }

    private fun showPendingLockReminder() {
        val prefs = getSharedPreferences("focus", MODE_PRIVATE)
        if (!prefs.getBoolean("pending_lock_reminder", false)) return
        if ((getSystemService(KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked) return
        val foreground = rootInActiveWindow?.packageName?.toString()
        if (foreground == null || foreground in whatsapp || (foreground in ignored && foreground != "com.studyguard.focus")) return
        prefs.edit().putBoolean("pending_lock_reminder", false).apply()
        pairAfterCurrentCard = true
        closeTaskAfterPair = true
        handler.postDelayed({ showCard("luffy") }, 500)
    }

    /** Polls only after the student paired a parent and enabled parent mode on this phone. */
    private fun scheduleParentControlPoll(delayMs: Long = 1_000L) {
        parentControlPollTask?.let { handler.removeCallbacks(it) }
        parentControlPollTask = null
        val settings = try { ParentControlClient.settings(this) } catch (_: Exception) { return }
        if (!settings.optBoolean("enabled", false) || !settings.optBoolean("paired", false)) {
            ParentVideoCalls.notifyRequest(this, null)
            return
        }
        val task = Runnable {
            parentControlPollTask = null
            if (parentControlPollInFlight) { scheduleParentControlPoll(15_000L); return@Runnable }
            parentControlPollInFlight = true
            Thread {
                try {
                    ParentControlClient.flushStops(this)
                    val result = ParentControlClient.poll(this)
                    ParentVideoCalls.notifyRequest(this, result.callId)
                    handler.post { ParentVideoCalls.tryAutoAnswer(this, result.callId) }
                    result.commands.forEach { command ->
                        val accepted = applyParentFocusCommand(command)
                        val id = command.optString("id")
                        if (id.matches(Regex("[0-9a-fA-F-]{36}"))) ParentControlClient.acknowledge(this, id, accepted)
                    }
                    val focus = getSharedPreferences("focus", MODE_PRIVATE)
                    val currentApp = if (getSharedPreferences("parent_control", MODE_PRIVATE).getBoolean("share_current_app", false)) currentAppLabel() else null
                    ParentControlClient.publishStatus(this, focus.getBoolean("monitoring", false), focus.getLong("session_ends_at", 0L), currentApp)
                } catch (_: Exception) {
                    // The next poll retries; no server response can disable the student's local controls.
                } finally {
                    handler.post {
                        parentControlPollInFlight = false
                        scheduleParentControlPoll(15_000L)
                    }
                }
            }.apply { name = "StudyGuard-Parent-Command-Poll"; isDaemon = true; start() }
        }
        parentControlPollTask = task
        handler.postDelayed(task, delayMs)
    }

    private fun currentAppLabel(): String? {
        val keyguard = getSystemService(KEYGUARD_SERVICE) as android.app.KeyguardManager
        val power = getSystemService(POWER_SERVICE) as android.os.PowerManager
        if (keyguard.isKeyguardLocked || !power.isInteractive) return null
        val pkg = try { rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null } ?: return null
        if (pkg == launcherPackage || pkg == "com.android.systemui") return null
        return try {
            val info = packageManager.getApplicationInfo(pkg, 0)
            packageManager.getApplicationLabel(info).toString().trim().take(80).ifBlank { null }
        } catch (_: Exception) { null }
    }

    private fun applyParentFocusCommand(command: JSONObject): Boolean {
        if (command.optString("command") != "start_focus") return false
        val parentPrefs = getSharedPreferences("parent_control", MODE_PRIVATE)
        if (!parentPrefs.getBoolean("enabled", false) || !ParentControlClient.settings(this).optBoolean("paired", false)) return false
        val focus = getSharedPreferences("focus", MODE_PRIVATE)
        val commandId = command.optString("id")
        if (!commandId.matches(Regex("[0-9a-fA-F-]{36}"))) return false
        if (focus.getBoolean("monitoring", false)) return focus.getString("parent_command_id", "") == commandId
        val minutes = command.optInt("minutes", 0)
        if (minutes !in 5..180) return false
        val startedAt = System.currentTimeMillis()
        val strict = command.optBoolean("strict_mode", false)
        val previousStrict = focus.getBoolean("strict_blocking", false)
        AttentionCoach.start(getSharedPreferences("attention", MODE_PRIVATE), startedAt, minutes, "parent")
        focus.edit().putBoolean("monitoring", true).putInt("session_minutes", minutes)
            .putString("parent_command_id", commandId).putBoolean("parent_previous_strict", previousStrict)
            .putBoolean("parent_strict", strict).putBoolean("strict_blocking", strict || previousStrict)
            .putLong("session_started_at", startedAt).putLong("session_ends_at", startedAt + minutes * 60_000L)
            .putBoolean("session_completion_pending", false).putBoolean("verified_required", false).apply()
        sendBroadcast(Intent(ACTION_SESSION_CHANGED).setPackage(packageName))
        handler.post { Toast.makeText(this, "Parent-requested focus started · you can use the emergency exit at any time.", Toast.LENGTH_LONG).show() }
        return true
    }

    private fun scheduleSessionExpiry() {
        expiryRunnable?.let { handler.removeCallbacks(it) }
        expiryRunnable = null
        foregroundWatchdog?.let { handler.removeCallbacks(it) }
        foregroundWatchdog = null
        val prefs = getSharedPreferences("focus", MODE_PRIVATE)
        if (!prefs.getBoolean("monitoring", false)) return
        scheduleForegroundWatchdog()
        val remaining = prefs.getLong("session_ends_at", 0L) - System.currentTimeMillis()
        val task = Runnable {
            val current = getSharedPreferences("focus", MODE_PRIVATE)
            if (current.getBoolean("monitoring", false) && current.getLong("session_ends_at", 0L) <= System.currentTimeMillis()) {
                val endedAt = current.getLong("session_ends_at", System.currentTimeMillis())
                ParentControlClient.finishParentSession(this, false)
                closeTrackedApp(endedAt)
                current.edit().putBoolean("monitoring", false)
                    .putLong("session_ends_at", 0L)
                    .putLong("session_completed_start", current.getLong("session_started_at", 0L))
                    .putLong("session_started_at", 0L)
                    .putBoolean("session_completion_pending", true)
                    .putLong("completed_session_end", endedAt)
                    .putInt("completed_session_minutes", current.getInt("session_minutes", 25))
                    .apply()
                foregroundWatchdog?.let { handler.removeCallbacks(it) }
                foregroundWatchdog = null
            }
        }
        expiryRunnable = task
        if (remaining <= 0L) handler.post(task) else handler.postDelayed(task, remaining)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null || event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_WINDOWS_CHANGED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_SCROLLED &&
            event.eventType != AccessibilityEvent.TYPE_VIEW_CLICKED) return
        val pkg = event.packageName?.toString() ?: return
        val now = System.currentTimeMillis()
        if (getSharedPreferences("focus", MODE_PRIVATE).getBoolean("parent_call_screen_active", false)) {
            dismissCard()
            removeGuideViews()
            if (pkg != packageName) lastPackage = pkg
            return
        }
        updateGuideForForeground(pkg)
        if (event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED && (pkg == launcherPackage || pkg == "com.android.systemui")) {
            pendingUserAppClickUntil = now + 12_000L
        }
        val youtube = pkg == "com.google.android.youtube" || pkg == "com.google.android.youtube.tv"
        val gatePrefs = getSharedPreferences("poneglyph_gate", MODE_PRIVATE)
        if (youtube && gatePrefs.getBoolean("enabled", false)) {
            val passUntil = gatePrefs.getLong("pass_until", 0L)
            if (now > passUntil && now - lastGateLaunchAt > 2_000L) {
                lastGateLaunchAt = now
                try {
                    startActivity(Intent(this, PoneglyphGateActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                } catch (_: Exception) { }
                return
            }
        }
        val appChanged = pkg != lastPackage
        if (appChanged) {
            lastPackage = pkg
            handleAppSwitch(pkg, now, youtube)
        }
        val prefs = getSharedPreferences("focus", MODE_PRIVATE)
        if (!prefs.getBoolean("monitoring", false)) {
            if (prefs.getBoolean("pending_lock_reminder", false) && pkg !in whatsapp && (pkg !in ignored || pkg == "com.studyguard.focus")) showPendingLockReminder()
            return
        }
        if (pkg in whatsapp || pkg == packageName) return
        // Embedded lessons run inside StudyGuard. External video apps, including YouTube, are blocked in strict mode.
        if (prefs.getBoolean("strict_blocking", false) && pkg !in ignored) return
        if (youtube) {
            val labels = visibleLabels(rootInActiveWindow).lowercase()
            val sourceId = try { event.source?.viewIdResourceName?.lowercase() ?: "" } catch (_: Exception) { "" }
            val shortsPlayer = "shorts_player" in labels || "shorts_player" in sourceId ||
                ("shorts" in sourceId && ("player" in sourceId || "view" in sourceId || "container" in sourceId)) ||
                ("reel" in sourceId && ("player" in sourceId || "view" in sourceId))
            val studyOnlyYt = prefs.getBoolean("study_only_youtube", true)
            val reminder = when {
                shortsPlayer -> "kanao"
                looksLikeVideo(labels) -> {
                    if (studyOnlyYt && isStudyOrMotivationalVideo(labels)) return
                    "kanao"
                }
                else -> return
            }
            maybeShow(reminder, now)
            return
        }
        if (pkg in ignored) return
    }

    private fun handleAppSwitch(pkg: String, now: Long, youtube: Boolean = pkg == "com.google.android.youtube" || pkg == "com.google.android.youtube.tv") {
        val prefs = getSharedPreferences("focus", MODE_PRIVATE)
        if (!prefs.getBoolean("monitoring", false)) return
        val strict = prefs.getBoolean("strict_blocking", false)
        val labelsHint = try { visibleLabels(rootInActiveWindow).take(200) } catch (_: Exception) { "" }
        val appLabel = DistractionDetector.classifyApp(pkg, labelsHint, true)
        DistractionDetector.recordLabeledSwitch(this, pkg, appLabel)
        if (appLabel == DistractionDetector.AppLabel.AMBIGUOUS) {
            Thread { DistractionDetector.requestAmbiguousSecondOpinion(this, pkg, labelsHint) }.apply { isDaemon = true; start() }
        }
        trackApp(pkg, now, strict && pkg !in ignored && pkg !in whatsapp && pkg != packageName && pkg != launcherPackage)
        if (pkg in whatsapp || pkg == packageName || pkg in ignored || pkg == launcherPackage || (youtube && !strict)) {
            if (pkg != launcherPackage) pendingUserAppClickUntil = 0L
            return
        }
        if (lastReminder == "other_app" && now - lastShownAt < cooldownMs && !strict) return
        pendingUserAppClickUntil = 0L
        recordInterruptionDebt(now)
        showOtherAppReminder()
    }

    private fun scheduleForegroundWatchdog() {
        val task = object : Runnable {
            override fun run() {
                val prefs = getSharedPreferences("focus", MODE_PRIVATE)
                if (!prefs.getBoolean("monitoring", false)) { foregroundWatchdog = null; return }
                val pkg = try { rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
                if (pkg != null && pkg != lastPackage) {
                    lastPackage = pkg
                    handleAppSwitch(pkg, System.currentTimeMillis())
                }
                handler.postDelayed(this, 750L)
            }
        }
        foregroundWatchdog = task
        handler.postDelayed(task, 750L)
    }

    private fun showOtherAppReminder() {
        if (getSharedPreferences("focus", MODE_PRIVATE).getBoolean("parent_call_screen_active", false)) return
        if (card != null) return
        val companionPrefs = getSharedPreferences("companion", MODE_PRIVATE)
        val focusPrefs = getSharedPreferences("focus", MODE_PRIVATE)
        if (companionPrefs.getBoolean("enabled", false) && companionPrefs.getBoolean("adaptive_nudges", true)) {
            AdaptiveCompanion.recordSlip(companionPrefs, focusPrefs.getLong("session_started_at", 0L), System.currentTimeMillis(), "app_switch")
        }
        AttentionCoach.interruption(getSharedPreferences("attention", MODE_PRIVATE), focusPrefs.getLong("session_started_at", 0L), System.currentTimeMillis(), "app_switch")
        removeGuideViews()
        lastReminder = "other_app"
        lastShownAt = System.currentTimeMillis()
        handler.post { showFullScreenReminderVideo("other_app_reminder.mp4", "", "") }
    }

    private fun analyticsDay(time: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(time))

    private fun recordInterruptedFocus(startAt: Long, endAt: Long, outcome: String) {
        if (startAt <= 0L || endAt <= startAt) return
        val study = getSharedPreferences("study", MODE_PRIVATE)
        if (startAt <= study.getLong("last_recorded_interrupted_start", 0L)) return
        val focus = getSharedPreferences("focus", MODE_PRIVATE)
        val history = try { JSONArray(study.getString("session_history", "[]")) } catch (_: Exception) { JSONArray() }
        val recent = JSONArray(); val cutoff = endAt - 90L * 24 * 60 * 60 * 1000
        for (i in 0 until history.length()) { val row = history.optJSONObject(i) ?: continue; if (row.optLong("end", 0L) >= cutoff) recent.put(row) }
        recent.put(JSONObject().put("start", startAt).put("end", endAt).put("plannedMinutes", focus.getInt("session_minutes", 25))
            .put("elapsedSeconds", (endAt - startAt) / 1000L).put("completed", false).put("outcome", outcome))
        study.edit().putString("session_history", recent.toString()).putLong("last_recorded_interrupted_start", startAt).apply()
    }

    private fun trackApp(pkg: String, now: Long, blockedAttempt: Boolean) {
        val focus = getSharedPreferences("focus", MODE_PRIVATE)
        if (!focus.getBoolean("analytics_enabled", false)) return
        val changed = trackedPackage != pkg
        if (changed) closeTrackedApp(now)
        if (blockedAttempt && changed) addBlockedAttempt(analyticsDay(now))
        if (!changed) return
        if ((pkg in ignored && pkg != packageName) || pkg.startsWith("com.android.") || pkg.startsWith("com.google.android.permissioncontroller")) return
        trackedPackage = pkg
        trackedSince = now
        val flush = Runnable {
            flushTrackedUsage()
            if (trackedPackage != null) handler.postDelayed(usageFlush!!, 60_000L)
        }
        usageFlush = flush
        handler.postDelayed(flush, 60_000L)
    }

    private fun flushTrackedUsage(endAt: Long = System.currentTimeMillis()) {
        val pkg = trackedPackage
        val startAt = trackedSince
        if (pkg != null && startAt > 0L && endAt > startAt) addAppTime(analyticsDay(endAt), pkg, endAt - startAt)
        if (pkg != null) trackedSince = endAt
    }

    private fun closeTrackedApp(endAt: Long = System.currentTimeMillis()) {
        usageFlush?.let { handler.removeCallbacks(it) }
        usageFlush = null
        flushTrackedUsage(endAt)
        trackedPackage = null
        trackedSince = 0L
    }

    private fun addAppTime(dayKey: String, pkg: String, elapsed: Long) {
        val prefs = getSharedPreferences("analytics", MODE_PRIVATE)
        val all = try { JSONObject(prefs.getString("daily", "{}")) } catch (_: Exception) { JSONObject() }
        val day = all.optJSONObject(dayKey) ?: JSONObject()
        val apps = day.optJSONObject("apps") ?: JSONObject()
        apps.put(pkg, apps.optLong(pkg, 0L) + elapsed)
        day.put("apps", apps)
        all.put(dayKey, day)
        pruneAnalytics(all, dayKey)
        prefs.edit().putString("daily", all.toString()).apply()
    }

    private fun recordInterruptionDebt(now: Long) {
        val prefs = getSharedPreferences("analytics", MODE_PRIVATE)
        val costMin = prefs.getInt("debt_cost_minutes", 23).coerceIn(5, 30)
        val dayKey = analyticsDay(now)
        val all = try { JSONObject(prefs.getString("daily", "{}")) } catch (_: Exception) { JSONObject() }
        val day = all.optJSONObject(dayKey) ?: JSONObject()
        day.put("interruptions", day.optInt("interruptions", 0) + 1)
        day.put("focusDebtMinutes", day.optInt("focusDebtMinutes", 0) + costMin)
        all.put(dayKey, day)
        pruneAnalytics(all, dayKey)
        prefs.edit().putString("daily", all.toString()).apply()
    }

    private fun addBlockedAttempt(dayKey: String) {
        val prefs = getSharedPreferences("analytics", MODE_PRIVATE)
        val all = try { JSONObject(prefs.getString("daily", "{}")) } catch (_: Exception) { JSONObject() }
        val day = all.optJSONObject(dayKey) ?: JSONObject()
        day.put("blockedAttempts", day.optInt("blockedAttempts", 0) + 1)
        all.put(dayKey, day)
        pruneAnalytics(all, dayKey)
        prefs.edit().putString("daily", all.toString()).apply()
    }

    private fun pruneAnalytics(all: JSONObject, currentDay: String) {
        val cutoff = try {
            val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(currentDay) ?: Date()
            SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(date.time - 90L * 24 * 60 * 60 * 1000))
        } catch (_: Exception) { "0000-00-00" }
        val keys = all.keys(); val remove = mutableListOf<String>()
        while (keys.hasNext()) { val key = keys.next(); if (key < cutoff) remove += key }
        remove.forEach { all.remove(it) }
    }

    private fun showStrictBlockingScreen(blockedPackage: String) {
        if (currentWho == "strict") return
        if (card != null) dismissCard()
        currentWho = "strict"
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(30, 36, 30, 30)
            background = GradientDrawable().apply { setColor(0xFF10131B.toInt()); setStroke(2, 0xFFB5F2D2.toInt()) }
        }
        panel.addView(TextView(this).apply {
            text = "Focus session is active"; setTextColor(Color.WHITE); textSize = 26f; typeface = Typeface.DEFAULT_BOLD; gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(-1, -2))
        panel.addView(TextView(this).apply {
            text = "This app is paused by your optional strict-blocking setting. WhatsApp remains allowed. Use Android's unpin gesture to access system controls or Settings."
            setTextColor(0xFFE5E6EF.toInt()); textSize = 17f; gravity = Gravity.CENTER; setPadding(0, 20, 0, 24)
        }, LinearLayout.LayoutParams(-1, -2))
        val back = Button(this).apply {
            text = "Return to StudyGuard"; isAllCaps = false
            setOnClickListener {
                dismissCard()
                try { startActivity(Intent(this@FocusAccessibilityService, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)) }
                catch (_: Exception) { performGlobalAction(GLOBAL_ACTION_HOME) }
            }
        }
        panel.addView(back, LinearLayout.LayoutParams(-1, 58))
        panel.addView(Button(this).apply {
            text = "Go out · stop focus"; isAllCaps = false
            setOnClickListener { emergencyExit() }
        }, LinearLayout.LayoutParams(-1, 58).apply { topMargin = 12 })
        val params = WindowManager.LayoutParams(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY, WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_FULLSCREEN,
            android.graphics.PixelFormat.TRANSLUCENT).apply { gravity = Gravity.CENTER }
        try { attachCardOverlay(panel, params) }
        catch (_: Exception) { card = null; currentWho = null }
        cardTimeout = Runnable { dismissCard() }.also { handler.postDelayed(it, 120_000L) }
    }

    private fun isStudyOrMotivationalVideo(labels: String): Boolean {
        val blocked = listOf(
            "shorts", "meme", "prank", "roast", "reaction", "vlog", "gaming",
            "gameplay", "highlights", "trailer", "comedy", "gossip", "unboxing"
        )
        if (blocked.any { it in labels }) return false
        val allowed = listOf(
            "study", "lecture", "class", "chapter", "physics", "chemistry", "math",
            "calculus", "algebra", "organic", "biology", "jee", "neet", "sat", "upsc",
            "gate", "suneung", "exam", "revision", "notes", "ncert", "solution",
            "derivation", "tutorial", "course", "coding", "programming", "algorithm",
            "science", "history", "economics", "motivat", "inspir", "discipline",
            "mindset", "speech", "ted", "lofi", "lo-fi", "focus music", "study music",
            "instrumental", "ambient", "pomodoro", "binaural", "classical", "workout",
            "gym", "anime ost", "epic music", "motivational song", "study with me"
        )
        if (allowed.any { it in labels }) return true
        val taskWords = currentTimetableTask().lowercase(Locale.ROOT)
            .split(Regex("\\W+")).filter { it.length >= 4 }
        return taskWords.any { it in labels }
    }

    private fun looksLikeVideo(labels: String): Boolean {
        val cues = listOf("comments", "subscribe", "video player", "pause video", "play video", "share video", "watch_player", "player_view", "player_controls", "player_control", "video_player", "player_seek_bar", "scrim")
        return cues.any { it in labels }
    }

    private fun visibleLabels(root: AccessibilityNodeInfo?): String {
        if (root == null) return ""
        val result = StringBuilder()
        fun visit(node: AccessibilityNodeInfo) {
            node.text?.let { result.append(it).append(' ') }
            node.contentDescription?.let { result.append(it).append(' ') }
            node.viewIdResourceName?.let { result.append(it).append(' ') }
            for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)
        }
        visit(root)
        return result.toString()
    }

    private fun maybeShow(who: String, now: Long) {
        if (card != null) return
        if (who == lastReminder && now - lastShownAt < cooldownMs) return
        if (who == "kanao" || who == "shinobu") {
            val companionPrefs = getSharedPreferences("companion", MODE_PRIVATE)
            val focusPrefs = getSharedPreferences("focus", MODE_PRIVATE)
            if (companionPrefs.getBoolean("enabled", false) && companionPrefs.getBoolean("adaptive_nudges", true)) {
                AdaptiveCompanion.recordSlip(companionPrefs, focusPrefs.getLong("session_started_at", 0L), now, "video_distraction")
            }
            AttentionCoach.interruption(getSharedPreferences("attention", MODE_PRIVATE), focusPrefs.getLong("session_started_at", 0L), now, "video_distraction")
        }
        lastReminder = who
        lastShownAt = now
        handler.post { showCard(who) }
    }

    private fun showCard(who: String) {
        if (card != null) return
        if (who == "luffy" && PersonalReminders.file(this, "luffy") != null) {
            showFullScreenReminderVideo("luffy_personal.mp4", "", "")
            return
        }
        if (who == "kanao") {
            showFullScreenReminderVideo(
                "kanao_shorts.mp4",
                "Kanao says:",
                "You know that if you play, you play to win. Why distract yourself?"
            )
            return
        }
        if (who == "shinobu") {
            showFullScreenReminderVideo("shinobu_video.mp4", "Shinobu says:", "")
            return
        }
        if (who == "zoro") {
            showFullScreenReminderVideo(
                "zoro_distraction.mp4",
                "Zoro says:",
                "No, you cannot defeat Tanishq-sama. You know what you have to do: study."
            )
            return
        }
        currentWho = who
        val reminder = when (who) {
            "kanao" -> Reminder("Kanao", "You know that if you play, you play to win. Why distract yourself?", "https://image.tensorartassets.com/cdn-cgi/image/anim%3Dtrue%2Cplain%3Dfalse%2Cw%3D500%2Cq%3D85/model_showcase/0/44569fb9-2479-f083-7a59-6e203ea930ee.jpeg", "🦋", 0xFFCEB3FF.toInt())
            "shinobu" -> Reminder("Shinobu", "Why now? Is that all?", "https://i.pinimg.com/736x/d7/3e/9e/d73e9e22b35f02393629d19dfa3cab66.jpg", "🦋", 0xFFD7BCFF.toInt())
            "zoro" -> Reminder("Zoro", "Korusteara e't ni' me koresteara.", "https://imagedelivery.net/LBWXYQ-XnKSYxbZ-NuYGqQ/576bf733-58d8-4bbe-ab52-ae234b348500/avatarhd", "⚔️", 0xFFB5F2D2.toInt())
            else -> Reminder("Luffy", "I am baka, but you shall study.", "https://images.everyeye.it/img-notizie/perchE-one-piece-non-introdotto-canti-marinareschi-veri-pirati-v3-816684-1200x1200.webp", "🏴‍☠️", 0xFFFFB7A7.toInt())
        }
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(24, 22, 24, 18)
            background = rounded(0xFF191E29.toInt(), 28, 0xFF41495B.toInt())
            elevation = 18f
        }
        val portrait = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = rounded(reminder.tint, 100, reminder.tint)
            clipToOutline = true
            contentDescription = "${reminder.name} reminder portrait"
            setImageDrawable(rounded(reminder.tint, 100, reminder.tint))
        }
        panel.addView(portrait, LinearLayout.LayoutParams(220, 220))
        Thread {
            try {
                val bitmap = URL(reminder.imageUrl).openConnection().apply { connectTimeout = 3500; readTimeout = 3500 }.getInputStream().use { BitmapFactory.decodeStream(it) }
                if (bitmap != null) handler.post { if (card === panel) portrait.setImageBitmap(bitmap) }
            } catch (_: Exception) { }
        }.start()
        panel.addView(TextView(this).apply {
            text = "${reminder.emoji}  ${reminder.name}"
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(0, 12, 0, 2)
        })
        panel.addView(TextView(this).apply {
            text = reminder.message
            setTextColor(0xFFE5E6EF.toInt())
            textSize = 17f
            gravity = Gravity.CENTER
            setPadding(4, 8, 4, 16)
        })
        speak(reminder.message)
        val close = Button(this).apply {
            text = "Okay, back to it"
            isAllCaps = false
            setTextColor(0xFF102019.toInt())
            background = rounded(0xFFB5F2D2.toInt(), 16, 0xFFB5F2D2.toInt())
            setOnClickListener { dismissCard() }
        }
        panel.addView(close, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 52))
        panel.addView(Button(this).apply {
            text = "Go out · stop focus"; isAllCaps = false
            setOnClickListener { emergencyExit() }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 48).apply { topMargin = 8 })
        val params = WindowManager.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.90f).toInt(),
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.CENTER; windowAnimations = android.R.style.Animation_Dialog }
        try {
            attachCardOverlay(panel, params)
            val timeout = Runnable { dismissCard() }
            cardTimeout = timeout
            handler.postDelayed(timeout, 14_000)
        } catch (_: Exception) { card = null }
    }

    private fun showFullScreenReminderVideo(assetName: String, heading: String, message: String) {
        if (getSharedPreferences("focus", MODE_PRIVATE).getBoolean("parent_call_screen_active", false)) return
        val who = when (assetName) {
            "kanao_shorts.mp4" -> "kanao"
            "shinobu_video.mp4" -> "shinobu"
            "other_app_reminder.mp4" -> "other_app"
            "luffy_personal.mp4" -> "luffy"
            else -> "zoro"
        }
        currentWho = who
        val personalFile = PersonalReminders.file(this, who)
        val personal = PersonalReminders.settings(this, who)
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val video = VideoView(this).apply { setZOrderMediaOverlay(true) }
        root.addView(video, FrameLayout.LayoutParams(-1, -1))

        val headline = TextView(this).apply {
            text = if (personalFile != null) "" else heading
            setTextColor(Color.WHITE)
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(24, 32, 24, 16)
            background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xCC080A10.toInt(), Color.TRANSPARENT))
        }
        if (heading.isBlank() || personalFile != null) headline.visibility = View.GONE
        root.addView(headline, FrameLayout.LayoutParams(-1, 112, Gravity.TOP))

        val quote = TextView(this).apply {
            text = message
            setTextColor(Color.WHITE)
            textSize = 20f
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(28, 18, 28, 18)
            background = rounded(0xB8000000.toInt(), 20, 0x66FFFFFF)
        }
        if (message.isBlank() || personalFile != null) quote.visibility = View.GONE
        val quoteParams = FrameLayout.LayoutParams(-1, WindowManager.LayoutParams.WRAP_CONTENT, Gravity.CENTER).apply {
            leftMargin = 24; rightMargin = 24
        }
        root.addView(quote, quoteParams)

        val backToStudy = Button(this).apply {
            text = if (assetName == "other_app_reminder.mp4") "Back to StudyGuard" else "Back to study"
            isAllCaps = false
            textSize = 18f
            setTextColor(0xFF102019.toInt())
            background = rounded(0xFFB5F2D2.toInt(), 18, 0xFFB5F2D2.toInt())
            setOnClickListener {
                dismissCard()
                try {
                    startActivity(Intent(this@FocusAccessibilityService, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
                } catch (_: Exception) { performGlobalAction(GLOBAL_ACTION_BACK) }
            }
        }
        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(14, 10, 14, 12)
            background = rounded(0xDD10131B.toInt(), 22, 0x99FFFFFF.toInt())
        }
        controls.addView(backToStudy, LinearLayout.LayoutParams(-1, 56).apply { bottomMargin = 8 })
        if (assetName == "kanao_shorts.mp4") {
            val openStudyYt = Button(this).apply {
                text = "Open Study / Motivational Videos"
                isAllCaps = false
                textSize = 16f
                setTextColor(Color.WHITE)
                background = rounded(0xFF3A2A52.toInt(), 18, 0xFFB892E6.toInt())
                setOnClickListener {
                    dismissCard()
                    try {
                        startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=study+with+me+motivational+music"))
                                .setPackage("com.google.android.youtube")
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    } catch (_: Exception) {
                        try {
                            startActivity(
                                Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=study+with+me+motivational+music"))
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        } catch (_: Exception) { }
                    }
                }
            }
            controls.addView(openStudyYt, LinearLayout.LayoutParams(-1, 52).apply { bottomMargin = 8 })
        }
        if (assetName == "other_app_reminder.mp4") {
            val emergencyPanel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; visibility = View.GONE
                setPadding(22, 22, 22, 18)
                background = rounded(0xFF191E29.toInt(), 24, 0xFFB5F2D2.toInt())
            }
            emergencyPanel.addView(TextView(this).apply {
                text = "Is the mobile hanged?"; setTextColor(Color.WHITE); textSize = 21f; gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(-1, -2))
            emergencyPanel.addView(Button(this).apply {
                text = "Yes — remove this layer"; isAllCaps = false
                setOnClickListener { dismissCard() }
            }, LinearLayout.LayoutParams(-1, 54))
            emergencyPanel.addView(Button(this).apply {
                text = "No — keep watching"; isAllCaps = false
                setOnClickListener { emergencyPanel.visibility = View.GONE }
            }, LinearLayout.LayoutParams(-1, 50))
            root.addView(emergencyPanel, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { leftMargin = 28; rightMargin = 28 })
            val emergency = Button(this).apply {
                text = "Emergency · Is my mobile hanged?"; isAllCaps = false
                visibility = View.GONE
                setOnClickListener { emergencyPanel.visibility = View.VISIBLE }
            }
            controls.addView(emergency, LinearLayout.LayoutParams(-1, 54).apply { bottomMargin = 8 })
            emergency.postDelayed({ if (card === root) emergency.visibility = View.VISIBLE }, 35_000L)
        }
        val goOut = Button(this).apply {
            text = "Go out · stop focus"; isAllCaps = false
            setTextColor(Color.WHITE); setBackgroundColor(0xFF8B1D2C.toInt())
            setOnClickListener { emergencyExit() }
        }
        controls.addView(goOut, LinearLayout.LayoutParams(-1, 56))
        root.addView(controls, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            leftMargin = 18; rightMargin = 18; bottomMargin = (resources.displayMetrics.density * 42).toInt()
        })

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_FULLSCREEN,
            android.graphics.PixelFormat.TRANSLUCENT
        ).apply { gravity = Gravity.TOP or Gravity.START }
        try {
            attachCardOverlay(root, params)
            val timeout = Runnable { dismissCard() }
            cardTimeout = timeout
            handler.postDelayed(timeout, 120_000L)
            val file = personalFile ?: java.io.File(cacheDir, assetName)
            if (personalFile == null && (!file.exists() || file.length() <= 0L)) {
                assets.open(assetName).use { input -> file.outputStream().use { output -> input.copyTo(output) } }
            }
            video.setVideoURI(Uri.fromFile(file))
            video.setOnPreparedListener { player ->
                if (android.os.Build.VERSION.SDK_INT >= 23) {
                    player.setVideoScalingMode(if (personalFile != null || assetName == "other_app_reminder.mp4") MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT else MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
                }
                player.isLooping = personalFile == null && assetName != "other_app_reminder.mp4"
                if (personalFile != null && personal.optBoolean("speak", false)) {
                    personalReminderSpeaking = true
                    speak(personal.optString("message"))
                }
                video.start()
            }
            if (personalFile != null) video.setOnCompletionListener { dismissCard() }
            else if (assetName == "other_app_reminder.mp4") video.setOnCompletionListener { video.pause() }
            video.setOnErrorListener { _, _, _ ->
                quote.text = if (assetName == "other_app_reminder.mp4") "Return to your study session when you’re ready." else "You know that if you play, you play to win. Why distract yourself?"
                quote.visibility = View.VISIBLE
                true
            }
        } catch (_: Exception) {
            quote.text = if (assetName == "other_app_reminder.mp4") "This reminder clip could not be played. Return to your study session when you’re ready." else "You know that if you play, you play to win. Why distract yourself?\n\nThe video could not be played on this device."
            quote.visibility = View.VISIBLE
        }
    }

    private fun rounded(color: Int, radiusDp: Int, stroke: Int): GradientDrawable = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radiusDp * resources.displayMetrics.density
        setStroke((1 * resources.displayMetrics.density).toInt().coerceAtLeast(1), stroke)
    }

    private fun attachCardOverlay(view: View, params: WindowManager.LayoutParams) {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val stale = activeCardOverlays.toList()
        activeCardOverlays.clear()
        card?.let { prev ->
            if (prev !in stale) {
                try { wm.removeViewImmediate(prev) } catch (_: Exception) { try { wm.removeView(prev) } catch (_: Exception) { } }
            }
        }
        stale.forEach { prev ->
            try { wm.removeViewImmediate(prev) } catch (_: Exception) { try { wm.removeView(prev) } catch (_: Exception) { } }
        }
        card = view
        activeCardOverlays.add(view)
        wm.addView(view, params)
    }

    private fun dismissCard() {
        val old = card
        val overlays = activeCardOverlays.toList()
        activeCardOverlays.clear()
        if (old == null && overlays.isEmpty()) return
        val dismissed = currentWho
        card = null
        currentWho = null
        if (personalReminderSpeaking) { speech?.stop(); pendingSpeech = null; personalReminderSpeaking = false }
        if (dismissed == "companion") {
            speech?.stop()
            companionLipTask?.let { handler.removeCallbacks(it) }; companionLipTask = null
            try { companionPlayer?.stop() } catch (_: Exception) { }
            try { companionPlayer?.release() } catch (_: Exception) { }
            companionPlayer = null
            companionAdviceView = null
        }
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        old?.let { v ->
            try { wm.removeViewImmediate(v) } catch (_: Exception) { try { wm.removeView(v) } catch (_: Exception) { } }
        }
        overlays.forEach { v ->
            if (v !== old) {
                try { wm.removeViewImmediate(v) } catch (_: Exception) { try { wm.removeView(v) } catch (_: Exception) { } }
            }
        }
        cardTimeout?.let { handler.removeCallbacks(it) }
        cardTimeout = null
        if (pairAfterCurrentCard && dismissed == "luffy") handler.post { showCard("zoro") }
        else if (pairAfterCurrentCard && dismissed == "zoro") {
            pairAfterCurrentCard = false
            if (closeTaskAfterPair) {
                closeTaskAfterPair = false
                try { (getSystemService(ACTIVITY_SERVICE) as ActivityManager).appTasks.forEach { it.finishAndRemoveTask() } } catch (_: Exception) { }
            }
        }
        if (dismissed == "companion") {
            val foreground = try { rootInActiveWindow?.packageName?.toString() } catch (_: Exception) { null }
            if (foreground != null) updateGuideForForeground(foreground)
        }
    }

    private fun emergencyExit() {
        closeTrackedApp()
        pairAfterCurrentCard = false
        closeTaskAfterPair = false
        handler.removeCallbacks(expiryRunnable ?: Runnable {})
        handler.removeCallbacks(foregroundWatchdog ?: Runnable {})
        expiryRunnable = null
        foregroundWatchdog = null
        speech?.stop()
        dismissCard()
        removeGuideViews()
        val prefs = getSharedPreferences("focus", MODE_PRIVATE)
        ParentControlClient.finishParentSession(this, true)
        prefs.edit().putBoolean("monitoring", false).putBoolean("strict_blocking", false)
            .putBoolean("pending_lock_reminder", false).putBoolean("session_completion_pending", false)
            .putLong("session_ends_at", 0L).putLong("session_started_at", 0L)
            .putLong("completed_session_end", 0L).putLong("session_completed_start", 0L).commit()
        sendBroadcast(Intent(ACTION_SESSION_CHANGED).setPackage(packageName))
        try {
            startActivity(Intent(this, MainActivity::class.java)
                .putExtra(MainActivity.EXTRA_EMERGENCY_EXIT, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        } catch (_: Exception) { performGlobalAction(GLOBAL_ACTION_HOME) }
    }

    private fun speak(text: String) {
        if (!speechReady) { pendingSpeech = text; return }
        pendingSpeech = null
        speech?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "focus-reminder")
    }

    override fun onInterrupt() = dismissCard()
    override fun onDestroy() {
        closeTrackedApp()
        dismissCard()
        removeGuideViews()
        handler.removeCallbacksAndMessages(null)
        if (receiverRegistered) try { unregisterReceiver(systemReceiver) } catch (_: Exception) { }
        speech?.stop()
        speech?.shutdown()
        companionScheduleTask?.let { handler.removeCallbacks(it) }
        try { companionPlayer?.release() } catch (_: Exception) { }; companionPlayer = null
        super.onDestroy()
    }
}
