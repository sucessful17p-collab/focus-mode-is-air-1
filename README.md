# StudyGuard

A small Android study-space starter project. Its optional cross-app focus reminders use an Android AccessibilityService and accessibility overlay. The user must first accept the in-app disclosure, then enable the service in Android Settings, and finally turn monitoring on in the app. Choose a 5–180 minute focus session. While enabled, the service checks foreground app changes and reads visible accessibility labels only for YouTube; it keeps that text in memory and does not save or upload it. WhatsApp and system settings are exempt. Shorts detection depends on labels exposed by the installed YouTube version and is not guaranteed on every screen/device. Locking the screen or shutting down ends focus; after unlock or the next service start, Luffy and Zoro appear once, then the app's task is removed when the Zoro card is dismissed.

PDFs open in StudyGuard's reader. After tapping **Done — take quiz**, the app extracts text locally from that PDF and generates three multiple-choice questions from its pages. The final **Done** button is available only after all three answers are correct. Completed PDFs are logged locally. Image-only/scanned PDFs or short PDFs without enough selectable text cannot generate the quiz and therefore cannot be marked done. Learning video links remain available, but they do not count as completed PDF study.

## Build

Open this folder in Android Studio and let Gradle sync, then use **Build > Build APK(s)**. Gradle downloads PdfBox-Android 2.0.27.0 from Maven Central for local PDF text extraction. Requires Android SDK 35 and Java 17. This workspace did not include an Android/Java build toolchain, so no APK binary is included.

Each push to `main` also builds the debug APK in GitHub Actions and publishes it in a GitHub Release. Download the [latest StudyGuard APK](https://github.com/sucessful17p-collab/focus-mode-is-air-1/releases/latest). The release includes a SHA-256 checksum.
