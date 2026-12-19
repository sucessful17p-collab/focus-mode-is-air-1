package com.studyguard.focus

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.atomic.AtomicBoolean
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** HTTPS client for the optional parent-control service. Authentication tokens are Keystore-encrypted. */
object ParentControlClient {
    private const val PREFS = "parent_control"
    private const val TOKEN_KEY = "student_token_enc"
    private const val ALIAS = "studyguard-parent-token-v1"
    private val flushingStops = AtomicBoolean(false)

    /** Call before clearing the focus state. Only explicit early exits are reported. */
    @Synchronized fun finishParentSession(context: Context, stopped: Boolean) {
        val focus = context.getSharedPreferences("focus", Context.MODE_PRIVATE)
        val id = focus.getString("parent_command_id", "").orEmpty()
        if (id.isBlank()) return
        val now = System.currentTimeMillis()
        val end = focus.getLong("session_ends_at", 0L)
        if (stopped && focus.getBoolean("monitoring", false) && now < end) {
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val pending = try { JSONArray(prefs.getString("pending_stops", "[]")) } catch (_: Exception) { JSONArray() }
            pending.put(JSONObject().put("id", id).put("ended_at", now))
            prefs.edit().putString("pending_stops", pending.toString()).commit()
        }
        val previous = focus.getBoolean("parent_previous_strict", false)
        focus.edit().putBoolean("strict_blocking", previous).remove("parent_command_id")
            .remove("parent_previous_strict").remove("parent_strict").apply()
        if (stopped) flushStops(context)
    }

    fun flushStops(context: Context) {
        val app = context.applicationContext
        if (!flushingStops.compareAndSet(false, true)) return
        Thread {
            try {
                val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val token = readToken(app) ?: return@Thread
                val base = validateBaseUrl(prefs.getString("base_url", "").orEmpty())
                val pending = try { JSONArray(prefs.getString("pending_stops", "[]")) } catch (_: Exception) { JSONArray() }
                for (i in 0 until pending.length()) {
                    val item = pending.optJSONObject(i) ?: continue
                    val id = item.optString("id")
                    if (!id.matches(Regex("[0-9a-fA-F-]{36}"))) continue
                    try {
                        request(base, "/api/student/commands/$id/end", "POST", JSONObject().put("ended_at", item.optLong("ended_at")), token, 7000)
                        synchronized(ParentControlClient) {
                            val latest = try { JSONArray(prefs.getString("pending_stops", "[]")) } catch (_: Exception) { JSONArray() }
                            val remaining = JSONArray()
                            for (j in 0 until latest.length()) if (latest.optJSONObject(j)?.optString("id") != id) remaining.put(latest.opt(j))
                            prefs.edit().putString("pending_stops", remaining.toString()).commit()
                        }
                    } catch (_: Exception) { break }
                }
            } catch (_: Exception) { } finally { flushingStops.set(false) }
        }.apply { name = "StudyGuard-Parent-Exit-Report"; isDaemon = true; start() }
    }

    fun validateBaseUrl(raw: String): String {
        require(raw.length <= 300) { "Server URL is too long." }
        val uri = try { URI(raw.trim()) } catch (_: Exception) { throw IllegalArgumentException("Enter your parent-control HTTPS server URL.") }
        require(uri.scheme.equals("https", true) && uri.host != null && uri.userInfo == null && uri.query == null && uri.fragment == null && (uri.path.isNullOrEmpty() || uri.path == "/")) {
            "Use the HTTPS server origin only, such as https://your-domain.example."
        }
        return "https://${uri.rawAuthority}"
    }

    fun saveSettings(context: Context, enabled: Boolean, baseUrl: String, label: String) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val safeBase = if (enabled) validateBaseUrl(baseUrl) else ""
        prefs.edit().putBoolean("enabled", enabled).putString("base_url", safeBase)
            .putString("device_label", label.trim().take(60).ifBlank { "Student phone" }).apply()
    }

    fun settings(context: Context): JSONObject {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return JSONObject().put("enabled", prefs.getBoolean("enabled", false))
            .put("base_url", prefs.getString("base_url", "").orEmpty())
            .put("device_label", prefs.getString("device_label", "Student phone").orEmpty())
            .put("share_current_app", prefs.getBoolean("share_current_app", false))
            .put("auto_answer", prefs.getBoolean("auto_answer", false))
            .put("paired", readToken(context) != null)
    }

    fun pair(context: Context, code: String): JSONObject {
        require(code.matches(Regex("\\d{6}"))) { "Enter the six-digit code from your parent." }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val base = validateBaseUrl(prefs.getString("base_url", "").orEmpty())
        val body = JSONObject().put("code", code).put("device_label", prefs.getString("device_label", "Student phone").orEmpty()).put("consent", true)
        val response = request(base, "/api/student/pair", "POST", body, null, 12_000)
        val token = response.optString("token")
        require(token.length >= 40) { "Server returned an invalid student session." }
        writeToken(context, token)
        return JSONObject().put("paired", true).put("student_id", response.optString("student_id"))
    }

    fun unlink(context: Context) {
        val token = readToken(context)
        val base = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("base_url", "").orEmpty()
        if (token != null && base.isNotBlank()) try { request(validateBaseUrl(base), "/api/student/link", "DELETE", null, token, 7000) } catch (_: Exception) { }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(TOKEN_KEY).putBoolean("enabled", false).putBoolean("auto_answer", false).apply()
        ParentVideoCalls.notifyRequest(context, null)
    }

    data class PollResult(val commands: List<JSONObject>, val callId: String?)
    fun poll(context: Context): PollResult {
        if (!context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false)) return PollResult(emptyList(), null)
        val token = readToken(context) ?: return PollResult(emptyList(), null)
        val base = validateBaseUrl(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("base_url", "").orEmpty())
        val response = request(base, "/api/student/commands", "GET", null, token, 7000)
        val array = response.optJSONArray("commands") ?: JSONArray()
        return PollResult((0 until array.length()).mapNotNull { array.optJSONObject(it) }, response.optString("call_id").takeIf { it.matches(Regex("[0-9a-fA-F-]{36}")) })
    }

    fun answerCall(context: Context, id: String, join: Boolean): String? {
        require(id.matches(Regex("[0-9a-fA-F-]{36}"))) { "Invalid call request." }
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        require(prefs.getBoolean("enabled", false)) { "Parent mode is off." }
        val token = readToken(context) ?: error("Phone is not paired.")
        val base = validateBaseUrl(prefs.getString("base_url", "").orEmpty())
        val response = request(base, "/api/student/calls/$id/${if (join) "join" else "decline"}", "POST", JSONObject(), token, 12000)
        return if (join) {
            val ticket = response.optString("token")
            require(ticket.matches(Regex("[A-Za-z0-9_-]{40,}"))) { "Invalid call ticket." }
            "$base/parent/call.html#id=$id&ticket=$ticket&role=student"
        } else null
    }

    fun acknowledge(context: Context, commandId: String, accepted: Boolean) {
        val token = readToken(context) ?: return
        val base = validateBaseUrl(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("base_url", "").orEmpty())
        request(base, "/api/student/commands/${commandId}/ack", "POST", JSONObject().put("status", if (accepted) "accepted" else "rejected"), token, 7000)
    }

    fun publishStatus(context: Context, active: Boolean, endsAt: Long, currentApp: String?) {
        val token = readToken(context) ?: return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean("enabled", false)) return
        val sharedApp = if (prefs.getBoolean("share_current_app", false)) currentApp?.take(80) else null
        val body = JSONObject().put("focus_active", active).put("focus_ends_at", if (active) endsAt else JSONObject.NULL)
            .put("current_app", sharedApp ?: JSONObject.NULL)
        request(validateBaseUrl(prefs.getString("base_url", "").orEmpty()), "/api/student/status", "POST", body, token, 7000)
    }

    private fun request(base: String, path: String, method: String, body: JSONObject?, token: String?, timeout: Int): JSONObject {
        var connection: HttpURLConnection? = null
        try {
            connection = (URL(base + path).openConnection() as HttpURLConnection).apply {
                requestMethod = method; connectTimeout = timeout; readTimeout = timeout; instanceFollowRedirects = false
                setRequestProperty("Accept", "application/json")
                if (token != null) setRequestProperty("Authorization", "Bearer $token")
                if (body != null) { doOutput = true; setRequestProperty("Content-Type", "application/json; charset=utf-8") }
            }
            if (body != null) connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = connection.responseCode
            if (code !in 200..299) {
                val text = try { connection.errorStream?.bufferedReader()?.use { it.readText().take(300) }.orEmpty() } catch (_: Exception) { "" }
                val serverMessage = try { JSONObject(text).optString("error") } catch (_: Exception) { "" }
                throw IllegalStateException(serverMessage.ifBlank { "Parent-control server returned HTTP $code." })
            }
            if (code == HttpURLConnection.HTTP_NO_CONTENT) return JSONObject()
            return JSONObject(connection.inputStream.bufferedReader().use { it.readText().take(100_000) })
        } finally { connection?.disconnect() }
    }

    private fun writeToken(context: Context, token: String) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val encrypted = cipher.doFinal(token.toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + encrypted
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(TOKEN_KEY, Base64.encodeToString(packed, Base64.NO_WRAP)).apply()
    }

    private fun readToken(context: Context): String? {
        val packed = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(TOKEN_KEY, null) ?: return null
        return try {
            val bytes = Base64.decode(packed, Base64.NO_WRAP)
            val iv = bytes.copyOfRange(0, 12)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(bytes.copyOfRange(12, bytes.size)), Charsets.UTF_8)
        } catch (_: Exception) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(TOKEN_KEY).apply(); null
        }
    }

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }
}
