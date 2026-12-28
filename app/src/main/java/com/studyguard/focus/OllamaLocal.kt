package com.studyguard.focus

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Direct Ollama access is restricted to RFC1918 IPv4 hosts on Ollama's standard port. */
object OllamaLocal {
    data class OllamaStats(val evalCount: Int, val tokensPerSec: Double)

    fun isWifiConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun normalizeUserUrl(raw: String): String {
        var s = raw.trim().trimEnd('/')
        if (s.isEmpty()) return s
        if (!s.startsWith("http://", true) && !s.startsWith("https://", true)) s = "http://$s"
        if (!Regex(":\\d+$").containsMatchIn(s)) s = "$s:11434"
        return normalizeBaseUrl(s)
    }

    fun discoverHosts(): List<String> {
        val localIps = ArrayList<String>()
        try {
            for (iface in Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!iface.isUp || iface.isLoopback) continue
                for (addr in Collections.list(iface.inetAddresses)) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        val parts = ip.split('.')
                        if (parts.size == 4) {
                            val a = parts[0].toIntOrNull() ?: -1
                            val b = parts[1].toIntOrNull() ?: -1
                            if (a == 10 || (a == 172 && b in 16..31) || (a == 192 && b == 168)) {
                                localIps.add("${parts[0]}.${parts[1]}.${parts[2]}")
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) { }
        if (localIps.isEmpty()) return emptyList()
        val found = Collections.synchronizedList(ArrayList<String>())
        val pool = Executors.newFixedThreadPool(24)
        for (prefix in localIps.distinct()) {
            for (host in 1..254) {
                val candidate = "$prefix.$host"
                pool.submit {
                    try {
                        Socket().use { sock ->
                            sock.connect(InetSocketAddress(candidate, 11434), 250)
                            found.add("http://$candidate:11434")
                        }
                    } catch (_: Exception) { }
                }
            }
        }
        pool.shutdown()
        try { pool.awaitTermination(3, TimeUnit.SECONDS) } catch (_: Exception) { pool.shutdownNow() }
        return found.distinct().sorted()
    }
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

    fun listModels(baseUrl: String): List<String> {
        val safeBase = normalizeBaseUrl(baseUrl)
        var connection: HttpURLConnection? = null
        try {
            connection = (URL("$safeBase/api/tags").openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 4_000
                readTimeout = 8_000
                instanceFollowRedirects = false
            }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader()?.use { it.readText().take(200_000) }.orEmpty()
            if (code !in 200..299) {
                throw IllegalStateException("Ollama returned HTTP $code${if (body.isBlank()) "." else ": ${body.take(200)}"}")
            }
            val arr = JSONObject(body).optJSONArray("models") ?: JSONArray()
            val names = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val name = arr.optJSONObject(i)?.optString("name")?.trim().orEmpty()
                if (name.isNotEmpty()) names.add(name)
            }
            return names.distinct().sorted()
        } catch (e: ConnectException) {
            throw IllegalStateException("Connection refused — make sure Ollama is running on that laptop.")
        } catch (e: SocketTimeoutException) {
            throw IllegalStateException("Timed out — check Windows Firewall (Private network) and OLLAMA_HOST=0.0.0.0:11434.")
        } catch (e: UnknownHostException) {
            throw IllegalStateException("Host unreachable — make sure phone and laptop share the same Wi-Fi.")
        } finally {
            connection?.disconnect()
        }
    }

    fun prewarm(baseUrl: String, modelName: String, keepAlive: String = "30m") {
        val safeBase = try { normalizeBaseUrl(baseUrl) } catch (_: Exception) { return }
        val model = try { normalizeModel(modelName) } catch (_: Exception) { return }
        var connection: HttpURLConnection? = null
        try {
            val payload = JSONObject()
                .put("model", model)
                .put("prompt", "")
                .put("stream", false)
                .put("keep_alive", keepAlive)
            connection = (URL("$safeBase/api/generate").openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 3_000
                readTimeout = 60_000
                doOutput = true
                instanceFollowRedirects = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            connection.inputStream.use { it.readBytes() }
        } catch (_: Exception) {
        } finally {
            connection?.disconnect()
        }
    }

    fun chat(
        baseUrl: String,
        modelName: String,
        systemPrompt: String,
        userPrompt: String,
        numPredict: Int = 320,
        numCtx: Int? = null,
        keepAlive: String = "30m",
        temperature: Float? = null
    ): String {
        val messages = listOf("system" to systemPrompt.take(6000), "user" to userPrompt.take(30_000))
        val connection = openChat(baseUrl, modelName, messages, stream = false, numPredict, numCtx, keepAlive, temperature)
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
        temperature: Float? = null,
        history: List<Pair<String, String>> = emptyList(),
        onConnection: ((HttpURLConnection) -> Unit)? = null,
        onStats: ((OllamaStats) -> Unit)? = null,
        onProgress: (String) -> Unit
    ): String {
        val messages = ArrayList<Pair<String, String>>(history.size + 2)
        messages.add("system" to systemPrompt.take(6000))
        history.forEach { (role, content) ->
            val trimmed = content.trim()
            if (trimmed.isNotEmpty()) messages.add(role to trimmed.take(4000))
        }
        messages.add("user" to userPrompt.take(30_000))
        val connection = openChat(baseUrl, modelName, messages, stream = true, numPredict, numCtx, keepAlive, temperature)
        onConnection?.invoke(connection)
        try {
            val out = StringBuilder()
            connection.inputStream.bufferedReader().use { reader ->
                while (out.length < 6000) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val obj = JSONObject(line)
                    val err = obj.optString("error")
                    if (err.isNotBlank()) throw IllegalStateException("Ollama error: $err")
                    val delta = obj.optJSONObject("message")?.optString("content").orEmpty()
                    if (delta.isNotEmpty()) {
                        val remaining = 6000 - out.length
                        out.append(if (delta.length > remaining) delta.substring(0, remaining) else delta)
                        onProgress(out.toString())
                    }
                    if (obj.optBoolean("done", false)) {
                        val evalCount = obj.optInt("eval_count", 0)
                        val evalDurationNs = obj.optLong("eval_duration", 0L)
                        if (evalCount > 0 && evalDurationNs > 0L) {
                            val tokPerSec = evalCount.toDouble() / (evalDurationNs.toDouble() / 1_000_000_000.0)
                            onStats?.invoke(OllamaStats(evalCount, tokPerSec))
                        }
                        break
                    }
                }
            }
            return out.toString().trim().takeIf { it.isNotBlank() }
                ?: throw IllegalStateException("Ollama returned an empty answer.")
        } catch (e: ConnectException) {
            throw IllegalStateException("Connection refused — Ollama is not running on that laptop.")
        } catch (e: SocketTimeoutException) {
            throw IllegalStateException("Timed out — model may still be loading or Windows Firewall is blocking port 11434.")
        } catch (e: UnknownHostException) {
            throw IllegalStateException("Host unreachable — check that phone and laptop share Wi-Fi.")
        } finally {
            connection.disconnect()
        }
    }

    private fun openChat(
        baseUrl: String,
        modelName: String,
        messages: List<Pair<String, String>>,
        stream: Boolean,
        numPredict: Int,
        numCtx: Int?,
        keepAlive: String,
        temperature: Float?
    ): HttpURLConnection {
        val safeBase = normalizeBaseUrl(baseUrl)
        val model = normalizeModel(modelName)
        val totalChars = messages.sumOf { it.second.length }
        val resolvedCtx = numCtx ?: if (totalChars > 4000 || messages.size > 3) 8192 else 2048
        val jsonMessages = JSONArray()
        messages.forEach { (role, content) ->
            jsonMessages.put(JSONObject().put("role", role).put("content", content))
        }
        val options = JSONObject()
            .put("num_predict", numPredict.coerceIn(32, 2048))
            .put("num_ctx", resolvedCtx.coerceIn(512, 8192))
        if (temperature != null) options.put("temperature", temperature.toDouble())
        val body = JSONObject()
            .put("model", model)
            .put("messages", jsonMessages)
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
            return connection
        } catch (e: Exception) {
            connection.disconnect()
            throw e
        }
    }
}
