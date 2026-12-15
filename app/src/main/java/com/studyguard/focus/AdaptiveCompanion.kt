package com.studyguard.focus

import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/** Small, local-only pattern model for the optional study companion. */
internal object AdaptiveCompanion {
    private const val STARTS = "adaptive_start_samples"
    private const val SLIPS = "adaptive_slip_samples"
    private const val RETENTION_DAYS = 60L

    data class Nudge(val message: String, val onceKey: String)

    fun recordStart(prefs: SharedPreferences, at: Long) {
        val rows = read(prefs, STARTS)
        val day = dayKey(at)
        if ((0 until rows.length()).any { rows.optJSONObject(it)?.optString("day") == day }) return
        rows.put(JSONObject().put("at", at).put("day", day))
        save(prefs, STARTS, prune(rows, at))
    }

    fun recordSlip(prefs: SharedPreferences, sessionStart: Long, at: Long, kind: String) {
        if (sessionStart <= 0L || at <= sessionStart + 4 * 60_000L) return
        val rows = read(prefs, SLIPS)
        if ((0 until rows.length()).any { rows.optJSONObject(it)?.optLong("session") == sessionStart }) return
        val elapsedMinutes = ((at - sessionStart) / 60_000L).toInt()
        val bucket = (((elapsedMinutes + 2) / 5) * 5).coerceAtLeast(5)
        rows.put(JSONObject().put("at", at).put("session", sessionStart).put("day", dayKey(at))
            .put("minute", bucket).put("kind", when (kind) { "early_end" -> "early_end"; "video_distraction" -> "video_distraction"; else -> "app_switch" }))
        save(prefs, SLIPS, prune(rows, at))
    }

    /** Returns a nudge in the five minutes before a start time seen on at least 3 different days. */
    fun startNudge(prefs: SharedPreferences, now: Long): Nudge? {
        val rows = recent(read(prefs, STARTS), now)
        val buckets = mutableMapOf<Int, MutableList<JSONObject>>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val c = Calendar.getInstance().apply { timeInMillis = row.optLong("at") }
            val minute = c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)
            buckets.getOrPut(minute / 30) { mutableListOf() }.add(row)
        }
        val ready = buckets.entries.filter { (_, samples) -> samples.map { it.optString("day") }.toSet().size >= 3 }
        if (ready.isEmpty()) return null
        val currentDay = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(now))
        val candidates = ready.mapNotNull { (bucket, samples) ->
            val minutes = samples.map { row ->
                Calendar.getInstance().apply { timeInMillis = row.optLong("at") }
                    .let { it.get(Calendar.HOUR_OF_DAY) * 60 + it.get(Calendar.MINUTE) }
            }
            val targetMinute = minutes.average().toInt()
            val c = Calendar.getInstance().apply {
                timeInMillis = now
                set(Calendar.HOUR_OF_DAY, targetMinute / 60)
                set(Calendar.MINUTE, targetMinute % 60)
                set(Calendar.SECOND, 0)
                set(Calendar.MILLISECOND, 0)
            }
            if (c.timeInMillis <= now) c.add(Calendar.DAY_OF_YEAR, 1)
            val delta = c.timeInMillis - now
            if (delta in 1..5 * 60_000L) Triple(c.timeInMillis, bucket, samples.size) else null
        }.sortedBy { it.first }
        val (target, bucket, _) = candidates.firstOrNull() ?: return null
        val key = "adaptive_start_${currentDay}_$bucket"
        if (prefs.getBoolean(key, false)) return null
        val mins = ((target - now + 30_000L) / 60_000L).coerceAtLeast(1)
        return Nudge("You often begin studying around this time. Your usual start is about $mins minute(s) away—open your next task and make starting easy.", key)
    }

    /** Predicts recurring early exits or app switches and nudges about two minutes before. */
    fun slipNudge(prefs: SharedPreferences, sessionStart: Long, now: Long): Nudge? {
        if (sessionStart <= 0L || now <= sessionStart) return null
        val rows = recent(read(prefs, SLIPS), now)
        val grouped = mutableMapOf<Int, MutableSet<Long>>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val session = row.optLong("session")
            if (session != sessionStart) grouped.getOrPut(row.optInt("minute")) { mutableSetOf() }.add(session)
        }
        val elapsed = now - sessionStart
        val upcoming = grouped.entries.filter { (minute, sessions) ->
            sessions.size >= 2 && elapsed >= (minute - 2).coerceAtLeast(0) * 60_000L && elapsed < (minute - 1).coerceAtLeast(1) * 60_000L
        }.maxByOrNull { it.value.size } ?: return null
        val key = "adaptive_slip_$sessionStart"
        if (prefs.getBoolean(key, false)) return null
        val minute = upcoming.key
        val type = rows.let { data ->
            (0 until data.length()).mapNotNull { data.optJSONObject(it) }
                .filter { it.optInt("minute") == minute }.groupingBy { it.optString("kind") }.eachCount().maxByOrNull { it.value }?.key
        }
        val pattern = when (type) { "app_switch" -> "switching to another app"; "video_distraction" -> "opening distracting videos"; else -> "ending a session early" }
        return Nudge("I’ve noticed you often start $pattern around minute $minute. You may be near that point now—stay with your task for one more small step.", key)
    }

    fun summary(prefs: SharedPreferences): String {
        val starts = recent(read(prefs, STARTS), System.currentTimeMillis())
        val slips = recent(read(prefs, SLIPS), System.currentTimeMillis())
        val startDays = (0 until starts.length()).mapNotNull { starts.optJSONObject(it)?.optString("day") }.toSet().size
        val slipSessions = (0 until slips.length()).mapNotNull { slips.optJSONObject(it)?.optLong("session") }.toSet().size
        val startReady = (0 until starts.length()).mapNotNull { i ->
            starts.optJSONObject(i)?.let { row ->
                val c = Calendar.getInstance().apply { timeInMillis = row.optLong("at") }
                (c.get(Calendar.HOUR_OF_DAY) * 60 + c.get(Calendar.MINUTE)) / 30 to row.optString("day")
            }
        }.groupBy({ it.first }, { it.second }).values.any { it.toSet().size >= 3 }
        val slipReady = (0 until slips.length()).mapNotNull { i ->
            slips.optJSONObject(i)?.let { it.optInt("minute") to it.optLong("session") }
        }.groupBy({ it.first }, { it.second }).values.any { it.toSet().size >= 2 }
        return "On this phone only · $startDays study-start days and $slipSessions early-exit/app-switch sessions learned. " +
            "${if (startReady) "Start-time nudges are ready" else "Start-time nudges are learning"}; " +
            "${if (slipReady) "slip nudges are ready" else "slip nudges need more patterns"}."
    }

    private fun read(prefs: SharedPreferences, key: String): JSONArray =
        try { JSONArray(prefs.getString(key, "[]")) } catch (_: Exception) { JSONArray() }

    private fun recent(rows: JSONArray, now: Long): JSONArray = prune(rows, now)

    private fun prune(rows: JSONArray, now: Long): JSONArray {
        val out = JSONArray()
        val cutoff = now - RETENTION_DAYS * 24 * 60 * 60 * 1000
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optLong("at") >= cutoff) out.put(row)
        }
        return out
    }

    private fun save(prefs: SharedPreferences, key: String, rows: JSONArray) {
        prefs.edit().putString(key, rows.toString()).apply()
    }

    private fun dayKey(at: Long): String = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(at))
}
