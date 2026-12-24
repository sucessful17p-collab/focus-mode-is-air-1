package com.studyguard.focus

import android.app.Activity
import android.media.MediaDataSource
import android.media.MediaPlayer
import android.content.res.ColorStateList
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.*
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Plays a complete, temporary in-memory copy of a user-owned direct video. */
class RamVideoActivity : Activity(), SurfaceHolder.Callback {
    companion object {
        const val EXTRA_URL = "ram_video_url"
        const val EXTRA_TITLE = "ram_video_title"
        fun directUrl(raw: String): URL? {
            val url = try { URL(raw) } catch (_: Exception) { return null }
            val host = url.host.lowercase(Locale.ROOT)
            if (url.protocol != "https" || host.isBlank() || url.userInfo != null || host == "youtu.be" ||
                host == "youtube.com" || host.endsWith(".youtube.com") || host.endsWith(".googlevideo.com")) return null
            return url
        }
    }

    private lateinit var surface: SurfaceView
    private lateinit var status: TextView
    private lateinit var play: Button
    private lateinit var seek: SeekBar
    private lateinit var buffer: ProgressBar
    private val handler = Handler(Looper.getMainLooper())
    private val cancelled = AtomicBoolean(false)
    @Volatile private var connection: HttpURLConnection? = null
    private var data: MemoryVideoSource? = null
    private var player: MediaPlayer? = null
    private var prepared = false
    private var surfaceReady = false
    private var touching = false
    private var resumed = false
    private val tick = object : Runnable {
        override fun run() {
            val p = player
            if (prepared && p != null && !touching) try {
                seek.max = p.duration.coerceAtLeast(1); seek.progress = p.currentPosition
            } catch (_: Exception) { }
            if (!cancelled.get()) handler.postDelayed(this, 500)
        }
    }
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) { finish(); return }
        val url = directUrl(intent.getStringExtra(EXTRA_URL).orEmpty()) ?: run { finish(); return }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(14), dp(16), dp(14), dp(16)) }
        body.addView(TextView(this).apply { text = intent.getStringExtra(EXTRA_TITLE) ?: "Temporary video"; textSize = 22f })
        surface = SurfaceView(this); surface.holder.addCallback(this)
        body.addView(surface, LinearLayout.LayoutParams(-1, dp(220)))
        status = TextView(this).apply { text = "Loading into memory…"; setPadding(0, dp(10), 0, dp(10)) }; body.addView(status)
        buffer = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; progress = 0; progressTintList = ColorStateList.valueOf(0xFFFFFFFF.toInt())
            backgroundTintList = ColorStateList.valueOf(0xFF606674.toInt()); setBackgroundColor(0xFF606674.toInt())
            contentDescription = "Video loaded into memory"
        }; body.addView(buffer)
        seek = SeekBar(this).apply {
            isEnabled = false
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) { if (fromUser && prepared) try { player?.seekTo(value) } catch (_: Exception) { } }
                override fun onStartTrackingTouch(bar: SeekBar?) { touching = true }
                override fun onStopTrackingTouch(bar: SeekBar?) { touching = false }
            })
        }; body.addView(seek)
        play = Button(this).apply { text = "Play"; isEnabled = false; setOnClickListener { toggle() } }; body.addView(play)
        body.addView(Button(this).apply { text = "Replay from start"; setOnClickListener {
            if (prepared) try { player?.seekTo(0); player?.start(); play.text = "Pause" } catch (_: Exception) { }
        } })
        body.addView(Button(this).apply { text = "Close and clear memory"; setOnClickListener { finish() } })
        body.addView(TextView(this).apply { text = "The clip stays in memory until this screen closes. Maximum size depends on available memory, up to 64 MB." })
        setContentView(body)
        load(url); handler.post(tick)
    }

    private fun load(url: URL) {
        val runtime = Runtime.getRuntime()
        val available = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        val limit = minOf(64L * 1024 * 1024, available / 3)
        if (limit < 4L * 1024 * 1024) { status.text = "Not enough free app memory for a temporary video."; return }
        Thread {
            val source = MemoryVideoSource()
            try {
                val conn = url.openConnection() as HttpURLConnection
                connection = conn; conn.connectTimeout = 15000; conn.readTimeout = 20000; conn.instanceFollowRedirects = false
                require(conn.responseCode in 200..299) { "Use the final direct MP4 URL (HTTP ${conn.responseCode})." }
                val type = conn.contentType?.substringBefore(';')?.lowercase(Locale.ROOT).orEmpty()
                require(type == "video/mp4" || type == "application/octet-stream") { "The link does not return an MP4." }
                val expected = if (android.os.Build.VERSION.SDK_INT >= 24) conn.contentLengthLong else conn.contentLength.toLong()
                require(expected <= limit) { "Video exceeds this session's ${limit / 1024 / 1024} MB memory limit." }
                var lastUpdate = 0L
                conn.inputStream.use { input ->
                    val block = ByteArray(64 * 1024)
                    while (true) {
                        check(!cancelled.get())
                        val count = input.read(block); if (count < 0) break
                        require(source.sizeBytes + count <= limit) { "Video exceeds this session's memory limit." }
                        source.append(block, count)
                        if (System.currentTimeMillis() - lastUpdate > 500) {
                            lastUpdate = System.currentTimeMillis()
                            val progress = if (expected > 0) "${source.sizeBytes * 100 / expected}%" else "${source.sizeBytes / 1024 / 1024} MB"
                            val percent = if (expected > 0) (source.sizeBytes * 100 / expected).toInt().coerceIn(0, 100) else null
                            runOnUiThread { status.text = "Loading into memory… $progress"; if (percent != null) buffer.progress = percent }
                        }
                    }
                }
                check(!cancelled.get())
                require(source.sizeBytes > 1024 && (expected < 0 || source.sizeBytes == expected)) { "The video was incomplete." }
                runOnUiThread {
                    if (cancelled.get() || isFinishing || isDestroyed) source.close()
                    else prepare(source)
                }
            } catch (_: OutOfMemoryError) {
                source.close(); runOnUiThread { status.text = "Not enough memory for this video." }
            } catch (e: Exception) {
                source.close(); runOnUiThread { if (!cancelled.get()) status.text = "Could not load video. ${e.message ?: "Check the link."}" }
            } finally { connection?.disconnect(); connection = null }
        }.apply { name = "StudyGuard-RAM-Video"; isDaemon = true; start() }
    }

    private fun prepare(source: MemoryVideoSource) {
        data = source
        try {
            val p = MediaPlayer(); player = p
            p.setDataSource(source)
            if (surfaceReady) p.setDisplay(surface.holder)
            p.setOnPreparedListener {
                prepared = true; seek.isEnabled = true; play.isEnabled = true
                buffer.progress = 100
                status.text = "Fully loaded in memory. You can disconnect from the internet now."
                if (resumed) { it.start(); play.text = "Pause" }
            }
            p.setOnCompletionListener { play.text = "Play" }
            p.setOnErrorListener { _, _, _ -> status.text = "This video could not be played on this phone."; prepared = false; play.isEnabled = false; true }
            p.prepareAsync()
        } catch (_: Exception) { status.text = "This video could not be played on this phone."; player?.release(); player = null; data?.close(); data = null }
    }

    private fun toggle() {
        val p = player ?: return
        if (!prepared) return
        try { if (p.isPlaying) { p.pause(); play.text = "Play" } else { p.start(); play.text = "Pause" } } catch (_: Exception) { }
    }
    override fun surfaceCreated(holder: SurfaceHolder) { surfaceReady = true; player?.setDisplay(holder) }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) { }
    override fun surfaceDestroyed(holder: SurfaceHolder) { surfaceReady = false; player?.setDisplay(null) }
    override fun onResume() { super.onResume(); resumed = true }
    override fun onPause() { resumed = false; if (prepared) try { if (player?.isPlaying == true) { player?.pause(); play.text = "Play" } } catch (_: Exception) { }; super.onPause() }
    override fun onDestroy() {
        cancelled.set(true); connection?.disconnect(); handler.removeCallbacks(tick)
        player?.release(); player = null; data?.close(); data = null
        super.onDestroy()
    }
}

/** Seekable media source backed solely by heap memory. */
private class MemoryVideoSource : MediaDataSource() {
    private val chunks = ArrayList<ByteArray>()
    private val chunkSize = 256 * 1024
    var sizeBytes = 0L
        private set
    fun append(input: ByteArray, count: Int) {
        var offset = 0
        while (offset < count) {
            val index = (sizeBytes / chunkSize).toInt(); val within = (sizeBytes % chunkSize).toInt()
            if (index == chunks.size) chunks.add(ByteArray(chunkSize))
            val amount = minOf(count - offset, chunkSize - within)
            input.copyInto(chunks[index], within, offset, offset + amount)
            offset += amount; sizeBytes += amount
        }
    }
    override fun getSize(): Long = sizeBytes
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position < 0 || position >= sizeBytes) return -1
        val count = minOf(size.toLong(), sizeBytes - position).toInt()
        var copied = 0
        while (copied < count) {
            val cursor = position + copied; val index = (cursor / chunkSize).toInt(); val within = (cursor % chunkSize).toInt()
            val amount = minOf(count - copied, chunkSize - within)
            chunks[index].copyInto(buffer, offset + copied, within, within + amount); copied += amount
        }
        return count
    }
    override fun close() { chunks.clear(); sizeBytes = 0 }
}
