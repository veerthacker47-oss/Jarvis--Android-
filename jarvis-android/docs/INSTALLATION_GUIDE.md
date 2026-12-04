# J.A.R.V.I.S. Phone-Only Installation Guide (Galaxy A17 / Android 16)

This guide explains how to build and install the **J.A.R.V.I.S.** Android APK using **only your Samsung Galaxy A17**, **GitHub**, and **GitHub Actions** — no laptop, desktop, or Termux required, and at **`₹0` build cost** (GitHub Actions public/free tier).

---

## Step 1: Prepare Your GitHub Repository on Your Phone

1. Open your mobile browser (Chrome or Samsung Internet) on your Galaxy A17 and sign in to [GitHub](https://github.com).
2. Tap **+** -> **New repository**.
3. Give it a name (for example, `jarvis-android`), keep **Public** (for unlimited free GitHub Actions minutes) or **Private** (within GitHub Free monthly Action minutes), and tap **Create repository**.
4. Extract `jarvis-android-project.zip` using Samsung **My Files** (tap the ZIP -> **Extract**) so you have the top-level `jarvis-android` folder contents (`app/`, `gradle/`, `.github/`, `gradlew`, `build.gradle.kts`, `settings.gradle.kts`, `LICENSE`, `NOTICE.md`, `README.md`, `docs/`).
   - **Important**: Make sure `.github/workflows/build-apk.yml` and `gradlew` are at the root of the uploaded repository! (Samsung My Files sometimes hides dot-folders unless you enable **Show hidden files** in My Files settings — enable **Show hidden files** before uploading, or upload via a mobile Git app / GitHub Mobile / GitHub web file uploader.)

### Alternative Tip if Your Mobile Browser Skips Hidden `.github` Folder
1. Inside your GitHub repository page, tap **Add file** -> **Create new file**.
2. Type `.github/workflows/build-apk.yml` in the filename box (GitHub creates nested folders automatically).
3. Copy and paste the contents of `.github/workflows/build-apk.yml` from the extracted folder and commit directly to `main`.
4. Upload the remaining files/folders (`app/`, `gradle/`, `gradlew`, `gradlew.bat`, `gradle.properties`, `build.gradle.kts`, `settings.gradle.kts`, `LICENSE`, `NOTICE.md`, `README.md`, `docs/`).

---

## Step 2: Run the GitHub Actions APK Build

1. Open your repository on GitHub and tap the **Actions** tab.
2. If GitHub asks to enable workflows, tap **I understand my workflows, go ahead and enable them**.
3. Select **Build J.A.R.V.I.S. Android APK**.
4. Tap **Run workflow** -> select branch `main` -> tap **Run workflow** (or wait for the automatic build triggered by your push).
5. The cloud Ubuntu runner (`ubuntu-latest`, JDK 21, Android SDK, Gradle `8.11.1`) automatically executes:
   - `./gradlew clean --stacktrace`
   - `./gradlew testDebugUnitTest --stacktrace` (runs all 11 unit & Robolectric suites / 34 tests)
   - `./gradlew lintDebug --stacktrace`
   - `./gradlew assembleDebug --stacktrace`
   - `aapt2 dump badging` verification on the generated `.apk`
6. Wait ~3–5 minutes for the green checkmark.

---

## Step 3: Download & Install the APK on Samsung Galaxy A17 (`SM-A176B`, Android 16)

1. Tap the completed workflow run -> scroll down to **Artifacts**.
2. Download two artifacts:
   - **`jarvis-debug-apk`** (contains `app-debug.apk` built for `arm64-v8a`)
   - **`jarvis-test-and-lint-reports`** (HTML JUnit & Android Lint reports for verification)
3. Open Samsung **My Files** -> **Downloads** -> tap the downloaded `jarvis-debug-apk.zip` -> **Extract**.
4. Tap `app-debug.apk`.
5. If prompted *"For your security, your phone currently isn't allowed to install unknown apps from this source"*:
   - Tap **Settings** -> toggle **Allow from this source** for **My Files** (or your browser) -> go back -> tap **Install**.
6. If Google Play Protect shows a standard sideload check ("Scan app" or "Unrecognized developer"), allow scanning or proceed with install for your personal debug build.
7. Tap **Open** to launch J.A.R.V.I.S. directly to the First-Launch API Setup screen.

---

## Updating J.A.R.V.I.S. Later
- Whenever you push updates on GitHub, Actions builds a fresh `jarvis-debug-apk` automatically.
- Installing a new `app-debug.apk` over your existing install preserves your **Room SQLite database** (conversations, memories, notes, reminders, execution history) and **Encrypted Key Vault**, and triggers `MY_PACKAGE_REPLACED` so `BootReceiver` automatically re-registers scheduled alarms.
