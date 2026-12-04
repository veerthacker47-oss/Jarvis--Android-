# Samsung Galaxy A17 (`SM-A176B`, Android 16) QA Checklist

Each item below is tagged honestly by where it can be verified:
- **`[CI / JVM]`**: Verified automatically via GitHub Actions (`./gradlew testDebugUnitTest`, `./gradlew lintDebug`, `./gradlew assembleDebug`).
- **`[Physical Galaxy A17 Only]`**: Must be verified by you on your physical Galaxy A17 after installing `app-debug.apk`.

---

## 1. CI Build & Installation
- [ ] `[CI / JVM]` GitHub Actions workflow **Build J.A.R.V.I.S. Android APK** succeeds on `clean`, `testDebugUnitTest`, `lintDebug`, and `assembleDebug`.
- [ ] `[CI / JVM]` `aapt2 dump badging` confirms `package: name='com.jarvis.assistant.debug'`, `targetSdkVersion:'36'`, `native-code: 'arm64-v8a'`.
- [ ] `[Physical Galaxy A17 Only]` Download `jarvis-debug-apk` via mobile browser, extract via Samsung My Files, and install cleanly on SM-A176B (Android 16).

## 2. First-Launch Onboarding & Encrypted API Vault
- [ ] `[Physical Galaxy A17 Only]` First launch opens API Setup onboarding without any hardcoded API keys.
- [ ] `[Physical Galaxy A17 Only]` Add primary provider key (Gemini/Groq/OpenAI/Anthropic/OpenRouter/xAI/OmniRoute/Custom), verify masked preview (`xxxx...xxxx`) and live **Test** latency result.
- [ ] `[CI / JVM]` Verify AES-256-GCM encryption/decryption and `SecretRedactor` scrubbing (`SecretRedactorAndVaultTest`).

## 3. Multi-Provider Routing & Failover
- [ ] `[CI / JVM]` Rate limit (`429`), quota exhausted (`402`), service error (`500`), capability mismatch (`VISION`), and multi-key rotation verified (`ProviderRouterFallbackTest`).
- [ ] `[Physical Galaxy A17 Only]` Disable or invalidate Priority 1 key -> send prompt -> confirm J.A.R.V.I.S. transparently fails over to Priority 2 provider and logs health update.

## 4. Obsidian HUD & 3D White-Particle Human Face
- [ ] `[CI / JVM]` Point cloud anatomy, bounds, and zero non-white colors verified (`HumanFacePointCloudTest`).
- [ ] `[Physical Galaxy A17 Only]` Confirm smooth 60fps Compose rendering on Galaxy A17, white point-cloud human head over obsidian background, and state motion for Standby, Listening, Thinking, and Speaking without cartoon icons or neon glows.

## 5. Voice Mode, Wake Phrase & Real-Time Barge-In
- [ ] `[CI / JVM]` VAD speech onset, silence floor adaptation, and elevated barge-in threshold verified (`VoiceActivityDetectorTest`).
- [ ] `[Physical Galaxy A17 Only]` Grant `RECORD_AUDIO` -> tap Mic -> speak question -> verify live partial transcript -> verify natural TTS reply -> auto-listen follow-up turn.
- [ ] `[Physical Galaxy A17 Only]` Enable **Hands-Free** -> confirm persistent Android 16 foreground notification -> say **"Hey JARVIS, what time is it?"** -> interrupt J.A.R.V.I.S. mid-sentence by speaking again -> confirm TTS stops immediately and listens to your new command.

## 6. Independent Agents, Sandbox & Web Research
- [ ] `[CI / JVM]` ToolSandbox enforcement, ApprovalGate blocking, SSRF/redirect blocking, and concurrent pause/resume/cancel verified (`AgentRegistryAndSandboxTest`, `WebResearchAndOrchestratorTest`).
- [ ] `[Physical Galaxy A17 Only]` Launch Research Agent + create a Custom Agent -> expand inline **Agent Activity Dashboard** card on Home Screen -> verify live progress bar, tool logs, Pause/Resume/Cancel, and approval prompt before external actions (e.g. WhatsApp/Instagram).

## 7. Accessibility, Permissions & ML Kit Screen OCR
- [ ] `[CI / JVM]` Permission state tracking, optional decline isolation, password/OTP/CAPTCHA refusal, and safe file containment verified (`PermissionsAndScreenUnderstandingTest`, `DeviceAutomationBridgeTest`).
- [ ] `[Physical Galaxy A17 Only]` Enable **Allow restricted settings** -> activate **Accessibility Service** -> ask J.A.R.V.I.S. to read current screen or tap a non-sensitive button -> confirm accurate post-action check.
- [ ] `[Physical Galaxy A17 Only]` Trigger on-demand **Screen Capture (MediaProjection)** consent -> run ML Kit OCR on a visible article -> verify `FLAG_SECURE` banking/password app refuses capture safely.

## 8. Room Persistence, Memory, Notes & Conversations
- [ ] `[CI / JVM]` Room CRUD, search, v1->v2 migration, secret rejection (`OTP`/`API key`/`password`), and memory vs chat isolation verified (`JarvisDatabaseAndMemoryTest`).
- [ ] `[Physical Galaxy A17 Only]` Create 2 chat sessions, save a note & memory, try saving `"my otp is 123456"` (must be refused), force-close app from Recents, reopen -> verify all data persists.

## 9. Natural-Language Reminders, Reboot & Force-Stop Handling
- [ ] `[CI / JVM]` Relative/absolute/recurring English parsing, timezone handling, `AlarmManager` exact/inexact fallback, `BootReceiver`, and `WorkManager` maintenance verified (`NaturalLanguageReminderParserTest`, `ReminderSchedulerAndReceiversTest`).
- [ ] `[Physical Galaxy A17 Only]` Schedule `"Remind me in 2 minutes"` and `"Remind me tomorrow at 7 AM"` -> confirm notification & **Complete** quick action -> test reboot recovery (schedule future reminder, reboot Galaxy A17, verify reminder remains active and fires or marks `Missed` honestly if overdue).
