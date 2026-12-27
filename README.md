# Ultron — Private Owner-Only Android Assistant

Package: `com.ultron.assistant` · Min SDK: Android 8.0 (API 26) · Target SDK: Android 14 (API 34)

## Key Features
- **Black, Gold, and Red Neon WebView UI** (`app/src/main/assets/ultron.html`), 100% offline with zero third-party fonts or trackers.
- **Strict Local Privacy**: SQLite local vault (`ultron_local.db`), cloud backup disabled (`allowBackup="false"`), zero analytics/ads/telemetry.
- **Owner-Only Voice Verification**: Pure-Kotlin MFCC + pitch + energy + vocal-band DSP engine runs **before** any speech recognition. Until 5 enrolment phrases are saved, Ultron answers nothing. Background noise (fan, TV, music) and unrecognized voices are discarded silently with trace `"Voice not recognised, ignored"`.
- **Gemini Privacy & Retries**: Sends only the owner's question plus up to 1–2 relevant memory lines. Photos and screen text require the Settings switch (`Allow photos and screen text to Gemini`, OFF by default) **and** explicit confirmation (`"Sending this photo to Gemini. Say yes to continue."`). Logs every request in **Data Sent Log**. Retries busy/503 errors 3 times (2s, 4s, 8s) rotating across models before speaking `"Gemini is busy right now. Try again in a minute."`.
- **Settings Fingerprint Lock**: `BiometricPrompt` gates all settings, voice enrolment, ADB slots, Memory, Data Sent Log, and Device Unlock.
- **9-Dot Pattern Unlock**: Interactive 3×3 pattern grid in Settings encrypted with Android Keystore AES-256-GCM. When the owner's voice matches on `"Wake the phone"` / `"Unlock the phone"`, Ultron wakes the screen and replays the pattern via ADB/Shizuku. Mismatched voices get silence.
- **Shizuku + Termux Fallback & 3 ADB Slots**: Phone 1 (in hand), Phone 2, Phone 3 with individual IDs and live status lights.
- **CameraX & Photo Editor**: Live in-app preview, `"What is this"` capture + confirmation, built-in crop/rotate/brightness/contrast editor with Save, plus share-to-editor intent.
- **Calls & Notifications**: `"Attend the call"` (speakerphone + greeting + sentence-by-sentence relay + mute/unmute + end call) and WhatsApp/Instagram notification reading/reply with confirmation.
- **Foreground Listening Service**: Runs with `foregroundServiceType="microphone"`, restarts after errors and reboot, stops on `"Ultron, stop listening"`.

## Build
```bash
gradle assembleDebug
```
Or push to GitHub to run `.github/workflows/build.yml`.
