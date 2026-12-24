package com.studyguard.focus

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

class StudyVideoActivity : Activity() {
    companion object {
        const val EXTRA_VIDEO_ID = "study_video_id"
        const val EXTRA_VERIFIED = "verified_video_session"
        const val EXTRA_FROM_SECONDS = "verified_video_from_seconds"
        const val EXTRA_TO_SECONDS = "verified_video_to_seconds"
    }
    private data class VideoQuestion(val prompt: String, val options: List<String>, val answer: String, val source: String, val start: Float)
    private lateinit var web: WebView
    private lateinit var root: FrameLayout
    private var zoroOverlay: View? = null
    private var speech: TextToSpeech? = null
    private var speechReady = false
    private val allowedTopHosts = setOf("studyguard.local")
    private val handler = Handler(Looper.getMainLooper())
    private var verifiedMode = false
    private var verifyFrom = 0
    private var verifyTo = 0
    private var verificationUiOpen = false
    private var videoQuestionIndex = 0
    private var videoCorrect = 0
    private var videoDeadline = 0L
    private var videoCountdown: Runnable? = null
    private var verificationWatcher: Runnable? = null
    private var videoTimerView: TextView? = null
    private var videoQuestions = mutableListOf<VideoQuestion>()
    private var captionLines = mutableListOf<Caption>()
    private var watchedSegmentSeconds = 0f
    private var lastVideoPosition = -1f
    private var lastVideoAt = 0L
    private var coverageCheckRunning = false
    private var videoChatLoading = false
    private var resumeVideoAfterChat = false
    private var verificationLayer: View? = null
    private data class Caption(val start: Float, val end: Float, val text: String)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val videoId = intent.getStringExtra(EXTRA_VIDEO_ID)
        if (videoId == null || !videoId.matches(Regex("[A-Za-z0-9_-]{6,20}"))) { finish(); return }
        verifiedMode = intent.getBooleanExtra(EXTRA_VERIFIED, false)
        verifyFrom = intent.getIntExtra(EXTRA_FROM_SECONDS, 0).coerceAtLeast(0)
        verifyTo = intent.getIntExtra(EXTRA_TO_SECONDS, verifyFrom + 300).coerceAtLeast(verifyFrom + 1)

        speech = TextToSpeech(applicationContext) { status -> speechReady = status == TextToSpeech.SUCCESS }
        web = WebView(this)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.mediaPlaybackRequiresUserGesture = !verifiedMode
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
        if (verifiedMode) startVerificationWatcher()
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
            </style></head><body><div class="head"><div class="eyebrow">STUDY VIDEO · ONE LINK</div><h1>Your selected lesson</h1><p>Pause reminders stay in this player. Other videos are not listed here.</p></div><div class="player"><div id="player"></div><div class="shield" id="shield"><div><b>Study video finished</b><p>That was the selected lesson. Return to your study list when you’re ready.</p><button onclick="Android.closePlayer()">Back to study list</button></div></div></div><div class="playback"><input id="seek" type="range" min="0" max="100" value="0" onchange="seekTo(this.value)" aria-label="Seek video"><span class="time" id="time">0:00 / 0:00</span></div><div class="controls" style="display:grid;grid-template-columns:repeat(3,minmax(0,1fr))"><button onclick="jump(-10)">−10s</button><button onclick="toggleVideo()" id="play">Play / Pause</button><button onclick="jump(10)">+10s</button><button id="fullbtn" onclick="toggleFullscreen()">Full screen</button><button id="loopbtn" onclick="toggleLoop()" aria-pressed="false">Loop: Off</button><select id="speed" onchange="setSpeed(this.value)" aria-label="Playback speed"><option value="1" selected>1×</option></select></div><div id="customSpeedControls" style="display:flex;gap:8px;padding:0 14px 12px;align-items:center"><label for="requestedSpeed">Custom speed</label><input id="requestedSpeed" type="number" min="0.25" max="2" step="0.05" value="1" style="width:86px;padding:9px;border-radius:10px" aria-label="Requested playback speed"><span>×</span><button onclick="applyRequestedSpeed()" style="padding:10px;border:0;border-radius:10px;background:#b5f2d2;color:#122019">Apply</button><span id="speedNote" aria-live="polite"></span></div><button id="summaryBtn" onclick="Android.openVideoShinobu(player&&player.getVideoData?player.getVideoData().title:'')" style="margin:0 14px 12px;padding:13px;border:0;border-radius:14px;background:#bea7ff;color:#17121f;font-weight:700">Summarize video with Shinobu · ask follow-ups</button><p class="foot">Custom speed uses the nearest rate supported by this video. Loop repeats the selected segment during verified study.</p><div class="overlay" id="overlay"><div class="modal"><img id="portrait" class="portrait" alt="Anime character"><div class="fallback" id="fallback">🏴‍☠️</div><div class="name" id="name"></div><div class="quote" id="quote"></div><button id="next" onclick="nextReminder()">Next reminder</button></div></div>
            <script>
            let player,ready=false,pauseCard=false,ending=false,pauseTimer=0,progressTimer=0,loopEnabled=false,lastSegmentLoop=0;
            const verifyRange=VERIFIED_RANGE,verifyFrom=VIDEO_START_SECONDS,verifyTo=VIDEO_END_SECONDS;
            function installBufferIndicator(){
              const playback=document.querySelector('.playback'),track=document.createElement('div'),fill=document.createElement('div');
              const style=document.createElement('style');style.textContent='.playback{flex-wrap:wrap}.bufferBox{width:100%;padding:8px 0;color:#fff;font-size:14px}.bufferTrack{height:10px;background:#515968;border-radius:8px;overflow:hidden;margin-top:5px}body.fullscreen .playback{position:fixed}';document.head.append(style);
              const box=document.createElement('div');box.className='bufferBox';
              const note=document.createElement('div');note.textContent='Video buffer · waiting for player';box.append(note);
              track.className='bufferTrack';
              track.setAttribute('role','progressbar');track.setAttribute('aria-label','Video player buffer estimate');track.setAttribute('aria-valuemin','0');track.setAttribute('aria-valuemax','100');
              fill.style.cssText='height:100%;width:0%;background:white;border-radius:8px';track.append(fill);box.append(track);playback.prepend(box);
              setInterval(()=>{if(!ready||!player)return;try{const fraction=player.getVideoLoadedFraction();if(!Number.isFinite(fraction))return;const percent=Math.round(Math.max(0,Math.min(1,fraction))*100);fill.style.width=percent+'%';track.setAttribute('aria-valuenow',String(percent));note.textContent='Video buffer · '+percent+'% loaded'}catch(_){}},1000);
              const replay=document.createElement('button');replay.textContent='Replay';replay.onclick=()=>{if(!ready)return;ending=false;document.getElementById('shield').style.display='none';player.seekTo(verifyRange?verifyFrom:0,true);player.playVideo()};document.querySelector('.controls').append(replay);
              const help=document.createElement('p');help.className='foot';help.textContent='The white bar estimates how much the YouTube player has loaded. Replay and Loop may reuse buffered data, but the player can still need internet.';document.querySelector('.foot').after(help);
            }
            function configurePlaybackControls(){
              const speed=document.getElementById('speed'),available=player.getAvailablePlaybackRates()||[],rates=available.length?available:[1],current=player.getPlaybackRate()||1;
              speed.innerHTML='';rates.forEach(rate=>{const option=document.createElement('option');option.value=String(rate);option.textContent=String(rate)+'×';speed.appendChild(option)});
              const chosen=rates.indexOf(current)>=0?current:(rates.indexOf(1)>=0?1:rates[0]);speed.value=String(chosen);if(chosen!==current)player.setPlaybackRate(chosen);
            }
            function onYouTubeIframeAPIReady(){player=new YT.Player('player',{width:'100%',height:'100%',videoId:VIDEO_ID,playerVars:{autoplay:1,controls:0,disablekb:1,fs:0,rel:0,playsinline:1,enablejsapi:1},events:{onReady:()=>{ready=true;configurePlaybackControls();if(verifyRange)player.seekTo(verifyFrom,false);player.playVideo();progressTimer=setInterval(updateProgress,500)},onStateChange:e=>{if(e.data===YT.PlayerState.PAUSED&&!pauseCard&&!ending){clearTimeout(pauseTimer);pauseTimer=setTimeout(()=>{if(player&&player.getPlayerState()===YT.PlayerState.PAUSED&&!ending){pauseCard=true;Android.onStudyPause()}},60000)}if(e.data===YT.PlayerState.PLAYING){clearTimeout(pauseTimer);pauseTimer=0}if(e.data===YT.PlayerState.ENDED){if(loopEnabled){player.seekTo(verifyRange?verifyFrom:0,true);player.playVideo();return}ending=true;player.pauseVideo();document.getElementById('shield').style.display='grid'}}}})}
            function formatTime(n){n=Math.max(0,Math.floor(n||0));return Math.floor(n/60)+":"+String(n%60).padStart(2,"0")}
            function updateProgress(){if(!ready||!player||ending)return;let d=player.getDuration()||0,c=player.getCurrentTime()||0;if(d>0){document.getElementById('seek').max=d;document.getElementById('seek').value=c;document.getElementById('time').textContent=formatTime(c)+' / '+formatTime(d);Android.reportVideoProgress(c,player.getPlayerState());if(verifyRange&&c>=verifyTo){if(loopEnabled){if(Date.now()-lastSegmentLoop>1000){lastSegmentLoop=Date.now();player.seekTo(verifyFrom,true);player.playVideo()}}else player.pauseVideo()}}}
            function seekTo(v){if(ready)player.seekTo(Number(v),true)}function jump(s){if(ready){let d=player.getDuration()||0;player.seekTo(Math.max(0,Math.min(d,player.getCurrentTime()+s)),true)}}
            function setSpeed(v){if(ready){let rate=Number(v),rates=player.getAvailablePlaybackRates()||[];if(rates.indexOf(rate)>=0){player.setPlaybackRate(rate);document.getElementById('speedNote').textContent='Selected '+rate+'×'}}}
            function applyRequestedSpeed(){if(!ready)return;let requested=Number(document.getElementById('requestedSpeed').value);if(!Number.isFinite(requested)||requested<0.25||requested>2){document.getElementById('speedNote').textContent='Enter a speed from 0.25× to 2×';return}let rates=player.getAvailablePlaybackRates()||[1],actual=rates.reduce((best,rate)=>Math.abs(rate-requested)<Math.abs(best-requested)?rate:best,rates[0]);player.setPlaybackRate(actual);document.getElementById('speed').value=String(actual);document.getElementById('speedNote').textContent=Math.abs(actual-requested)<0.001?'Playing at '+actual+'×':'Closest rate this video supports: '+actual+'×'}
            function toggleLoop(){loopEnabled=!loopEnabled;const button=document.getElementById('loopbtn');button.textContent=loopEnabled?'Loop: On':'Loop: Off';button.setAttribute('aria-pressed',String(loopEnabled))}
            function toggleFullscreen(){const full=document.body.classList.toggle('fullscreen'),button=document.getElementById('fullbtn'),custom=document.getElementById('customSpeedControls');button.textContent=full?'Exit full screen':'Full screen';if(full){custom.style.position='fixed';custom.style.bottom='112px';custom.style.left='0';custom.style.right='0';custom.style.zIndex='12';custom.style.background='#10131bcc'}else{custom.removeAttribute('style');custom.style.display='flex';custom.style.gap='8px';custom.style.padding='0 14px 12px';custom.style.alignItems='center'}}function toggleVideo(){if(!ready)return;if(player.getPlayerState()===YT.PlayerState.PLAYING)player.pauseVideo();else if(!ending)player.playVideo()}
            function showCard(who){document.getElementById('overlay').style.display='flex';document.getElementById('name').textContent=who==='luffy'?'Luffy':'Zoro';document.getElementById('quote').textContent=who==='luffy'?'I am baka, but you shall study.':"Korusteara e't ni' me koresteara.";document.getElementById('portrait').src=who==='luffy'?LUFFY_URL:ZORO_URL;document.getElementById('fallback').textContent=who==='luffy'?'🏴‍☠️':'⚔️';document.getElementById('portrait').onerror=()=>{document.getElementById('portrait').style.display='none';document.getElementById('fallback').style.display='block'};document.getElementById('next').textContent=who==='luffy'?'Show Zoro':'Back to study video';document.getElementById('next').onclick=who==='luffy'?()=>{Android.showZoroVideo()}:()=>{document.getElementById('overlay').style.display='none';pauseCard=false;Android.resumeStudyVideo()}}function nextReminder(){document.getElementById('overlay').style.display='none';Android.showZoroVideo()}
            function loadPlayer(){let s=document.createElement('script');s.src='https://www.youtube.com/iframe_api';document.head.appendChild(s)}installBufferIndicator();loadPlayer();</script></body></html>
        """.trimIndent()
        return code
            .replace("VIDEO_ID", JSONObject.quote(intent.getStringExtra(EXTRA_VIDEO_ID)!!))
            .replace("VERIFIED_RANGE", if (verifiedMode) "true" else "false")
            .replace("VIDEO_START_SECONDS", verifyFrom.toString())
            .replace("VIDEO_END_SECONDS", verifyTo.toString())
            .replace("LUFFY_URL", JSONObject.quote("https://images.everyeye.it/img-notizie/perchE-one-piece-non-introdotto-canti-marinareschi-veri-pirati-v3-816684-1200x1200.webp"))
            .replace("ZORO_URL", JSONObject.quote("https://imagedelivery.net/LBWXYQ-XnKSYxbZ-NuYGqQ/576bf733-58d8-4bbe-ab52-ae234b348500/avatarhd"))
    }

    private fun startVerificationWatcher() {
        val focus = getSharedPreferences("focus", MODE_PRIVATE)
        watchedSegmentSeconds = focus.getFloat("verified_video_watched_seconds", 0f)
        val task = object : Runnable {
            override fun run() {
                if (isFinishing || !verifiedMode) return
                val current = getSharedPreferences("focus", MODE_PRIVATE)
                if (current.getBoolean("session_completion_pending", false) && current.getBoolean("verified_required", false) && !verificationUiOpen) {
                    if (watchedSegmentSeconds >= (verifyTo - verifyFrom) * 0.75f) beginVideoQuiz()
                    else showVideoCoverage()
                    return
                }
                handler.postDelayed(this, 500L)
            }
        }
        verificationWatcher = task
        handler.post(task)
    }

    private fun openVideoShinobuChat(videoTitle: String) {
        if (videoChatLoading) return
        val videoId = intent.getStringExtra(EXTRA_VIDEO_ID) ?: return
        videoChatLoading = true
        web.evaluateJavascript("if(player){player.pauseVideo()};document.getElementById('summaryBtn').textContent='Loading captions…'", null)
        Toast.makeText(this, "Getting the video's available captions…", Toast.LENGTH_SHORT).show()
        Thread {
            val lines = fetchCaptionLines(videoId)
            val transcript = StringBuilder()
            for (line in lines) {
                val cue = "[${timeLabel(line.start)}] ${line.text}\n"
                if (transcript.length + cue.length > 24_000) break
                transcript.append(cue)
            }
            runOnUiThread {
                videoChatLoading = false
                web.evaluateJavascript("document.getElementById('summaryBtn').textContent='Summarize video with Shinobu · ask follow-ups'", null)
                if (transcript.isBlank()) {
                    Toast.makeText(this, "No readable YouTube captions were found for this video.", Toast.LENGTH_LONG).show()
                    return@runOnUiThread
                }
                val intent = Intent(this, ShinobuChatActivity::class.java)
                    .putExtra(ShinobuChatActivity.EXTRA_VIDEO_TRANSCRIPT, transcript.toString())
                    .putExtra(ShinobuChatActivity.EXTRA_VIDEO_TITLE, videoTitle.ifBlank { "Selected video" })
                resumeVideoAfterChat = true
                startActivity(intent)
            }
        }.apply { name = "StudyGuard-Video-Summary-Captions"; isDaemon = true; start() }
    }

    private fun recordVideoProgress(position: Float, state: Int) {
        if (!verifiedMode || position < 0f || position.isNaN()) return
        val now = System.currentTimeMillis()
        val focus = getSharedPreferences("focus", MODE_PRIVATE)
        val oldPosition = focus.getFloat("verified_video_last_position", -1f)
        val oldAt = focus.getLong("verified_video_last_at", 0L)
        if (state == 1 && oldPosition >= verifyFrom && oldPosition < verifyTo && position >= verifyFrom && position <= verifyTo && oldAt > 0L) {
            val mediaDelta = position - oldPosition
            val elapsed = ((now - oldAt).coerceAtLeast(0L) / 1000f)
            if (mediaDelta in 0.2f..(elapsed * 2.7f + 0.6f)) watchedSegmentSeconds += mediaDelta
        }
        lastVideoPosition = position
        lastVideoAt = now
        focus.edit().putFloat("verified_video_watched_seconds", watchedSegmentSeconds)
            .putLong("verified_video_last_at", now).putFloat("verified_video_last_position", position).apply()
        if (verifiedMode && focus.getBoolean("session_completion_pending", false) && !verificationUiOpen && watchedSegmentSeconds >= (verifyTo - verifyFrom) * 0.75f) beginVideoQuiz()
    }

    private fun showVideoCoverage() {
        if (verificationUiOpen) return
        verificationUiOpen = true
        val required = (verifyTo - verifyFrom) * 0.75f
        val screen = FrameLayout(this).apply { setBackgroundColor(0xFF10131B.toInt()) }
        val panel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(28, 28, 28, 28) }
        panel.addView(TextView(this).apply { text = "Finish your selected video segment"; setTextColor(0xFFB5F2D2.toInt()); textSize = 24f; gravity = Gravity.CENTER; setPadding(0, 0, 0, 18) })
        panel.addView(TextView(this).apply { text = "Watched ${watchedSegmentSeconds.toInt()} of ${required.toInt()} required seconds in the selected ${verifyFrom}s–${verifyTo}s range. Seek jumps do not count as watching."; setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER; setPadding(0, 0, 0, 20) })
        panel.addView(Button(this).apply { text = "Continue the selected segment"; isAllCaps = false; setOnClickListener { resumeVideoSegment() } }, FrameLayout.LayoutParams(-1, 54))
        panel.addView(videoSkipButton(), LinearLayout.LayoutParams(-1, 50).apply { topMargin = 12 })
        screen.addView(panel, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        replaceWithVerification(screen)
    }

    private fun resumeVideoSegment(at: Float = verifyFrom.toFloat()) {
        verificationUiOpen = false
        verificationLayer?.let(root::removeView); verificationLayer = null
        if (web.parent == null) root.addView(web, FrameLayout.LayoutParams(-1, -1))
        web.evaluateJavascript("if(player){player.seekTo(${at.coerceIn(verifyFrom.toFloat(), verifyTo.toFloat())},true);player.playVideo()}", null)
    }

    private fun replaceWithVerification(view: View) {
        verificationLayer?.let(root::removeView)
        if (web.parent != null) root.removeView(web)
        verificationLayer = view
        root.addView(view, FrameLayout.LayoutParams(-1, -1))
    }

    private fun beginVideoQuiz() {
        if (coverageCheckRunning || verificationUiOpen) return
        coverageCheckRunning = true; verificationUiOpen = true
        web.evaluateJavascript("if(player){player.pauseVideo()}", null)
        val loading = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setBackgroundColor(0xFF10131B.toInt())
            addView(TextView(this@StudyVideoActivity).apply { text = "Shinobu is preparing questions from captions in your selected timestamps…"; setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER; setPadding(28, 28, 28, 28) }) }
        replaceWithVerification(loading)
        Thread {
            captionLines = fetchCaptionLines(intent.getStringExtra(EXTRA_VIDEO_ID)!!).filter { it.end > verifyFrom && it.start < verifyTo }.toMutableList()
            videoQuestions = buildVideoQuestions(captionLines).toMutableList()
            runOnUiThread {
                coverageCheckRunning = false
                if (videoQuestions.size >= 3) { videoQuestionIndex = 0; videoCorrect = 0; startVideoQuizTimer(); showVideoQuestion() }
                else showVideoSummaryCheck()
            }
        }.apply { name = "StudyGuard-Video-Captions"; isDaemon = true; start() }
    }

    private fun fetchCaptionLines(videoId: String): List<Caption> {
        val urls = listOf(
            "https://www.youtube.com/api/timedtext?lang=en&v=$videoId&fmt=srv3",
            "https://www.youtube.com/api/timedtext?lang=en&v=$videoId&kind=asr&fmt=srv3"
        )
        for (address in urls) try {
            val connection = (URL(address).openConnection() as HttpURLConnection).apply { connectTimeout = 6000; readTimeout = 6000; instanceFollowRedirects = true }
            val body = connection.inputStream.bufferedReader().use { it.readText().take(1_000_000) }
            connection.disconnect()
            val parser = XmlPullParserFactory.newInstance().newPullParser()
            parser.setInput(java.io.StringReader(body))
            val found = mutableListOf<Caption>()
            var cueStart = 0f; var cueEnd = 0f; var inCue = false; val text = StringBuilder()
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG && parser.name in setOf("p", "text")) {
                    val rawStart = parser.getAttributeValue(null, "t") ?: parser.getAttributeValue(null, "start")
                    val rawDuration = parser.getAttributeValue(null, "d") ?: parser.getAttributeValue(null, "dur")
                    val raw = rawStart?.toFloatOrNull() ?: 0f
                    cueStart = if (parser.getAttributeValue(null, "t") != null) raw / 1000f else raw
                    cueEnd = cueStart + ((rawDuration?.toFloatOrNull() ?: 2000f) / 1000f)
                    text.setLength(0); inCue = true
                } else if (event == XmlPullParser.TEXT && inCue) text.append(parser.text).append(' ')
                else if (event == XmlPullParser.END_TAG && parser.name in setOf("p", "text") && inCue) {
                    @Suppress("DEPRECATION")
                    val line = android.text.Html.fromHtml(text.toString()).toString().replace(Regex("\\s+"), " ").trim()
                    if (line.split(Regex("\\s+")).size >= 4) found += Caption(cueStart, cueEnd, line)
                    inCue = false
                }
                event = parser.next()
            }
            if (found.isNotEmpty()) return found
        } catch (_: Exception) { }
        return emptyList()
    }

    private fun buildVideoQuestions(lines: List<Caption>): List<VideoQuestion> {
        val stop = setOf("about", "after", "also", "because", "before", "between", "could", "first", "from", "have", "into", "more", "most", "other", "should", "their", "there", "these", "those", "through", "under", "using", "which", "while", "would", "your", "this", "that", "they", "them", "then", "than", "when", "what", "with", "were", "will")
        val terms = lines.flatMap { Regex("[A-Za-z][A-Za-z-]{4,}").findAll(it.text).map { match -> match.value }.toList() }.filter { it.lowercase(Locale.ROOT) !in stop }.distinctBy { it.lowercase(Locale.ROOT) }
        if (terms.size < 4) return emptyList()
        val made = mutableListOf<VideoQuestion>(); val used = mutableSetOf<String>()
        for (line in lines.shuffled()) {
            if (made.size == 3) break
            val match = Regex("[A-Za-z][A-Za-z-]{4,}").findAll(line.text).firstOrNull { it.value.lowercase(Locale.ROOT) !in stop && it.value.lowercase(Locale.ROOT) !in used } ?: continue
            val answer = match.value; used += answer.lowercase(Locale.ROOT)
            val blank = line.text.replaceRange(match.range, "________")
            val options = (terms.filter { it.lowercase(Locale.ROOT) != answer.lowercase(Locale.ROOT) }.shuffled().take(3) + answer).shuffled()
            if (options.size == 4) made += VideoQuestion("Which word completes this caption at ${timeLabel(line.start)}?\n\n$blank", options, answer, line.text, line.start)
        }
        return made
    }

    private fun startVideoQuizTimer() {
        videoDeadline = System.currentTimeMillis() + 90_000L
        videoCountdown?.let { handler.removeCallbacks(it) }
        val task = object : Runnable {
            override fun run() {
                if (videoDeadline <= 0L || isFinishing) return
                if (System.currentTimeMillis() >= videoDeadline) { videoDeadline = 0L; showVideoReview(videoQuestions.getOrNull(videoQuestionIndex)); return }
                videoTimerView?.text = "${((videoDeadline - System.currentTimeMillis() + 999L) / 1000L)} seconds left · three questions"
                handler.postDelayed(this, 500L)
            }
        }
        videoCountdown = task; handler.post(task)
    }

    private fun showVideoQuestion() {
        val q = videoQuestions.getOrNull(videoQuestionIndex) ?: run { finishVideoVerification(videoCorrect == 3); return }
        val screen = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(22, 22, 22, 14); setBackgroundColor(0xFF10131B.toInt()) }
        screen.addView(TextView(this).apply { text = "SHINOBU · VIDEO CHECK · ${videoQuestionIndex + 1}/3"; setTextColor(0xFFB5F2D2.toInt()); textSize = 14f })
        videoTimerView = TextView(this).apply { text = "90 seconds · based on captions inside ${verifyFrom}s–${verifyTo}s"; setTextColor(0xFFBAC4D1.toInt()); textSize = 12f; setPadding(0, 6, 0, 12) }
        screen.addView(videoTimerView)
        screen.addView(TextView(this).apply { text = q.prompt; setTextColor(Color.WHITE); textSize = 17f; setPadding(0, 0, 0, 12) })
        var choice: String? = null
        val choices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        q.options.forEach { option -> choices.addView(Button(this).apply { text = option; isAllCaps = false; setOnClickListener { choice = option; for (i in 0 until choices.childCount) choices.getChildAt(i).alpha = if ((choices.getChildAt(i) as Button).text == option) 1f else 0.65f } }, LinearLayout.LayoutParams(-1, 44).apply { bottomMargin = 4 }) }
        screen.addView(choices)
        val timer = TextView(this).apply { text = "90 seconds left · three questions"; setTextColor(0xFFBAC4D1.toInt()); textSize = 12f; setPadding(0, 4, 0, 6) }
        screen.addView(timer)
        screen.addView(Button(this).apply { text = "Check answer"; isAllCaps = false; setOnClickListener {
            if (choice == null) Toast.makeText(this@StudyVideoActivity, "Choose an answer.", Toast.LENGTH_SHORT).show()
            else if (choice.equals(q.answer, true)) { videoCorrect++; videoQuestionIndex++; if (videoQuestionIndex == 3) finishVideoVerification(true) else showVideoQuestion() }
            else showVideoReview(q)
        } }, LinearLayout.LayoutParams(-1, 48))
        screen.addView(videoSkipButton(), LinearLayout.LayoutParams(-1, 42))
        replaceWithVerification(screen)
    }

    private fun showVideoReview(question: VideoQuestion?) {
        videoDeadline = 0L; videoCountdown?.let { handler.removeCallbacks(it) }; videoCountdown = null
        val screen = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding(24, 24, 24, 24); setBackgroundColor(0xFF10131B.toInt()) }
        screen.addView(TextView(this).apply { text = "Replay the source, then try again"; setTextColor(0xFFB5F2D2.toInt()); textSize = 21f; gravity = Gravity.CENTER })
        screen.addView(TextView(this).apply { text = "Exact caption at ${timeLabel(question?.start ?: verifyFrom.toFloat())}:\n\n${question?.source ?: "Review the selected timestamps in the video."}"; setTextColor(Color.WHITE); textSize = 16f; gravity = Gravity.CENTER; setPadding(0, 14, 0, 16) })
        screen.addView(Button(this).apply { text = "Replay this range for five minutes"; isAllCaps = false; setOnClickListener {
            resumeVideoSegment(question?.start ?: verifyFrom.toFloat())
            handler.postDelayed({ if (!isFinishing && verifiedMode) beginVideoQuiz() }, 5 * 60_000L)
        } }, LinearLayout.LayoutParams(-1, 50))
        screen.addView(videoSkipButton(), LinearLayout.LayoutParams(-1, 46).apply { topMargin = 8 })
        replaceWithVerification(screen)
    }

    private fun showVideoSummaryCheck() {
        videoDeadline = 0L; videoCountdown?.let { handler.removeCallbacks(it) }; videoCountdown = null
        val screen = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL; setPadding(22, 24, 22, 20); setBackgroundColor(0xFF10131B.toInt()) }
        screen.addView(TextView(this).apply { text = "One-line video recall check"; setTextColor(0xFFB5F2D2.toInt()); textSize = 22f })
        screen.addView(TextView(this).apply { text = "Captions were unavailable or too short for grounded questions in this timestamp range. Write one sentence about what you learned from the segment."; setTextColor(Color.WHITE); textSize = 15f; setPadding(0, 12, 0, 12) })
        val summary = EditText(this).apply { hint = "One-line summary"; setSingleLine(true); filters = arrayOf(android.text.InputFilter.LengthFilter(200)) }
        screen.addView(summary, LinearLayout.LayoutParams(-1, 54))
        screen.addView(Button(this).apply { text = "Confirm recall"; isAllCaps = false; setOnClickListener {
            if (summary.text.toString().trim().split(Regex("\\s+")).size < 6) Toast.makeText(this@StudyVideoActivity, "Add one specific sentence from memory.", Toast.LENGTH_SHORT).show()
            else finishVideoVerification(true, summaryCheck = true)
        } }, LinearLayout.LayoutParams(-1, 50).apply { topMargin = 10 })
        screen.addView(videoSkipButton(), LinearLayout.LayoutParams(-1, 46).apply { topMargin = 8 })
        replaceWithVerification(screen)
    }

    private fun videoSkipButton() = Button(this).apply {
        val study = getSharedPreferences("study", MODE_PRIVATE)
        val today = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date())
        val available = study.getString("verification_skip_day", "") != today
        text = if (available) "Skip today · mark unverified (1/day)" else "Skip used today · unverified"
        isAllCaps = false; isEnabled = available
        setOnClickListener { study.edit().putString("verification_skip_day", today).apply(); finishVideoVerification(false, skipped = true) }
    }

    private fun finishVideoVerification(passed: Boolean, skipped: Boolean = false, summaryCheck: Boolean = false) {
        videoDeadline = 0L; videoCountdown?.let { handler.removeCallbacks(it) }; videoCountdown = null
        val result = Intent()
        if (passed) result.putExtra(PdfStudyActivity.EXTRA_VERIFIED_SESSION, true).putExtra("summary_check", summaryCheck)
            .putExtra(PdfStudyActivity.EXTRA_NAME, "Verified study video segment")
            .putExtra(PdfStudyActivity.EXTRA_MINUTES, getSharedPreferences("focus", MODE_PRIVATE).getInt("completed_session_minutes", 0))
        if (skipped) result.putExtra(PdfStudyActivity.EXTRA_UNVERIFIED, true)
        setResult(RESULT_OK, result); finish()
    }

    private fun timeLabel(seconds: Float): String = "%d:%02d".format(Locale.US, seconds.toInt() / 60, seconds.toInt() % 60)

    override fun onResume() {
        super.onResume()
        getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("study_screen_active", true).apply()
        if (resumeVideoAfterChat) {
            resumeVideoAfterChat = false
            if (!verificationUiOpen) web.postDelayed({ if (!isFinishing) web.evaluateJavascript("if(player&&!ending){player.playVideo()}", null) }, 250)
        }
    }

    override fun onPause() {
        if (verifiedMode) web.evaluateJavascript("if(player){player.pauseVideo()}", null)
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
        @JavascriptInterface fun reportVideoProgress(position: Float, state: Int) = runOnUiThread { recordVideoProgress(position, state) }
        @JavascriptInterface fun openVideoShinobu(title: String?) = runOnUiThread { openVideoShinobuChat(title.orEmpty().take(160)) }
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
        verificationWatcher?.let { handler.removeCallbacks(it) }; verificationWatcher = null
        videoCountdown?.let { handler.removeCallbacks(it) }; videoCountdown = null
        getSharedPreferences("focus", MODE_PRIVATE).edit().putBoolean("study_screen_active", false).apply()
        zoroOverlay?.let(root::removeView)
        zoroOverlay = null
        web.apply { stopLoading(); loadUrl("about:blank"); removeAllViews(); destroy() }
        speech?.stop()
        speech?.shutdown()
        super.onDestroy()
    }
}
