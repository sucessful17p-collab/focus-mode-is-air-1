package com.studyguard.focus

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Local, private knowledge-tracing + half-life regression (HLR) engine.
 * Tracks per-concept mastery and memory half-life on-device, predicting recall p = 2^(-dt / h)
 * so every distraction gate serves the concept most at risk of being forgotten.
 */
object PoneglyphEngine {
    private const val PREFS = "poneglyph_engine"
    private const val KEY_ITEMS = "items"

    data class EngineSummary(
        val trackedCount: Int,
        val avgMasteryPct: Int,
        val avgRecallPct: Int,
        val atRiskCount: Int,
        val weakestLabel: String
    )

    fun recallProbability(item: JSONObject, nowMs: Long = System.currentTimeMillis()): Double {
        val lastSeen = item.optLong("lastSeenAt", nowMs)
        val halfLifeHours = item.optDouble("halfLifeHours", 12.0).coerceAtLeast(1.0)
        val elapsedHours = max(0.0, (nowMs - lastSeen).toDouble() / 3_600_000.0)
        return 2.0.pow(-elapsedHours / halfLifeHours).coerceIn(0.01, 1.0)
    }

    fun upsertQuestions(context: Context, items: List<JSONObject>) {
        if (items.isEmpty()) return
        val map = loadMap(context)
        val now = System.currentTimeMillis()
        for (raw in items) {
            val id = raw.optString("id").ifBlank {
                "${raw.optString("pdfName", "PDF")}_${raw.optInt("page", 1)}_${raw.optString("question").hashCode()}"
            }
            val existing = map[id]
            if (existing == null) {
                val copy = JSONObject(raw.toString())
                    .put("id", id)
                    .put("halfLifeHours", 12.0)
                    .put("mastery", 0.35)
                    .put("attempts", 0)
                    .put("correctCount", 0)
                    .put("lastSeenAt", now)
                map[id] = copy
            } else {
                existing.put("question", raw.optString("question"))
                    .put("options", raw.optJSONArray("options") ?: existing.optJSONArray("options"))
                    .put("correctIndex", raw.optInt("correctIndex", existing.optInt("correctIndex", 0)))
                    .put("snippet", raw.optString("snippet", existing.optString("snippet")))
            }
        }
        saveMap(context, map)
    }

    fun recordOutcome(context: Context, item: JSONObject, correct: Boolean) {
        val map = loadMap(context)
        val now = System.currentTimeMillis()
        val id = item.optString("id").ifBlank {
            "${item.optString("pdfName", "PDF")}_${item.optInt("page", 1)}_${item.optString("question").hashCode()}"
        }
        val current = map[id] ?: JSONObject(item.toString()).apply {
            put("id", id)
            put("halfLifeHours", 12.0)
            put("mastery", 0.35)
            put("attempts", 0)
            put("correctCount", 0)
        }
        val oldH = current.optDouble("halfLifeHours", 12.0)
        val oldM = current.optDouble("mastery", 0.35)
        val attempts = current.optInt("attempts", 0) + 1
        val correctCount = current.optInt("correctCount", 0) + if (correct) 1 else 0

        val newH = if (correct) {
            (oldH * (1.8 + 0.4 * oldM)).coerceIn(6.0, 720.0)
        } else {
            (oldH * 0.45).coerceAtLeast(2.0)
        }
        val newM = if (correct) {
            (oldM + 0.22 * (1.0 - oldM)).coerceIn(0.05, 0.99)
        } else {
            (oldM * 0.60).coerceAtLeast(0.05)
        }

        current.put("halfLifeHours", newH)
            .put("mastery", newM)
            .put("attempts", attempts)
            .put("correctCount", correctCount)
            .put("lastSeenAt", now)
        map[id] = current
        saveMap(context, map)
    }

    fun daysUntilExam(context: Context): Int? {
        val dateStr = context.getSharedPreferences("suneung", Context.MODE_PRIVATE)
            .getString("dday_date", "").orEmpty().trim()
        if (!dateStr.matches(Regex("\\d{4}-\\d{2}-\\d{2}"))) return null
        return try {
            val sdf = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
            val target = sdf.parse(dateStr)?.time ?: return null
            val now = System.currentTimeMillis()
            ((target - now) / 86_400_000L).toInt()
        } catch (_: Exception) {
            null
        }
    }

    fun optimalGapDays(daysUntilExam: Int): Int = when {
        daysUntilExam <= 7 -> 1
        daysUntilExam <= 30 -> 3
        daysUntilExam <= 90 -> 7
        else -> 14
    }

    fun pickWeakestQuestions(
        context: Context,
        count: Int = 3,
        excludeIds: Set<String> = emptySet(),
        preferPdfs: Set<String> = emptySet()
    ): List<JSONObject> {
        syncFromLegacyStores(context)
        val valid = loadMap(context).values.filter { (it.optJSONArray("options")?.length() ?: 0) >= 4 }
        if (valid.isEmpty()) return emptyList()
        val now = System.currentTimeMillis()
        val sorted = valid.sortedBy { item ->
            val base = recallProbability(item, now) * 0.75 + item.optDouble("mastery", 0.35) * 0.25
            val pdfBoost = if (preferPdfs.isNotEmpty() && item.optString("pdfName") in preferPdfs) -0.15 else 0.0
            val excludePenalty = if (item.optString("id") in excludeIds) 0.50 else 0.0
            base + pdfBoost + excludePenalty
        }
        return sorted.take(count)
    }

    fun pickNextQuestion(context: Context): JSONObject? {
        syncFromLegacyStores(context)
        val map = loadMap(context)
        val valid = map.values.filter { (it.optJSONArray("options")?.length() ?: 0) >= 4 }
        if (valid.isEmpty()) return null
        val now = System.currentTimeMillis()
        // Pick the concept with the lowest predicted recall probability (with slight tie-breaking by mastery)
        return valid.minByOrNull { item ->
            recallProbability(item, now) * 0.75 + item.optDouble("mastery", 0.35) * 0.25
        }
    }

    fun summary(context: Context): EngineSummary {
        syncFromLegacyStores(context)
        val items = loadMap(context).values.toList()
        if (items.isEmpty()) return EngineSummary(0, 0, 0, 0, "None yet")
        val now = System.currentTimeMillis()
        val avgM = (items.map { it.optDouble("mastery", 0.35) }.average() * 100.0).roundToInt().coerceIn(0, 100)
        val recalls = items.map { recallProbability(it, now) }
        val avgR = (recalls.average() * 100.0).roundToInt().coerceIn(0, 100)
        val atRisk = recalls.count { it < 0.65 }
        val weakest = items.minByOrNull { recallProbability(it, now) }
        val weakLabel = if (weakest != null) {
            "${weakest.optString("pdfName", "PDF").take(24)} p.${weakest.optInt("page", 1)}"
        } else "None"
        return EngineSummary(items.size, avgM, avgR, atRisk, weakLabel)
    }

    private fun syncFromLegacyStores(context: Context) {
        val toSeed = ArrayList<JSONObject>()
        val gateRaw = context.getSharedPreferences("poneglyph_gate", Context.MODE_PRIVATE).getString("pool", "[]").orEmpty()
        try {
            val arr = JSONArray(gateRaw)
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { toSeed.add(it) }
        } catch (_: Exception) { }

        val errRaw = context.getSharedPreferences("suneung", Context.MODE_PRIVATE).getString("error_notebook", "[]").orEmpty()
        try {
            val arr = JSONArray(errRaw)
            for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { toSeed.add(it) }
        } catch (_: Exception) { }

        if (toSeed.isNotEmpty()) {
            val existing = loadMap(context)
            val missing = toSeed.filter { item ->
                val id = item.optString("id").ifBlank {
                    "${item.optString("pdfName", "PDF")}_${item.optInt("page", 1)}_${item.optString("question").hashCode()}"
                }
                !existing.containsKey(id)
            }
            if (missing.isNotEmpty()) upsertQuestions(context, missing)
        }
    }

    private fun loadMap(context: Context): MutableMap<String, JSONObject> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_ITEMS, "[]").orEmpty()
        val map = LinkedHashMap<String, JSONObject>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val id = obj.optString("id")
                if (id.isNotBlank()) map[id] = obj
            }
        } catch (_: Exception) { }
        return map
    }

    private fun saveMap(context: Context, map: Map<String, JSONObject>) {
        val out = JSONArray()
        map.values.toList().takeLast(250).forEach { out.put(it) }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_ITEMS, out.toString()).apply()
    }
}
