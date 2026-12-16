package com.studyguard.focus

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.util.Calendar

/** Local personal-attention model: self-rated readiness plus observed session interruptions. */
internal object AttentionCoach {
    private const val SESSIONS = "attention_sessions"
    private const val RETENTION_DAYS = 60L
    data class Nudge(val message: String, val key: String)

    fun recordNextRating(prefs: SharedPreferences, rating: Int) {
        if (rating in 1..5) prefs.edit().putInt("next_attention_rating", rating).apply()
    }

    fun start(prefs: SharedPreferences, sessionStart: Long, plannedMinutes: Int, source: String) {
        if (!prefs.getBoolean("enabled", false) || sessionStart <= 0L) return
        val rows = recent(read(prefs), sessionStart)
        if ((0 until rows.length()).any { rows.optJSONObject(it)?.optLong("start") == sessionStart }) return
        val calendar = Calendar.getInstance().apply { timeInMillis = sessionStart }
        val rating = prefs.getInt("next_attention_rating", 0)
        rows.put(JSONObject().put("start", sessionStart).put("start_hour_block", calendar.get(Calendar.HOUR_OF_DAY) / 4)
            .put("start_rating", rating).put("planned_minutes", plannedMinutes).put("source", source.take(30))
            .put("interruptions", 0).put("first_dip_minute", 0).put("outcome", "active"))
        prefs.edit().remove("next_attention_rating").putString(SESSIONS, rows.toString()).apply()
    }

    fun interruption(prefs: SharedPreferences, sessionStart: Long, at: Long, kind: String) {
        if (!prefs.getBoolean("enabled", false) || sessionStart <= 0L || at <= sessionStart) return
        updateSession(prefs, sessionStart) { row ->
            val minute = ((at - sessionStart) / 60_000L).toInt().coerceAtLeast(1)
            row.put("interruptions", row.optInt("interruptions") + 1)
            if (row.optInt("first_dip_minute") == 0) row.put("first_dip_minute", minute)
            val kinds = row.optJSONArray("interruption_kinds") ?: JSONArray()
            if ((0 until kinds.length()).none { kinds.optString(it) == kind }) kinds.put(kind.take(30))
            row.put("interruption_kinds", kinds)
        }
    }

    fun finish(prefs: SharedPreferences, sessionStart: Long, endedAt: Long, outcome: String) {
        if (!prefs.getBoolean("enabled", false) || sessionStart <= 0L || endedAt <= sessionStart) return
        updateSession(prefs, sessionStart) { row ->
            row.put("outcome", outcome.take(30)).put("actual_minutes", ((endedAt - sessionStart) / 60_000L).toInt())
            if (outcome != "verified" && row.optInt("first_dip_minute") == 0) {
                row.put("first_dip_minute", ((endedAt - sessionStart) / 60_000L).toInt().coerceAtLeast(1))
            }
        }
    }

    /** Predict a personal dip only after 3 prior sessions in the same four-hour start block. */
    fun nudge(prefs: SharedPreferences, sessionStart: Long, now: Long): Nudge? {
        if (!prefs.getBoolean("enabled", false) || sessionStart <= 0L || now <= sessionStart) return null
        val rows = recent(read(prefs), now)
        val current = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.firstOrNull { it.optLong("start") == sessionStart } ?: return null
        if (current.optInt("interruptions") > 0 || current.optString("outcome") != "active") return null
        val block = current.optInt("start_hour_block")
        val comparisons = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
            .filter { it.optLong("start") != sessionStart && it.optInt("start_hour_block", -1) == block && it.optInt("first_dip_minute") > 0 }
        if (comparisons.map { it.optLong("start") }.distinct().size < 3) return null
        val predictedMinute = comparisons.map { it.optInt("first_dip_minute") }.sorted().let { it[it.size / 2] }
        val elapsedMinutes = (now - sessionStart) / 60_000L
        if (elapsedMinutes !in (predictedMinute - 1).coerceAtLeast(1)..(predictedMinute + 1)) return null
        val key = "attention_nudge_$sessionStart"
        if (prefs.getBoolean(key, false)) return null
        val startRating = current.optInt("start_rating")
        val ratingTip = if (startRating in 1..2) " You rated your readiness low today, so take one breath and choose the next tiny step." else " Pause for a moment, then name the next small step."
        return Nudge("Your past sessions around this time often hit an attention dip near minute $predictedMinute.$ratingTip", key)
    }

    fun summary(prefs: SharedPreferences): String {
        val rows = recent(read(prefs), System.currentTimeMillis())
        val rated = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.filter { it.optInt("start_rating") in 1..5 }
        val dips = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }.filter { it.optInt("first_dip_minute") > 0 }
        val predictionsReady = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
            .groupBy { it.optInt("start_hour_block", -1) }.values.any { block -> block.count { it.optInt("first_dip_minute") > 0 } >= 3 }
        return "On this phone only · ${rows.length()} sessions observed, ${rated.size} readiness ratings, ${dips.size} sessions with a dip pattern. " +
            if (predictionsReady) "Personal attention check-ins are learning your patterns." else "Need 3 sessions with interruptions in a time block before predicting a dip."
    }

    fun clear(prefs: SharedPreferences) { prefs.edit().clear().apply() }

    private fun updateSession(prefs: SharedPreferences, start: Long, update: (JSONObject) -> Unit) {
        val rows = recent(read(prefs), System.currentTimeMillis())
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optLong("start") == start) { update(row); prefs.edit().putString(SESSIONS, rows.toString()).apply(); return }
        }
    }

    private fun read(prefs: SharedPreferences): JSONArray = try { JSONArray(prefs.getString(SESSIONS, "[]")) } catch (_: Exception) { JSONArray() }

    private fun recent(rows: JSONArray, now: Long): JSONArray {
        val out = JSONArray(); val cutoff = now - RETENTION_DAYS * 24 * 60 * 60 * 1000
        for (i in 0 until rows.length()) { val row = rows.optJSONObject(i) ?: continue; if (row.optLong("start") >= cutoff) out.put(row) }
        if (out.length() > 120) {
            val trimmed = JSONArray()
            for (i in out.length() - 120 until out.length()) trimmed.put(out.getJSONObject(i))
            return trimmed
        }
        return out
    }
}
