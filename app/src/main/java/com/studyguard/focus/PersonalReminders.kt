package com.studyguard.focus

import android.content.Context
import org.json.JSONObject
import java.io.File

object PersonalReminders {
    val slots = listOf("kanao", "shinobu", "zoro", "luffy", "other_app")
    fun file(context: Context, slot: String): File? {
        if (slot !in slots) return null
        val file = File(context.filesDir, "personal_reminders/$slot.mp4")
        return file.takeIf { it.isFile && it.length() > 0 && context.getSharedPreferences("personal_reminders", Context.MODE_PRIVATE).contains(slot) }
    }
    fun settings(context: Context, slot: String): JSONObject {
        val raw = context.getSharedPreferences("personal_reminders", Context.MODE_PRIVATE).getString(slot, null)
        return try { JSONObject(raw ?: "{}") } catch (_: Exception) { JSONObject() }
    }
    fun save(context: Context, slot: String, source: File, name: String, message: String, speak: Boolean, embeddedAudio: Boolean, motion: Int, accent: Int) {
        require(slot in slots)
        val dir = File(context.filesDir, "personal_reminders").apply { mkdirs() }
        val destination = File(dir, "$slot.mp4")
        if (!source.renameTo(destination)) throw IllegalStateException("Could not save the reminder video.")
        context.getSharedPreferences("personal_reminders", Context.MODE_PRIVATE).edit()
            .putString(slot, JSONObject().put("name", name).put("message", message).put("speak", speak)
                .put("embedded_audio", embeddedAudio).put("motion", motion).put("accent", accent).toString()).apply()
    }
    fun reset(context: Context, slot: String) {
        if (slot !in slots) return
        context.getSharedPreferences("personal_reminders", Context.MODE_PRIVATE).edit().remove(slot).apply()
        File(context.filesDir, "personal_reminders/$slot.mp4").delete()
    }
}
