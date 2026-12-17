# StudyGuard

A small Android study-space starter project. Its optional cross-app focus reminders use an Android AccessibilityService and accessibility overlay. The user must first accept the in-app disclosure, then enable the service in Android Settings, and finally turn monitoring on in the app. Choose a 5–180 minute focus session. While enabled, the service checks foreground app changes and reads visible accessibility labels only for YouTube; it keeps that text in memory and does not save or upload it. WhatsApp and system settings are exempt. Shorts detection depends on labels exposed by the installed YouTube version and is not guaranteed on every screen/device. Locking the screen or shutting down ends focus; after unlock or the next service start, Luffy and Zoro appear once, then the app's task is removed when the Zoro card is dismissed.

PDFs open in StudyGuard's reader. After tapping **Done — take quiz**, the app extracts text locally from that PDF and generates three multiple-choice questions from its pages. The final **Done** button is available only after all three answers are correct. Completed PDFs are logged locally. Image-only/scanned PDFs or short PDFs without enough selectable text cannot generate the quiz and therefore cannot be marked done. Learning video links remain available, but they do not count as completed PDF study.

The selected-video player provides speed choices reported as supported by the current YouTube video, a custom requested speed from 0.25× to 2× (rounded to the nearest rate that video supports), and a loop toggle. In verified sessions, loop repeats the selected timestamp segment; otherwise it repeats the full video. YouTube may limit available speed rates per video, so the app lists the rates exposed by the player API.

Tap **Summarize video with Shinobu** in the selected-video player to fetch available English captions and open a transcript-aware chat. Shinobu creates a short summary and accepts follow-up questions grounded in those captions, with timestamps where available. This requires Ollama to be enabled and reachable; videos without readable captions cannot be summarized this way. The player pauses while chatting and resumes when returning to it.

## Connect Shinobu to Ollama on a laptop

In StudyGuard, open **Shinobu study guide**, enable **Use Ollama on my laptop**, enter the laptop's private Wi-Fi IPv4 address with port `11434` (for example, `http://192.168.1.20:11434`), and enter an installed model tag from `ollama list`. When enabled, Shinobu chat and companion check-ins use Ollama instead of the HTTPS chat backend. Chat text, the saved timetable, and study stats are sent to the configured laptop; StudyGuard restricts the Ollama target to private IPv4 addresses on port `11434`.

Ollama listens on `127.0.0.1:11434` by default. To allow the phone to reach it, set the Windows user environment variable `OLLAMA_HOST` to `0.0.0.0:11434`, quit and restart Ollama, and allow inbound port `11434` only on the Windows **Private** network profile. Connect the phone and laptop to the same trusted Wi-Fi, use the laptop's Wi-Fi IPv4 address from `ipconfig`, and keep that port blocked on public networks. Ollama has no built-in login, so do not expose the port beyond your trusted LAN. The Ollama API is `POST /api/chat`; see [Ollama's API docs](https://github.com/ollama/ollama/blob/main/docs/api/introduction.mdx) and [network configuration FAQ](https://ollama.readthedocs.io/en/faq/#how-can-i-expose-ollama-on-my-network).

## Build

Open this folder in Android Studio and let Gradle sync, then use **Build > Build APK(s)**. Gradle downloads PdfBox-Android 2.0.27.0 from Maven Central for local PDF text extraction. Requires Android SDK 35 and Java 17. This workspace did not include an Android/Java build toolchain, so no APK binary is included.

Each push to `main` also builds the debug APK in GitHub Actions and publishes it in a GitHub Release. Download the [latest StudyGuard APK](https://github.com/sucessful17p-collab/focus-mode-is-air-1/releases/latest). The release includes a SHA-256 checksum.
