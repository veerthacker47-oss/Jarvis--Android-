# Troubleshooting Guide (Build, Galaxy A17 & Runtime)

---

## 1. GitHub Actions CI & Build Issues

### Workflow does not appear in GitHub Actions tab
- **Cause**: `.github/workflows/build-apk.yml` was not uploaded at the repository root (mobile file managers often skip hidden dot-folders like `.github`).
- **Fix**: Verify the path in GitHub web view is `.github/workflows/build-apk.yml` (at root alongside `app/` and `gradlew`, or alongside `jarvis-android/` if you uploaded the full workspace root).

### `Permission denied: ./gradlew`
- **Fix**: Both workflow files run `chmod +x ./gradlew` automatically, and `jarvis-android-project.zip` preserves `+x` permissions on `gradlew`.

### Room KSP Schema / Compilation Errors
- `ksp { arg("room.schemaLocation", "$projectDir/schemas") }` in `app/build.gradle.kts` exports Room schema JSONs cleanly. Ensure `app/schemas/` exists and Kotlin `2.1.0` matches KSP `2.1.0-1.0.29` in `gradle/libs.versions.toml`.

---

## 2. APK Installation & Restricted Settings on Galaxy A17 (Android 16)

### Accessibility or Notification Access toggle is greyed out ("Restricted setting")
- **Cause**: Android 13–16 protects Accessibility and Notification Listener permissions for sideloaded APKs.
- **Fix**: Go to **Android Settings -> Apps -> J.A.R.V.I.S. -> Top-right `⋮` menu -> Allow restricted settings**, unlock with biometrics/PIN, then return and enable Accessibility / Notification Access.

### "App not installed" or signature conflict when upgrading
- **Fix**: Always install matching `debug` builds (`com.jarvis.assistant.debug`) from `jarvis-debug-apk`. If switching between signed build variants, uninstall the old variant first (note: uninstalling clears Room DB and Keystore keys).

---

## 3. Voice, Microphone & Barge-In Issues

### Hands-Free Mode stops automatically
- **Cause**: On Android 14–16, foreground services of type `microphone` cannot be started from background contexts (`ForegroundServiceStartNotAllowedException`), or Samsung **Sleeping / Deep Sleeping Apps** killed the process.
- **Fix**:
  1. Re-enable Hands-Free directly inside the open J.A.R.V.I.S. app.
  2. Set **Settings -> Apps -> J.A.R.V.I.S. -> Battery -> Unrestricted**.
  3. Add J.A.R.V.I.S. to **Settings -> Device care -> Battery -> Background usage limits -> Never auto sleeping apps**.

### Wake phrase `"Hey JARVIS"` not triggering or slow to respond
- Ensure **Microphone** permission is granted and Google **Speech Services by Google** (system SpeechRecognizer) is enabled and has internet access.
- Verify volume/speaker playback isn't overwhelming the mic; barge-in uses `VOICE_COMMUNICATION` + `AcousticEchoCanceler` where hardware supports it.

---

## 4. Reminders & Alarms

### Reminder fired slightly late or marked "Missed"
- **Cause**: Either `SCHEDULE_EXACT_ALARM` wasn't granted (`inexact` fallback used), battery saver restricted wakeup, or the phone was powered off / force-stopped past the scheduled window.
- **Fix**:
  - Enable **Alarms & reminders** in **Settings -> Apps -> Special access** and set Battery to **Unrestricted**.
  - Overdue non-recurring reminders are intentionally flagged **`Missed`** instead of disappearing silently; check **Memory / Notes / Reminders** to review or reschedule them.

---

## 5. AI Providers & Network Errors

### "All configured AI providers failed"
- Check your internet connection on Galaxy A17.
- Open **Settings -> AI & Routing**, tap **Test** on each provider to inspect exact status (`401` invalid key, `429` rate limit, `402` quota exhausted, malformed endpoint URL).
- Add a free-tier backup provider (e.g., Groq or Google Gemini) so `ProviderRouter` can fail over automatically.

### Custom OpenAI or OmniRoute returns "Cleartext HTTP traffic not permitted"
- Remote endpoints **must use `https://`** per `app/src/main/res/xml/network_security_config.xml`. Only loopback addresses (`127.0.0.1`, `localhost`, `10.0.2.2`) allow `http://`.

### Web Research blocks a local URL
- Intentional security guardrail: `WebResearchEngine` blocks private/loopback/metadata IP ranges (`127.0.0.0/8`, `10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`, `169.254.169.254`, `.local`, `.internal`) including HTTP redirect chains.
