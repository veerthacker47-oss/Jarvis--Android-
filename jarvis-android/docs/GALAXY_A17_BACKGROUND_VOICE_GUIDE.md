# J.A.R.V.I.S. Background Voice Assistant & Phone-Unlock Guide (Samsung Galaxy A17 / Android 16)

This guide explains how J.A.R.V.I.S. runs persistently in the background, handles on-device wake-word listening, speaks post-unlock greetings, and respects Android 16 and Samsung One UI security and power boundaries.

---

## 1. Persistent Foreground Voice Service Architecture

- **Headless Runtime (`JarvisRuntimeContainer`)**: All core repositories, `ProviderRouter`, `ConversationEngine`, `JarvisAgentEngine`, `ApprovalGate`, Room v6 persistence, `OnDeviceWakeWordDetector`, `UnlockGreetingManager`, and `VoiceSessionCoordinator` live in an Application-scoped runtime shared across `MainActivity`, `JarvisVoiceService`, `UnlockGreetingReceiver`, and `BootReceiver`.
- **Foreground Microphone Service (`JarvisVoiceService`)**: Declares `FOREGROUND_SERVICE_TYPE_MICROPHONE` in `AndroidManifest.xml` and runs independently of `MainActivity`. Closing or swiping away the UI or switching to apps like WhatsApp does not terminate listening while **Persistent Background Voice Assistant** is enabled.
- **Persistent Transparent Notification**: Displays live listening/paused status and exposes immediate controls:
  - **Talk Now**: Captures a command immediately (even while paused) or interrupts active speech.
  - **Pause / Resume**: Stops audio capture immediately (`AudioRecord` released) without killing the session controls, or resumes standby listening.
  - **Stop**: Stops the foreground service and disables background listening.
- **Never Silent Activation**: Background listening only starts when you explicitly grant `RECORD_AUDIO` and enable **Persistent Background Voice Assistant** in **Settings → Voice**.

---

## 2. Two-Stage On-Device Wake-Word Detection

J.A.R.V.I.S. never streams continuous ambient microphone audio to cloud AI providers:

1. **Stage 1 (Always-Local RAM Buffer + VAD)**: `OnDeviceWakeWordDetector` captures low-duty 16 kHz PCM-16 frames inside a bounded in-memory `LocalPcmRingBuffer` (~2.5 s capacity) and monitors RMS speech onset via `VoiceActivityDetector`.
2. **Stage 2 (Local Verifier)**: Only when speech onset is detected, J.A.R.V.I.S. invokes Android's on-device `SpeechRecognizer` (`createOnDeviceSpeechRecognizer` on Android 12+ when an offline pack is installed, or `EXTRA_PREFER_OFFLINE = true` fallback) to match your configurable wake phrase (default `"Hey JARVIS"`).
3. **Full Command Execution**: Only after the wake phrase matches does J.A.R.V.I.S. capture and dispatch your spoken command through the selected STT provider and `ConversationEngine`.

Check **Settings → Voice → Voice & System Diagnostics** to confirm whether your Galaxy A17 has the strict on-device speech pack installed or is using local `SpeechRecognizer` fallback.

---

## 3. Samsung Galaxy A17 (One UI / Android 16) Setup & Limitations

### Recommended One UI Settings
1. Open **Settings → Apps → J.A.R.V.I.S. → Battery** and select **Unrestricted** (or tap **Configure Battery Settings** inside **Settings → Voice → Voice & System Diagnostics**).
2. Open **Settings → Device care → Battery → Background usage limits**:
   - Ensure **J.A.R.V.I.S.** is **not** inside *Sleeping apps* or *Deep sleeping apps*.
   - Optionally add **J.A.R.V.I.S.** to *Never auto sleeping apps*.
3. Grant **Microphone** (`RECORD_AUDIO`) and **Notifications** (`POST_NOTIFICATIONS`) so ongoing controls, reboot recovery prompts, and off-screen `ApprovalGate` notifications work cleanly.

### Honest Android 16 & Hardware Realities
- **Screen-Off Mic Restrictions**: Unlike privileged system apps with dedicated OEM DSP hotword hardware, standard third-party Android 16 apps—especially under Samsung One UI battery management—may receive zero-filled audio or have background mic capture suspended during deep screen-off sleep. When J.A.R.V.I.S. detects silent/suspended mic frames while the display is off, it updates diagnostics honestly to **Screen-off OS restricted** instead of burning battery in a tight loop. Wake/unlock or tap **Talk Now** in the notification to capture immediately.
- **Phone Calls & Microphone Contention**: `OnDeviceWakeWordDetector` monitors `AudioManager.AudioRecordingCallback` and `AudioManager.mode`. Whenever a cellular/VoIP call (`MODE_IN_CALL`, `MODE_IN_COMMUNICATION`), incoming ringtone (`MODE_RINGTONE`), or another app records audio, wake detection automatically releases the microphone (`Paused (Mic in use)`) and resumes when free.
- **Post-Reboot FGS Restrictions (`BOOT_COMPLETED`)**: Android 14/15/16 strictly restricts starting `foregroundServiceType="microphone"` directly from `BOOT_COMPLETED` when the user has not interacted with the app yet. After a reboot:
  - `BootReceiver` automatically restores alarms, timers, WorkManager background tasks, and sweeps interrupted Room v6 `agent_task_checkpoints` cleanly (`RUNNING` → `INTERRUPTED` while preserving `pendingApprovalJson`).
  - If Android blocks direct microphone FGS launch at boot, J.A.R.V.I.S. updates diagnostics to **Blocked / Recoverable** and posts a **J.A.R.V.I.S. Ready After Restart** notification so one tap restores background listening.

---

## 4. Phone-Unlock Greeting (`ACTION_USER_PRESENT`)

Configure **Settings → Voice → Phone-Unlock Greeting**:
- Triggers strictly on `Intent.ACTION_USER_PRESENT` **after** lock screen authentication completes—never on screen-on while locked.
- Never launches or interrupts `MainActivity` or your current foreground screen.
- **Automatic Respectful Suppression**:
  - Rapid duplicate unlock broadcasts (< 5 seconds).
  - Active cooldown window (Off / 5m / 15m / 30m / 1h).
  - Ringer set to **Silent** or **Vibrate**.
  - **Do Not Disturb** active (`INTERRUPTION_FILTER_PRIORITY`, `ALARMS`, `NONE`).
  - Active phone call or incoming ringtone.
  - Active media/game/communication audio (`isMusicActive` or active playback configurations).
- **Audio Focus**: Uses transient `AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK` and releases focus immediately on completion.
- **Zero-Leak Guarantee**: Only neutral configured greeting text (default `"Welcome back. J.A.R.V.I.S. is ready."`) is spoken; notification bodies, personal messages, and credentials/OTPs are stripped via `UnlockGreetingManager.sanitizeGreetingText`.
