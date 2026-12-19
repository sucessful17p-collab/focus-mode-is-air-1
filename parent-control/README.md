# StudyGuard Parent Control service

This is a single-origin HTTPS web dashboard and API for parent opt-in pairing. It requires Node.js 20+, PostgreSQL, a stable public HTTPS URL, and persistent database storage. Ollama is not used for pairing or remote commands.

## Deploy

1. Create a managed PostgreSQL database with TLS enabled.
2. Deploy this directory as a Node web service, or build it with the included Dockerfile. Set the start command to `npm start` and use Node 20 or newer.
3. Configure these private service environment variables:

   - `DATABASE_URL`: the database connection URL.
   - `SESSION_PEPPER`: independent random secret, at least 32 characters.
   - `PAIRING_HMAC_SECRET`: a second independent random secret, at least 32 characters.
   - `CREATOR_ADMIN_PASSWORD`: optional private creator sign-in password, 12–200 characters. Set it in the host's environment settings. For local development, edit `parent-control/.env` in VS Code. This file is ignored by Git.
   - `NODE_ENV=production`.
   - `PORT`: set by many deployment hosts; defaults to `8080`.

   Generate two different secret values in PowerShell with this command, run it twice:

   ```powershell
   [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(48))
   ```

   Do not commit these secrets or put them in the Android app. Keep PostgreSQL TLS verification enabled. `PGSSL=disable` exists only for local development.

4. Configure the host to terminate HTTPS and forward `X-Forwarded-Proto: https`. Confirm `/healthz` returns `{"ok":true}` and `/parent/` loads over HTTPS.
5. Build/install a StudyGuard APK containing the parent-control client, then enter the deployed origin such as `https://focus.example.com` in the student's **Parent-managed focus** settings.

The server creates its tables on startup. Parent accounts use email as a sign-in identifier and a salted scrypt password hash. Email ownership is not independently verified; the student must approve pairing on their device. Add an email provider and verified password-reset flow before offering this as a public service.

## Pair and request focus

1. The parent registers or signs in at `/parent/` and generates a six-digit code. It expires after 10 minutes and is single-use.
2. The student enables Parent-managed focus, sets the same HTTPS origin, enters the code, and confirms. The pairing token is encrypted with Android Keystore on the phone.
3. The student must keep parent mode enabled and StudyGuard's accessibility service running. The service polls the HTTPS API roughly every 15 seconds. The parent dashboard can queue a 5–180 minute focus start; queued requests expire after 24 hours.
4. The student can end a session or use StudyGuard's emergency exit, pause parent mode, or unlink. The parent cannot issue a remote stop or hide the student controls.

For each request, the parent can select strict blocking. StudyGuard applies its existing strict blocking rules for that session and restores the previous setting afterward. If the student explicitly ends the parent session early, the dashboard shows the time of the stop. The phone retries the report when it can reconnect. This is a dashboard notice, with no push notification or email.

## Limitations

This is not a device-owner app. Android system unpin, force-stop, uninstall, disabling Accessibility, network loss, battery restrictions, or restarting the phone can stop delivery. There is no FCM push channel; the student AccessibilityService must be running for timely polling. The parent sees only the student's paired phone label, last check-in, focus-active state, and session end time. Focus command history is kept in PostgreSQL; use database retention/backup policies appropriate for your deployment.

The student can also enable **Share my current app name** in Parent-managed focus. It is off by default. While parent mode and the accessibility service are running, the phone sends the app display name with its status about every 15 seconds. The dashboard shows the latest name for up to 60 seconds after the last check-in. The database stores only the latest name, which is cleared when sharing is switched off and the next status arrives or the phone is unlinked. Screen text, messages, URLs, and app history are not sent by this feature.

## Video calls

The student can optionally enable **Automatically answer paired parent video calls** on the phone and grant camera and microphone permissions. When unlocked, StudyGuard attempts to open the visible call screen and join automatically. Android may block background activity launches; the ringing notification remains available as a fallback. The student can disable auto-answer or leave the call at any time. Locked phones never auto-answer.

From a linked student's card, select **Request video call**. The phone checks for requests about every 15 seconds while parent mode and the accessibility service are enabled. Allow StudyGuard notifications and enable the **Parent video call ringing** notification channel for sound and vibration. Android sound, Do Not Disturb, and battery settings can affect alerts. The ringing notification times out after 45 seconds; use **Open pending parent video call** in the app to check an unanswered request. The student can join, decline, or leave. Camera and microphone access is requested when joining the call screen.

Calls use WebRTC. By default, connection discovery uses Google's public STUN server, which receives network address information. Set `STUN_URL` to use your own STUN server. Networks that need a relay also require `TURN_URL`, `TURN_USERNAME`, and `TURN_PASSWORD` for a TURN service. These credentials are provided to the two call participants, so use restricted, short-lived credentials where possible. The server temporarily stores connection signaling, which can include network addresses. Signals are deleted when a call ends, and expired calls are cleaned up periodically. Media is exchanged between the participants or through the configured TURN relay. Calls expire after 30 minutes and unanswered requests after 5 minutes.

Protect the HTTPS service and database, back up PostgreSQL, and restrict access to trusted parent/student accounts. Do not expose Ollama on the internet as a substitute for this service.

## Creator sign-in

Use **Creator admin** on `/parent/` with the configured password. The creator account can generate pairing codes, request focus and view the current app name when the student has enabled sharing. Only devices that explicitly approve pairing appear. The creator password grants no access to unpaired installations. Change `CREATOR_ADMIN_PASSWORD` in the host environment or local `.env` and restart the service to rotate it. Restarting revokes creator sessions. Environment variables supplied by the host take precedence over `.env`. Never commit the password or put it in the APK.
