# J.A.R.V.I.S. Personal Android Assistant

An independent, clean-room, online-only **J.A.R.V.I.S.** personal Android assistant built natively in **Kotlin + Jetpack Compose**, targeting **Samsung Galaxy A17 (`SM-A176B`, `arm64-v8a`, 6 GB RAM)** on **Android 16 (API 36)** under the **MIT License**.

Built specifically for a **phone-only workflow** with **GitHub** and **GitHub Actions** (`₹0` budget wherever practical) — no laptop, desktop, Termux, or offline/local AI inference required.

---

## Implemented Capabilities (Phases 1–8)

1. **Unified Obsidian Home Screen & 3D White-Particle Human Face**
   - Central `ParticleHumanFace` point-cloud human head silhouette rendered in pure white particles over an obsidian HUD backdrop (`#05070B`), subtly reacting to **Idle**, **Listening**, **Thinking**, and **Speaking** states without emojis, cartoons, robots, or neon outlines.
   - Single central workspace combining voice controls, live chat transcript, expandable Agent Activity cards, and quick sheets for AI routing, permissions, agents, and memory/notes/reminders.

2. **Online-Only Multi-Provider AI Brain & Encrypted Key Vault**
   - Supports **OpenAI**, **Groq**, **Google Gemini**, **Anthropic**, **OpenRouter**, **xAI / Grok**, **OmniRoute Gateway** (endpoint, API key, model routing, fallback routing), and **Custom OpenAI-Compatible** endpoints.
   - Multiple API keys per provider with round-robin balancing, capability matching (`Chat`, `Voice`, `Vision`, `Reasoning`, `Tools`), automatic fallback on rate limits (`429`), quota exhaustion (`402`), auth/service errors, and network failures.
   - **Android Keystore AES-256-GCM** encrypted key vault (`EncryptedKeyVault`) with `SecretRedactor` scrubbing keys across logs, diagnostics, transcripts, and Room storage (`allowBackup="false"`).

3. **Hands-Free Voice Interaction & Real-Time Barge-In**
   - Foreground microphone service (`JarvisVoiceService`) with persistent Android 16 status notification.
   - Low-power VAD (`VoiceActivityDetector`) + `"Hey JARVIS"` wake-phrase matching (`WakePhraseMatcher`) + Android `SpeechRecognizer` STT + `TextToSpeech` natural spoken replies + Acoustic Echo Canceler-assisted real-time **barge-in interruption**.

4. **Independent AI Agents, Tool Sandbox & Web Research**
   - `AgentOrchestrator` managing concurrent built-in agents (**Research**, **Browser**, **WhatsApp**, **Instagram**, **Reminder**, **Phone Operator**, **File Management**) plus user-created **Custom Agents** with per-agent prompts and tool allowlists.
   - Inline expandable **Agent Activity Dashboard** on the Home Screen with live progress, tool call trail, outputs/errors, and **Pause / Resume / Cancel** controls.
   - `ToolSandbox` capability enforcement + `ApprovalGate` confirmation dialogs for sensitive or externally visible actions + SSRF-hardened `WebResearchEngine` (private/loopback/metadata IP blocking + redirect hop validation).

5. **Android Phone Automation, Screen Understanding & Permissions**
   - `JarvisAccessibilityService` for permitted UI-tree inspection, element tapping, typing (blocking password fields & auth/CAPTCHA challenges), scrolling, global navigation, and Android 11+ verified screenshots.
   - `ScreenUnderstandingEngine` powered by Google **ML Kit Text Recognition** (on-demand image/capture OCR respecting `FLAG_SECURE` and MediaProjection foreground consent).
   - Guided Permission Inspector (`PermissionsSheet`) explaining every permission and keeping declined optional permissions non-blocking.

6. **Room SQLite Persistence, Memory, Notes, Reminders & Background Scheduling**
   - Room database (`JarvisDatabase`, version 2 with safe `MIGRATION_1_2`) persisting multiple conversations, messages, explicit assistant memories (strictly blocking accidental saving of passwords/OTPs/PINs/API keys/cards), notes, reminders, and agent execution history across restarts & reboots.
   - `NaturalLanguageReminderParser` supporting relative, absolute, and recurring English schedules in the device timezone with ambiguity confirmation dialogs.
   - `ReminderScheduler` (`AlarmManager` exact/inexact fallback), `BootReceiver` reboot/timezone recovery, and periodic `WorkManager` maintenance (`ReminderMaintenanceWorker`).

---

## Project Structure

```text
jarvis-android/
├── .github/workflows/build-apk.yml   # GitHub Actions CI: clean, testDebugUnitTest, lintDebug, assembleDebug
├── app/
│   ├── schemas/                      # Exported Room database schemas (v2)
│   ├── src/main/java/com/jarvis/assistant/
│   │   ├── ai/                       # Provider clients, router, error mapper, encrypted repo
│   │   ├── agents/                   # AgentRegistry, AgentOrchestrator, ToolSandbox, ApprovalGate, WebResearchEngine
│   │   ├── automation/               # AccessibilityService, ScreenUnderstandingEngine, ML Kit OCR, NotificationPolicy
│   │   ├── data/local/               # Room entities, DAOs, database & migrations, persistence repository
│   │   ├── domain/model/             # Core immutable models & enums
│   │   ├── scheduling/               # Natural-language parser, AlarmManager, BootReceiver, WorkManager
│   │   ├── security/                 # AES-256-GCM EncryptedKeyVault & SecretRedactor
│   │   ├── ui/                       # Compose Obsidian HUD, ParticleHumanFace, Agent Dashboard, Sheets
│   │   └── voice/                    # Foreground VoiceService, VAD, STT, TTS, WakePhrase & Barge-In
│   └── src/test/java/                # 11 unit & Robolectric test suites (34 @Test cases)
├── docs/                             # Installation, API Setup, Permissions, Troubleshooting, QA & Traceability
├── LICENSE                           # MIT License
└── NOTICE.md                         # Clean-room attribution & dependency notices
```

---

## Phone-Only APK Build via GitHub Actions

1. Upload the project files to your GitHub repository (see [`../docs/INSTALLATION_GUIDE.md`](./docs/INSTALLATION_GUIDE.md)).
2. Open the **Actions** tab on GitHub and run **Build J.A.R.V.I.S. Android APK** (`build-apk.yml`).
3. Download **`jarvis-debug-apk`** directly onto your **Samsung Galaxy A17 (Android 16)** and install it.

---

## Documentation

- [Installation Guide (Phone-Only GitHub Actions)](./docs/INSTALLATION_GUIDE.md)
- [AI Provider & API Key Setup Guide](./docs/API_SETUP_GUIDE.md)
- [Android 16 & Samsung One UI Permissions Guide](./docs/PERMISSIONS_GUIDE.md)
- [Troubleshooting Guide](./docs/TROUBLESHOOTING.md)
- [Galaxy A17 Physical Testing Checklist](./docs/GALAXY_A17_TESTING_CHECKLIST.md)
- [Phase 8 Final QA & Security Report](./docs/FINAL_QA_REPORT.md)
- [226-Requirement Traceability Matrix](./docs/REQUIREMENTS_TRACEABILITY_226.md)
