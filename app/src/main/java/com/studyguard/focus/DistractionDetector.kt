package com.studyguard.focus

import android.app.usage.UsageStatsManager
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Offline Context-Aware App Labeling + Distraction Pattern Detection.
 * - Rule engine classifies apps as FOCUSED, DISTRACTED, NEUTRAL, or AMBIGUOUS.
 * - Only AMBIGUOUS cases during focus are sent to Ollama for a second opinion.
 * - Lightweight decision-tree ensemble scores distraction risk from app-hopping, unlocks, and UsageStats.
 */
object DistractionDetector {
    enum class AppLabel { FOCUSED, DISTRACTED, NEUTRAL, AMBIGUOUS }

    data class FocusMetrics(
        val focusScore: Int,
        val distractionRiskPct: Int,
        val riskLevel: String,
        val appSwitchesToday: Int,
        val unlocksToday: Int,
        val usageStatsAvailable: Boolean,
        val topDistractor: String,
        val summaryLine: String
    )

    private val focusedPackages = setOf(
        "com.studyguard.focus", "com.ichi2.anki", "com.adobe.reader",
        "com.google.android.apps.docs", "com.microsoft.office.word",
        "com.microsoft.office.onenote", "md.obsidian", "notion.id"
    )

    private val distractedKeywords = listOf(
        "instagram", "tiktok", "musically", "snapchat", "facebook", "twitter",
        "reddit", "netflix", "primevideo", "hotstar", "twitch", "roblox",
        "pubg", "freefire", "clash", "candycrush", "game"
    )

    private val neutralPackages = setOf(
        "com.whatsapp", "com.whatsapp.w4b", "com.android.settings",
        "com.android.systemui", "com.android.dialer", "com.google.android.dialer"
    )

    fun classifyApp(pkg: String, labels: String, inFocusSession: Boolean): AppLabel {
        val p = pkg.lowercase(Locale.ROOT)
        if (p in focusedPackages || p.contains("pdf") || p.contains("calc")) return AppLabel.FOCUSED
        if (p in neutralPackages || p.contains("launcher")) return AppLabel.NEUTRAL
        if (distractedKeywords.any { it in p }) return AppLabel.DISTRACTED

        if (p == "com.google.android.youtube" || p == "com.google.android.youtube.tv") {
            val l = labels.lowercase(Locale.ROOT)
            if ("shorts" in l || "meme" in l || "prank" in l || "gaming" in l) return AppLabel.DISTRACTED
            if ("lecture" in l || "physics" in l || "chemistry" in l || "math" in l || "study" in l || "jee" in l || "neet" in l) {
                return AppLabel.FOCUSED
            }
            return if (inFocusSession) AppLabel.AMBIGUOUS else AppLabel.NEUTRAL
        }

        if (p.contains("chrome") || p.contains("browser") || p.contains("firefox") || p.contains("brave")) {
            return if (inFocusSession) AppLabel.AMBIGUOUS else AppLabel.NEUTRAL
        }
        return if (inFocusSession) AppLabel.AMBIGUOUS else AppLabel.NEUTRAL
    }

    fun recordUnlock(context: Context) {
        val prefs = context.getSharedPreferences("analytics", Context.MODE_PRIVATE)
        val dayKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val all = try { JSONObject(prefs.getString("daily", "{}")) } catch (_: Exception) { JSONObject() }
        val day = all.optJSONObject(dayKey) ?: JSONObject()
        day.put("unlocks", day.optInt("unlocks", 0) + 1)
        all.put(dayKey, day)
        prefs.edit().putString("daily", all.toString()).apply()
    }

    fun recordLabeledSwitch(context: Context, pkg: String, label: AppLabel) {
        val prefs = context.getSharedPreferences("analytics", Context.MODE_PRIVATE)
        val dayKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val all = try { JSONObject(prefs.getString("daily", "{}")) } catch (_: Exception) { JSONObject() }
        val day = all.optJSONObject(dayKey) ?: JSONObject()
        val counts = day.optJSONObject("labelCounts") ?: JSONObject()
        val key = label.name.lowercase(Locale.ROOT)
        counts.put(key, counts.optInt(key, 0) + 1)
        day.put("labelCounts", counts)
        if (label == AppLabel.DISTRACTED) {
            day.put("lastDistractor", pkg)
        }
        all.put(dayKey, day)
        prefs.edit().putString("daily", all.toString()).apply()
    }

    fun requestAmbiguousSecondOpinion(context: Context, pkg: String, contextHint: String) {
        val prefs = context.getSharedPreferences("companion", Context.MODE_PRIVATE)
        if (!prefs.getBoolean("ollama_enabled", false)) return
        val base = prefs.getString("ollama_base_url", "").orEmpty()
        val model = prefs.getString("ollama_model", "").orEmpty()
        try {
            val reply = OllamaLocal.chat(
                base,
                model,
                "Classify this app usage during a study session as ONE word: FOCUSED, DISTRACTED, or NEUTRAL.",
                "App package: $pkg. Visible context: ${contextHint.take(200)}",
                numPredict = 16,
                numCtx = 1024,
                temperature = 0.1f
            ).uppercase(Locale.ROOT)
            val verdict = when {
                "DISTRACTED" in reply -> AppLabel.DISTRACTED
                "FOCUSED" in reply -> AppLabel.FOCUSED
                else -> AppLabel.NEUTRAL
            }
            recordLabeledSwitch(context, pkg, verdict)
        } catch (_: Exception) { }
    }

    fun computeFocusMetrics(context: Context): FocusMetrics {
        val prefs = context.getSharedPreferences("analytics", Context.MODE_PRIVATE)
        val dayKey = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
        val all = try { JSONObject(prefs.getString("daily", "{}")) } catch (_: Exception) { JSONObject() }
        val day = all.optJSONObject(dayKey) ?: JSONObject()

        val unlocks = day.optInt("unlocks", 0)
        val interruptions = day.optInt("interruptions", 0)
        val blocked = day.optInt("blockedAttempts", 0)
        val topDistractor = day.optString("lastDistractor", "None")

        var usageAvailable = false
        var shortHopApps = 0
        try {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            if (usm != null) {
                val now = System.currentTimeMillis()
                val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, now - 12 * 3_600_000L, now)
                if (!stats.isNullOrEmpty()) {
                    usageAvailable = true
                    shortHopApps = stats.count { it.totalTimeInForeground in 1_000L..120_000L }
                }
            }
        } catch (_: Exception) { }

        val hopRate = interruptions + blocked + (shortHopApps / 3)
        // Lightweight 3-tree ensemble scoring distraction likelihood (0.0 .. 1.0)
        val tree1 = if (hopRate >= 6) 0.85 else if (hopRate >= 2) 0.45 else 0.15
        val tree2 = if (unlocks >= 25) 0.80 else if (unlocks >= 10) 0.40 else 0.10
        val tree3 = if (day.optInt("focusDebtMinutes", 0) >= 45) 0.85 else if (day.optInt("focusDebtMinutes", 0) > 0) 0.45 else 0.10
        val risk = ((tree1 * 0.45 + tree2 * 0.30 + tree3 * 0.25) * 100.0).roundToInt().coerceIn(5, 95)
        val focusScore = (100 - risk).coerceIn(5, 98)
        val riskLevel = when {
            risk >= 65 -> "High"
            risk >= 35 -> "Moderate"
            else -> "Low"
        }
        val summary = "Focus Score: $focusScore/100 ($riskLevel distraction risk) · $hopRate app hops · $unlocks unlocks"
        return FocusMetrics(focusScore, risk, riskLevel, hopRate, unlocks, usageAvailable, topDistractor, summary)
    }

    fun generateAiInsight(context: Context): String {
        val m = computeFocusMetrics(context)
        val prefs = context.getSharedPreferences("companion", Context.MODE_PRIVATE)
        if (prefs.getBoolean("ollama_enabled", false)) {
            try {
                return OllamaLocal.chat(
                    prefs.getString("ollama_base_url", "").orEmpty(),
                    prefs.getString("ollama_model", "").orEmpty(),
                    "You are Shinobu, a concise focus coach. Give 2 short sentences of actionable, encouraging advice based on these metrics.",
                    "${m.summaryLine}. Top distractor: ${m.topDistractor}.",
                    numPredict = 90,
                    numCtx = 1024,
                    temperature = 0.4f
                )
            } catch (_: Exception) { }
        }
        return when (m.riskLevel) {
            "High" -> "High app-hopping (${m.appSwitchesToday} hops, ${m.unlocksToday} unlocks). Try a 25-min strict block or Poneglyph Gate."
            "Moderate" -> "Moderate distraction risk (${m.focusScore}/100). Put the phone face-down for one 25-min block."
            else -> "Strong focus pattern (${m.focusScore}/100). Keep your momentum going!"
        }
    }
}
