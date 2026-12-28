package com.studyguard.focus

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.speech.RecognizerIntent
import android.view.Gravity
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import kotlin.math.pow

/** A student-controlled JEE mistake review. Media is sent only after an explicit confirmation. */
class JeeDiagnosisActivity : Activity() {
    companion object {
        private const val REQUEST_VOICE = 6101
        private const val REQUEST_VIDEO = 6102
        private const val REQUEST_SCAN_IMAGE = 6103
        private const val REQUEST_SCAN_CAMERA = 6104
    }
    private lateinit var question: EditText
    private lateinit var options: List<EditText>
    private lateinit var answer: EditText
    private lateinit var solution: EditText
    private lateinit var approach: EditText
    private lateinit var topic: EditText
    private lateinit var confidenceGroup: RadioGroup
    private lateinit var answerChoiceGroup: RadioGroup
    private lateinit var profile: TextView
    private lateinit var graph: TextView
    private lateinit var status: TextView
    private var videoUri: Uri? = null
    private var selectedOption = ""
    private var confidence = 0
    private var scanCameraUri: Uri? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(22), dp(20), dp(24)); setBackgroundColor(0xFF10131B.toInt()) }
        content.addView(TextView(this).apply { text = "JEE · OPTION MISTAKE DECODER"; setTextColor(0xFFB5F2D2.toInt()); textSize = 14f })
        content.addView(TextView(this).apply { text = "Add the question, choices, and worked steps. Explain your approach and rate your confidence before checking; Shinobu will point to the earliest likely slip."; setTextColor(-1); textSize = 16f; setPadding(0, dp(10), 0, dp(16)) })
        profile = TextView(this).apply { setTextColor(0xFFB5F2D2.toInt()); textSize = 13f; setPadding(dp(10), dp(10), dp(10), dp(10)); setBackgroundColor(0xFF191E29.toInt()); text = profileSummary() }
        content.addView(profile)
        graph = TextView(this).apply { setTextColor(0xFFBAC4D1.toInt()); textSize = 12f; setPadding(dp(10), dp(8), dp(10), dp(8)); text = fingerprintSummary() }
        content.addView(graph)
        content.addView(button("Study a due mistake") { loadDueReview() }, lp())
        content.addView(button("Queue a verified focus session for this topic") { queueTopicFocus() }, lp())
        content.addView(button("Reset my local learning profile") { confirmResetProfile() }, lp())
        content.addView(button("Load the 5 m incline example") { loadExample() }, lp())
        content.addView(button("Scan a question · camera or photo") { chooseScanSource() }, lp())
        content.addView(button("Ask Shinobu to explain scanned question") { explainScannedQuestion() }, lp())
        topic = field("Topic label · e.g. Mechanics / Work-energy", multiline = false).apply { setText("Mechanics / Work-energy") }
        content.addView(topic)
        question = field("Question and given values", multiline = true); content.addView(question)
        options = (0..3).map { field("Option ${'A' + it} · value / expression", multiline = false) }
        options.forEach { content.addView(it) }
        content.addView(TextView(this).apply { text = "Tap the answer you chose"; setTextColor(0xFFB5F2D2.toInt()); setPadding(0, dp(8), 0, 0) })
        answerChoiceGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        ('A'..'D').forEach { letter -> answerChoiceGroup.addView(RadioButton(this).apply { text = letter.toString(); setTextColor(-1); setOnClickListener { selectedOption = letter.toString() } }) }
        content.addView(answerChoiceGroup)
        answer = field("Correct option (A, B, C, or D)", multiline = false); content.addView(answer)
        content.addView(TextView(this).apply { text = "How confident are you in your chosen answer? Choose before checking."; setTextColor(0xFFB5F2D2.toInt()); textSize = 13f; setPadding(0, dp(8), 0, 0) })
        confidenceGroup = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        (1..5).forEach { score -> confidenceGroup.addView(RadioButton(this).apply { text = score.toString(); setTextColor(-1); setOnClickListener { confidence = score } }) }
        content.addView(confidenceGroup)
        solution = field("Worked solution · one step per line", multiline = true); content.addView(solution)
        content.addView(TextView(this).apply { text = "Your approach (type it, dictate it, or attach a short video)"; setTextColor(0xFFB5F2D2.toInt()); textSize = 14f; setPadding(0, dp(12), 0, dp(6)) })
        approach = field("Write each step you tried", multiline = true); content.addView(approach)
        content.addView(button("Dictate my approach") { dictate() }, lp())
        content.addView(button("Choose an explanation video") { chooseVideo() }, lp())
        status = TextView(this).apply { setTextColor(0xFFBAC4D1.toInt()); textSize = 13f; setPadding(0, dp(8), 0, dp(10)) }; content.addView(status)
        content.addView(TextView(this).apply { text = fingerprintSummary(); setTextColor(0xFFB5F2D2.toInt()); textSize = 13f; setPadding(0, dp(8), 0, dp(8)) })
        content.addView(button("Check my selected option") { diagnose() }, lp())
        content.addView(button("Analyze explanation video with my AI backend") { confirmVideoAnalysis() }, lp())
        content.addView(TextView(this).apply { text = "Your topic mastery, confidence, and mistake history are stored on this phone. Voice dictation uses the installed speech recognizer (offline is requested, subject to Android support). AI-only diagnoses are likely, never symbolic proof. A selected video is sent only after you review the HTTPS destination and confirm."; setTextColor(0xFF9AA4B5.toInt()); textSize = 12f; setPadding(0, dp(14), 0, 0) })
        val scroll = ScrollView(this); scroll.addView(content); setContentView(scroll)
    }

    private fun field(hintText: String, multiline: Boolean): EditText = EditText(this).apply {
        hint = hintText; setTextColor(-1); setHintTextColor(0xFF9AA4B5.toInt()); textSize = 15f
        minLines = if (multiline) 3 else 1; maxLines = if (multiline) 6 else 1
        inputType = if (multiline) android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            else android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        setPadding(dp(12), dp(8), dp(12), dp(8)); setBackgroundColor(0xFF191E29.toInt())
    }

    private fun lp() = LinearLayout.LayoutParams(-1, dp(50)).apply { topMargin = dp(7) }
    private fun button(label: String, action: () -> Unit) = Button(this).apply { text = label; isAllCaps = false; setOnClickListener { action() } }
    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun loadExample() {
        question.setText("A block drops 5 m down a smooth incline. Take g = 10 m/s². Find its speed at the bottom.")
        options[0].setText("5 m/s"); options[1].setText("7.07 m/s"); options[2].setText("10 m/s"); options[3].setText("14.14 m/s")
        answer.setText("C")
        solution.setText("mgh = ½mv²\nv = √(2gh) = √(2 × 10 × 5) = 10 m/s")
        approach.setText("")
        topic.setText("Mechanics / Work-energy")
        selectedOption = ""; answerChoiceGroup.clearCheck(); confidence = 0; confidenceGroup.clearCheck()
        status.text = "Example loaded. Tap B, explain your steps, then check the option."
    }

    private fun queueTopicFocus() {
        val label = topic.text.toString().trim().take(80)
        if (label.isBlank()) { status.text = "Add a topic first."; return }
        startActivity(Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_JEE_FOCUS_TOPIC, label)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        finish()
    }

    private fun dictate() {
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault())
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Say the steps you used to choose your answer")
            putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
        }
        try { startActivityForResult(intent, REQUEST_VOICE) }
        catch (_: Exception) { Toast.makeText(this, "No speech recognition service is available on this phone.", Toast.LENGTH_LONG).show() }
    }

    private fun chooseVideo() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "video/*" }
        startActivityForResult(intent, REQUEST_VIDEO)
    }

    private fun chooseScanSource() {
        AlertDialog.Builder(this).setTitle("Scan a study question")
            .setItems(arrayOf("Take a photo", "Choose a photo")) { _, choice ->
                if (choice == 0) captureQuestionPhoto() else chooseQuestionPhoto()
            }.show()
    }

    private fun chooseQuestionPhoto() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply { addCategory(Intent.CATEGORY_OPENABLE); type = "image/*" }
        try { startActivityForResult(intent, REQUEST_SCAN_IMAGE) }
        catch (_: Exception) { status.text = "No photo picker is available on this phone." }
    }

    private fun captureQuestionPhoto() {
        val intent = Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE)
        if (intent.resolveActivity(packageManager) == null) { status.text = "No camera app is available."; return }
        try { startActivityForResult(intent, REQUEST_SCAN_CAMERA) }
        catch (_: Exception) { status.text = "Could not open the camera." }
    }

    private fun recognizeQuestion(uri: Uri? = null, bitmap: Bitmap? = null) {
        status.text = "Reading the question on this phone…"
        try {
            val image = if (bitmap != null) InputImage.fromBitmap(bitmap, 0) else InputImage.fromFilePath(this, uri ?: error("No scan image was received."))
            TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).process(image)
                .addOnSuccessListener { result ->
                    val text = result.text.trim()
                    if (text.length < 8) { status.text = "I couldn’t read enough text. Retake the photo with clear, bright focus."; return@addOnSuccessListener }
                    showRecognizedQuestion(text)
                }
                .addOnFailureListener { error -> status.text = "Scan failed: ${error.message ?: "could not read the image"}. Try another photo." }
        } catch (error: Exception) { status.text = "Could not open that image: ${error.message ?: "unsupported image"}." }
    }

    private fun showRecognizedQuestion(text: String) {
        val lines = text.lines().map { it.trim() }.filter { it.isNotBlank() }
        val optionRegex = Regex("^\\(?([A-D])\\)?[.)]\\s*(.+)$", RegexOption.IGNORE_CASE)
        val parsed = lines.mapNotNull { line -> optionRegex.find(line)?.let { it.groupValues[1].uppercase(Locale.ROOT) to it.groupValues[2] } }.toMap()
        val questionText = lines.filterNot { optionRegex.containsMatchIn(it) }.joinToString("\n")
        AlertDialog.Builder(this).setTitle("Review scanned text")
            .setMessage("Check OCR before using it. The scan stays on this phone until you choose to ask your configured AI.\n\n${text.take(1800)}")
            .setNegativeButton("Retake", null)
            .setPositiveButton("Use text") { _, _ ->
                question.setText(questionText.ifBlank { text })
                parsed.forEach { (label, value) -> options[label[0] - 'A'].setText(value) }
                status.text = if (parsed.isEmpty()) "Question text filled. Add or check choices, then use the decoder or ask Shinobu." else "Question and ${parsed.size} detected choice(s) filled. Check the OCR, then ask Shinobu or decode your answer."
            }.show()
    }

    private fun explainScannedQuestion() {
        val prompt = question.text.toString().trim()
        if (prompt.isBlank()) { status.text = "Scan a question or enter its text first."; return }
        val prefs = getSharedPreferences("companion", MODE_PRIVATE)
        val useOllama = prefs.getBoolean("ollama_enabled", false)
        val endpoint = prefs.getString("endpoint", "").orEmpty()
        if (!useOllama && !endpoint.startsWith("https://", true)) {
            status.text = "Enable your laptop Ollama or save an HTTPS AI backend in Shinobu settings first."; return
        }
        val destination = if (useOllama) "your configured Ollama laptop" else Uri.parse(endpoint).host ?: "your configured HTTPS backend"
        AlertDialog.Builder(this).setTitle("Ask Shinobu about this scan?")
            .setMessage("The recognized question text will be sent to $destination for an explanation. The photo itself stays on this phone.")
            .setNegativeButton("Cancel", null).setPositiveButton("Ask Shinobu") { _, _ ->
                status.text = "Shinobu is explaining the scanned question…"
                Thread {
                    try {
                        val system = "You are Shinobu, a concise and careful study tutor. Explain the question and a clear solving method step by step. If OCR text is incomplete or ambiguous, state what is unclear and do not invent missing values. Do not assume an answer key."
                        var lastUiUpdate = 0L
                        val reply = if (useOllama) {
                            OllamaLocal.chatStream(
                                prefs.getString("ollama_base_url", "").orEmpty(),
                                prefs.getString("ollama_model", "").orEmpty(),
                                system,
                                prompt,
                                numPredict = 500,
                                temperature = 0.2f
                            ) { partial ->
                                val now = System.currentTimeMillis()
                                if (now - lastUiUpdate >= 80L) {
                                    lastUiUpdate = now
                                    runOnUiThread { status.text = "SHINOBU · SCAN EXPLANATION\n\n$partial" }
                                }
                            }
                        } else {
                            val body = JSONObject().put("message", prompt).put("context", JSONObject().put("task", system).put("source", "student-confirmed on-device OCR scan"))
                            val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                                requestMethod = "POST"; connectTimeout = 12_000; readTimeout = 90_000; doOutput = true; instanceFollowRedirects = false
                                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                            }
                            try {
                                connection.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                                val code = connection.responseCode
                                if (code !in 200..299) error("AI backend returned HTTP $code.")
                                JSONObject(connection.inputStream.bufferedReader().use { it.readText().take(30_000) }).optString("reply").ifBlank { error("The AI backend returned no explanation.") }
                            } finally { connection.disconnect() }
                        }
                        runOnUiThread { status.text = "SHINOBU · SCAN EXPLANATION\n\n$reply" }
                    } catch (error: Exception) { runOnUiThread { status.text = "Could not explain this scan: ${error.message ?: "connection failed"}" } }
                }.apply { name = "JEE-scan-explanation"; isDaemon = true; start() }
            }.show()
    }

    @Deprecated("Android activity result compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != RESULT_OK || data == null) return
        if (requestCode == REQUEST_VOICE) {
            val words = data.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
            if (words.isNotBlank()) approach.append(if (approach.text.isNullOrBlank()) words else "\n$words")
        } else if (requestCode == REQUEST_VIDEO) {
            videoUri = data.data
            try { videoUri?.let { contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } } catch (_: SecurityException) { }
            status.text = if (videoUri != null) "Video selected. It stays on this phone unless you confirm analysis below." else "No video selected."
        } else if (requestCode == REQUEST_SCAN_IMAGE) {
            val uri = data.data ?: return
            try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (_: SecurityException) { }
            recognizeQuestion(uri = uri)
        } else if (requestCode == REQUEST_SCAN_CAMERA) {
            val bitmap = data.extras?.get("data") as? Bitmap
            if (bitmap == null) status.text = "Camera did not return a photo. Choose an existing photo instead." else recognizeQuestion(bitmap = bitmap)
        }
    }

    private fun diagnose() {
        val q = question.text.toString().trim()
        val key = answer.text.toString().trim().uppercase(Locale.ROOT)
        val choices = options.map { it.text.toString().trim() }
        if (q.isBlank() || key !in listOf("A", "B", "C", "D") || choices.any { it.isBlank() }) {
            status.text = "Enter the question, all four options, and the correct option first."; return
        }
        val topicName = topic.text.toString().trim().take(80)
        if (topicName.isBlank()) { status.text = "Add a topic label so the personal mastery map can track it."; return }
        if (confidence !in 1..5) { status.text = "Rate your confidence before checking the answer."; return }
        if (solution.text.toString().isBlank()) { status.text = "Add the worked solution steps first."; return }
        val picked = selectedOption.takeIf { it in listOf("A", "B", "C", "D") } ?: run {
            status.text = "Tap the option you chose (A–D) first."; return
        }
        if (approach.text.toString().isBlank()) { status.text = "Explain the steps you used first (type them or use voice dictation) so the app can review your reasoning."; return }
        if (picked.equals(key, true)) {
            recordAttempt(topicName, correct = true, confidence = confidence)
            scheduleReview(topicName, q, choices, key, solution.text.toString(), confidence, isWrong = false)
            refreshLearningViews()
            val nextReview = if (confidence >= 4) "Review scheduled in 7 days" else if (confidence == 3) "Review scheduled in 3 days" else "Review scheduled tomorrow"
            status.text = "Correct. Confidence: $confidence/5. $nextReview.\n\n${profile.text}\n\n${graph.text}"
            return
        }
        recordAttempt(topicName, correct = false, confidence = confidence)
        scheduleReview(topicName, q, choices, key, solution.text.toString(), confidence, isWrong = true)
        refreshLearningViews()
        val selectedIndex = picked[0].uppercaseChar() - 'A'
        val correctIndex = key[0] - 'A'
        val deterministic = decodeDroppedHalf(q, choices[selectedIndex], choices[correctIndex])
        if (deterministic != null) {
            recordSlip("dropped_1_2", true, topicName, picked, q, confidence)
            refreshLearningViews()
            status.text = "VERIFIED · exact option match: dropped ½ in kinetic energy.\n\nYour selected value matches v = √(gh), from mgh = mv². The correct energy line is mgh = ½mv², so v = √(2gh).\n\nYour approach: ${approach.text}\n\n${profile.text}\n\n${graph.text}"
            return
        }
        recordSlip("unmapped_option", false, topicName, picked, q, confidence)
        refreshLearningViews()
        val endpoint = getSharedPreferences("companion", MODE_PRIVATE).getString("endpoint", "").orEmpty()
        if (endpoint.startsWith("https://")) {
            status.text = "No exact local slip match. Asking your configured backend for a likely diagnosis…\n\n${profile.text}"
            requestAi(endpoint, makePayload(q, choices, key, picked, approach.text.toString(), solution.text.toString(), topicName, confidence, null))
        } else status.text = "No verified slip match. Your attempt is saved to the local mastery map and review queue. Configure your HTTPS backend for a likely step-by-step diagnosis.\n\n${profile.text}\n\n${graph.text}"
    }

    private fun decodeDroppedHalf(prompt: String, selected: String, correct: String): String? {
        if (!prompt.contains("smooth", true) || !(prompt.contains("incline", true) || prompt.contains("drop", true))) return null
        val h = Regex("(?:drops?|height(?: of)?|falls? from)\\s*(\\d+(?:\\.\\d+)?)\\s*m", RegexOption.IGNORE_CASE).find(prompt)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: return null
        val g = Regex("\\bg\\s*=\\s*(\\d+(?:\\.\\d+)?)", RegexOption.IGNORE_CASE).find(prompt)?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: return null
        val value = Regex("-?\\d+(?:\\.\\d+)?").find(selected)?.value?.toDoubleOrNull() ?: return null
        val correctValue = Regex("-?\\d+(?:\\.\\d+)?").find(correct)?.value?.toDoubleOrNull() ?: return null
        val omittedHalf = kotlin.math.sqrt(g * h)
        val properSpeed = kotlin.math.sqrt(2 * g * h)
        val exactWrongOption = kotlin.math.abs(value - omittedHalf) <= maxOf(0.015, omittedHalf * 0.001)
        val matchingCorrectOption = kotlin.math.abs(correctValue - properSpeed) <= maxOf(0.015, properSpeed * 0.001)
        return "dropped_1_2".takeIf { exactWrongOption && matchingCorrectOption }
    }

    private fun makePayload(q: String, choices: List<String>, correct: String, picked: String, explanation: String, workedSolution: String, topicName: String, confidenceValue: Int, video: ByteArray?, videoMime: String = "video/mp4"): JSONObject {
        val opts = JSONArray(); choices.forEachIndexed { i, value -> opts.put(JSONObject().put("label", ('A' + i).toString()).put("value", value)) }
        val context = JSONObject().put("task", "Analyze every wrong option by injecting plausible student slips into the supplied solution steps. For the selected option, identify the earliest matching step and show the line. Return option_diagnoses: an array with option_label, slip_tag, confidence (likely or unknown only), matched_step, and explanation. Say unknown when no slip matches. Do not claim symbolic exactness from pattern matching.")
            .put("question", q).put("options", opts).put("correct_option", correct).put("selected_option", picked)
            .put("solution_steps", workedSolution.trim()).put("student_approach", explanation.trim())
            .put("topic", topicName).put("student_confidence_1_to_5", confidenceValue)
            .put("confidence_policy", "Only the app's deterministic local rules can mark VERIFIED. Return likely or unknown for AI analysis; never say verified.")
            .put("requested_response", JSONObject().put("reply", "short coaching response").put("option_diagnoses", JSONArray().put(JSONObject().put("option_label", "B").put("slip_tag", "dropped_1_2").put("confidence", "likely").put("matched_step", "equation line").put("explanation", "why the option follows"))))
        if (video != null) context.put("video_base64", android.util.Base64.encodeToString(video, android.util.Base64.NO_WRAP)).put("video_mime", videoMime)
        return JSONObject().put("message", "Find the earliest step where my selected answer diverges from the solution. Explain the likely slip and show the matching line; do not claim exact symbolic verification.")
            .put("context", context)
    }

    private fun confirmVideoAnalysis() {
        val uri = videoUri ?: run { status.text = "Choose an explanation video first."; return }
        val prefs = getSharedPreferences("companion", MODE_PRIVATE)
        val endpoint = prefs.getString("endpoint", "").orEmpty()
        if (!endpoint.startsWith("https://")) { status.text = "Save your HTTPS AI backend URL in Shinobu study guide settings first."; return }
        val q = question.text.toString().trim(); val key = answer.text.toString().trim().uppercase(Locale.ROOT)
        val choices = options.map { it.text.toString().trim() }
        if (q.isBlank() || key !in listOf("A", "B", "C", "D") || choices.any { it.isBlank() }) { status.text = "Enter the question, four options, and correct option first."; return }
        if (topic.text.toString().isBlank()) { status.text = "Add a topic label first."; return }
        if (confidence !in 1..5) { status.text = "Rate your confidence before analysis."; return }
        if (solution.text.toString().isBlank()) { status.text = "Add the worked solution steps first."; return }
        if (selectedOption !in listOf("A", "B", "C", "D")) { status.text = "Tap the option you chose (A–D) first."; return }
        if (selectedOption.equals(key, true)) { status.text = "Select the wrong option you chose before analyzing your video."; return }
        AlertDialog.Builder(this).setTitle("Send this video for analysis?")
            .setMessage("The selected video, question, choices, correct answer, and solution will be uploaded to:\n\n${Uri.parse(endpoint).host}\n\nOnly continue if this is your trusted HTTPS backend. The video is limited to 12 MB and is not saved by StudyGuard.")
            .setNegativeButton("Cancel", null).setPositiveButton("Send video") { _, _ ->
                val topicName = topic.text.toString().trim().take(80)
                recordAttempt(topicName, correct = false, confidence = confidence)
                scheduleReview(topicName, q, choices, key, solution.text.toString(), confidence, isWrong = true)
                recordSlip("unmapped_option", false, topicName, selectedOption, q, confidence)
                refreshLearningViews()
                uploadVideo(uri, endpoint, q, choices, key)
            }.show()
    }

    private fun uploadVideo(uri: Uri, endpoint: String, q: String, choices: List<String>, key: String) {
        if (selectedOption !in listOf("A", "B", "C", "D")) { status.text = "Tap the option you chose (A–D) first."; return }
        if (selectedOption.equals(key, true)) { status.text = "Select the wrong option you chose before analyzing your video."; return }
        status.text = "Reading the selected clip…"
        val studentWork = approach.text.toString()
        val picked = selectedOption
        val workedSolution = solution.text.toString()
        val topicName = topic.text.toString().trim().take(80)
        val confidenceValue = confidence
        val mime = contentResolver.getType(uri) ?: "video/mp4"
        Thread {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                    val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192); var total = 0
                    while (true) { val count = stream.read(buffer); if (count <= 0) break; total += count; if (total > 12 * 1024 * 1024) error("Choose a video smaller than 12 MB"); output.write(buffer, 0, count) }
                    output.toByteArray()
                } ?: error("Could not read the video")
                if (bytes.size > 12 * 1024 * 1024) error("Choose a video smaller than 12 MB")
                val analysis = makePayload(q, choices, key, picked, studentWork, workedSolution, topicName, confidenceValue, bytes, mime)
                requestAi(endpoint, analysis)
            } catch (e: Exception) { runOnUiThread { status.text = "Video analysis could not start: ${e.message ?: "file error"}" } }
        }.apply { name = "JEE-approach-video"; isDaemon = true; start() }
    }

    private fun requestAi(endpoint: String, payload: JSONObject) {
        Thread {
            try {
                val connection = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"; connectTimeout = 12000; readTimeout = 20000; doOutput = true; instanceFollowRedirects = false
                    setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                connection.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
                val code = connection.responseCode
                val stream = if (code in 200..299) connection.inputStream else connection.errorStream
                val body = stream?.bufferedReader()?.use { it.readText().take(20000) }.orEmpty()
                connection.disconnect()
                if (code !in 200..299) error("Backend returned HTTP $code")
                val reply = JSONObject(body).optString("reply", "No diagnosis was returned.")
                val decoded = try { JSONObject(body) } catch (_: Exception) { JSONObject() }
                val confidence = decoded.optString("confidence", "").lowercase(Locale.ROOT)
                val tag = decoded.optString("slip_tag", "").take(60)
                val context = payload.optJSONObject("context")
                val optionNotes = mutableListOf<String>()
                val diagnoses = decoded.optJSONArray("option_diagnoses")
                if (diagnoses != null && diagnoses.length() > 0) {
                    for (i in 0 until diagnoses.length()) {
                        val item = diagnoses.optJSONObject(i) ?: continue
                        val optionLabel = item.optString("option_label", "?").take(8)
                        val slipTag = item.optString("slip_tag", "").take(60)
                        val level = item.optString("confidence", "unknown").lowercase(Locale.ROOT)
                        if (level == "likely" && slipTag.isNotBlank()) {
                            val step = item.optString("matched_step", "").take(160)
                            recordSlip(slipTag, false, context?.optString("topic", "unknown") ?: "unknown", optionLabel,
                                context?.optString("question", "") ?: "", context?.optInt("student_confidence_1_to_5", 0) ?: 0, step)
                            optionNotes += "$optionLabel · likely $slipTag${step.takeIf { it.isNotBlank() }?.let { " at $it" } ?: ""}"
                        }
                    }
                } else if (tag.isNotBlank() && confidence == "likely") {
                    recordSlip(tag, false, context?.optString("topic", "unknown") ?: "unknown",
                        context?.optString("selected_option", "?") ?: "?", context?.optString("question", "") ?: "",
                        context?.optInt("student_confidence_1_to_5", 0) ?: 0, decoded.optString("matched_step", ""))
                    optionNotes += "${context?.optString("selected_option", "?") ?: "?"} · likely $tag"
                }
                runOnUiThread {
                    refreshLearningViews()
                    val label = when (confidence) { "unknown" -> "UNKNOWN · no supported slip"; "likely" -> "LIKELY · AI approach review (not symbolically verified)"; else -> "AI feedback · no slip confidence supplied" }
                    val optionReport = optionNotes.takeIf { it.isNotEmpty() }?.joinToString("\n", prefix = "\nOption map:\n").orEmpty()
                    status.text = "$label\n\n$reply$optionReport\n\n${graph.text}"
                }
            } catch (e: Exception) { runOnUiThread { status.text = "AI analysis failed: ${e.message ?: "connection error"}" } }
        }.apply { name = "JEE-approach-analysis"; isDaemon = true; start() }
    }

    /** Interpretable on-device Bayesian knowledge tracing; no student history leaves SharedPreferences. */
    private fun recordAttempt(topicName: String, correct: Boolean, confidence: Int) {
        val prefs = getSharedPreferences("jee_decoder", MODE_PRIVATE)
        val mastery = try { JSONObject(prefs.getString("mastery", "{}")) } catch (_: Exception) { JSONObject() }
        val old = mastery.optJSONObject(topicName) ?: JSONObject()
        val prior = old.optDouble("p", 0.35).coerceIn(0.01, 0.99)
        val guess = 0.20; val slip = 0.10
        val likelihoodKnown = (if (correct) 1.0 - slip else slip).let { it.pow(confidence / 3.0) }
        val likelihoodUnknown = (if (correct) guess else 1.0 - guess).let { it.pow(confidence / 3.0) }
        val posterior = (prior * likelihoodKnown / (prior * likelihoodKnown + (1.0 - prior) * likelihoodUnknown)).coerceIn(0.01, 0.99)
        val pLearn = 0.08
        val updated = posterior + (1.0 - posterior) * pLearn
        mastery.put(topicName, JSONObject().put("p", updated).put("attempts", old.optInt("attempts") + 1)
            .put("correct", old.optInt("correct") + if (correct) 1 else 0).put("last_at", System.currentTimeMillis()))
        val history = try { JSONArray(prefs.getString("attempt_history", "[]")) } catch (_: Exception) { JSONArray() }
        val recent = JSONArray(); for (i in (history.length() - 99).coerceAtLeast(0) until history.length()) history.optJSONObject(i)?.let { recent.put(it) }
        recent.put(JSONObject().put("topic", topicName).put("correct", correct).put("confidence", confidence).put("at", System.currentTimeMillis()))
        prefs.edit().putString("mastery", mastery.toString()).putString("attempt_history", recent.toString()).apply()
    }

    private fun scheduleReview(topicName: String, questionText: String, choices: List<String>, correct: String, worked: String, confidenceValue: Int, isWrong: Boolean) {
        val prefs = getSharedPreferences("jee_decoder", MODE_PRIVATE)
        val rows = try { JSONArray(prefs.getString("reviews", "[]")) } catch (_: Exception) { JSONArray() }
        val id = "$topicName|${questionText.hashCode()}"
        val updated = JSONArray()
        for (i in 0 until rows.length()) {
            val item = rows.optJSONObject(i) ?: continue
            if (item.optString("id") != id) updated.put(item)
        }
        val delayDays = when { isWrong -> 1; confidenceValue <= 2 -> 1; confidenceValue == 3 -> 3; else -> 7 }
        val values = JSONArray(); choices.forEach { values.put(it) }
        updated.put(JSONObject().put("id", id).put("topic", topicName).put("question", questionText)
            .put("options", values).put("correct", correct).put("solution", worked)
            .put("due_at", System.currentTimeMillis() + delayDays * 86_400_000L).put("last_wrong", isWrong))
        val capped = JSONArray(); for (i in (updated.length() - 99).coerceAtLeast(0) until updated.length()) capped.put(updated.getJSONObject(i))
        prefs.edit().putString("reviews", capped.toString()).apply()
    }

    private fun loadDueReview() {
        val rows = try { JSONArray(getSharedPreferences("jee_decoder", MODE_PRIVATE).getString("reviews", "[]")) } catch (_: Exception) { JSONArray() }
        if (rows.length() == 0) { status.text = "No review is queued yet. Solve a question to schedule one."; return }
        val now = System.currentTimeMillis()
        val items = (0 until rows.length()).mapNotNull { rows.optJSONObject(it) }
        val dueItems = items.filter { it.optLong("due_at") <= now }
        val item = if (dueItems.isNotEmpty()) dueItems.minByOrNull { it.optLong("due_at") } else items.minByOrNull { it.optLong("due_at") }
        if (item == null) { status.text = "Your review queue is empty."; return }
        topic.setText(item.optString("topic"))
        question.setText(item.optString("question"))
        val values = item.optJSONArray("options") ?: JSONArray()
        for (i in options.indices) options[i].setText(values.optString(i))
        answer.setText(item.optString("correct")); solution.setText(item.optString("solution"))
        approach.setText(""); selectedOption = ""; answerChoiceGroup.clearCheck(); confidence = 0; confidenceGroup.clearCheck()
        status.text = "Loaded a ${if (item.optLong("due_at") <= now) "due" else "scheduled"} review for ${item.optString("topic")}. Explain your steps and rate confidence again."
    }

    private fun recordSlip(tag: String, verified: Boolean, topicName: String, option: String, questionText: String, confidenceValue: Int = 0, solutionStep: String = "") {
        val prefs = getSharedPreferences("jee_decoder", MODE_PRIVATE)
        val rows = try { JSONArray(prefs.getString("slips", "[]")) } catch (_: Exception) { JSONArray() }
        val recent = JSONArray()
        for (i in (rows.length() - 29).coerceAtLeast(0) until rows.length()) rows.optJSONObject(i)?.let { recent.put(it) }
        recent.put(JSONObject().put("tag", tag.take(60)).put("verified", verified).put("topic", topicName.take(80))
            .put("option", option.take(8)).put("question", questionText.take(300)).put("confidence", confidenceValue)
            .put("solution_step", solutionStep.take(160)).put("at", System.currentTimeMillis()))
        val edges = try { JSONArray(prefs.getString("mistake_graph", "[]")) } catch (_: Exception) { JSONArray() }
        val nextEdges = JSONArray(); for (i in (edges.length() - 99).coerceAtLeast(0) until edges.length()) edges.optJSONObject(i)?.let { nextEdges.put(it) }
        nextEdges.put(recent.getJSONObject(recent.length() - 1))
        prefs.edit().putString("slips", recent.toString()).putString("mistake_graph", nextEdges.toString()).apply()
    }

    private fun profileSummary(): String {
        val prefs = getSharedPreferences("jee_decoder", MODE_PRIVATE)
        val mastery = try { JSONObject(prefs.getString("mastery", "{}")) } catch (_: Exception) { JSONObject() }
        if (mastery.length() == 0) return "PERSONAL MASTERY MAP · learning stays on this phone\nNo topic history yet. Each answer updates an interpretable Bayesian learner model."
        val topics = mutableListOf<Pair<String, JSONObject>>()
        val keys = mastery.keys(); while (keys.hasNext()) { val key = keys.next(); mastery.optJSONObject(key)?.let { topics += key to it } }
        val mapText = topics.sortedByDescending { it.second.optDouble("p") }.take(5).joinToString("\n") { (name, state) ->
            val score = (state.optDouble("p") * 100).toInt()
            val label = when { state.optInt("attempts") < 3 -> "Building"; score >= 80 -> "Strong"; score >= 50 -> "Practicing"; else -> "Needs review" }
            "$name · $score% · $label · ${state.optInt("attempts")} attempts"
        }
        val due = try { JSONArray(prefs.getString("reviews", "[]")) } catch (_: Exception) { JSONArray() }
        val dueCount = (0 until due.length()).count { (due.optJSONObject(it)?.optLong("due_at") ?: Long.MAX_VALUE) <= System.currentTimeMillis() }
        val history = try { JSONArray(prefs.getString("attempt_history", "[]")) } catch (_: Exception) { JSONArray() }
        var sureErrors = 0; var unsureCorrect = 0
        for (i in 0 until history.length()) {
            val row = history.optJSONObject(i) ?: continue
            if (row.optInt("confidence") >= 4 && !row.optBoolean("correct")) sureErrors++
            if (row.optInt("confidence") <= 2 && row.optBoolean("correct")) unsureCorrect++
        }
        return "PERSONAL MASTERY MAP · estimated with a local Bayesian learner model\n$mapText\nDue reviews: $dueCount · confident errors: $sureErrors · unsure correct: $unsureCorrect"
    }

    private fun fingerprintSummary(): String {
        val rows = try { JSONArray(getSharedPreferences("jee_decoder", MODE_PRIVATE).getString("mistake_graph", "[]")) } catch (_: Exception) { JSONArray() }
        val totals = mutableMapOf<String, Int>(); val verified = mutableMapOf<String, Int>(); val steps = mutableMapOf<String, String>()
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val tag = row.optString("tag"); if (tag == "unmapped_option") continue
            val edge = "${row.optString("topic")} → $tag"
            totals[edge] = (totals[edge] ?: 0) + 1
            if (row.optBoolean("verified")) verified[edge] = (verified[edge] ?: 0) + 1
            if (row.optString("solution_step").isNotBlank()) steps[edge] = row.optString("solution_step")
        }
        val top = totals.entries.sortedByDescending { it.value }.take(3).joinToString("\n") { (edge, count) ->
            val verifiedCount = verified[edge] ?: 0
            "$edge · $verifiedCount verified / ${count - verifiedCount} likely${steps[edge]?.let { " · step: $it" } ?: ""}"
        }.ifBlank { "No named error pattern yet." }
        return "MISTAKE GRAPH · last ${rows.length()} option reviews\n$top"
    }

    private fun confirmResetProfile() {
        AlertDialog.Builder(this).setTitle("Reset local learning profile?")
            .setMessage("This clears topic mastery, mistake patterns, and scheduled reviews from this phone.")
            .setNegativeButton("Cancel", null).setPositiveButton("Reset") { _, _ ->
                getSharedPreferences("jee_decoder", MODE_PRIVATE).edit().clear().apply()
        refreshLearningViews(); status.text = "Local learning profile cleared."
            }.show()
    }

    private fun refreshLearningViews() { if (::profile.isInitialized) profile.text = profileSummary(); if (::graph.isInitialized) graph.text = fingerprintSummary() }
}
