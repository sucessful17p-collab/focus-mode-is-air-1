package com.studyguard.focus

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL

/** Direct Ollama access is restricted to RFC1918 IPv4 hosts on Ollama's standard port. */
object OllamaLocal {
    fun normalizeBaseUrl(raw: String): String {
        require(raw.length <= 100) { "Ollama address is too long." }
        val uri = try { URI(raw.trim()) } catch (_: Exception) { throw IllegalArgumentException("Enter an address such as http://192.168.1.20:11434") }
        require(uri.scheme.equals("http", true) && uri.userInfo == null && uri.query == null && uri.fragment == null &&
            (uri.path.isNullOrEmpty() || uri.path == "/")) { "Use a plain HTTP laptop address with no path or credentials." }
        require(uri.port == 11434) { "Use Ollama's port 11434." }
        val host = uri.host ?: throw IllegalArgumentException("Enter your laptop's private IPv4 address, not localhost or a public host.")
        val octets = host.split('.')
        require(octets.size == 4 && octets.all { part -> part.isNotEmpty() && part.all { char -> char in '0'..'9' } && (part == "0" || !part.startsWith('0')) }) {
            "Enter your laptop's private IPv4 address, not localhost or a public host."
        }
        val ip = octets.map { it.toIntOrNull() ?: -1 }
        require(ip.all { it in 0..255 }) { "That IPv4 address is invalid." }
        val privateAddress = ip[0] == 10 || (ip[0] == 172 && ip[1] in 16..31) || (ip[0] == 192 && ip[1] == 168)
        require(privateAddress) { "For safety, Ollama must use a private 10.x, 172.16–31.x, or 192.168.x laptop address." }
        return "http://${octets.joinToString(".")}:11434"
    }

    fun normalizeModel(raw: String): String {
        val model = raw.trim()
        require(model.length in 1..100 && model.matches(Regex("[A-Za-z0-9][A-Za-z0-9._:/-]*"))) {
            "Enter the exact model tag shown by `ollama list`."
        }
        return model
    }

    fun chat(
        baseUrl: String,
        modelName: String,
        systemPrompt: String,
        userPrompt: String,
        numPredict: Int = 320,
        numCtx: Int? = null,
        keepAlive: String = "30m"
    ): String {
        val (connection, _) = openChat(baseUrl, modelName, systemPrompt, userPrompt, stream = false, numPredict, numCtx, keepAlive)
        try {
            val response = connection.inputStream.bufferedReader().use { reader ->
                val out = StringBuilder()
                val chunk = CharArray(4096)
                while (out.length < 100_000) {
                    val count = reader.read(chunk, 0, minOf(chunk.size, 100_000 - out.length))
                    if (count < 0) break
                    out.append(chunk, 0, count)
                }
                out.toString()
            }
            return JSONObject(response).optJSONObject("message")?.optString("content")?.trim()?.take(6000)
                ?.takeIf { it.isNotBlank() } ?: throw IllegalStateException("Ollama returned an empty answer.")
        } finally {
            connection.disconnect()
        }
    }

    fun chatStream(
        baseUrl: String,
        modelName: String,
        systemPrompt: String,
        userPrompt: String,
        numPredict: Int = 900,
        numCtx: Int? = null,
        keepAlive: String = "30m",
        onProgress: (String) -> Unit
    ): String {
        val (connection, _) = openChat(baseUrl, modelName, systemPrompt, userPrompt, stream = true, numPredict, numCtx, keepAlive)
        try {
            val out = StringBuilder()
            connection.inputStream.bufferedReader().use { reader ->
                while (out.length < 6000) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val obj = JSONObject(line)
                    val delta = obj.optJSONObject("message")?.optString("content").orEmpty()
                    if (delta.isNotEmpty()) {
                        val remaining = 6000 - out.length
                        out.append(if (delta.length > remaining) delta.substring(0, remaining) else delta)
                        onProgress(out.toString())
                    }
                    if (obj.optBoolean("done", false)) break
                }
            }
            return out.toString().trim().takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Ollama returned an empty answer.")
        } finally {
            connection.disconnect()
        }
    }

    private fun openChat(
        baseUrl: String,
        modelName: String,
        systemPrompt: String,
        userPrompt: String,
        stream: Boolean,
        numPredict: Int,
        numCtx: Int?,
        keepAlive: String
    ): Pair<HttpURLConnection, String> {
        val safeBase = normalizeBaseUrl(baseUrl)
        val model = normalizeModel(modelName)
        val resolvedCtx = numCtx ?: if (systemPrompt.length + userPrompt.length > 4000) 4096 else 1536
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", systemPrompt.take(6000)))
            .put(JSONObject().put("role", "user").put("content", userPrompt.take(30_000)))
        val options = JSONObject()
            .put("num_predict", numPredict.coerceIn(32, 2048))
            .put("num_ctx", resolvedCtx.coerceIn(512, 8192))
        val body = JSONObject()
            .put("model", model)
            .put("messages", messages)
            .put("stream", stream)
            .put("keep_alive", keepAlive)
            .put("options", options)
        val connection = (URL("$safeBase/api/chat").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8_000
            readTimeout = 120_000
            doOutput = true
            instanceFollowRedirects = false
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val responseCode = connection.responseCode
            if (responseCode !in 200..299) {
                val detail = try { connection.errorStream?.bufferedReader()?.use { it.readText().take(400) }.orEmpty() } catch (_: Exception) { "" }
                throw IllegalStateException("Ollama returned HTTP $responseCode${if (detail.isBlank()) "." else ": $detail"}")
            }
            return connection to safeBase
        } catch (e: Exception) {
            connection.disconnect()
            throw e
        }
    }
}
