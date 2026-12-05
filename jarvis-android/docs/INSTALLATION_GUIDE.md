# J.A.R.V.I.S. Phone-Only Installation Guide (Galaxy A17 / Android 16)

This guide explains how to build and install the **J.A.R.V.I.S.** Android APK using **only your Samsung Galaxy A17**, **GitHub**, and **GitHub Actions** — no laptop, desktop, or Termux required, and at **`₹0` build cost** (GitHub Actions public/free tier).

---

## Step 1: Ensure Your GitHub Repository Has the Updated Workflow

1. Open your mobile browser (Chrome or Samsung Internet) on your Galaxy A17 and sign in to [GitHub](https://github.com).
2. If you are creating a fresh repository from `jarvis-android-project.zip`, extract it using Samsung **My Files** and upload the contents (`app/`, `gradle/`, `.github/`, `gradlew`, `build.gradle.kts`, `settings.gradle.kts`, `LICENSE`, `NOTICE.md`, `README.md`, `docs/`) so `.github/workflows/build-apk.yml` and `gradlew` sit at the repository root.
   - If you are syncing from this Google AI Studio workspace, make sure `.github/workflows/build-apk.yml` matches the updated workspace workflow before triggering Actions.

---

## Step 2: Run the Direct APK Build on GitHub Actions

1. Open your repository on GitHub and tap the **Actions** tab.
2. Select **Build J.A.R.V.I.S. Android APK**.
3. Tap **Run workflow** → choose your branch (e.g., `main`) → tap **Run workflow** (or push an approved update).
4. The GitHub Actions runner (`ubuntu-latest`, Temurin JDK 21, Android SDK 36, Gradle `8.11.1`) executes direct APK assembly without running tests or lint:
   - `./gradlew --no-daemon clean assembleDebug --stacktrace`
   - Verifies `app/build/outputs/apk/debug/app-debug.apk` exists
   - Inspects package name (`com.jarvis.assistant.debug`), version (`1.0.0-debug`), `minSdk` (`26`), `targetSdk` (`36`), `arm64-v8a`, ZIP integrity (`unzip -tq`), and APK signature (`apksigner verify`) via `aapt2`
   - Uploads `jarvis-debug-apk` (`app-debug.apk`)
5. Wait for the green checkmark on the `build-apk` job.

---

## Step 3: Download & Install `app-debug.apk` on Samsung Galaxy A17 (`SM-A176B`, Android 16)

1. Open the completed workflow run on GitHub → scroll down to **Artifacts**.
2. Tap **`jarvis-debug-apk`** to download `jarvis-debug-apk.zip`.
3. Open Samsung **My Files** → **Downloads** → tap `jarvis-debug-apk.zip` → **Extract**.
4. Tap **`app-debug.apk`**.
5. If Android prompts *"For your security, your phone currently isn't allowed to install unknown apps from this source"*:
   - Tap **Settings** → turn on **Allow from this source** for **My Files** (or your browser) → navigate back → tap **Install**.
6. If Google Play Protect prompts to scan the personal debug APK, allow the scan or proceed with installation.
7. Tap **Open** to launch J.A.R.V.I.S. directly to the First-Launch API Setup screen.

---

## Updating J.A.R.V.I.S. Later
- Trigger **Run workflow** (`workflow_dispatch`) or push approved changes to rebuild `jarvis-debug-apk`.
- Installing a newer `app-debug.apk` over your existing install preserves your **Room SQLite database** (conversations, memories, notes, reminders, execution history) and **Android Keystore Encrypted Key Vault**, and triggers `MY_PACKAGE_REPLACED` so `BootReceiver` automatically re-schedules saved reminders.
