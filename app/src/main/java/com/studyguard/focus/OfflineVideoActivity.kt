package com.studyguard.focus

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.media.MediaMetadataRetriever
import android.view.Gravity
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Downloads direct links to videos the user is entitled to store. */
class OfflineVideoActivity : Activity() {
    companion object { const val EXTRA_RAM_MODE = "ram_mode" }
    private val folder get() = File(filesDir, "offline_videos").apply { mkdirs() }
    private val prefs get() = getSharedPreferences("offline_videos", MODE_PRIVATE)
    private lateinit var urlField: EditText
    private lateinit var titleField: EditText
    private lateinit var consent: CheckBox
    private lateinit var download: Button
    private lateinit var cancel: Button
    private lateinit var status: TextView
    private lateinit var list: LinearLayout
    private val cancelled = AtomicBoolean(false)
    @Volatile private var connection: HttpURLConnection? = null

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val ramMode = intent.getBooleanExtra(EXTRA_RAM_MODE, false)
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(20), dp(16), dp(20)) }
        fun label(s: String) = TextView(this).apply { text = s; textSize = 16f; setPadding(0, dp(8), 0, dp(8)) }
        body.addView(label(if (ramMode) "Temporary RAM video" else "Offline study videos").apply { textSize = 24f })
        body.addView(label("Paste a direct HTTPS link to your own MP4. YouTube links use the online player."))
        titleField = EditText(this).apply { hint = "Lesson title"; setSingleLine(); filters = arrayOf(android.text.InputFilter.LengthFilter(80)) }; body.addView(titleField)
        urlField = EditText(this).apply { hint = "https://…/lesson.mp4"; setSingleLine(); inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_URI }; body.addView(urlField)
        consent = CheckBox(this).apply { text = "I own the video and its audio, and it contains no third-party music." }; body.addView(consent)
        download = Button(this).apply { text = "Download full video"; if (ramMode) visibility = android.view.View.GONE; setOnClickListener { startDownload() } }; body.addView(download)
        body.addView(Button(this).apply { text = "Load into RAM for this session"; setOnClickListener {
            val raw = urlField.text.toString().trim()
            val title = titleField.text.toString().trim()
            if (RamVideoActivity.directUrl(raw) == null) status.text = "Use a direct HTTPS MP4 link to your own video."
            else if (title.isBlank() || !consent.isChecked) status.text = "Enter a title and confirm ownership first."
            else if (download.isEnabled) startActivity(Intent(this@OfflineVideoActivity, RamVideoActivity::class.java)
                .putExtra(RamVideoActivity.EXTRA_URL, raw).putExtra(RamVideoActivity.EXTRA_TITLE, title))
        } })
        cancel = Button(this).apply { text = "Cancel download"; isEnabled = false; setOnClickListener { cancelled.set(true); connection?.disconnect() } }; body.addView(cancel)
        status = label(""); body.addView(status)
        body.addView(label("Saved on this phone").apply { textSize = 20f; if (ramMode) visibility = android.view.View.GONE })
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; if (ramMode) visibility = android.view.View.GONE }; body.addView(list)
        body.addView(Button(this).apply { text = "Back"; setOnClickListener { finish() } })
        setContentView(ScrollView(this).apply { addView(body) })
        renderList()
    }

    private fun entries() = try { JSONArray(prefs.getString("items", "[]")) } catch (_: Exception) { JSONArray() }
    private fun renderList() {
        list.removeAllViews()
        val items = entries()
        if (items.length() == 0) list.addView(TextView(this).apply { text = "No offline videos yet." })
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val file = File(folder, item.optString("file"))
            if (!file.isFile) continue
            val title = item.optString("title", "Study video")
            list.addView(TextView(this).apply { text = title; textSize = 18f; setPadding(0, dp(12), 0, 0) })
            val row = LinearLayout(this)
            row.addView(Button(this).apply { text = "Play offline"; setOnClickListener { play(file, title) } })
            row.addView(Button(this).apply { text = "Remove"; setOnClickListener {
                AlertDialog.Builder(this@OfflineVideoActivity).setMessage("Remove this offline video?").setNegativeButton("Cancel", null)
                    .setPositiveButton("Remove") { _, _ ->
                        val old = entries(); val remaining = JSONArray()
                        for (j in 0 until old.length()) if (old.optJSONObject(j)?.optString("file") != file.name) remaining.put(old.opt(j))
                        prefs.edit().putString("items", remaining.toString()).apply(); file.delete(); renderList()
                    }.show()
            } })
            list.addView(row)
        }
    }

    private fun startDownload() {
        val raw = urlField.text.toString().trim()
        val title = titleField.text.toString().trim()
        val url = try { URL(raw) } catch (_: Exception) { status.text = "Enter a direct HTTPS video link."; return }
        val host = url.host.lowercase(Locale.ROOT)
        if (url.protocol != "https" || host.isBlank() || url.userInfo != null || host == "youtu.be" || host == "youtube.com" || host.endsWith(".youtube.com") || host.endsWith(".googlevideo.com")) {
            status.text = "Use a direct HTTPS MP4 link. YouTube links cannot be downloaded here."; return
        }
        if (title.isBlank() || !consent.isChecked) { status.text = "Enter a title and confirm permission to download."; return }
        val filename = "${UUID.randomUUID()}.mp4"
        val partial = File(folder, "$filename.part")
        val finalFile = File(folder, filename)
        cancelled.set(false); download.isEnabled = false; cancel.isEnabled = true; status.text = "Downloading…"
        Thread {
            try {
                val conn = url.openConnection() as HttpURLConnection
                connection = conn
                conn.connectTimeout = 15000; conn.readTimeout = 20000; conn.instanceFollowRedirects = false
                require(conn.responseCode in 200..299) { "The link returned HTTP ${conn.responseCode}. Use the final direct file URL." }
                val type = conn.contentType?.substringBefore(';')?.lowercase(Locale.ROOT).orEmpty()
                require(type == "video/mp4" || type == "application/octet-stream") { "This link does not point to an MP4 file." }
                val expected = if (android.os.Build.VERSION.SDK_INT >= 24) conn.contentLengthLong else conn.contentLength.toLong()
                val limit = 1_073_741_824L
                require(expected <= limit) { "Video exceeds the 1 GB limit." }
                var bytes = 0L; var lastUpdate = 0L
                conn.inputStream.use { input -> partial.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        check(!cancelled.get()) { "Download cancelled." }
                        val count = input.read(buffer); if (count < 0) break
                        bytes += count; require(bytes <= limit) { "Video exceeds the 1 GB limit." }; output.write(buffer, 0, count)
                        if (System.currentTimeMillis() - lastUpdate > 500) {
                            lastUpdate = System.currentTimeMillis()
                            val progress = if (expected > 0) "${bytes * 100 / expected}%" else "${bytes / 1024 / 1024} MB"
                            runOnUiThread { status.text = "Downloading… $progress" }
                        }
                    }
                } }
                check(!cancelled.get()) { "Download cancelled." }
                require(bytes > 1024 && (expected < 0 || bytes == expected)) { "The download was incomplete." }
                val reader = MediaMetadataRetriever()
                try {
                    reader.setDataSource(partial.absolutePath)
                    require(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO) == "yes") { "The file has no playable video." }
                } finally { reader.release() }
                check(partial.renameTo(finalFile)) { "Could not save the video." }
                runOnUiThread {
                    val items = entries().put(JSONObject().put("file", filename).put("title", title))
                    prefs.edit().putString("items", items.toString()).apply()
                    status.text = "Downloaded. Ready for offline playback."; renderList()
                    urlField.text.clear(); titleField.text.clear(); consent.isChecked = false
                }
            } catch (e: Exception) {
                partial.delete()
                runOnUiThread { status.text = if (cancelled.get()) "Download cancelled." else "Download failed. ${e.message ?: "Check the link and connection."}" }
            } finally {
                connection?.disconnect(); connection = null
                runOnUiThread { download.isEnabled = true; cancel.isEnabled = false }
            }
        }.apply { name = "StudyGuard-Offline-Video"; isDaemon = true; start() }
    }

    private fun play(file: File, title: String) {
        val video = VideoView(this).apply { minimumHeight = dp(220) }
        val dialog = AlertDialog.Builder(this).setTitle(title).setView(video).setNegativeButton("Close") { _, _ -> video.stopPlayback() }.create()
        dialog.setOnCancelListener { video.stopPlayback() }; dialog.show()
        video.setMediaController(MediaController(this).apply { setAnchorView(video) })
        video.setVideoURI(Uri.fromFile(file)); video.setOnPreparedListener { video.start() }
        video.setOnErrorListener { _, _, _ -> Toast.makeText(this, "This video format could not be played.", Toast.LENGTH_LONG).show(); true }
    }

    override fun onDestroy() { cancelled.set(true); connection?.disconnect(); super.onDestroy() }
}
