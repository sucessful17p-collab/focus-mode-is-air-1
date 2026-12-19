package com.studyguard.focus

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.InputFilter
import android.view.Gravity
import android.widget.*
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.ceil

class ReminderStudioActivity : Activity() {
    private val labels = listOf("Kanao · YouTube Shorts", "Shinobu · YouTube videos", "Zoro · End reminder", "Luffy · Lock reminder", "Other apps · Strict mode")
    private val names = listOf("Kanao", "Shinobu", "Zoro", "Luffy", "Study guide")
    private val presets = mapOf("kanao" to "kanao_shorts.mp4", "shinobu" to "shinobu_video.mp4", "zoro" to "zoro_distraction.mp4", "other_app" to "other_app_reminder.mp4")
    private lateinit var slotPicker: Spinner
    private lateinit var name: EditText
    private lateinit var message: EditText
    private lateinit var speak: CheckBox
    private lateinit var status: TextView
    private lateinit var generate: Button
    private lateinit var motion: Spinner
    private lateinit var accent: Spinner
    private val accents = listOf(0xFFB5F2D2.toInt(), 0xFFCEB3FF.toInt(), 0xFFFFAFD4.toInt(), 0xFFFFD28A.toInt())
    private val durations = listOf(4, 6, 8, 10, 14, 20)
    private var tts: TextToSpeech? = null
    @Volatile private var ttsReady = false
    private var photo: Uri? = null
    private var loadedSlot = -1
    private val cancelled = AtomicBoolean(false)
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun slot() = PersonalReminders.slots[slotPicker.selectedItemPosition.coerceIn(0, 4)]

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tts = TextToSpeech(this) { status -> ttsReady = status == TextToSpeech.SUCCESS }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(20), dp(18), dp(24)); setBackgroundColor(0xFF10131B.toInt()) }
        fun label(value: String) = TextView(this).apply { text = value; setTextColor(0xFFB5F2D2.toInt()); textSize = 15f; setPadding(0, dp(10), 0, dp(5)) }
        fun button(value: String, action: () -> Unit) = Button(this).apply { text = value; isAllCaps = false; setOnClickListener { action() } }
        body.addView(label("PERSONAL REMINDER STUDIO"))
        body.addView(TextView(this).apply { text = "Create a short portrait MP4 from a character frame or your own image. Videos are generated and saved on this phone."; setTextColor(-1); textSize = 16f })
        body.addView(label("When should this reminder play?"))
        slotPicker = Spinner(this).apply { adapter = ArrayAdapter(this@ReminderStudioActivity, android.R.layout.simple_spinner_dropdown_item, labels) }
        body.addView(slotPicker)
        body.addView(label("Character name"))
        name = EditText(this).apply { setTextColor(-1); filters = arrayOf(InputFilter.LengthFilter(24)); setSingleLine() }; body.addView(name)
        body.addView(label("Personal message"))
        message = EditText(this).apply { setTextColor(-1); minLines = 3; filters = arrayOf(InputFilter.LengthFilter(140)); gravity = Gravity.TOP }; body.addView(message)
        body.addView(button("Draft a message with my Ollama") { draftMessage() })
        body.addView(button("Choose my character image") {
            try { startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*" }, 5901) }
            catch (_: Exception) { status.text = "No image picker is available." }
        })
        body.addView(button("Use bundled character frame") { photo = null; status.text = "Using the bundled frame for this reminder, if available." })
        speak = CheckBox(this).apply { text = "Embed spoken message in the video"; setTextColor(-1) }; body.addView(speak)
        body.addView(TextView(this).apply { text = "Your Android speech engine may use a network connection. If embedding fails, playback will try speaking aloud."; setTextColor(0xFFBAC4D1.toInt()) })
        body.addView(label("Clip length"))
        val length = Spinner(this).apply { adapter = ArrayAdapter(this@ReminderStudioActivity, android.R.layout.simple_spinner_dropdown_item, durations.map { "$it seconds" }); setSelection(1) }
        body.addView(length)
        body.addView(label("Camera motion"))
        motion = Spinner(this).apply { adapter = ArrayAdapter(this@ReminderStudioActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Gentle", "Smooth", "Dynamic")); setSelection(1) }; body.addView(motion)
        body.addView(label("Caption accent"))
        accent = Spinner(this).apply { adapter = ArrayAdapter(this@ReminderStudioActivity, android.R.layout.simple_spinner_dropdown_item, listOf("Mint", "Lavender", "Rose", "Amber")) }; body.addView(accent)
        status = TextView(this).apply { setTextColor(0xFFBAC4D1.toInt()); textSize = 14f; setPadding(0, dp(10), 0, dp(10)) }
        generate = button("Generate preview") { generateClip(durations[length.selectedItemPosition]) }
        body.addView(generate)
        body.addView(button("Restore original reminder") {
            val key = slot()
            AlertDialog.Builder(this).setMessage("Remove the generated video for this trigger?").setNegativeButton("Cancel", null)
                .setPositiveButton("Restore") { _, _ -> PersonalReminders.reset(this, key); loadSlot(slotPicker.selectedItemPosition); status.text = "Original reminder restored." }.show()
        })
        body.addView(status)
        val scroll = ScrollView(this); scroll.addView(body); setContentView(scroll)
        slotPicker.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: android.view.View?, position: Int, id: Long) { if (position != loadedSlot) loadSlot(position) }
            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) {}
        }
        loadSlot(0)
    }

    private fun loadSlot(index: Int) {
        loadedSlot = index
        val saved = PersonalReminders.settings(this, PersonalReminders.slots[index])
        name.setText(saved.optString("name", names[index]))
        message.setText(saved.optString("message", listOf("You play to win. Return to your study goal.", "Stay with the lesson. You can do this.", "Your focus is your strength. Keep studying.", "Come back and study. You've got this.", "Return to your study session.")[index]))
        speak.isChecked = saved.optBoolean("speak", false) || saved.optBoolean("embedded_audio", false)
        motion.setSelection(saved.optInt("motion", 1).coerceIn(0, 2))
        accent.setSelection(saved.optInt("accent", 0).coerceIn(accents.indices))
        photo = null
        status.text = if (PersonalReminders.file(this, slot()) != null) "A generated reminder is active for this trigger." else "Original reminder is active."
    }

    @Deprecated("Legacy activity result")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 5901 && resultCode == RESULT_OK && data?.data != null) {
            photo = data.data
            status.text = "Image selected. It stays on this phone."
        }
    }

    private fun loadImage(uri: Uri?, key: String): Bitmap {
        if (uri != null) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            require(bounds.outWidth > 0 && bounds.outHeight > 0) { "Cannot read this image." }
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2
            return contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample }) }
                ?: error("Cannot decode this image.")
        }
        val asset = presets[key] ?: error("Choose an image for Luffy first.")
        val temp = File.createTempFile("character-frame", ".mp4", cacheDir)
        try {
            assets.open(asset).use { input -> temp.outputStream().use { input.copyTo(it) } }
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(temp.absolutePath)
                return retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: error("Could not read the bundled frame.")
            } finally { retriever.release() }
        } finally { temp.delete() }
    }

    private fun generateClip(seconds: Int) {
        val key = slot(); val title = name.text.toString().trim(); val quote = message.text.toString().trim()
        val imageUri = photo; val voice = speak.isChecked
        val motionStyle = motion.selectedItemPosition; val accentStyle = accent.selectedItemPosition
        if (title.isBlank() || quote.isBlank()) { status.text = "Enter a character name and message."; return }
        if (imageUri == null && key !in presets) { status.text = "Choose a character image first."; return }
        generate.isEnabled = false; cancelled.set(false); status.text = "Generating video…"
        val output = File.createTempFile("personal-reminder", ".mp4", filesDir)
        Thread {
            val wav = File.createTempFile("reminder-voice", ".wav", cacheDir)
            val mux = File.createTempFile("reminder-mux", ".mp4", filesDir)
            try {
                var audioReady = false
                var embedded = false
                var actualSeconds = seconds
                if (voice) {
                    try {
                        runOnUiThread { if (!isFinishing && !isDestroyed) status.text = "Preparing spoken message…" }
                        synthesize(quote, wav)
                        val duration = ReminderAudio.durationSeconds(wav)
                        require(duration <= 19.3) { "Spoken message exceeds 20 seconds." }
                        actualSeconds = maxOf(seconds, ceil(duration + .7).toInt())
                        audioReady = true
                    } catch (_: Exception) { check(!cancelled.get()) { "Generation cancelled." } }
                }
                val image = loadImage(imageUri, key)
                try {
                    ReminderVideoEncoder.generate(image, title, quote, actualSeconds, motionStyle, accents[accentStyle], output, cancelled) { p ->
                        if (p % 10 == 0) runOnUiThread { if (!isFinishing && !isDestroyed) status.text = "Generating video… $p%" }
                    }
                } finally { image.recycle() }
                if (audioReady) {
                    try {
                        ReminderAudio.combine(output, wav, mux, cancelled)
                        check(mux.renameTo(output)) { "Could not save the audio track." }
                        embedded = true
                    } catch (_: Exception) { check(!cancelled.get()) { "Generation cancelled." } }
                }
                val hasAudio = embedded
                runOnUiThread {
                    if (isFinishing || isDestroyed) { output.delete(); return@runOnUiThread }
                    generate.isEnabled = true
                    status.text = if (voice && !hasAudio) "Preview ready. Voice will be attempted during playback." else "Preview ready."
                    preview(output, key, title, quote, voice, hasAudio, motionStyle, accentStyle)
                }
            } catch (error: Exception) {
                output.delete()
                runOnUiThread {
                    if (!isFinishing && !isDestroyed) { generate.isEnabled = true; status.text = "Could not generate: ${error.message ?: "encoder error"}" }
                }
            } finally { wav.delete(); mux.delete() }
        }.apply { name = "StudyGuard-Reminder-Encoder"; isDaemon = true; start() }
    }

    private fun synthesize(text: String, destination: File) {
        val engine = tts ?: error("Speech engine unavailable.")
        check(ttsReady) { "Speech engine is not ready." }
        val done = CountDownLatch(1)
        val failed = AtomicBoolean(false)
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { done.countDown() }
            @Deprecated("Legacy speech callback")
            override fun onError(id: String?) { failed.set(true); done.countDown() }
        })
        check(engine.synthesizeToFile(text, Bundle(), destination, "studyguard-reminder") == TextToSpeech.SUCCESS) { "Speech synthesis failed." }
        check(done.await(45, TimeUnit.SECONDS) && !failed.get() && destination.length() > 44) { "Speech synthesis failed." }
    }

    private fun draftMessage() {
        val prefs = getSharedPreferences("companion", MODE_PRIVATE)
        if (!prefs.getBoolean("ollama_enabled", false)) {
            status.text = "Enable Ollama in Shinobu study guide settings first."
            return
        }
        val base = prefs.getString("ollama_base_url", "").orEmpty()
        val model = prefs.getString("ollama_model", "").orEmpty()
        val key = slot(); val character = name.text.toString().trim(); val original = message.text.toString()
        AlertDialog.Builder(this).setTitle("Draft with Ollama?")
            .setMessage("The character name and current message will be sent to your configured Ollama laptop at $base.")
            .setNegativeButton("Cancel", null).setPositiveButton("Send") { _, _ ->
                status.text = "Waiting for Ollama…"
                Thread {
                    try {
                        val draft = OllamaLocal.chat(base, model,
                            "Write one short original study reminder in the requested character's tone. Return only the message, at most 140 characters. Avoid insults.",
                            "Character: $character. Use this goal or draft: $original")
                            .lineSequence().firstOrNull().orEmpty().trim().trim('"').take(140)
                        require(draft.isNotBlank()) { "Ollama returned an empty message." }
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed && slot() == key && message.text.toString() == original) {
                                message.setText(draft); status.text = "Draft ready. Edit it before generating."
                            }
                        }
                    } catch (e: Exception) { runOnUiThread { if (!isFinishing && !isDestroyed) status.text = "Ollama could not draft: ${e.message ?: "connection failed"}" } }
                }.apply { name = "StudyGuard-Reminder-Draft"; isDaemon = true; start() }
            }.show()
    }

    private fun preview(output: File, key: String, title: String, quote: String, voice: Boolean, embedded: Boolean, motionStyle: Int, accentStyle: Int) {
        val video = VideoView(this)
        val dialog = AlertDialog.Builder(this).setTitle("Preview reminder").setView(video)
            .setNegativeButton("Discard") { _, _ -> video.stopPlayback(); output.delete() }
            .setPositiveButton("Use this video") { _, _ ->
                video.stopPlayback()
                try { PersonalReminders.save(this, key, output, title, quote, voice && !embedded, embedded, motionStyle, accentStyle); status.text = "Personal reminder saved for this trigger." }
                catch (e: Exception) { output.delete(); status.text = e.message ?: "Could not save video." }
            }.create()
        dialog.setOnCancelListener { video.stopPlayback(); output.delete() }
        dialog.show()
        video.setVideoURI(Uri.fromFile(output)); video.setOnPreparedListener { it.isLooping = true; video.start() }
    }
    override fun onDestroy() { cancelled.set(true); tts?.stop(); tts?.shutdown(); super.onDestroy() }
}
