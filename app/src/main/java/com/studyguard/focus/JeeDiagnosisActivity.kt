package com.studyguard.focus

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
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
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/** A student-controlled JEE mistake review. Media is sent only after an explicit confirmation. */
class JeeDiagnosisActivity : Activity() {
    companion object {
        private const val REQUEST_VOICE = 6101
        private const val REQUEST_VIDEO = 6102
    }
    private lateinit var question: EditText
    private lateinit var options: List<EditText>
    private lateinit var answer: EditText
    private lateinit var solution: EditText
    private lateinit var approach: EditText
    private lateinit var status: TextView
    private var videoUri: Uri? = null
    private var selectedOption = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(22), dp(20), dp(24)); setBackgroundColor(0xFF10131B.toInt()) }
        content.addView(TextView(this).apply { text = "JEE · OPTION MISTAKE DECODER"; setTextColor(0xFFB5F2D2.toInt()); textSize = 14f })
        content.addView(TextView(this).apply { text = "Add the question, choices, and your solution steps. When an option is wrong, explain how you got it; Shinobu will compare your approach with the working."; setTextColor(-1); textSize = 16f; setPadding(0, dp(10), 0, dp(16)) })
        content.addView(button("Load the 5 m incline example") { loadExample() }, lp())
        question = field("Question and given values", multiline = true); content.addView(question)
        options = (0..3).map { field("Option ${'A' + it} · value / expression", multiline = false) }
        options.forEach { content.addView(it) }
        content.addView(TextView(this).apply { text = "Tap the answer you chose"; setTextColor(0xFFB5F2D2.toInt()); setPadding(0, dp(8), 0, 0) })
        val selected = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        ('A'..'D').forEach { letter -> selected.addView(RadioButton(this).apply { text = letter.toString(); setTextColor(-1); setOnClickListener { selectedOption = letter.toString() } }) }
        content.addView(selected)
        answer = field("Correct option (A, B, C, or D)", multiline = false); content.addView(answer)
        solution = field("Worked solution · one step per line", multiline = true); content.addView(solution)
        content.addView(TextView(this).apply { text = "Your approach (type it, dictate it, or attach a short video)"; setTextColor(0xFFB5F2D2.toInt()); textSize = 14f; setPadding(0, dp(12), 0, dp(6)) })
        approach = field("Write each step you tried", multiline = true); content.addView(approach)
        content.addView(button("Dictate my approach") { dictate() }, lp())
        content.addView(button("Choose an explanation video") { chooseVideo() }, lp())
        status = TextView(this).apply { setTextColor(0xFFBAC4D1.toInt()); textSize = 13f; setPadding(0, dp(8), 0, dp(10)) }; content.addView(status)
        content.addView(TextView(this).apply { text = fingerprintSummary(); setTextColor(0xFFB5F2D2.toInt()); textSize = 13f; setPadding(0, dp(8), 0, dp(8)) })
        content.addView(button("Check my selected option") { diagnose() }, lp())
        content.addView(button("Analyze explanation video with my AI backend") { confirmVideoAnalysis() }, lp())
        content.addView(TextView(this).apply { text = "Speech uses your phone’s installed recognizer (offline is requested but availability depends on Android). The local exact check currently verifies one mechanics slip: dropping ½ from kinetic energy (mgh = mv²). Any AI-only diagnosis is labeled likely; model output is not treated as symbolic proof. A selected video is sent only after you review the configured HTTPS destination and confirm."; setTextColor(0xFF9AA4B5.toInt()); textSize = 12f; setPadding(0, dp(14), 0, 0) })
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
        status.text = "Example loaded. Tap B, explain your steps, then check the option."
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
        }
    }

    private fun diagnose() {
        val q = question.text.toString().trim()
        val key = answer.text.toString().trim().uppercase(Locale.ROOT)
        val choices = options.map { it.text.toString().trim() }
        if (q.isBlank() || key !in listOf("A", "B", "C", "D") || choices.any { it.isBlank() }) {
            status.text = "Enter the question, all four options, and the correct option first."; return
        }
        if (solution.text.toString().isBlank()) { status.text = "Add the worked solution steps first."; return }
        val picked = selectedOption.takeIf { it in listOf("A", "B", "C", "D") } ?: run {
            status.text = "Tap the option you chose (A–D) first."; return
        }
        if (picked.equals(key, true)) { status.text = "That is the correct option. Add your work to review the reasoning."; return }
        if (approach.text.toString().isBlank()) { status.text = "Explain your steps first (type them or use voice dictation) so the review can compare your approach."; return }
        val selectedIndex = ('A'..'D').indexOf(picked.uppercase(Locale.ROOT))
        val correctIndex = ('A'..'D').indexOf(key[0])
        val deterministic = decodeDroppedHalf(q, choices[selectedIndex], choices[correctIndex])
        if (deterministic != null) {
            recordSlip("dropped_1_2", true)
            status.text = "VERIFIED · exact option match: dropped ½ in kinetic energy.\n\nYour selected value matches v = √(gh), from mgh = mv². The correct energy line is mgh = ½mv², so v = √(2gh).\n\nYour approach: ${approach.text}"
            return
        }
        val endpoint = getSharedPreferences("companion", MODE_PRIVATE).getString("endpoint", "").orEmpty()
        if (endpoint.startsWith("https://")) {
            status.text = "No exact local slip match. Sending the written approach and problem to your configured AI backend for a likely diagnosis…"
            requestAi(endpoint, makePayload(q, choices, key, picked, approach.text.toString(), solution.text.toString(), null))
        } else status.text = "No verified slip match for this option. Add a written approach and configure your HTTPS AI backend for a likely step-by-step diagnosis."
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

    private fun makePayload(q: String, choices: List<String>, correct: String, picked: String, explanation: String, workedSolution: String, video: ByteArray?, videoMime: String = "video/mp4"): JSONObject {
        val opts = JSONArray(); choices.forEachIndexed { i, value -> opts.put(JSONObject().put("label", ('A' + i).toString()).put("value", value)) }
        val context = JSONObject().put("task", "Analyze every wrong option by injecting plausible student slips into the supplied solution steps. For the selected option, identify the earliest matching step and show the line. Return a slip tag and confidence only when supported; say unknown when no slip reproduces the option. Do not claim symbolic exactness from pattern matching.")
            .put("question", q).put("options", opts).put("correct_option", correct).put("selected_option", picked)
            .put("solution_steps", workedSolution.trim()).put("student_approach", explanation.trim())
            .put("confidence_policy", "The client only marks a local exact formula match VERIFIED. All model diagnoses must remain LIKELY or UNKNOWN.")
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
        if (solution.text.toString().isBlank()) { status.text = "Add the worked solution steps first."; return }
        if (selectedOption !in listOf("A", "B", "C", "D")) { status.text = "Tap the option you chose (A–D) first."; return }
        AlertDialog.Builder(this).setTitle("Send this video for analysis?")
            .setMessage("The selected video, question, choices, correct answer, and solution will be uploaded to:\n\n${Uri.parse(endpoint).host}\n\nOnly continue if this is your trusted HTTPS backend. The video is limited to 12 MB and is not saved by StudyGuard.")
            .setNegativeButton("Cancel", null).setPositiveButton("Send video") { _, _ -> uploadVideo(uri, endpoint, q, choices, key) }.show()
    }

    private fun uploadVideo(uri: Uri, endpoint: String, q: String, choices: List<String>, key: String) {
        if (selectedOption !in listOf("A", "B", "C", "D")) { status.text = "Tap the option you chose (A–D) first."; return }
        if (selectedOption.equals(key, true)) { status.text = "Select the wrong option you chose before analyzing your video."; return }
        status.text = "Reading the selected clip…"
        val studentWork = approach.text.toString()
        val picked = selectedOption
        val workedSolution = solution.text.toString()
        val mime = contentResolver.getType(uri) ?: "video/mp4"
        Thread {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { stream ->
                    val output = java.io.ByteArrayOutputStream(); val buffer = ByteArray(8192); var total = 0
                    while (true) { val count = stream.read(buffer); if (count <= 0) break; total += count; if (total > 12 * 1024 * 1024) error("Choose a video smaller than 12 MB"); output.write(buffer, 0, count) }
                    output.toByteArray()
                } ?: error("Could not read the video")
                if (bytes.size > 12 * 1024 * 1024) error("Choose a video smaller than 12 MB")
                val analysis = makePayload(q, choices, key, picked, studentWork, workedSolution, bytes, mime)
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
                if (tag.isNotBlank() && confidence in listOf("likely", "unknown")) recordSlip(tag, false)
                runOnUiThread { status.text = "${if (confidence == "unknown") "UNKNOWN" else "LIKELY"} · AI approach review (not symbolically verified)\n\n$reply\n\n${fingerprintSummary()}" }
            } catch (e: Exception) { runOnUiThread { status.text = "AI analysis failed: ${e.message ?: "connection error"}" } }
        }.apply { name = "JEE-approach-analysis"; isDaemon = true; start() }
    }

    private fun recordSlip(tag: String, verified: Boolean) {
        val prefs = getSharedPreferences("jee_decoder", MODE_PRIVATE)
        val rows = try { JSONArray(prefs.getString("slips", "[]")) } catch (_: Exception) { JSONArray() }
        val recent = JSONArray()
        for (i in (rows.length() - 29).coerceAtLeast(0) until rows.length()) rows.optJSONObject(i)?.let { recent.put(it) }
        recent.put(JSONObject().put("tag", tag).put("verified", verified).put("at", System.currentTimeMillis()))
        prefs.edit().putString("slips", recent.toString()).apply()
    }

    private fun fingerprintSummary(): String {
        val rows = try { JSONArray(getSharedPreferences("jee_decoder", MODE_PRIVATE).getString("slips", "[]")) } catch (_: Exception) { JSONArray() }
        val counts = mutableMapOf<String, Int>(); var verifiedTotal = 0
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            if (row.optBoolean("verified", false)) { val tag = row.optString("tag"); counts[tag] = (counts[tag] ?: 0) + 1; verifiedTotal++ }
        }
        val top = counts.maxByOrNull { it.value }?.let { (tag, count) -> "$tag · $count of $verifiedTotal verified slips" }
            ?: "No exact slip patterns recorded yet."
        return "YOUR MISTAKE PATTERN · last ${rows.length()} reviews\n$top. Only exact local matches count as verified."
    }
}
