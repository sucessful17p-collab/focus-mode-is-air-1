package com.studyguard.focus

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.ComponentName
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.MediaMetadataRetriever
import android.media.AudioTrack
import android.media.AudioFormat
import android.media.AudioAttributes
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import android.widget.LinearLayout
import android.widget.EditText
import android.os.Handler
import android.os.Looper
import android.Manifest
import android.content.ContentValues
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.security.MessageDigest
import java.util.Date
import java.util.Locale
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient

class MainActivity : Activity() {
    companion object {
        const val EXTRA_EMERGENCY_EXIT = "com.studyguard.focus.EMERGENCY_EXIT"
        const val EXTRA_JEE_FOCUS_TOPIC = "com.studyguard.focus.JEE_FOCUS_TOPIC"
    }
    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private var cheerLayer: FrameLayout? = null
    private var cheerPlayer: VideoView? = null
    private var speech: TextToSpeech? = null
    private var speechReady = false
    private var pendingSpeech: String? = null
    private var recorder: MediaRecorder? = null
    private var recordingDialog: AlertDialog? = null
    private var recordingPath: File? = null
    private var recordingCapsule = false
    private var recordingActive = false
    private var recordingTimeout: Runnable? = null
    private var verificationActivityLaunched = false
    private val handler = Handler(Looper.getMainLooper())
    private val recordPermissionRequest = 73
    private val videoNoteRequest = 74
    private var videoCapsule = false
    private var pendingVideoCaptureUri: Uri? = null
    private var notePlayer: MediaPlayer? = null
    private var soundTrack: AudioTrack? = null
    private var soundThread: Thread? = null
    private val soundActive = AtomicBoolean(false)
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ParentControlClient.flushStops(this)
        speech = TextToSpeech(applicationContext) { status ->
            speechReady = status == TextToSpeech.SUCCESS
            pendingSpeech?.let { speakReminder(it) }
        }
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                if (intent.getBooleanExtra(EXTRA_EMERGENCY_EXIT, false)) completeEmergencyExit() else {
                    syncWebState()
                    val queuedTopic = intent.getStringExtra(EXTRA_JEE_FOCUS_TOPIC)
                    if (!queuedTopic.isNullOrBlank()) web.evaluateJavascript("window.queueTopicFocus && window.queueTopicFocus(${JSONObject.quote(queuedTopic.take(80))})", null)
                }
            }
        }
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(Bridge(), "Android")
        root = FrameLayout(this)
        root.addView(web, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        web.loadUrl("file:///android_asset/index.html")
        showParentCallRequest(intent)
    }
    override fun onResume() {
        super.onResume()
        val parent = getSharedPreferences("parent_control", MODE_PRIVATE)
        if (android.os.Build.VERSION.SDK_INT >= 33 && parent.getBoolean("enabled", false) &&
            !parent.getBoolean("notification_prompted", false) && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            parent.edit().putBoolean("notification_prompted", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 4822)
        }
        getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("study_screen_active", false).putBoolean("main_activity_visible", true).apply()
        if (::web.isInitialized) {
            web.postDelayed({ syncWebState() }, 250)
        }
    }
    override fun onPause() {
        getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("main_activity_visible", false).apply()
        super.onPause()
    }
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        showParentCallRequest(intent)
        if (intent.getBooleanExtra(EXTRA_EMERGENCY_EXIT, false)) completeEmergencyExit()
        val topic = intent.getStringExtra(EXTRA_JEE_FOCUS_TOPIC)
        if (!topic.isNullOrBlank() && ::web.isInitialized) {
            web.post { web.evaluateJavascript("window.queueTopicFocus && window.queueTopicFocus(${JSONObject.quote(topic.take(80))})", null) }
        }
    }
    private fun showParentCallRequest(intent: Intent) {
        val id = intent.getStringExtra(ParentVideoCalls.EXTRA_CALL_ID) ?: return
        val decline = intent.getBooleanExtra(ParentVideoCalls.EXTRA_DECLINE, false)
        val auto = intent.getBooleanExtra(ParentVideoCalls.EXTRA_AUTO, false)
        intent.removeExtra(ParentVideoCalls.EXTRA_CALL_ID)
        intent.removeExtra(ParentVideoCalls.EXTRA_DECLINE)
        intent.removeExtra(ParentVideoCalls.EXTRA_AUTO)
        if (!id.matches(Regex("[0-9a-fA-F-]{36}"))) return
        if (decline) { answerParentCall(id, false); return }
        if (auto && ParentVideoCalls.canAutoAnswer(this)) { answerParentCall(id, true, true); return }
        AlertDialog.Builder(this).setTitle("Parent video call")
            .setMessage("Your paired parent requested a video call. Join opens the call screen, where you choose whether to share your camera and microphone.")
            .setNegativeButton("Decline") { _, _ -> answerParentCall(id, false) }
            .setNeutralButton("Later", null)
            .setPositiveButton("Join") { _, _ -> answerParentCall(id, true) }.show()
    }
    private fun answerParentCall(id: String, join: Boolean, auto: Boolean = false) {
        Thread {
            try {
                val url = ParentControlClient.answerCall(this, id, join)
                if (url != null) runOnUiThread {
                    ParentVideoCalls.notifyRequest(this, null)
                    val automatic = auto && ParentVideoCalls.canAutoAnswer(this)
                    startActivity(Intent(this, ParentCallActivity::class.java).putExtra(ParentCallActivity.EXTRA_URL, url)
                        .putExtra(ParentCallActivity.EXTRA_AUTO_JOIN, automatic))
                }
            } catch (error: Exception) {
                runOnUiThread { Toast.makeText(this, error.message ?: "Call request expired.", Toast.LENGTH_LONG).show() }
            }
        }.apply { name = "StudyGuard-Answer-Call"; isDaemon = true; start() }
    }
    private fun completeEmergencyExit() {
        ParentControlClient.finishParentSession(this, true)
        getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("monitoring", false)
            .putBoolean("strict_blocking", false).putBoolean("pending_lock_reminder", false)
            .putBoolean("session_completion_pending", false).putBoolean("verified_required", false).putLong("session_ends_at", 0L)
            .putLong("session_started_at", 0L).putLong("completed_session_end", 0L)
            .putLong("session_completed_start", 0L).apply()
        getSharedPreferences("parent_control", MODE_PRIVATE).edit().putBoolean("enabled", false).apply()
        sendBroadcast(Intent(FocusAccessibilityService.ACTION_SESSION_CHANGED).setPackage(packageName))
        val leave = {
            try { stopLockTask() } catch (_: Exception) { }
            finishAndRemoveTask()
        }
        if (::web.isInitialized) web.evaluateJavascript("localStorage.setItem('strictMode','0');", { leave() }) else leave()
    }
    private fun syncWebState() {
        if (!::web.isInitialized) return
        val finishedSession = finalizeCompletedSession()
        val prefs = getSharedPreferences("focus", MODE_PRIVATE)
        val duration = prefs.getInt("session_minutes", 25)
        val remaining = ((prefs.getLong("session_ends_at", 0L) - System.currentTimeMillis()) / 1000L).coerceAtLeast(0)
        val active = prefs.getBoolean("monitoring", false) && isFocusServiceEnabled() && remaining > 0
        if (!active && prefs.getBoolean("session_completion_pending", false) && prefs.getBoolean("verified_required", false) && !verificationActivityLaunched) {
            launchPendingVerification(prefs)
        }
        if (!active) {
            val wasActive = prefs.getBoolean("monitoring", false)
            val startedAt = prefs.getLong("session_started_at", 0L)
            if (wasActive && startedAt > 0L) recordInterruptedSession(startedAt, minOf(System.currentTimeMillis(), prefs.getLong("session_ends_at", System.currentTimeMillis())), "interrupted")
            prefs.edit().putBoolean("monitoring", false).putLong("session_ends_at", 0L).putLong("session_started_at", 0L).apply()
            try { stopLockTask() } catch (_: Exception) { }
        }
        web.evaluateJavascript("window.setSessionDuration && window.setSessionDuration($duration); window.monitoringState && window.monitoringState($active,$remaining)", null)
        val completed = getSharedPreferences("study", MODE_PRIVATE).getString("completed_pdfs", "[]") ?: "[]"
        web.evaluateJavascript("window.loadCompleted && window.loadCompleted($completed)", null)
        web.evaluateJavascript("window.loadStudyStats && window.loadStudyStats(${studyStatsJson()})", null)
        if (finishedSession) showSessionCelebration()
    }
    inner class Bridge {
        @JavascriptInterface fun openReminderStudio() = runOnUiThread {
            startActivity(Intent(this@MainActivity, ReminderStudioActivity::class.java))
        }
        @JavascriptInterface fun openJeeDiagnosis() = runOnUiThread {
            startActivity(Intent(this@MainActivity, JeeDiagnosisActivity::class.java))
        }
        @JavascriptInterface fun openSuneungMode() = runOnUiThread {
            startActivity(Intent(this@MainActivity, SuneungExamActivity::class.java))
        }
        @JavascriptInterface fun getPoneglyphGateStatus(): String {
            val prefs = getSharedPreferences("poneglyph_gate", MODE_PRIVATE)
            val passUntil = prefs.getLong("pass_until", 0L)
            val remainingMin = ((passUntil - System.currentTimeMillis()) / 60_000L).coerceAtLeast(0L)
            val sum = PoneglyphEngine.summary(this@MainActivity)
            return JSONObject().put("enabled", prefs.getBoolean("enabled", false))
                .put("pass_minutes", remainingMin)
                .put("pool_count", sum.trackedCount)
                .put("avg_mastery", sum.avgMasteryPct)
                .put("avg_recall", sum.avgRecallPct)
                .put("at_risk", sum.atRiskCount)
                .put("weakest", sum.weakestLabel).toString()
        }
        @JavascriptInterface fun setPoneglyphGateEnabled(enabled: Boolean) {
            getSharedPreferences("poneglyph_gate", MODE_PRIVATE).edit().putBoolean("enabled", enabled).apply()
            if (enabled && !isFocusServiceEnabled()) runOnUiThread {
                Toast.makeText(this@MainActivity, "Enable StudyGuard accessibility service so Poneglyph Gate can guard YouTube.", Toast.LENGTH_LONG).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        @JavascriptInterface fun getExamCountdown(): String {
            val prefs = getSharedPreferences("suneung", MODE_PRIVATE)
            return JSONObject().put("name", prefs.getString("dday_name", "").orEmpty())
                .put("date", prefs.getString("dday_date", "").orEmpty()).toString()
        }
        @JavascriptInterface fun saveExamCountdown(name: String, date: String) {
            getSharedPreferences("suneung", MODE_PRIVATE).edit()
                .putString("dday_name", name.trim().take(40))
                .putString("dday_date", date.trim().take(10)).apply()
        }
        @JavascriptInterface fun openSleepReview(mode: String) = runOnUiThread {
            startActivity(
                Intent(this@MainActivity, SleepReviewActivity::class.java)
                    .putExtra(SleepReviewActivity.EXTRA_MODE, mode)
            )
        }
        @JavascriptInterface fun getSleepSettings(): String {
            val prefs = getSharedPreferences("sleep_loop", MODE_PRIVATE)
            return JSONObject().put("bedtime", prefs.getString("bedtime", "22:30").orEmpty())
                .put("auto_morning", prefs.getBoolean("auto_morning", true))
                .put("morning_pending", prefs.getBoolean("morning_pending", false)).toString()
        }
        @JavascriptInterface fun saveSleepSettings(bedtime: String, autoMorning: Boolean) {
            getSharedPreferences("sleep_loop", MODE_PRIVATE).edit()
                .putString("bedtime", bedtime.trim().take(5))
                .putBoolean("auto_morning", autoMorning).apply()
        }
        @JavascriptInterface fun openActiveLearning(mode: String) = runOnUiThread {
            startActivity(
                Intent(this@MainActivity, ActiveLearningActivity::class.java)
                    .putExtra(ActiveLearningActivity.EXTRA_MODE, mode)
            )
        }
        @JavascriptInterface fun getInterruptionLedger(): String {
            val prefs = getSharedPreferences("analytics", MODE_PRIVATE)
            val cost = prefs.getInt("debt_cost_minutes", 23)
            val daily = try { JSONObject(prefs.getString("daily", "{}")) } catch (_: Exception) { JSONObject() }
            val todayKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
            val todayObj = daily.optJSONObject(todayKey)
            val todayInt = todayObj?.optInt("interruptions", 0) ?: 0
            val todayDebt = todayObj?.optInt("focusDebtMinutes", 0) ?: 0
            var weekDebt = 0
            var weekInt = 0
            val cal = java.util.Calendar.getInstance()
            val fmt = SimpleDateFormat("yyyy-MM-dd", Locale.US)
            for (i in 0 until 7) {
                val obj = daily.optJSONObject(fmt.format(cal.time))
                if (obj != null) {
                    weekInt += obj.optInt("interruptions", 0)
                    weekDebt += obj.optInt("focusDebtMinutes", 0)
                }
                cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
            }
            return JSONObject().put("cost", cost)
                .put("today_interruptions", todayInt)
                .put("today_debt_min", todayDebt)
                .put("week_interruptions", weekInt)
                .put("week_debt_min", weekDebt).toString()
        }
        @JavascriptInterface fun setFocusDebtCost(minutes: Int) {
            getSharedPreferences("analytics", MODE_PRIVATE).edit()
                .putInt("debt_cost_minutes", minutes.coerceIn(5, 30)).apply()
        }
        @JavascriptInterface fun isStudyOnlyYoutubeEnabled(): Boolean =
            getSharedPreferences("focus", MODE_PRIVATE).getBoolean("study_only_youtube", true)
        @JavascriptInterface fun setStudyOnlyYoutubeEnabled(enabled: Boolean) {
            getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("study_only_youtube", enabled).apply()
        }
        @JavascriptInterface fun getDistractionMetrics(): String {
            val m = DistractionDetector.computeFocusMetrics(this@MainActivity)
            return JSONObject().put("focus_score", m.focusScore)
                .put("risk_pct", m.distractionRiskPct)
                .put("risk_level", m.riskLevel)
                .put("hops", m.appSwitchesToday)
                .put("unlocks", m.unlocksToday)
                .put("usage_stats", m.usageStatsAvailable)
                .put("summary", m.summaryLine).toString()
        }
        @JavascriptInterface fun refreshFocusInsight() {
            Thread {
                val insight = DistractionDetector.generateAiInsight(this@MainActivity)
                runOnUiThread {
                    web.evaluateJavascript("window.onFocusInsightLoaded && window.onFocusInsightLoaded(${JSONObject.quote(insight)})", null)
                }
            }.apply { name = "StudyGuard-Focus-Insight"; isDaemon = true; start() }
        }
        @JavascriptInterface fun speakReminder(text: String) = runOnUiThread { this@MainActivity.speakReminder(text.take(180)) }
        @JavascriptInterface fun stopReminder() = runOnUiThread { speech?.stop(); pendingSpeech = null }
        @JavascriptInterface fun emergencyExit() = runOnUiThread { completeEmergencyExit() }
        @JavascriptInterface fun completeFocusSession() = runOnUiThread { syncWebState() }
        @JavascriptInterface fun recordPastNote(capsule: Boolean) = runOnUiThread { chooseNoteType(capsule) }
        @JavascriptInterface fun playPastNote() = runOnUiThread { playSavedNote() }
        @JavascriptInterface fun playTimeCapsule() = runOnUiThread { playSavedNote(true) }
        @JavascriptInterface fun setStrictBlocking(enabled: Boolean): Boolean {
            if (!enabled && getSharedPreferences("focus", MODE_PRIVATE).getBoolean("parent_strict", false)) {
                runOnUiThread { Toast.makeText(this@MainActivity, "End the parent session to turn off its strict mode.", Toast.LENGTH_LONG).show() }
                return false
            }
            getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("strict_blocking", enabled).apply()
            runOnUiThread {
                if (enabled && getSharedPreferences("focus", MODE_PRIVATE).getBoolean("monitoring", false)) try { startLockTask() } catch (_: Exception) { }
                if (!enabled) try { stopLockTask() } catch (_: Exception) { }
                Toast.makeText(this@MainActivity, if (enabled) "Strict blocking enabled for focus sessions" else "Strict blocking disabled", Toast.LENGTH_SHORT).show()
            }
            return true
        }
        @JavascriptInterface fun setAnalytics(enabled: Boolean) {
            getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("analytics_enabled", enabled).apply()
            sendBroadcast(Intent(FocusAccessibilityService.ACTION_SESSION_CHANGED).setPackage(packageName))
            runOnUiThread { web.evaluateJavascript("window.loadStudyStats && window.loadStudyStats(${studyStatsJson()})", null) }
        }
        @JavascriptInterface fun getStudyStats(): String = studyStatsJson()
        @JavascriptInterface fun clearAnalytics() {
            getSharedPreferences("analytics", MODE_PRIVATE).edit().clear().apply()
            runOnUiThread { web.evaluateJavascript("window.loadStudyStats && window.loadStudyStats(${studyStatsJson()})", null) }
        }
        @JavascriptInterface fun setSoundscape(name: String) = runOnUiThread { playSoundscape(name) }
        @JavascriptInterface fun isCompanionEnabled(): Boolean = getSharedPreferences("companion", MODE_PRIVATE).getBoolean("enabled", false)
        @JavascriptInterface fun isAdaptiveCompanionEnabled(): Boolean = getSharedPreferences("companion", MODE_PRIVATE).getBoolean("adaptive_nudges", true)
        @JavascriptInterface fun getAdaptiveCompanionSummary(): String = AdaptiveCompanion.summary(getSharedPreferences("companion", MODE_PRIVATE))
        @JavascriptInterface fun isAttentionCoachEnabled(): Boolean = getSharedPreferences("attention", MODE_PRIVATE).getBoolean("enabled", false)
        @JavascriptInterface fun setAttentionCoachEnabled(enabled: Boolean) {
            val prefs = getSharedPreferences("attention", MODE_PRIVATE)
            prefs.edit().putBoolean("enabled", enabled).apply()
            runOnUiThread { web.evaluateJavascript("window.updateAttentionSummary && window.updateAttentionSummary(${JSONObject.quote(AttentionCoach.summary(prefs))})", null) }
        }
        @JavascriptInterface fun recordAttentionRating(rating: Int) {
            val prefs = getSharedPreferences("attention", MODE_PRIVATE)
            AttentionCoach.recordNextRating(prefs, rating.coerceIn(1, 5))
            runOnUiThread { web.evaluateJavascript("window.updateAttentionSummary && window.updateAttentionSummary(${JSONObject.quote(AttentionCoach.summary(prefs))})", null) }
        }
        @JavascriptInterface fun getAttentionSummary(): String = AttentionCoach.summary(getSharedPreferences("attention", MODE_PRIVATE))
        @JavascriptInterface fun clearAttentionData() {
            val prefs = getSharedPreferences("attention", MODE_PRIVATE)
            AttentionCoach.clear(prefs)
            runOnUiThread { web.evaluateJavascript("window.updateAttentionSummary && window.updateAttentionSummary(${JSONObject.quote(AttentionCoach.summary(prefs))})", null) }
        }
        @JavascriptInterface fun setAdaptiveCompanionEnabled(enabled: Boolean) {
            getSharedPreferences("companion", MODE_PRIVATE).edit().putBoolean("adaptive_nudges", enabled).apply()
            sendBroadcast(Intent(FocusAccessibilityService.ACTION_COMPANION_SETTINGS).setPackage(packageName))
        }
        @JavascriptInterface fun clearAdaptiveCompanionData() {
            val prefs = getSharedPreferences("companion", MODE_PRIVATE)
            val edit = prefs.edit().remove("adaptive_start_samples").remove("adaptive_slip_samples")
            prefs.all.keys.filter { it.startsWith("adaptive_") }.forEach { edit.remove(it) }
            edit.apply()
            runOnUiThread { web.evaluateJavascript("window.updateAdaptiveSummary && window.updateAdaptiveSummary(${JSONObject.quote(AdaptiveCompanion.summary(prefs))})", null) }
        }
        @JavascriptInterface fun setCompanionSettings(enabled: Boolean, schedule: String, endpoint: String) {
            val safeSchedule = schedule.take(4000)
            val safeEndpoint = endpoint.trim().take(300)
            if (safeEndpoint.isNotEmpty() && !safeEndpoint.startsWith("https://", true)) {
                runOnUiThread { Toast.makeText(this@MainActivity, "The companion AI endpoint must use HTTPS.", Toast.LENGTH_LONG).show() }
                return
            }
            val companionPrefs = getSharedPreferences("companion", MODE_PRIVATE)
            val wasEnabled = companionPrefs.getBoolean("enabled", false)
            val companionEdit = companionPrefs.edit().putBoolean("enabled", enabled)
                .putString("schedule", safeSchedule).putString("endpoint", safeEndpoint)
            if (enabled && !wasEnabled) companionEdit.putBoolean("welcome_pending", true).remove("guide_hidden_until")
            if (!enabled) companionEdit.putBoolean("welcome_pending", false)
            companionEdit.apply()
            sendBroadcast(Intent(FocusAccessibilityService.ACTION_COMPANION_SETTINGS).setPackage(packageName))
            runOnUiThread {
                Toast.makeText(this@MainActivity, if (enabled) "Shinobu timetable calls saved. Accessibility service must be enabled." else "Shinobu calls disabled.", Toast.LENGTH_LONG).show()
                if (enabled && !isFocusServiceEnabled()) startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
        }
        @JavascriptInterface fun getOllamaSettings(): String {
            val prefs = getSharedPreferences("companion", MODE_PRIVATE)
            return JSONObject().put("enabled", prefs.getBoolean("ollama_enabled", false))
                .put("base_url", prefs.getString("ollama_base_url", "").orEmpty())
                .put("model", prefs.getString("ollama_model", "").orEmpty()).toString()
        }
        @JavascriptInterface fun saveOllamaSettings(enabled: Boolean, baseUrl: String, model: String): Boolean {
            try {
                val safeUrl = if (enabled) OllamaLocal.normalizeBaseUrl(baseUrl) else ""
                val safeModel = if (enabled) OllamaLocal.normalizeModel(model) else model.trim().take(100)
                getSharedPreferences("companion", MODE_PRIVATE).edit()
                    .putBoolean("ollama_enabled", enabled).putString("ollama_base_url", safeUrl)
                    .putString("ollama_model", safeModel).apply()
                return true
            } catch (e: IllegalArgumentException) {
                runOnUiThread { Toast.makeText(this@MainActivity, e.message ?: "Check Ollama settings.", Toast.LENGTH_LONG).show() }
                return false
            }
        }
        @JavascriptInterface fun testOllamaConnection(baseUrl: String) {
            Thread {
                try {
                    val normalized = OllamaLocal.normalizeUserUrl(baseUrl)
                    val models = OllamaLocal.listModels(normalized)
                    val arr = org.json.JSONArray()
                    models.forEach { arr.put(it) }
                    val msg = if (models.isEmpty()) "Connected to $normalized, but no models installed. Run: ollama pull qwen2.5:1.5b"
                        else "Connected to $normalized — ${models.size} model(s) loaded."
                    runOnUiThread {
                        web.evaluateJavascript("window.onOllamaModelsLoaded && window.onOllamaModelsLoaded(true,${JSONObject.quote(msg)},$arr,${JSONObject.quote(normalized)})", null)
                    }
                } catch (e: Exception) {
                    val msg = e.message ?: "Could not reach Ollama. Check Wi-Fi, OLLAMA_HOST=0.0.0.0:11434, and Windows Firewall."
                    runOnUiThread {
                        web.evaluateJavascript("window.onOllamaModelsLoaded && window.onOllamaModelsLoaded(false,${JSONObject.quote(msg)},[],\"\")", null)
                    }
                }
            }.apply { name = "StudyGuard-Ollama-Test"; isDaemon = true; start() }
        }
        @JavascriptInterface fun scanOllamaOnWifi() {
            Thread {
                val hosts = OllamaLocal.discoverHosts()
                val arr = org.json.JSONArray()
                hosts.forEach { arr.put(it) }
                runOnUiThread {
                    web.evaluateJavascript("window.onOllamaHostsScanned && window.onOllamaHostsScanned($arr)", null)
                }
            }.apply { name = "StudyGuard-Ollama-Scan"; isDaemon = true; start() }
        }
        @JavascriptInterface fun getParentControlSettings(): String = ParentControlClient.settings(this@MainActivity)
            .put("service_enabled", isFocusServiceEnabled()).toString()
        @JavascriptInterface fun setParentAutoAnswer(enabled: Boolean) = runOnUiThread {
            val prefs = getSharedPreferences("parent_control", MODE_PRIVATE)
            if (!enabled) {
                prefs.edit().putBoolean("auto_answer", false).apply()
                updateAutoAnswerUi(false)
            } else {
                AlertDialog.Builder(this@MainActivity).setTitle("Enable automatic video calls?")
                    .setMessage("When your paired parent calls, StudyGuard may open the visible call screen and share your camera and microphone automatically while the phone is unlocked. You can turn this off here or leave the call at any time.")
                    .setNegativeButton("Cancel") { _, _ -> updateAutoAnswerUi(false) }
                    .setOnCancelListener { updateAutoAnswerUi(false) }
                    .setPositiveButton("Enable") { _, _ ->
                        val missing = arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
                            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
                        if (missing.isEmpty()) { prefs.edit().putBoolean("auto_answer", true).apply(); updateAutoAnswerUi(true) }
                        else requestPermissions(missing, 4824)
                    }.show()
            }
        }
        @JavascriptInterface fun openPendingParentCall() = runOnUiThread {
            val id = getSharedPreferences("parent_control", MODE_PRIVATE).getString("pending_call_id", null)
            if (id == null) Toast.makeText(this@MainActivity, "No pending parent call.", Toast.LENGTH_SHORT).show()
            else showParentCallRequest(Intent().putExtra(ParentVideoCalls.EXTRA_CALL_ID, id))
        }
        @JavascriptInterface fun setParentAppSharing(enabled: Boolean) {
            getSharedPreferences("parent_control", MODE_PRIVATE).edit().putBoolean("share_current_app", enabled).apply()
            sendBroadcast(Intent(FocusAccessibilityService.ACTION_SESSION_CHANGED).setPackage(packageName))
        }
        @JavascriptInterface fun saveParentControlSettings(enabled: Boolean, baseUrl: String, deviceLabel: String): Boolean {
            return try {
                ParentControlClient.saveSettings(this@MainActivity, enabled, baseUrl, deviceLabel)
                sendBroadcast(Intent(FocusAccessibilityService.ACTION_SESSION_CHANGED).setPackage(packageName))
                if (enabled && android.os.Build.VERSION.SDK_INT >= 33 &&
                    !getSharedPreferences("parent_control", MODE_PRIVATE).getBoolean("notification_prompted", false) &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) runOnUiThread {
                    getSharedPreferences("parent_control", MODE_PRIVATE).edit().putBoolean("notification_prompted", true).apply()
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 4822)
                }
                if (enabled && !isFocusServiceEnabled()) runOnUiThread {
                    Toast.makeText(this@MainActivity, "Enable StudyGuard focus reminders so this phone can check for parent requests.", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                true
            } catch (e: IllegalArgumentException) {
                runOnUiThread { Toast.makeText(this@MainActivity, e.message ?: "Check parent-control settings.", Toast.LENGTH_LONG).show() }
                false
            }
        }
        @JavascriptInterface fun pairWithParent(code: String) {
            Thread {
                try {
                    ParentControlClient.pair(this@MainActivity, code)
                    sendBroadcast(Intent(FocusAccessibilityService.ACTION_SESSION_CHANGED).setPackage(packageName))
                    runOnUiThread { web.evaluateJavascript("window.parentPairResult(true,${JSONObject.quote("Parent pairing verified. Enable StudyGuard focus reminders so parent requests can reach this phone.")})", null) }
                } catch (e: Exception) {
                    runOnUiThread { web.evaluateJavascript("window.parentPairResult(false,${JSONObject.quote(e.message ?: "Could not verify the parent code.")})", null) }
                }
            }.apply { name = "StudyGuard-Parent-Pairing"; isDaemon = true; start() }
        }
        @JavascriptInterface fun unlinkParentControl() {
            Thread {
                ParentControlClient.unlink(this@MainActivity)
                sendBroadcast(Intent(FocusAccessibilityService.ACTION_SESSION_CHANGED).setPackage(packageName))
                runOnUiThread { Toast.makeText(this@MainActivity, "Parent link removed.", Toast.LENGTH_SHORT).show() }
            }.apply { name = "StudyGuard-Parent-Unlink"; isDaemon = true; start() }
        }
        @JavascriptInterface fun callCompanion() {
            if (!isFocusServiceEnabled()) {
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "Enable the StudyGuard accessibility service to show the call layer.", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
                return
            }
            sendBroadcast(Intent(FocusAccessibilityService.ACTION_COMPANION_CALL).setPackage(packageName)
                .putExtra("task", ""))
        }
        @JavascriptInterface fun playCompanionVoiceSample() { runOnUiThread { this@MainActivity.playCompanionVoiceSample() } }
        @JavascriptInterface fun openShinobuChat() { runOnUiThread { startActivity(Intent(this@MainActivity, ShinobuChatActivity::class.java)) } }
        @JavascriptInterface fun setMonitoring(enabled: Boolean, minutes: Int) {
            runOnUiThread {
                val prefs = getSharedPreferences("focus", MODE_PRIVATE)
                if (!enabled) {
                    ParentControlClient.finishParentSession(this@MainActivity, true)
                    val wasActive = prefs.getBoolean("monitoring", false)
                    val startedAt = prefs.getLong("session_started_at", 0L)
                    if (wasActive && startedAt > 0L) recordInterruptedSession(startedAt, System.currentTimeMillis(), "ended_early")
                    prefs.edit().putBoolean("monitoring", false).putLong("session_ends_at", 0L).putLong("session_started_at", 0L)
                        .putBoolean("verified_required", false).remove("verified_source_uri").remove("verified_source_type").apply()
                    try { stopLockTask() } catch (_: Exception) { }
                    sendBroadcast(Intent(FocusAccessibilityService.ACTION_SESSION_CHANGED).setPackage(packageName))
                    Toast.makeText(this@MainActivity, "Study reminders paused", Toast.LENGTH_SHORT).show()
                    web.evaluateJavascript("window.monitoringState(false)", null)
                    web.evaluateJavascript("window.loadStudyStats && window.loadStudyStats(${studyStatsJson()})", null)
                    return@runOnUiThread
                }
                if (!isFocusServiceEnabled()) {
                    Toast.makeText(this@MainActivity, "Turn on StudyGuard focus reminders in Accessibility settings, then return and enable monitoring", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                    return@runOnUiThread
                }
                val sessionMinutes = minutes.coerceIn(5, 180)
                val startedAt = System.currentTimeMillis()
                AttentionCoach.start(getSharedPreferences("attention", MODE_PRIVATE), startedAt, sessionMinutes, "timer")
                val companionPrefs = getSharedPreferences("companion", MODE_PRIVATE)
                if (companionPrefs.getBoolean("enabled", false) && companionPrefs.getBoolean("adaptive_nudges", true)) {
                    AdaptiveCompanion.recordStart(companionPrefs, startedAt)
                    web.evaluateJavascript("window.updateAdaptiveSummary && window.updateAdaptiveSummary(${JSONObject.quote(AdaptiveCompanion.summary(companionPrefs))})", null)
                }
                prefs.edit().putBoolean("monitoring", true)
                    .putInt("session_minutes", sessionMinutes)
                    .putLong("session_started_at", startedAt)
                    .putLong("session_ends_at", startedAt + sessionMinutes * 60_000L)
                    .putBoolean("session_completion_pending", false).putLong("completed_session_end", 0L).apply()
                if (prefs.getBoolean("strict_blocking", false)) try { startLockTask() } catch (_: Exception) { Toast.makeText(this@MainActivity, "Android screen pinning isn't available; strict app blocking remains on.", Toast.LENGTH_LONG).show() }
                sendBroadcast(Intent(FocusAccessibilityService.ACTION_SESSION_CHANGED).setPackage(packageName))
                Toast.makeText(this@MainActivity, "On-device study reminders are active. WhatsApp is exempt.", Toast.LENGTH_LONG).show()
                web.evaluateJavascript("window.monitoringState(true,${sessionMinutes * 60})", null)
            }
        }
        @JavascriptInterface fun choosePdf() {
            runOnUiThread {
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/pdf"
                }
                startActivityForResult(intent, 41)
            }
        }
        @JavascriptInterface fun chooseVerifiedPdf(minutes: Int) {
            runOnUiThread {
                if (!isFocusServiceEnabled()) {
                    Toast.makeText(this@MainActivity, "Enable StudyGuard focus reminders in Accessibility settings before starting a verified session.", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); return@runOnUiThread
                }
                getSharedPreferences("focus", MODE_PRIVATE).edit().putInt("verified_focus_minutes", minutes.coerceIn(5, 180)).apply()
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "application/pdf" }
                startActivityForResult(intent, 43)
            }
        }
        @JavascriptInterface fun startVerifiedVideoSession(videoId: String, fromSeconds: Int, toSeconds: Int, minutes: Int) {
            runOnUiThread {
                if (!videoId.matches(Regex("[A-Za-z0-9_-]{6,20}")) || fromSeconds < 0 || toSeconds <= fromSeconds) {
                    Toast.makeText(this@MainActivity, "Choose a valid saved video and timestamp range.", Toast.LENGTH_SHORT).show(); return@runOnUiThread
                }
                if (!isFocusServiceEnabled()) {
                    Toast.makeText(this@MainActivity, "Enable StudyGuard focus reminders in Accessibility settings before starting a verified session.", Toast.LENGTH_LONG).show()
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)); return@runOnUiThread
                }
                val length = minutes.coerceIn(5, 180)
                val startedAt = System.currentTimeMillis()
                AttentionCoach.start(getSharedPreferences("attention", MODE_PRIVATE), startedAt, length, "video")
                val focus = getSharedPreferences("focus", MODE_PRIVATE)
                focus.edit().putBoolean("monitoring", true).putBoolean("verified_required", true).putBoolean("session_completion_pending", false)
                    .putLong("session_started_at", startedAt).putLong("session_ends_at", startedAt + length * 60_000L).putInt("session_minutes", length)
                    .putString("verified_source_type", "video").putString("verified_video_id", videoId)
                    .putInt("verified_video_from", fromSeconds).putInt("verified_video_to", toSeconds)
                    .putFloat("verified_video_watched_seconds", 0f).putLong("verified_video_last_at", 0L).putFloat("verified_video_last_position", -1f)
                    .putLong("session_completed_start", 0L).putLong("completed_session_end", 0L).apply()
                val companion = getSharedPreferences("companion", MODE_PRIVATE)
                if (companion.getBoolean("enabled", false) && companion.getBoolean("adaptive_nudges", true)) AdaptiveCompanion.recordStart(companion, startedAt)
                sendBroadcast(Intent(FocusAccessibilityService.ACTION_SESSION_CHANGED).setPackage(packageName))
                verificationActivityLaunched = true
                try { startActivityForResult(Intent(this@MainActivity, StudyVideoActivity::class.java).putExtra(StudyVideoActivity.EXTRA_VIDEO_ID, videoId)
                    .putExtra(StudyVideoActivity.EXTRA_VERIFIED, true).putExtra(StudyVideoActivity.EXTRA_FROM_SECONDS, fromSeconds)
                    .putExtra(StudyVideoActivity.EXTRA_TO_SECONDS, toSeconds), 45) }
                catch (_: Exception) { verificationActivityLaunched = false; focus.edit().putBoolean("monitoring", false).putBoolean("verified_required", false).apply(); Toast.makeText(this@MainActivity, "Could not open the selected lesson.", Toast.LENGTH_LONG).show() }
            }
        }
        @JavascriptInterface fun openOfflineVideos() = runOnUiThread {
            startActivity(Intent(this@MainActivity, OfflineVideoActivity::class.java))
        }
        @JavascriptInterface fun openRamVideos() = runOnUiThread {
            startActivity(Intent(this@MainActivity, OfflineVideoActivity::class.java).putExtra(OfflineVideoActivity.EXTRA_RAM_MODE, true))
        }
        @JavascriptInterface fun youtubeLinkOptions() = runOnUiThread {
            val input = EditText(this@MainActivity).apply {
                hint = "https://www.youtube.com/watch?v=…"
                setSingleLine()
                inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI
            }
            AlertDialog.Builder(this@MainActivity).setTitle("YouTube link options").setView(input)
                .setNegativeButton("Cancel", null).setPositiveButton("Continue") { _, _ ->
                    val uri = Uri.parse(input.text.toString().trim())
                    val host = uri.host?.lowercase(Locale.ROOT)
                    val id = when {
                        host == "youtu.be" -> uri.pathSegments.firstOrNull()
                        host in setOf("youtube.com", "www.youtube.com", "m.youtube.com") && uri.path == "/watch" -> uri.getQueryParameter("v")
                        host in setOf("youtube.com", "www.youtube.com", "m.youtube.com") && uri.pathSegments.firstOrNull() in setOf("embed", "live") -> uri.pathSegments.getOrNull(1)
                        else -> null
                    }
                    if (uri.scheme !in setOf("https", "http") || id == null || !id.matches(Regex("[A-Za-z0-9_-]{11}"))) {
                        Toast.makeText(this@MainActivity, "Enter a regular YouTube video link.", Toast.LENGTH_LONG).show()
                    } else showYoutubeLinkActions(id)
                }.show()
        }
        @JavascriptInterface fun openVideo(videoId: String) {
            if (!videoId.matches(Regex("[A-Za-z0-9_-]{6,20}"))) return
            runOnUiThread {
                getSharedPreferences("study", MODE_PRIVATE).edit().putString("selected_study_video_id", videoId).apply()
                try { startActivity(Intent(this@MainActivity, StudyVideoActivity::class.java).putExtra(StudyVideoActivity.EXTRA_VIDEO_ID, videoId)) }
                catch (_: Exception) { Toast.makeText(this@MainActivity, "Could not open the selected study video", Toast.LENGTH_SHORT).show() }
            }
        }
    }

    private fun showYoutubeLinkActions(id: String) {
        AlertDialog.Builder(this).setTitle("YouTube video")
            .setMessage("StudyGuard can play this link online. For offline viewing, open YouTube and use its Download option if available. YouTube controls buffering, so this link cannot be loaded into StudyGuard RAM.")
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Open in YouTube") { _, _ ->
                val uri = Uri.parse("https://www.youtube.com/watch?v=$id")
                try { startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage("com.google.android.youtube")) }
                catch (_: Exception) { try { startActivity(Intent(Intent.ACTION_VIEW, uri)) } catch (_: Exception) {
                    Toast.makeText(this, "No app can open YouTube.", Toast.LENGTH_LONG).show()
                } }
            }
            .setPositiveButton("Play in StudyGuard") { _, _ ->
                startActivity(Intent(this, StudyVideoActivity::class.java).putExtra(StudyVideoActivity.EXTRA_VIDEO_ID, id))
            }.show()
    }

    private fun updateAutoAnswerUi(enabled: Boolean) {
        if (::web.isInitialized) web.evaluateJavascript("window.updateParentAutoAnswer && window.updateParentAutoAnswer($enabled)", null)
    }
    private fun speakReminder(text: String) {
        if (!speechReady) { pendingSpeech = text; return }
        pendingSpeech = null
        speech?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "study-reminder")
    }

    private fun todayKey(time: Long = System.currentTimeMillis()): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(time))

    private fun recordSessionHistory(startAt: Long, endAt: Long, plannedMinutes: Int, completed: Boolean, outcome: String) {
        if (startAt <= 0L || endAt <= startAt) return
        val study = getSharedPreferences("study", MODE_PRIVATE)
        val history = try { JSONArray(study.getString("session_history", "[]")) } catch (_: Exception) { JSONArray() }
        val cutoff = endAt - 90L * 24 * 60 * 60 * 1000
        val recent = JSONArray()
        for (i in 0 until history.length()) {
            val row = history.optJSONObject(i) ?: continue
            if (row.optLong("end", 0L) >= cutoff) recent.put(row)
        }
        recent.put(JSONObject().put("start", startAt).put("end", endAt).put("plannedMinutes", plannedMinutes)
            .put("elapsedSeconds", ((endAt - startAt) / 1000L).coerceAtLeast(0L)).put("completed", completed)
            .put("verified", completed && outcome == "verified").put("outcome", outcome))
        study.edit().putString("session_history", recent.toString()).apply()
    }

    private fun recordInterruptedSession(startAt: Long, endAt: Long, outcome: String) {
        AttentionCoach.finish(getSharedPreferences("attention", MODE_PRIVATE), startAt, endAt, outcome)
        val study = getSharedPreferences("study", MODE_PRIVATE)
        if (startAt <= study.getLong("last_recorded_interrupted_start", 0L)) return
        recordSessionHistory(startAt, endAt, getSharedPreferences("focus", MODE_PRIVATE).getInt("session_minutes", 25), false, outcome)
        study.edit().putLong("last_recorded_interrupted_start", startAt).apply()
        val companionPrefs = getSharedPreferences("companion", MODE_PRIVATE)
        if (companionPrefs.getBoolean("enabled", false) && companionPrefs.getBoolean("adaptive_nudges", true)) {
            AdaptiveCompanion.recordSlip(companionPrefs, startAt, endAt, "early_end")
        }
    }

    private fun totalStudyMinutes(): Int {
        val values = try { JSONObject(getSharedPreferences("study", MODE_PRIVATE).getString("daily_minutes", "{}")) } catch (_: Exception) { JSONObject() }
        var total = 0
        val keys = values.keys()
        while (keys.hasNext()) total += values.optInt(keys.next(), 0)
        return total
    }

    private fun notePrefs() = getSharedPreferences("past_me", MODE_PRIVATE)

    private fun playSoundscape(name: String) {
        val valid = setOf("off", "lofi", "deep", "white", "space", "binaural") + (1..7).map { "phonk$it" }
        if (name !in valid) return
        stopSoundscape()
        if (name == "off") { Toast.makeText(this, "Focus sound is off", Toast.LENGTH_SHORT).show(); return }
        try {
            val rate = 44100
            val phonkIndex = name.removePrefix("phonk").toIntOrNull()?.minus(1)
            val bpm = 112 + (phonkIndex ?: 0) * 7
            val beatFrames = (rate * 60.0 / bpm).toLong().coerceAtLeast(1L)
            val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val bufferFrames = (min / 4).coerceAtLeast(2048)
            val track = AudioTrack.Builder().setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(bufferFrames * 4).setTransferMode(AudioTrack.MODE_STREAM).build()
            soundTrack = track; soundActive.set(true); track.play()
            soundThread = Thread {
                val pcm = ShortArray(bufferFrames * 2)
                val random = Random()
                var frame = 0L; var low = 0.0
                val notes = doubleArrayOf(130.81, 164.81, 196.00, 246.94)
                val phonkBassNotes = doubleArrayOf(49.0, 55.0, 61.74, 46.25, 65.41, 51.91, 58.27)
                while (soundActive.get()) {
                    for (i in 0 until bufferFrames) {
                        val t = (frame + i).toDouble() / rate
                        val noise = random.nextDouble() * 2 - 1
                        low = low * 0.985 + noise * 0.015
                        val left: Double
                        val right: Double
                        val sampleFrame = frame + i
                        when {
                            phonkIndex != null -> {
                                val p = phonkIndex ?: 0
                                val beat = sampleFrame % beatFrames
                                val step = ((sampleFrame / beatFrames) % 8).toInt()
                                val kick = if (beat < rate / 7) kotlin.math.sin(2 * Math.PI * (86 - 48.0 * beat / (rate / 7)) * beat / rate) * 0.22 else 0.0
                                val bassHz = phonkBassNotes[p]
                                val bass = kotlin.math.sin(2 * Math.PI * bassHz * t) * (0.055 + low.coerceIn(-1.0, 1.0) * 0.012)
                                val cowbellOn = step == 2 || step == 6 || (p % 2 == 1 && step == 7)
                                val cowbell = if (cowbellOn) (kotlin.math.sin(2 * Math.PI * (620 + p * 31) * t) * 0.045 + kotlin.math.sin(2 * Math.PI * (930 + p * 23) * t) * 0.022) else 0.0
                                // A short formant-style synth chop gives each beat a voice-like accent without recording or uploading audio.
                                val chopWindow = (rate * 0.19).toLong()
                                val chopPhase = (sampleFrame % (beatFrames * 4))
                                val chop = if (chopPhase < chopWindow && (sampleFrame / (beatFrames * 4)) % 2L == 0L) {
                                    val env = 1.0 - chopPhase.toDouble() / chopWindow
                                    val f1 = 420.0 + p * 37; val f2 = 1180.0 + p * 53
                                    (kotlin.math.sin(2 * Math.PI * f1 * t) * 0.024 + kotlin.math.sin(2 * Math.PI * f2 * t) * 0.012) * env
                                } else 0.0
                                left = kick + bass + cowbell + chop + low * 0.012
                                right = kick + bass + cowbell + chop + low * 0.012
                            }
                            name == "white" -> { left = noise * 0.12; right = left }
                            name == "binaural" -> { left = kotlin.math.sin(2 * Math.PI * 200 * t) * 0.09; right = kotlin.math.sin(2 * Math.PI * 210 * t) * 0.09 }
                            name == "space" -> { val pad = kotlin.math.sin(2 * Math.PI * 110 * t) * 0.045 + kotlin.math.sin(2 * Math.PI * 164.81 * t) * 0.025; left = pad + low * 0.02; right = pad - low * 0.02 }
                            name == "deep" -> { val pad = kotlin.math.sin(2 * Math.PI * 98 * t) * 0.045 + kotlin.math.sin(2 * Math.PI * 146.83 * t) * 0.025; left = pad + low * 0.025; right = pad - low * 0.025 }
                            else -> {
                                val note = notes[((frame / (rate * 2)) % notes.size).toInt()]
                                val beat = frame % (rate / 2)
                                val kick = if (beat < rate / 18) kotlin.math.sin(2 * Math.PI * (75 - 45.0 * beat / (rate / 18)) * beat.toDouble() / rate) * 0.13 else 0.0
                                val chord = kotlin.math.sin(2 * Math.PI * note * t) * 0.035 + kotlin.math.sin(2 * Math.PI * note * 1.25 * t) * 0.018
                                left = chord + kick + low * 0.02; right = chord + kick + low * 0.02
                            }
                        }
                        pcm[i * 2] = (left.coerceIn(-0.8, 0.8) * Short.MAX_VALUE).toInt().toShort()
                        pcm[i * 2 + 1] = (right.coerceIn(-0.8, 0.8) * Short.MAX_VALUE).toInt().toShort()
                    }
                    val written = try { track.write(pcm, 0, pcm.size, AudioTrack.WRITE_BLOCKING) } catch (_: Exception) { -1 }
                    if (written < 0) break
                    frame += bufferFrames
                }
            }.apply { this.name = "StudyGuard-Soundscape"; isDaemon = true; start() }
            Toast.makeText(this, "Soundscape playing · ${name.replaceFirstChar { it.uppercase() }}", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) { stopSoundscape(); Toast.makeText(this, "Couldn't start focus audio on this device.", Toast.LENGTH_SHORT).show() }
    }

    private fun stopSoundscape() {
        soundActive.set(false)
        try { soundTrack?.pause(); soundTrack?.flush(); soundTrack?.stop(); soundTrack?.release() } catch (_: Exception) { }
        soundTrack = null; soundThread = null
    }
    private fun chooseNoteType(capsule: Boolean) {
        if (capsule && totalStudyMinutes() < 3000) { Toast.makeText(this, "Your time capsule unlocks after 50 study hours.", Toast.LENGTH_LONG).show(); return }
        AlertDialog.Builder(this)
            .setTitle(if (capsule) "Time capsule (unlocks at 50h)" else "Leave a 10s note for future you")
            .setItems(arrayOf("Record a 10-second voice note", "Record a 10-second video note")) { _, which ->
                recordingCapsule = capsule
                if (which == 0) {
                    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), recordPermissionRequest)
                    else startVoiceRecording()
                } else {
                    videoCapsule = capsule
                    try {
                        val intent = Intent(MediaStore.ACTION_VIDEO_CAPTURE)
                            .putExtra("android.intent.extra.durationLimit", 10)
                        if (android.os.Build.VERSION.SDK_INT >= 29) {
                            val values = ContentValues().apply {
                                put(MediaStore.Video.Media.DISPLAY_NAME, "studyguard_note_${System.currentTimeMillis()}.mp4")
                                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/StudyGuard")
                            }
                            val output = contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                                ?: error("Could not prepare a video file.")
                            pendingVideoCaptureUri = output
                            intent.putExtra(MediaStore.EXTRA_OUTPUT, output)
                                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                        }
                        startActivityForResult(intent, videoNoteRequest)
                    } catch (error: Exception) {
                        pendingVideoCaptureUri?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) { } }
                        pendingVideoCaptureUri = null
                        Toast.makeText(this, "Could not open a camera for recording: ${error.message ?: "no camera app"}", Toast.LENGTH_LONG).show()
                    }
                }
            }.setNegativeButton("Not now", null).show()
    }

    private fun startVoiceRecording() {
        val temp = File(cacheDir, "past_me_${System.currentTimeMillis()}.m4a")
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 20, 32, 8) }
        val hint = TextView(this).apply { text = "Say something kind to your future self. Recording stops after 10 seconds."; textSize = 15f; gravity = Gravity.CENTER }
        val record = Button(this).apply { text = "Start 10-second recording"; isAllCaps = false }
        val finish = Button(this).apply { text = "Finish and save"; isAllCaps = false; isEnabled = false }
        box.addView(hint); box.addView(record); box.addView(finish)
        recordingDialog = AlertDialog.Builder(this).setTitle(if (recordingCapsule) "Your 50-hour time capsule" else "Past Me to Present Me")
            .setView(box).setNegativeButton("Cancel") { _, _ -> stopVoiceRecording(false) }.create().apply {
                setOnCancelListener { stopVoiceRecording(false) }
            }
        record.setOnClickListener {
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), recordPermissionRequest)
                return@setOnClickListener
            }
            record.isEnabled = false
            try {
                val media = if (android.os.Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
                recorder = media
                recordingPath = temp
                media.setAudioSource(MediaRecorder.AudioSource.MIC)
                media.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
                media.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
                media.setMaxDuration(10_000)
                media.setOutputFile(temp.absolutePath)
                media.prepare(); media.start()
                recordingActive = true
                finish.isEnabled = true
                hint.text = "Recording… speak now. It saves automatically after 10 seconds."
                finish.setOnClickListener { stopVoiceRecording(true) }
                recordingTimeout = Runnable { stopVoiceRecording(true) }.also { handler.postDelayed(it, 10_000L) }
            } catch (error: Exception) {
                stopVoiceRecording(false)
                Toast.makeText(this, "Couldn't start recording. Check microphone permission and try again.", Toast.LENGTH_LONG).show()
            }
        }
        recordingDialog?.show()
    }

    private fun stopVoiceRecording(save: Boolean) {
        recordingTimeout?.let { handler.removeCallbacks(it) }; recordingTimeout = null
        val media = recorder; recorder = null
        val hadStarted = recordingActive
        recordingActive = false
        var recordingValid = !hadStarted
        if (hadStarted) try { media?.stop(); recordingValid = true } catch (_: Exception) { recordingValid = false }
        try { media?.release() } catch (_: Exception) { }
        val temp = recordingPath; recordingPath = null
        if (save && hadStarted && recordingValid && temp != null && temp.exists() && temp.length() > 512) {
            try {
                val target = File(filesDir, if (recordingCapsule) "time_capsule.m4a" else "past_me_note.m4a")
                temp.copyTo(target, overwrite = true)
                if (target.length() <= 512) throw IllegalStateException("Recording file is empty")
                notePrefs().edit().putString(if (recordingCapsule) "capsule" else "note", target.absolutePath).apply()
                Toast.makeText(this, if (recordingCapsule) "Time capsule saved and locked until 50 study hours." else "Your voice note was saved.", Toast.LENGTH_LONG).show()
                syncWebState()
            } catch (_: Exception) {
                Toast.makeText(this, "The recording couldn't be saved. Please try again and allow microphone access.", Toast.LENGTH_LONG).show()
            }
        } else {
            temp?.delete()
            if (save && hadStarted) Toast.makeText(this, "No clear audio was captured. Hold the phone closer and try again.", Toast.LENGTH_LONG).show()
        }
        recordingDialog?.dismiss(); recordingDialog = null
    }

    private fun playSavedNote(capsule: Boolean = false) {
        if (capsule && totalStudyMinutes() < 3000) { Toast.makeText(this, "Keep going — this opens after 50 study hours.", Toast.LENGTH_LONG).show(); return }
        val path = notePrefs().getString(if (capsule) "capsule" else "note", null)
        if (path.isNullOrBlank() || !File(path).exists()) { Toast.makeText(this, "Record a note to future you first.", Toast.LENGTH_SHORT).show(); return }
        val file = File(path)
        if (file.extension.equals("mp4", true)) {
            val layer = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
            val player = VideoView(this)
            layer.addView(player, FrameLayout.LayoutParams(-1, -1))
            val close = Button(this).apply { text = "Back"; setOnClickListener { player.stopPlayback(); root.removeView(layer) } }
            layer.addView(close, FrameLayout.LayoutParams(-1, 58, Gravity.BOTTOM).apply { leftMargin = 24; rightMargin = 24; bottomMargin = 24 })
            root.addView(layer, FrameLayout.LayoutParams(-1, -1)); player.setVideoURI(Uri.fromFile(file)); player.setOnPreparedListener { it.isLooping = false; player.start() }; return
        }
        try { notePlayer?.release(); notePlayer = MediaPlayer().apply { setDataSource(path); setOnCompletionListener { it.release(); notePlayer = null }; prepare(); start() } }
        catch (_: Exception) { Toast.makeText(this, "Couldn't play your note.", Toast.LENGTH_SHORT).show() }
    }

    private fun playCompanionVoiceSample() {
        try {
            val audio = File(cacheDir, "companion_call.mp3")
            if (!audio.exists() || audio.length() < 1000) assets.open("companion_call.mp3").use { input -> audio.outputStream().use { output -> input.copyTo(output) } }
            notePlayer?.release()
            notePlayer = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                setVolume(1f, 1f)
                setDataSource(audio.absolutePath)
                setOnPreparedListener { if (notePlayer === it) it.start() else it.release() }
                setOnCompletionListener { it.release(); if (notePlayer === it) notePlayer = null }
                setOnErrorListener { player, _, _ -> player.release(); if (notePlayer === player) notePlayer = null; Toast.makeText(this@MainActivity, "Couldn't play the companion voice clip.", Toast.LENGTH_LONG).show(); true }
                prepareAsync()
            }
            Toast.makeText(this, "Playing Shinobu's voice clip. Check media volume.", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) { Toast.makeText(this, "Couldn't play the companion voice clip.", Toast.LENGTH_LONG).show() }
    }

    private fun launchPendingVerification(focus: android.content.SharedPreferences) {
        val uri = focus.getString("verified_source_uri", null)
        val name = focus.getString("verified_source_name", "Verified study session") ?: "Verified study session"
        verificationActivityLaunched = true
        try {
            if (focus.getString("verified_source_type", "pdf") == "video") {
                val videoId = focus.getString("verified_video_id", null) ?: run { verificationActivityLaunched = false; return }
                startActivityForResult(Intent(this, StudyVideoActivity::class.java).putExtra(StudyVideoActivity.EXTRA_VIDEO_ID, videoId)
                    .putExtra(StudyVideoActivity.EXTRA_VERIFIED, true)
                    .putExtra(StudyVideoActivity.EXTRA_FROM_SECONDS, focus.getInt("verified_video_from", 0))
                    .putExtra(StudyVideoActivity.EXTRA_TO_SECONDS, focus.getInt("verified_video_to", 300)), 45)
            } else {
                val pdfUri = uri?.let(Uri::parse) ?: run { verificationActivityLaunched = false; return }
                startActivityForResult(Intent(this, PdfStudyActivity::class.java).apply {
                    setData(pdfUri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    putExtra(PdfStudyActivity.EXTRA_NAME, name); putExtra(PdfStudyActivity.EXTRA_VERIFIED_SETUP, true)
                    putExtra(PdfStudyActivity.EXTRA_VERIFY_MINUTES, focus.getInt("session_minutes", 25))
                }, 44)
            }
        } catch (_: Exception) { verificationActivityLaunched = false; Toast.makeText(this, "Open your selected study source to verify this session.", Toast.LENGTH_LONG).show() }
    }

    private fun recordUnverifiedPendingSession() {
        val focus = getSharedPreferences("focus", MODE_PRIVATE)
        if (focus.getBoolean("session_completion_pending", false) && focus.getBoolean("verified_required", false)) {
            val started = focus.getLong("session_completed_start", 0L)
            val ended = focus.getLong("completed_session_end", System.currentTimeMillis())
            recordSessionHistory(started, ended, focus.getInt("completed_session_minutes", focus.getInt("session_minutes", 25)), false, "unverified")
        }
        focus.edit().putBoolean("monitoring", false).putBoolean("verified_required", false).putBoolean("session_completion_pending", false)
            .putLong("session_started_at", 0L).putLong("session_ends_at", 0L).putLong("session_completed_start", 0L)
            .putLong("completed_session_end", 0L).remove("verified_source_uri").remove("verified_source_type").apply()
    }

    private fun finalizeCompletedSession(requireVerified: Boolean = false): Boolean {
        val focus = getSharedPreferences("focus", MODE_PRIVATE)
        val pending = focus.getBoolean("session_completion_pending", false)
        val endAt = if (pending) focus.getLong("completed_session_end", 0L) else focus.getLong("session_ends_at", 0L)
        val startAt = if (pending) focus.getLong("session_completed_start", 0L) else focus.getLong("session_started_at", 0L)
        val dueNow = focus.getBoolean("monitoring", false) && endAt > 0L && endAt <= System.currentTimeMillis()
        if (!pending && !dueNow) return false
        val verifiedRequired = focus.getBoolean("verified_required", false)
        if (verifiedRequired != requireVerified) return false

        val duration = if (pending) focus.getInt("completed_session_minutes", 25) else focus.getInt("session_minutes", 25)
        ParentControlClient.finishParentSession(this, false)
        focus.edit().putBoolean("monitoring", false).putLong("session_ends_at", 0L)
            .putLong("session_started_at", 0L).putBoolean("session_completion_pending", false)
            .putLong("completed_session_end", 0L).putLong("session_completed_start", 0L).putBoolean("verified_required", false)
            .remove("verified_source_uri").remove("verified_source_type").apply()
        val study = getSharedPreferences("study", MODE_PRIVATE)
        if (endAt <= study.getLong("last_awarded_session_end", 0L)) return false
        recordSessionHistory(startAt, endAt, duration, true, if (requireVerified) "verified" else "completed")
        AttentionCoach.finish(getSharedPreferences("attention", MODE_PRIVATE), startAt, endAt, if (requireVerified) "verified" else "completed")

        val day = todayKey(endAt)
        val activeDays = study.getStringSet("active_study_days", emptySet()).orEmpty().toMutableSet()
        if (duration >= 15) activeDays.add(day)
        val minutes = try { JSONObject(study.getString("daily_minutes", "{}")) } catch (_: Exception) { JSONObject() }
        val sessions = try { JSONObject(study.getString("daily_sessions", "{}")) } catch (_: Exception) { JSONObject() }
        minutes.put(day, minutes.optInt(day, 0) + duration.coerceAtLeast(0))
        sessions.put(day, sessions.optInt(day, 0) + 1)
        val intervals = try { JSONArray(study.getString("focus_intervals", "[]")) } catch (_: Exception) { JSONArray() }
        val recent = JSONArray()
        val cutoff = endAt - 90L * 24 * 60 * 60 * 1000
        for (i in 0 until intervals.length()) {
            val interval = intervals.optJSONObject(i) ?: continue
            if (interval.optLong("end", 0L) >= cutoff) recent.put(interval)
        }
        if (startAt > 0L && endAt > startAt) recent.put(JSONObject().put("start", startAt).put("end", endAt))
        study.edit().putStringSet("active_study_days", activeDays)
            .putString("daily_minutes", minutes.toString()).putString("daily_sessions", sessions.toString())
            .putString("focus_intervals", recent.toString())
            .putInt("xp", study.getInt("xp", 0) + duration.coerceAtLeast(0))
            .putInt("finished_sessions", study.getInt("finished_sessions", 0) + 1)
            .putLong("last_awarded_session_end", endAt).apply()
        return true
    }

    private fun awardQuizXp(studyMinutes: Int, pdfUri: Uri?, pdfIntervals: LongArray?) {
        val study = getSharedPreferences("study", MODE_PRIVATE)
        // A standalone PDF quiz records completion, but only a verified timed session earns XP/minutes/streak credit.
        study.edit().putInt("passed_quizzes", study.getInt("passed_quizzes", 0) + 1).apply()
    }

    private fun pdfContentId(uri: Uri?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        if (uri == null) return ""
        try {
            val input = contentResolver.openInputStream(uri)
            if (input != null) input.use { stream ->
                val buffer = ByteArray(8192)
                while (true) { val count = stream.read(buffer); if (count <= 0) break; digest.update(buffer, 0, count) }
            } else digest.update(uri.toString().toByteArray())
        } catch (_: Exception) { digest.update(uri.toString().toByteArray()) }
        return digest.digest().joinToString("") { "%02x".format(Locale.US, it.toInt() and 0xff) }
    }

    private fun distinctPdfMinutes(studyMinutes: Int, pdfIntervals: LongArray?, study: android.content.SharedPreferences): Int {
        val pdfPairs = mutableListOf<Pair<Long, Long>>()
        if (pdfIntervals != null) for (i in 0 until pdfIntervals.size - 1 step 2) {
            val start = pdfIntervals[i]; val end = pdfIntervals[i + 1]
            if (end > start) pdfPairs += start to end
        }
        if (pdfPairs.isEmpty()) return studyMinutes.coerceAtLeast(0)
        val focusPairs = mutableListOf<Pair<Long, Long>>()
        val history = try { JSONArray(study.getString("focus_intervals", "[]")) } catch (_: Exception) { JSONArray() }
        for (i in 0 until history.length()) {
            val row = history.optJSONObject(i) ?: continue
            val start = row.optLong("start", 0L); val end = row.optLong("end", 0L)
            if (end > start) focusPairs += start to end
        }
        val focus = getSharedPreferences("focus", MODE_PRIVATE)
        if (focus.getBoolean("monitoring", false)) {
            val start = focus.getLong("session_started_at", 0L)
            val end = minOf(System.currentTimeMillis(), focus.getLong("session_ends_at", System.currentTimeMillis()))
            if (start > 0L && end > start) focusPairs += start to end
        } else if (focus.getBoolean("session_completion_pending", false)) {
            val start = focus.getLong("session_completed_start", 0L)
            val end = focus.getLong("completed_session_end", 0L)
            if (start > 0L && end > start) focusPairs += start to end
        }
        var pdfMs = 0L; var overlapMs = 0L
        for ((pStart, pEnd) in pdfPairs) {
            pdfMs += pEnd - pStart
            for ((fStart, fEnd) in focusPairs) overlapMs += (minOf(pEnd, fEnd) - maxOf(pStart, fStart)).coerceAtLeast(0L)
        }
        return ((pdfMs - overlapMs).coerceAtLeast(0L) / 60_000L).toInt()
    }

    private fun studyStatsJson(): String {
        val study = getSharedPreferences("study", MODE_PRIVATE)
        val activeDays = JSONArray()
        study.getStringSet("active_study_days", emptySet()).orEmpty().sorted().forEach { activeDays.put(it) }
        val sessions = try { JSONArray(study.getString("session_history", "[]")) } catch (_: Exception) { JSONArray() }
        var completedMinutes = 0.0; var completedCount = 0; var longestMinutes = 0.0
        for (i in 0 until sessions.length()) {
            val row = sessions.optJSONObject(i) ?: continue
            if (!row.optBoolean("completed", false)) continue
            val elapsed = row.optLong("elapsedSeconds", 0L) / 60.0
            completedMinutes += elapsed; completedCount++
            longestMinutes = maxOf(longestMinutes, elapsed)
        }
        return JSONObject().put("xp", study.getInt("xp", 0))
            .put("finishedSessions", study.getInt("finished_sessions", 0))
            .put("passedQuizzes", study.getInt("passed_quizzes", 0))
            .put("activeDays", activeDays)
            .put("dailyMinutes", JSONObject(study.getString("daily_minutes", "{}")))
            .put("dailySessions", JSONObject(study.getString("daily_sessions", "{}")))
            .put("totalStudyMinutes", totalStudyMinutes())
            .put("analyticsEnabled", getSharedPreferences("focus", MODE_PRIVATE).getBoolean("analytics_enabled", false))
            .put("appUsage", analyticsUsageJson())
            .put("sessionHistory", sessions)
            .put("averageSessionMinutes", if (completedCount == 0) 0.0 else completedMinutes / completedCount)
            .put("longestSessionMinutes", longestMinutes)
            .put("hasPastNote", !notePrefs().getString("note", null).isNullOrBlank())
            .put("hasTimeCapsule", !notePrefs().getString("capsule", null).isNullOrBlank()).toString()
    }

    private fun analyticsUsageJson(): JSONObject {
        val saved = try { JSONObject(getSharedPreferences("analytics", MODE_PRIVATE).getString("daily", "{}")) } catch (_: Exception) { JSONObject() }
        val output = JSONObject(); val keys = saved.keys()
        while (keys.hasNext()) {
            val dayKey = keys.next(); val day = saved.optJSONObject(dayKey) ?: continue
            val apps = day.optJSONObject("apps") ?: JSONObject()
            val appMinutes = JSONObject(); val categories = JSONObject(); val appKeys = apps.keys()
            while (appKeys.hasNext()) {
                val pkg = appKeys.next()
                val minutes = apps.optLong(pkg, 0L) / 60_000.0
                val label = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() } catch (_: Exception) { pkg.substringAfterLast('.') }
                appMinutes.put(label, appMinutes.optDouble(label, 0.0) + minutes)
                val category = when {
                    pkg.contains("youtube") || pkg.contains("netflix") || pkg.contains("video") || pkg.contains("instagram") -> "Video & social"
                    pkg.contains("whatsapp") || pkg.contains("telegram") || pkg.contains("messenger") -> "Messaging"
                    pkg.contains("chrome") || pkg.contains("browser") -> "Browsers"
                    pkg.contains("studyguard") || pkg.contains("reader") || pkg.contains("kindle") -> "Study & reading"
                    else -> "Other apps"
                }
                categories.put(category, categories.optDouble(category, 0.0) + minutes)
            }
            output.put(dayKey, JSONObject().put("appMinutes", appMinutes).put("categoryMinutes", categories)
                .put("blockedAttempts", day.optInt("blockedAttempts", 0)))
        }
        return output
    }

    private fun showSessionCelebration() {
        if (!::root.isInitialized || cheerLayer != null) return
        val layer = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val player = VideoView(this)
        layer.addView(player, FrameLayout.LayoutParams(-1, -1))
        val heading = TextView(this).apply {
            text = "Focus session complete!"
            setTextColor(Color.WHITE); textSize = 23f; gravity = Gravity.CENTER
            setPadding(18, 20, 18, 20)
            background = GradientDrawable().apply { setColor(0xBB10131B.toInt()); cornerRadius = 20f }
        }
        layer.addView(heading, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { leftMargin = 20; rightMargin = 20; topMargin = 34 })
        val done = Button(this).apply {
            text = "Continue · leave a note for future you"
            isAllCaps = false
            setOnClickListener {
                cheerPlayer?.stopPlayback()
                cheerLayer?.let(root::removeView)
                cheerPlayer = null; cheerLayer = null
                chooseNoteType(false)
            }
        }
        layer.addView(done, FrameLayout.LayoutParams(-1, 58, Gravity.BOTTOM).apply { leftMargin = 30; rightMargin = 30; bottomMargin = 30 })
        val exit = Button(this).apply {
            text = "Go out · stop focus"; isAllCaps = false
            setOnClickListener { cheerPlayer?.stopPlayback(); completeEmergencyExit() }
        }
        layer.addView(exit, FrameLayout.LayoutParams(-1, 52, Gravity.BOTTOM).apply { leftMargin = 30; rightMargin = 30; bottomMargin = 100 })
        root.addView(layer, FrameLayout.LayoutParams(-1, -1))
        cheerLayer = layer; cheerPlayer = player
        try {
            val file = File(cacheDir, "session_cheer.mp4")
            if (!file.exists()) assets.open("session_cheer.mp4").use { input -> file.outputStream().use { output -> input.copyTo(output) } }
            player.setVideoURI(Uri.fromFile(file))
            player.setOnPreparedListener { media ->
                if (android.os.Build.VERSION.SDK_INT >= 23) media.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
                player.start()
            }
            player.setOnCompletionListener { heading.text = "Great work! Your session is complete." }
        } catch (_: Exception) { heading.text = "Great work! Your session is complete." }
    }
    private fun isFocusServiceEnabled(): Boolean {
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        val expected = ComponentName(this, FocusAccessibilityService::class.java)
        return enabled.split(':').any {
            it.equals(expected.flattenToString(), ignoreCase = true) ||
                it.equals(expected.flattenToShortString(), ignoreCase = true)
        }
    }
    @Deprecated("Legacy result callback used for broad Android compatibility")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 4824) {
            val allowed = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            getSharedPreferences("parent_control", MODE_PRIVATE).edit().putBoolean("auto_answer", allowed).apply()
            updateAutoAnswerUi(allowed)
            if (!allowed) Toast.makeText(this, "Camera and microphone permissions are needed for auto-answer.", Toast.LENGTH_LONG).show()
            return
        }
        if (requestCode == recordPermissionRequest) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) startVoiceRecording()
            else Toast.makeText(this, "Microphone permission is needed to record a voice note.", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Legacy result callback used for broad Android compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == videoNoteRequest) {
            val captureUri = pendingVideoCaptureUri
            pendingVideoCaptureUri = null
            if (resultCode == RESULT_OK) {
                val uri = captureUri ?: data?.data
                var staged: File? = null
                try {
                    require(uri != null) { "Camera did not return a saved video." }
                    val target = File(filesDir, if (videoCapsule) "time_capsule.mp4" else "past_me_note.mp4")
                    val stagedFile = File.createTempFile("past-me-video-", ".mp4", cacheDir)
                    staged = stagedFile
                    contentResolver.openInputStream(uri)?.use { input -> stagedFile.outputStream().use { output -> input.copyTo(output) } }
                        ?: error("Camera video could not be opened.")
                    require(stagedFile.isFile && stagedFile.length() > 1024L) { "Recorded video file is empty." }
                    val retriever = MediaMetadataRetriever()
                    val duration = try {
                        retriever.setDataSource(stagedFile.absolutePath)
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                    } finally { retriever.release() }
                    require(duration > 0L) { "The camera did not finish a playable video." }
                    stagedFile.copyTo(target, overwrite = true)
                    notePrefs().edit().putString(if (videoCapsule) "capsule" else "note", target.absolutePath).apply()
                    Toast.makeText(this, if (videoCapsule) "Time capsule video saved and locked until 50 study hours." else "Your video note was saved and is ready to play.", Toast.LENGTH_LONG).show()
                    syncWebState()
                } catch (error: Exception) {
                    Toast.makeText(this, "Video was not saved: ${error.message ?: "recording unavailable"}. Please record it again.", Toast.LENGTH_LONG).show()
                } finally {
                    staged?.delete()
                    captureUri?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) { } }
                    if (data?.data != null && data.data != captureUri) try { contentResolver.delete(data.data!!, null, null) } catch (_: Exception) { }
                }
            } else {
                captureUri?.let { try { contentResolver.delete(it, null, null) } catch (_: Exception) { } }
                Toast.makeText(this, "Video recording cancelled. Your existing note is unchanged.", Toast.LENGTH_SHORT).show()
            }
        } else if (requestCode == 43 && resultCode == RESULT_OK) {
            val uri = data?.data ?: return
            val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null } ?: "Study PDF"
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) { }
            verificationActivityLaunched = true
            startActivityForResult(Intent(this, PdfStudyActivity::class.java).apply {
                setData(uri); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                putExtra(PdfStudyActivity.EXTRA_NAME, name); putExtra(PdfStudyActivity.EXTRA_VERIFIED_SETUP, true)
                putExtra(PdfStudyActivity.EXTRA_VERIFY_MINUTES, getSharedPreferences("focus", MODE_PRIVATE).getInt("verified_focus_minutes", 25))
            }, 44)
        } else if (requestCode == 44 || requestCode == 45) {
            verificationActivityLaunched = false
            if (resultCode == RESULT_OK && data?.getBooleanExtra(PdfStudyActivity.EXTRA_VERIFIED_SESSION, false) == true) {
                val name = data.getStringExtra(PdfStudyActivity.EXTRA_NAME) ?: "Verified study session"
                val minutes = data.getIntExtra(PdfStudyActivity.EXTRA_MINUTES, 0)
                if (finalizeCompletedSession(requireVerified = true)) {
                    val study = getSharedPreferences("study", MODE_PRIVATE)
                    val completed = try { JSONArray(study.getString("completed_pdfs", "[]")) } catch (_: Exception) { JSONArray() }
                    if (name != "Verified study session") completed.put(JSONObject().put("name", name).put("minutes", minutes).put("verified", true))
                    study.edit().putString("completed_pdfs", completed.toString()).putInt("passed_quizzes", study.getInt("passed_quizzes", 0) + 1).apply()
                    showSessionCelebration()
                }
                web.evaluateJavascript("window.loadStudyStats && window.loadStudyStats(${studyStatsJson()})", null)
            } else if (resultCode == RESULT_OK && data?.getBooleanExtra(PdfStudyActivity.EXTRA_UNVERIFIED, false) == true) {
                recordUnverifiedPendingSession()
            }
            syncWebState()
        } else if (requestCode == 41 && resultCode == RESULT_OK) {
            val uri: Uri? = data?.data
            if (uri != null) {
                val name = contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: "Selected study PDF"
                web.evaluateJavascript("window.pdfPicked(${org.json.JSONObject.quote(name)})", null)
                try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) { }
                startActivityForResult(Intent(this, PdfStudyActivity::class.java).apply {
                    setData(uri)
                    putExtra(PdfStudyActivity.EXTRA_NAME, name)
                    putExtra(PdfStudyActivity.EXTRA_VIDEO_ID, getSharedPreferences("study", MODE_PRIVATE).getString("selected_study_video_id", null))
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }, 42)
            }
        } else if (requestCode == 42 && resultCode == RESULT_OK) {
            val name = data?.getStringExtra(PdfStudyActivity.EXTRA_NAME) ?: "PDF"
            val minutes = data?.getIntExtra(PdfStudyActivity.EXTRA_MINUTES, 0) ?: 0
            val prefs = getSharedPreferences("study", MODE_PRIVATE)
            val completed = try { JSONArray(prefs.getString("completed_pdfs", "[]")) } catch (_: Exception) { JSONArray() }
            completed.put(JSONObject().put("name", name).put("minutes", minutes))
            prefs.edit().putString("completed_pdfs", completed.toString()).apply()
            val pdfUri = data?.getStringExtra(PdfStudyActivity.EXTRA_URI)?.let { Uri.parse(it) } ?: data?.data
            awardQuizXp(minutes, pdfUri, data?.getLongArrayExtra(PdfStudyActivity.EXTRA_ACTIVE_INTERVALS))
            web.evaluateJavascript("window.pdfCompleted(${org.json.JSONObject.quote(name)},$minutes)", null)
            web.evaluateJavascript("window.loadStudyStats && window.loadStudyStats(${studyStatsJson()})", null)
        }
    }
    @Deprecated("Legacy back navigation for broad Android compatibility")
    override fun onBackPressed() {
        if (::web.isInitialized && web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("study_screen_active", false).putBoolean("main_activity_visible", false).apply()
        cheerPlayer?.stopPlayback()
        cheerLayer?.let { if (::root.isInitialized) root.removeView(it) }
        cheerPlayer = null; cheerLayer = null
        speech?.stop()
        speech?.shutdown()
        notePlayer?.release(); notePlayer = null
        stopSoundscape()
        if (recordingActive) stopVoiceRecording(false) else try { recorder?.release() } catch (_: Exception) { }
        recordingTimeout?.let { handler.removeCallbacks(it) }; recordingTimeout = null
        super.onDestroy()
    }
}
