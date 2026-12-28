# Ultron Feature Status

## Works Out of the Box (Once Built & Permissions Granted)
- Black, gold & red neon WebView UI (`assets/ultron.html`) with animated orb, mic ring, `"Hello Surya!"`, hamburger menu, bell badge, bottom bar (`Home`, `Chat`, `History`, `Tasks`, `Profile`), Auto Scroll toggle, and gold/red send button.
- Four smooth-transition mode tiles (`GAME`, `CLASS`, `PROFESSIONAL`, `FRIEND`) toggling back to `NORMAL`.
- Local <1s commands: greetings (`"Hi"`), time, date, battery, volume (±1 step reporting only real changes), brightness (±25/255 after disabling auto-brightness, requires `WRITE_SETTINGS`), open apps (`"Open Instagram"`), Maps (`"Go to Chennai"`), reminders/alarms, local memory save/search/recall, daily summary.
- Calm male English TTS with sequential non-overlapping queue, mute/unmute, and stop speaking.
- Foreground listening service with adaptive loudness threshold, ~400 ms silence detection, `"Ultron, stop listening"`, and parallel clip processing.
- Local 5-sample owner voice enrolment + pre-transcription spectral/pitch check (approximate matching; drops non-matching voices and logs `"Voice not recognised, ignored"`).
- `BiometricPrompt (BIOMETRIC_STRONG)` fingerprint gate on Settings (gear icon, menu, tab, and voice command).
- Concurrent coroutine multitasking (`TaskManager`) with running/history Tasks page and Cancel button.
- Background web search sending only search words, clickable links in Chat, `"Surya, I found it."`, `"Open the first result"`.
- Streaming Gemini client (`gemini-3.5-flash-lite` -> `gemini-3.5-flash`, `v1beta` -> `v1` on 404, 503 backoff 2/4/8s, empty-key & busy spoken once, max 2 memory lines, never speaks technical errors).
- CameraX live preview with Capture/Close, bundled TFLite `efficientdet_lite0` object detection (boxes, labels, confidence %, 0.50 threshold, FPS, side counts panel, Tracking/Analysis buttons).
- `"What is this"` single-shot photo capture showing confirmation prompt `"Sending this photo to Gemini. Say yes to continue."` before upload.
- On-device ML Kit OCR page reading with word-position underlines (handwritten/angled disclaimer shown).
- Gallery Lab: object boxes, `"Find photos with a table"`, OCR underlining, `"Pick the best photo of me"` sharpness + lighting ranking (no face recognition).
- Photo Editor: rotate 90°, crop 4:3, brightness, contrast, live preview, Save Copy (keeps original intact).
- Room local DB, Data Sent log, Trace diagnostics, Emergency Wipe (stops listening first; never touches user gallery).

## Needs Extra Setup / Android Platform Limits
- **Gemini answers & photo/page Gemini features**: require owner's Gemini API key in Settings.
- **`Turn off the screen` (`KEYCODE_SLEEP`) & `Close Instagram` (`am force-stop`)**: require Shizuku (or optional Termux `RUN_COMMAND` fallback). Without them, Ultron uses Accessibility `GLOBAL_ACTION_LOCK_SCREEN` (API 28+) or opens App Info.
- **`Go to home`, `Play a song` button click, `What's on the screen`**: require enabling **Ultron Accessibility** in Android Settings.
- **Notifications page & confirmed replies**: require enabling **Notification Access** for Ultron in Android Settings.
- **Call answering / hanging up**: uses Android Telecom API (`ANSWER_PHONE_CALLS`). Some OEMs/carriers restrict third-party call answering; Ultron states honestly if blocked. Never records or uploads call audio.
- **Phone 2 & Phone 3 remote actions**: require installing `companion-debug.apk`, granting permissions, matching the pairing token, and connecting the endpoint (`adb forward` or HTTPS tunnel).
- **Email check / read / send**: requires owner's Google Cloud OAuth Client ID and OAuth access token (never stores passwords).
- **Owner voice matching**: on-device DSP verification is **approximate** and may occasionally reject the owner in loud noise or accept very similar voices. It never replaces strong biometric lock.
- **Small object detection**: `efficientdet_lite0` can miss small items such as pencils and erasers or label them below 0.50 confidence.
