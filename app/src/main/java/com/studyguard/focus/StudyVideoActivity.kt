package com.studyguard.focus

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import org.json.JSONObject
import java.util.Locale

class StudyVideoActivity : Activity() {
    companion object { const val EXTRA_VIDEO_ID = "study_video_id" }
    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private var zoroOverlay: View? = null
    private var speech: TextToSpeech? = null
    private var speechReady = false
    private val allowedTopHosts = setOf("studyguard.local")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val videoId = intent.getStringExtra(EXTRA_VIDEO_ID)
        if (videoId == null || !videoId.matches(Regex("[A-Za-z0-9_-]{6,20}"))) { finish(); return }

        speech = TextToSpeech(applicationContext) { status -> speechReady = status == TextToSpeech.SUCCESS }
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = false
        web.webChromeClient = WebChromeClient()
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                if (request == null || !request.isForMainFrame) return false
                return request.url.host !in allowedTopHosts
            }
        }
        web.addJavascriptInterface(PlayerBridge(), "Android")
        root = FrameLayout(this)
        root.addView(web, FrameLayout.LayoutParams(-1, -1))
        setContentView(root)
        web.loadDataWithBaseURL("https://studyguard.local/", playerPage(), "text/html", "UTF-8", null)
    }

    private fun showZoroVideo() {
        if (zoroOverlay != null) return
        web.evaluateJavascript("document.getElementById('overlay').style.display='none'", null)
        window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        val screen = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val video = VideoView(this)
        screen.addView(video, FrameLayout.LayoutParams(-1, -1))
        val quote = TextView(this).apply {
            text = "Zoro says: No, you cannot defeat Tanishq-sama. Keep studying."
            setTextColor(Color.WHITE)
            textSize = 19f
            gravity = Gravity.CENTER
            setPadding(24, 18, 24, 18)
            background = GradientDrawable().apply { setColor(0xB8000000.toInt()); cornerRadius = 20f }
        }
        screen.addView(quote, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply { leftMargin = 22; rightMargin = 22 })
        val back = Button(this).apply {
            text = "Back to study video"
            isAllCaps = false
            setOnClickListener {
                zoroOverlay?.let(root::removeView)
                zoroOverlay = null
                window.decorView.systemUiVisibility = 0
                web.evaluateJavascript("pauseCard=false; if(player){player.playVideo()}", null)
            }
        }
        screen.addView(back, FrameLayout.LayoutParams(-1, 60, Gravity.BOTTOM).apply { leftMargin = 28; rightMargin = 28; bottomMargin = 32 })
        root.addView(screen, FrameLayout.LayoutParams(-1, -1))
        zoroOverlay = screen
        try {
            val file = java.io.File(cacheDir, "zoro_distraction.mp4")
            if (!file.exists()) assets.open("zoro_distraction.mp4").use { input -> file.outputStream().use { output -> input.copyTo(output) } }
            video.setVideoURI(Uri.fromFile(file))
            video.setOnPreparedListener { player ->
                if (android.os.Build.VERSION.SDK_INT >= 23) player.setVideoScalingMode(MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING)
                player.isLooping = true
                video.start()
            }
            video.setOnErrorListener { _, _, _ -> true }
        } catch (_: Exception) { quote.text = "Zoro says: Keep studying." }
    }

    private fun playerPage(): String {
        val code = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no"><meta name="referrer" content="strict-origin-when-cross-origin"><style>
            *{box-sizing:border-box}body{margin:0;background:#10131b;color:#f5f3ef;font:16px system-ui,sans-serif;min-height:100vh;display:flex;flex-direction:column}.head{padding:20px 18px 14px}.eyebrow{font-size:11px;letter-spacing:1.4px;color:#b5f2d2}.head h1{font-size:22px;margin:7px 0}.head p{font-size:13px;color:#aab2c0;margin:0}.player{width:100%;aspect-ratio:16/9;background:#000;position:relative}iframe{width:100%;height:100%;border:0}.controls{display:flex;gap:8px;padding:14px 14px;align-items:center}.controls button{padding:12px 8px;min-width:56px}.controls select{padding:11px;border-radius:12px;background:#293244;color:#fff;border:0;font:inherit}.playback{padding:0 18px 12px;display:flex;align-items:center;gap:10px}body.fullscreen .head,body.fullscreen .foot{display:none}body.fullscreen .player{position:fixed;inset:0;width:100vw;height:100vh;aspect-ratio:auto;z-index:10}body.fullscreen .playback{position:fixed;bottom:62px;left:0;right:0;z-index:12;background:#10131bcc;padding:12px}body.fullscreen .controls{position:fixed;bottom:0;left:0;right:0;z-index:12;background:#10131bcc;justify-content:center}body.fullscreen #fullbtn{position:fixed;top:14px;right:14px;z-index:13}.playback input{flex:1;accent-color:#b5f2d2}.time{font-size:12px;color:#aab2c0;min-width:82px;text-align:right}.controls button,.modal button{flex:1;border:0;border-radius:15px;padding:14px 10px;background:#b5f2d2;color:#122019;font-weight:750;font-size:15px}.foot{padding:0 20px;color:#9aa4b5;font-size:12px;line-height:1.5}.shield{position:absolute;inset:0;background:#111521f2;display:none;place-items:center;text-align:center;padding:25px;z-index:2}.shield b{font-size:23px}.shield p{color:#c4cbd7;line-height:1.5}.overlay{position:fixed;inset:0;background:#070910eF;display:none;align-items:center;justify-content:center;padding:20px;z-index:5}.modal{width:min(100%,430px);background:#1a1e29;border:1px solid #454b60;border-radius:28px;padding:22px;text-align:center;box-shadow:0 20px 80px #000a}.portrait{width:196px;height:196px;object-fit:cover;border-radius:50%;border:4px solid #bea7ff;background:#262333}.name{font-weight:800;font-size:23px;margin:10px 0 5px}.quote{font-size:18px;line-height:1.48;color:#e8e7ee;margin:10px 0 20px}.modal button{width:100%;flex:none}.fallback{font-size:65px;display:none}
            </style></head><body><div class="head"><div class="eyebrow">STUDY VIDEO · ONE LINK</div><h1>Your selected lesson</h1><p>Pause reminders stay in this player. Other videos are not listed here.</p></div><div class="player"><div id="player"></div><div class="shield" id="shield"><div><b>Study video finished</b><p>That was the selected lesson. Return to your study list when you’re ready.</p><button onclick="Android.closePlayer()">Back to study list</button></div></div></div><div class="playback"><input id="seek" type="range" min="0" max="100" value="0" onchange="seekTo(this.value)" aria-label="Seek video"><span class="time" id="time">0:00 / 0:00</span></div><div class="controls"><button onclick="jump(-10)">−10s</button><button onclick="toggleVideo()" id="play">Play / Pause</button><button onclick="jump(10)">+10s</button><button id="fullbtn" onclick="toggleFullscreen()">Full screen</button><select id="speed" onchange="setSpeed(this.value)" aria-label="Playback speed"><option value="0.5">0.5×</option><option value="0.75">0.75×</option><option value="1" selected>1×</option><option value="1.25">1.25×</option><option value="1.5">1.5×</option><option value="2">2×</option></select></div><p class="foot">Only the video you selected is loaded in this player.</p><div class="overlay" id="overlay"><div class="modal"><img id="portrait" class="portrait" alt="Anime character"><div class="fallback" id="fallback">🏴‍☠️</div><div class="name" id="name"></div><div class="quote" id="quote"></div><button id="next" onclick="nextReminder()">Next reminder</button></div></div>
            <script>let player,ready=false,pauseCard=false,ending=false,pauseTimer=0,progressTimer=0;function onYouTubeIframeAPIReady(){player=new YT.Player('player',{width:'100%',height:'100%',videoId:VIDEO_ID,playerVars:{autoplay:1,controls:0,disablekb:1,fs:0,rel:0,playsinline:1,enablejsapi:1},events:{onReady:()=>{ready=true;player.playVideo();progressTimer=setInterval(updateProgress,500)},onStateChange:e=>{if(e.data===YT.PlayerState.PAUSED&&!pauseCard&&!ending){clearTimeout(pauseTimer);pauseTimer=setTimeout(()=>{if(player&&player.getPlayerState()===YT.PlayerState.PAUSED&&!ending){pauseCard=true;Android.onStudyPause()}},60000)}if(e.data===YT.PlayerState.PLAYING){clearTimeout(pauseTimer);pauseTimer=0}if(e.data===YT.PlayerState.ENDED){ending=true;player.pauseVideo();document.getElementById('shield').style.display='grid'}}}})}function formatTime(n){n=Math.max(0,Math.floor(n||0));return Math.floor(n/60)+":"+String(n%60).padStart(2,"0")}function updateProgress(){if(!ready||!player||ending)return;let d=player.getDuration()||0,c=player.getCurrentTime()||0;if(d>0){document.getElementById("seek").max=d;document.getElementById("seek").value=c;document.getElementById("time").textContent=formatTime(c)+" / "+formatTime(d)}}function seekTo(v){if(ready)player.seekTo(Number(v),true)}function jump(s){if(ready){let d=player.getDuration()||0;player.seekTo(Math.max(0,Math.min(d,player.getCurrentTime()+s)),true)}}function setSpeed(v){if(ready)player.setPlaybackRate(Number(v))}function toggleFullscreen(){document.body.classList.toggle("fullscreen");document.getElementById("fullbtn").textContent=document.body.classList.contains("fullscreen")?"Exit full screen":"Full screen"}function toggleVideo(){if(!ready)return;if(player.getPlayerState()===YT.PlayerState.PLAYING)player.pauseVideo();else if(!ending)player.playVideo()}function showCard(who){document.getElementById('overlay').style.display='flex';document.getElementById('name').textContent=who==='luffy'?'Luffy':'Zoro';document.getElementById('quote').textContent=who==='luffy'?'I am baka, but you shall study.':"Korusteara e't ni' me koresteara.";document.getElementById('portrait').src=who==='luffy'?LUFFY_URL:ZORO_URL;document.getElementById('fallback').textContent=who==='luffy'?'🏴‍☠️':'⚔️';document.getElementById('portrait').onerror=()=>{document.getElementById('portrait').style.display='none';document.getElementById('fallback').style.display='block'};document.getElementById('next').textContent=who==='luffy'?'Show Zoro':'Back to study video';document.getElementById('next').onclick=who==='luffy'?()=>{Android.showZoroVideo()}:()=>{document.getElementById('overlay').style.display='none';pauseCard=false;Android.resumeStudyVideo()}}function nextReminder(){document.getElementById('overlay').style.display='none';Android.showZoroVideo()}function loadPlayer(){let s=document.createElement('script');s.src='https://www.youtube.com/iframe_api';document.head.appendChild(s)}loadPlayer();</script></body></html>
        """.trimIndent()
        return code
            .replace("VIDEO_ID", JSONObject.quote(intent.getStringExtra(EXTRA_VIDEO_ID)!!))
            .replace("LUFFY_URL", JSONObject.quote("https://images.everyeye.it/img-notizie/perchE-one-piece-non-introdotto-canti-marinareschi-veri-pirati-v3-816684-1200x1200.webp"))
            .replace("ZORO_URL", JSONObject.quote("https://imagedelivery.net/LBWXYQ-XnKSYxbZ-NuYGqQ/576bf733-58d8-4bbe-ab52-ae234b348500/avatarhd"))
    }

    override fun onResume() {
        super.onResume()
        getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("study_screen_active", true).apply()
    }

    override fun onPause() {
        getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("study_screen_active", false).apply()
        super.onPause()
    }

    inner class PlayerBridge {
        @JavascriptInterface fun onStudyPause() = runOnUiThread {
            speak("Luffy", "I am baka, but you shall study.")
            web.evaluateJavascript("showCard('luffy')", null)
        }
        @JavascriptInterface fun showZoroVideo() = runOnUiThread { this@StudyVideoActivity.showZoroVideo() }
        @JavascriptInterface fun resumeStudyVideo() = runOnUiThread { web.evaluateJavascript("if(player){player.playVideo()}", null) }
        @JavascriptInterface fun closePlayer() = runOnUiThread { finish() }
    }

    private fun speak(who: String, line: String) {
        if (speechReady) speech?.speak(line, TextToSpeech.QUEUE_FLUSH, null, "study-$who")
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        val overlay = zoroOverlay
        if (overlay != null) {
            root.removeView(overlay)
            zoroOverlay = null
            window.decorView.systemUiVisibility = 0
            web.evaluateJavascript("pauseCard=false; if(player){player.playVideo()}", null)
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("study_screen_active", false).apply()
        zoroOverlay?.let(root::removeView)
        zoroOverlay = null
        web.apply { stopLoading(); loadUrl("about:blank"); removeAllViews(); destroy() }
        speech?.stop()
        speech?.shutdown()
        super.onDestroy()
    }
}
