package com.studyguard.focus

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import org.json.JSONObject
import java.util.Locale

class StudyVideoActivity : Activity() {
    companion object { const val EXTRA_VIDEO_ID = "study_video_id" }
    private lateinit var web: WebView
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
        setContentView(web)
        web.loadDataWithBaseURL("https://studyguard.local/", playerPage(), "text/html", "UTF-8", null)
    }

    private fun playerPage(): String {
        val code = """
            <!doctype html><html><head><meta name="viewport" content="width=device-width,initial-scale=1,maximum-scale=1,user-scalable=no"><meta name="referrer" content="strict-origin-when-cross-origin"><style>
            *{box-sizing:border-box}body{margin:0;background:#10131b;color:#f5f3ef;font:16px system-ui,sans-serif;min-height:100vh;display:flex;flex-direction:column}.head{padding:20px 18px 14px}.eyebrow{font-size:11px;letter-spacing:1.4px;color:#b5f2d2}.head h1{font-size:22px;margin:7px 0}.head p{font-size:13px;color:#aab2c0;margin:0}.player{width:100%;aspect-ratio:16/9;background:#000;position:relative}iframe{width:100%;height:100%;border:0}.controls{display:flex;gap:12px;padding:16px 18px}.controls button,.modal button{flex:1;border:0;border-radius:15px;padding:14px 10px;background:#b5f2d2;color:#122019;font-weight:750;font-size:15px}.foot{padding:0 20px;color:#9aa4b5;font-size:12px;line-height:1.5}.shield{position:absolute;inset:0;background:#111521f2;display:none;place-items:center;text-align:center;padding:25px;z-index:2}.shield b{font-size:23px}.shield p{color:#c4cbd7;line-height:1.5}.overlay{position:fixed;inset:0;background:#070910eF;display:none;align-items:center;justify-content:center;padding:20px;z-index:5}.modal{width:min(100%,430px);background:#1a1e29;border:1px solid #454b60;border-radius:28px;padding:22px;text-align:center;box-shadow:0 20px 80px #000a}.portrait{width:196px;height:196px;object-fit:cover;border-radius:50%;border:4px solid #bea7ff;background:#262333}.name{font-weight:800;font-size:23px;margin:10px 0 5px}.quote{font-size:18px;line-height:1.48;color:#e8e7ee;margin:10px 0 20px}.modal button{width:100%;flex:none}.fallback{font-size:65px;display:none}
            </style></head><body><div class="head"><div class="eyebrow">STUDY VIDEO · ONE LINK</div><h1>Your selected lesson</h1><p>Pause reminders stay in this player. Other videos are not listed here.</p></div><div class="player"><div id="player"></div><div class="shield" id="shield"><div><b>Study video finished</b><p>That was the selected lesson. Return to your study list when you’re ready.</p><button onclick="Android.closePlayer()">Back to study list</button></div></div></div><div class="controls"><button onclick="toggleVideo()" id="play">Play / Pause</button></div><p class="foot">Only the video you selected is loaded in this player.</p><div class="overlay" id="overlay"><div class="modal"><img id="portrait" class="portrait" alt="Anime character"><div class="fallback" id="fallback">🏴‍☠️</div><div class="name" id="name"></div><div class="quote" id="quote"></div><button id="next" onclick="nextReminder()">Next reminder</button></div></div>
            <script>let player,ready=false,pauseCard=false,ending=false;function onYouTubeIframeAPIReady(){player=new YT.Player('player',{width:'100%',height:'100%',videoId:VIDEO_ID,playerVars:{autoplay:1,controls:0,disablekb:1,fs:0,rel:0,playsinline:1,enablejsapi:1},events:{onReady:()=>{ready=true;player.playVideo()},onStateChange:e=>{if(e.data===YT.PlayerState.PAUSED&&!pauseCard&&!ending){pauseCard=true;Android.onStudyPause()}if(e.data===YT.PlayerState.ENDED){ending=true;player.pauseVideo();document.getElementById('shield').style.display='grid'}}}})}function toggleVideo(){if(!ready)return;if(player.getPlayerState()===YT.PlayerState.PLAYING)player.pauseVideo();else if(!ending)player.playVideo()}function showCard(who){document.getElementById('overlay').style.display='flex';document.getElementById('name').textContent=who==='luffy'?'Luffy':'Zoro';document.getElementById('quote').textContent=who==='luffy'?'I am baka, but you shall study.':"Korusteara e't ni' me koresteara.";document.getElementById('portrait').src=who==='luffy'?LUFFY_URL:ZORO_URL;document.getElementById('fallback').textContent=who==='luffy'?'🏴‍☠️':'⚔️';document.getElementById('portrait').onerror=()=>{document.getElementById('portrait').style.display='none';document.getElementById('fallback').style.display='block'};document.getElementById('next').textContent=who==='luffy'?'Show Zoro':'Back to study video';document.getElementById('next').onclick=who==='luffy'?()=>{Android.speakZoro();showCard('zoro')}:()=>{document.getElementById('overlay').style.display='none';pauseCard=false;Android.resumeStudyVideo()}}function nextReminder(){Android.speakZoro();showCard('zoro')}function loadPlayer(){let s=document.createElement('script');s.src='https://www.youtube.com/iframe_api';document.head.appendChild(s)}loadPlayer();</script></body></html>
        """.trimIndent()
        return code
            .replace("VIDEO_ID", JSONObject.quote(intent.getStringExtra(EXTRA_VIDEO_ID)!!))
            .replace("LUFFY_URL", JSONObject.quote("https://images.everyeye.it/img-notizie/perchE-one-piece-non-introdotto-canti-marinareschi-veri-pirati-v3-816684-1200x1200.webp"))
            .replace("ZORO_URL", JSONObject.quote("https://imagedelivery.net/LBWXYQ-XnKSYxbZ-NuYGqQ/576bf733-58d8-4bbe-ab52-ae234b348500/avatarhd"))
    }

    inner class PlayerBridge {
        @JavascriptInterface fun onStudyPause() = runOnUiThread {
            speak("Luffy", "I am baka, but you shall study.")
            web.evaluateJavascript("showCard('luffy')", null)
        }
        @JavascriptInterface fun speakZoro() = runOnUiThread { speak("Zoro", "Korusteara e't ni' me koresteara.") }
        @JavascriptInterface fun resumeStudyVideo() = runOnUiThread { web.evaluateJavascript("if(player){player.playVideo()}", null) }
        @JavascriptInterface fun closePlayer() = runOnUiThread { finish() }
    }

    private fun speak(who: String, line: String) {
        if (speechReady) speech?.speak(line, TextToSpeech.QUEUE_FLUSH, null, "study-$who")
    }

    override fun onDestroy() {
        web.apply { stopLoading(); loadUrl("about:blank"); removeAllViews(); destroy() }
        speech?.stop()
        speech?.shutdown()
        super.onDestroy()
    }
}
