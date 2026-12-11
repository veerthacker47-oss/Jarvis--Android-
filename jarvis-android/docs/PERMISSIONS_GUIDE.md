# Android 16 & Samsung One UI Permissions Guide

J.A.R.V.I.S. treats **every system permission as transparent and optional**:
- You can inspect every permission inside **Settings -> Permissions** (`PermissionCatalog`).
- Declining any optional permission keeps all unrelated features (text chat, AI routing, notes, web research, custom agents) working normally without broken flows.

---

## Permission Matrix

| Permission | Why J.A.R.V.I.S. Requests It | Where to Enable on Galaxy A17 (Android 16 / One UI) | If Declined or Revoked |
| :--- | :--- | :--- | :--- |
| **Microphone** (`RECORD_AUDIO`) | Voice commands, `"Hey JARVIS"` wake-phrase listening, and barge-in interruption | Android system prompt or **Settings -> Apps -> J.A.R.V.I.S. -> Permissions -> Microphone** | Voice button shows permission notice; typing, agents, notes, and OCR images still work |
| **Camera** (`CAMERA`) | Capturing photos directly in chat and streaming bounded frames during **Live Camera + Voice** (`LiveVisionVoiceSheet`) | Android system prompt or **Settings -> Apps -> J.A.R.V.I.S. -> Permissions -> Camera** | Gallery photo/video picking still works; live camera vision stays disabled |
| **Notifications** (`POST_NOTIFICATIONS`) | Persistent foreground voice notification, scheduled reminder & countdown timer alerts, background task updates | Android 13–16 system prompt or **Settings -> Apps -> J.A.R.V.I.S. -> Notifications** | Voice, timers, & reminders stay tracked in-app (`statusNote` updates), but status-bar alerts are hidden |
| **Accessibility Service** | Read visible UI elements (including Samsung One UI Home `com.sec.android.app.launcher`) and run user-approved taps, typing, scrolling, and navigation | **Settings -> Accessibility -> Installed apps -> J.A.R.V.I.S. -> On** *(see Restricted Settings note below)* | Chat, voice, web research, and App launch intents still work; UI tapping/reading is disabled |
| **Display Over Other Apps** (`SYSTEM_ALERT_WINDOW`) | Compact floating HUD overlay showing active agent tasks with **Pause / Cancel / Close** controls | **Settings -> Apps -> Special access -> Appear on top -> J.A.R.V.I.S.** | Full agent dashboard stays available directly on the J.A.R.V.I.S. Home Screen |
| **Screen Capture** (`MediaProjection`) | Single-frame on-demand screen OCR & Vision inspection via `MediaProjection` + ML Kit when an app does not expose UI text *(single-use per Android 14–16 rules)* | System *"Start recording or casting?"* dialog triggered strictly when you ask to capture screen or tap **Authorize Session** | Accessibility UI tree reading and image-URI OCR still work; never captures in background |
| **Notification Access** (`NotificationListenerService`) | Read notifications **only from packages you allow** (default opt-in allowlist: WhatsApp, Messages, Instagram), scrubbing OTPs & PINs | **Settings -> Apps -> Special access -> Notification access -> J.A.R.V.I.S.** *(see Restricted Settings note below)* | Notification summaries disabled; unrelated notifications stay unread by default |
| **Alarms & Reminders** (`SCHEDULE_EXACT_ALARM`) | Trigger scheduled reminders and countdown timers at the exact time without Android Doze drift | **Settings -> Apps -> Special access -> Alarms & reminders -> J.A.R.V.I.S.** | Falls back safely to OS inexact `setAndAllowWhileIdle` alarms + 6-hour `WorkManager` recovery |
| **Battery / Background** (`REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`) | Reduces Samsung One UI / Doze killing active foreground voice or delayed alarm delivery | **Settings -> Apps -> J.A.R.V.I.S. -> Battery -> Unrestricted** | App operates under strict OS battery limits; foreground voice runs only while active |

---

## Android 13–16 "Restricted Setting" Note for Sideloaded APKs

Because APK installs from GitHub Actions (`app-debug.apk`) are sideloaded outside the Google Play Store, **Android 13–16 blocks Accessibility Service and Notification Access toggles by default** with *"Restricted setting — For your security, this setting is currently unavailable"*:
1. Enable **Allow restricted settings** once on your Galaxy A17:
   - Open **Settings -> Apps -> J.A.R.V.I.S.**
   - Tap the **three-dot menu (`⋮`)** in the top-right corner.
   - Tap **Allow restricted settings** and authenticate with fingerprint/PIN.
2. Return to **Accessibility -> Installed apps -> J.A.R.V.I.S.** or **Special access -> Notification access** and toggle it **On**.

---

## Built-In Privacy & Safety Guardrails
- **Continuous Awareness Controls**: Inside **Settings -> Permissions** or the **Permissions Wizard**, you can toggle Continuous Phone Awareness ON/OFF, **Pause 1h** / **Resume**, and toggle individual apps (including Samsung One UI Home `com.sec.android.app.launcher`, Chrome, WhatsApp, Instagram).
- **Password & Secure-Window Protection**: `JarvisAccessibilityService` masks `isPassword` fields, refuses typing into password boxes, refuses automation on auth/OTP/CAPTCHA screens, and respects `FLAG_SECURE` when taking screenshots.
- **Single-Use MediaProjection**: On Android 14–16, `MediaProjection` tokens are single-frame, cleared immediately after capture (`needsReauth` flag prompts honestly if another fallback frame is needed), and run inside an explicit `foregroundServiceType="mediaProjection"` notification.
- **No Secret Saving**: OTPs, PINs, passwords, payment card numbers, and API keys are automatically redacted from UI snapshots, notification captures, logs, and refused if submitted to Assistant Memory.
