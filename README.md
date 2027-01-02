# StudyGuard

## Personal reminder videos

Open **Personalize and generate reminder videos** from the StudyGuard home screen. Choose a reminder trigger, enter a character name and message, and use a bundled video frame or select your own image. Generate a preview, then choose **Use this video** to replace the reminder for that trigger. **Restore original reminder** removes the replacement.

The phone creates a short portrait MP4 with a moving crop and text. Optional speech is read by Android text-to-speech during playback and is not embedded in the MP4. This does not animate a character's lips. Luffy requires an image you choose. Video generation depends on the phone's AVC encoder supporting flexible YUV input.

If Ollama is enabled in Shinobu settings, **Draft a message with my Ollama** can suggest text after you confirm sending the character name and current message to your configured laptop. You can edit the draft before generating. Image and video rendering stay on the phone.

A small Android study-space starter project. Its optional cross-app focus reminders use an Android AccessibilityService and accessibility overlay. The user must first accept the in-app disclosure, then enable the service in Android Settings, and finally turn monitoring on in the app. Choose a 5–180 minute focus session. While enabled, the service checks foreground app changes and reads visible accessibility labels only for YouTube; it keeps that text in memory and does not save or upload it. WhatsApp and system settings are exempt. Shorts detection depends on labels exposed by the installed YouTube version and is not guaranteed on every screen/device. Locking the screen or shutting down ends focus; after unlock or the next service start, Luffy and Zoro appear once, then the app's task is removed when the Zoro card is dismissed.

PDFs open in StudyGuard's reader. After tapping **Done — take quiz**, the app extracts text locally from that PDF and generates three multiple-choice questions from its pages. The final **Done** button is available only after all three answers are correct. Completed PDFs are logged locally. Image-only/scanned PDFs or short PDFs without enough selectable text cannot generate the quiz and therefore cannot be marked done. Learning video links remain available, but they do not count as completed PDF study.

The selected-video player provides speed choices reported as supported by the current YouTube video, a custom requested speed from 0.25× to 2× (rounded to the nearest rate that video supports), and a loop toggle. In verified sessions, loop repeats the selected timestamp segment; otherwise it repeats the full video. YouTube may limit available speed rates per video, so the app lists the rates exposed by the player API.

Tap **Summarize video with Shinobu** in the selected-video player to fetch available English captions and open a transcript-aware chat. Shinobu creates a short summary and accepts follow-up questions grounded in those captions, with timestamps where available. This requires Ollama to be enabled and reachable; videos without readable captions cannot be summarized this way. The player pauses while chatting and resumes when returning to it.

## Connect Shinobu to Ollama on a laptop

In StudyGuard, open **Shinobu study guide**, enable **Use Ollama on my laptop**, enter the laptop's private Wi-Fi IPv4 address (for example, `192.168.0.105` or `http://192.168.0.105:11434` — **Test & Load Models** auto-normalizes `http://` and `:11434`), or tap **Find Laptop on Wi-Fi** to scan your local subnet for port `11434` and populate installed model tags from `ollama list`. When enabled, Shinobu chat, JEE scan explanations, and companion check-ins use Ollama instead of the HTTPS chat backend. Chat text, the saved timetable, and study stats are sent to the configured laptop; StudyGuard restricts the Ollama target to private IPv4 addresses (`10.x`, `172.16–31.x`, `192.168.x`) on port `11434`.

Shinobu chat streams replies live (with token count and tok/s stats), keeps the last 6 conversation turns (`num_ctx: 8192` for multi-turn/video context), pre-warms the selected model on Wi-Fi (`keep_alive: 30m`), survives screen rotation, renders Markdown and Unicode math (`\frac`, `\sqrt`, `x²`, Greek/logic symbols), supports long-press to copy, **Stop** (keeping partial output), **Regen / Retry**, and **Voice on / Muted** sentence-by-sentence TTS for replies up to ~600 words.

Ollama listens on `127.0.0.1:11434` by default. To allow the phone to reach it, set the Windows user environment variable `OLLAMA_HOST` to `0.0.0.0:11434`, quit and restart Ollama, and allow inbound port `11434` only on the Windows **Private** network profile. Connect the phone and laptop to the same trusted Wi-Fi, use the laptop's current Wi-Fi IPv4 address from `ipconfig`, and keep that port blocked on public networks. If you switch Wi-Fi networks, set the new Windows Wi-Fi profile to **Private** and update the IPv4 address in StudyGuard (note that some public/campus routers enable client isolation, which blocks device-to-device traffic). For faster responses on laptops with integrated GPUs or limited RAM, you can also set `OLLAMA_IGPU_ENABLE=1`, `OLLAMA_FLASH_ATTENTION=1`, `OLLAMA_KEEP_ALIVE=30m`, and `OLLAMA_CONTEXT_LENGTH=2048` before running `ollama serve`. Ollama has no built-in login, so do not expose the port beyond your trusted LAN. The Ollama API uses `GET /api/tags`, `POST /api/generate`, and `POST /api/chat`; see [Ollama's API docs](https://github.com/ollama/ollama/blob/main/docs/api/introduction.mdx) and [network configuration FAQ](https://ollama.readthedocs.io/en/faq/#how-can-i-expose-ollama-on-my-network).

## Poneglyph Engine & Gate (local knowledge tracing + quiz-gated YouTube)

Enable **Poneglyph Gate** on the home screen (requires StudyGuard's accessibility service). Under the hood, **PoneglyphEngine** runs an on-device **half-life regression & knowledge-tracing model** (`p = 2^(-Δt / h)`) over every PDF quiz, Suneung exam, and gate answer:
- Tracks per-concept mastery and memory half-life locally (no cloud sync).
- When YouTube opens without an active pass, a 5-second pause prompts your intention, then serves the **lowest-recall concept** (the one you're closest to forgetting).
- Answer **1 question** correctly to strengthen its half-life and unlock a **5-minute YouTube pass**.
- A wrong answer lowers its half-life, shows the **source PDF page snippet**, and offers **Read 2 minutes in StudyGuard** (no pass). Three consecutive misses trigger Zoro's warning and return to Home (`GLOBAL_ACTION_HOME`).
- You can also set a target exam and date to display a **D-Day countdown** (`D-30`, `D-7`, `D-Day!`).

- **Layered Shinobu Avatar & RMS Lip-Sync:** `ShinobuAvatarView` stacks `shinobu_base.png`, mouth sprites (`shinobu_mouth_small/med/wide.png`), and blinking eyes (`shinobu_eyes_open/closed.png`) with breathing and talking bob animations. `LipSyncEngine` synthesizes TTS replies to local WAVs, computes a 20 ms RMS amplitude envelope with coarticulation, and syncs mouth openness to `AudioTrack.playbackHeadPosition` at ~60 fps.
- **Distraction Pattern Detection & Context-Aware App Labeling:** `DistractionDetector` combines `UsageStatsManager` (when granted), app-hopping rate, and screen-unlock frequency into an on-device **Focus Score** (`0–100`) and distraction-risk estimate, with optional AI motivational insights. An offline rule engine labels app switches as `focused`, `distracted`, or `neutral`, and only sends `ambiguous` cases (such as YouTube or browsers during a study block) to Ollama for a second opinion.
- **Study-Only YouTube Filter (during Focus Mode):** When focus mode is active (and strict blocking is off), `FocusAccessibilityService` checks visible YouTube video labels and blocks Shorts and distracting videos with Kanao's overlay, while allowing study lectures, your current timetable topic, and motivational/focus music (with a 1-tap **Open Study / Motivational Videos** shortcut).

## Active Learning Loops & Interruption Ledger

- **Adaptive Fading Scaffold:** Automatically adapts to your `PoneglyphEngine` mastery — **Worked** (`<50%`, full 3-step solution + *"Why did Step 2 work?"*), **Faded** (`50–79%`, last step blank), or **Problem** (`≥80%`, pure retrieval).
- **The Sketch Loop:** 30-second drawing canvas saved locally as PNGs (`filesDir/sketches/`), with visual retrieval review (*"What concept does this represent?"*).
- **Teach Luffy (Voice Feynman):** Luffy asks a question via TTS; you explain it out loud via Android `SpeechRecognizer` (or text), and Ollama/local scoring reports coverage % and missing concepts.
- **Interruption Ledger (Focus Debt):** Tracks app-switch interruptions during focus sessions and prices each distraction (configurable `23`, `15`, or `5` min) to show daily and 7-day Focus Debt.

## Sleep Consolidation, D-Day Spacing & Power Nap

- **Bedtime Review & Morning Recall:** Complete a 3-minute, 3-question **Bedtime Review** of your weakest `PoneglyphEngine` concepts before sleep; on unlock after 4+ hours of sleep (or manually via **Morning Recall**), StudyGuard serves 3 fresh items from those same concepts/PDFs to lock in overnight consolidation.
- **D-Day-Aware Spacing:** When a target exam date is set, SM-2 review intervals automatically cap at `optimalGapDays(daysUntilExam)` (`<=7d → 1d`, `<=30d → 3d`, `<=90d → 7d`, `else → 14d`).
- **10-Min Power Nap:** Built-in 10-minute reset timer with a warning against napping >20 minutes (sleep inertia).

## Suneung Mode · Exam-Day Simulator

Open **Suneung Mode · Exam-Day Simulator** from the StudyGuard home screen to turn any text-selectable study PDF into a timed, full-dress rehearsal:
- Choose a PDF and paper preset (`30m / 10 Qs`, `60m / 15 Qs`, or `180m / 25 Qs`). Questions are generated with Ollama when enabled (or an on-device PDF extractor offline) and grouped into sections with source page numbers.
- During the exam, StudyGuard enables **Do Not Disturb** (when granted), requests Android **screen pinning** (`startLockTask`), blocks the Back button, and runs a hard countdown with an **OMR answer sheet** (`Answered` / `Marked for Review` / `Unanswered`) and per-question time tracking.
- On submission, you get a `+4 / -1` scorecard, time-per-question analytics, an auto-built **Error Notebook** (every wrong or skipped question with its exact source PDF page), and an **SM-2 spaced-repetition** review queue (**Again / Hard / Good / Easy**).

## Scan a question

In **JEE option mistake decoder**, tap **Scan a question · camera or photo**. Choose a photo or capture one, review the on-device OCR text, and then use the decoder fields or ask Shinobu to explain the recognized question. OCR uses the bundled ML Kit Latin text model; the photo stays on the phone, and only recognized text is sent after you confirm an AI request. Check and correct OCR before relying on formulas, symbols, or answer choices. The camera app may return a low-resolution preview; selecting a clear photo gives better results. See [ML Kit Text Recognition for Android](https://developers.google.com/ml-kit/vision/text-recognition/v2/android).

## Build

Open this folder in Android Studio and let Gradle sync, then use **Build > Build APK(s)**. Gradle downloads PdfBox-Android 2.0.27.0 from Maven Central for local PDF text extraction. Requires Android SDK 35 and Java 17. This workspace did not include an Android/Java build toolchain, so no APK binary is included.

Each push to `main` also builds the debug APK in GitHub Actions and publishes it in a GitHub Release. Download the [latest StudyGuard APK](https://github.com/sucessful17p-collab/focus-mode-is-air-1/releases/latest). The release includes a SHA-256 checksum.

## Optional parent-managed focus

The `parent-control/` folder contains a small HTTPS backend and parent dashboard. Deploy the folder with Node.js 20+ and PostgreSQL behind an HTTPS host. The host must provide persistent PostgreSQL storage and set `DATABASE_URL`, `SESSION_PEPPER`, and `PAIRING_HMAC_SECRET`; generate the two secret values independently with `node -e "console.log(require('node:crypto').randomBytes(48).toString('base64url'))"`. Never commit secrets. Set `NODE_ENV=production`, then open the deployed `/parent/` page. The backend serves the dashboard and API from one origin, uses secure same-site parent cookies, scrypt password hashes, one-use 10-minute pairing codes, short-lived command queues, and rate limits.

Parent flow: register/sign in at `/parent/`, generate a code, then have the student enter it in **StudyGuard → Parent-managed focus** and explicitly confirm pairing. The student configures the deployed HTTPS origin, enables parent mode, and must keep StudyGuard's accessibility service enabled for command polling. The parent can queue a 5–180 minute start request; the phone checks about every 15 seconds while that service is running. Commands expire after 24 hours. Pairing shares only focus-active state and the session end time. The student can disable parent mode, unlink, or use the emergency exit; Android still lets the device owner use system unpin, force-stop, or Settings. This is transparent opt-in coordination, not device-owner or parental-control enforcement. Ollama is not part of this transport.

The app-side pairing client and backend are included in source; build a new APK after deploying the backend. No backend host, database, push-notification credentials, or production domain is configured by this repository, so remote pairing will not work until you deploy it and enter its HTTPS origin in the student's app.
