# Permissions List

## Main App (`com.ultron.assistant`)
| Permission | Purpose |
|---|---|
| `RECORD_AUDIO` | Wake-word detection, owner voice check, and voice enrolment |
| `MODIFY_AUDIO_SETTINGS` | Volume control and speakerphone toggle during calls |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_MICROPHONE` | Continuous foreground listening service |
| `POST_NOTIFICATIONS` | Foreground listener notification and reminder alerts |
| `WAKE_LOCK` | Screen wake (`KEYCODE_WAKEUP` only — never unlocks) |
| `INTERNET` / `ACCESS_NETWORK_STATE` | Owner-requested Gemini calls, Google search, Gmail OAuth, and paired companion phones |
| `USE_BIOMETRIC` | `BiometricPrompt (BIOMETRIC_STRONG)` gate for Settings |
| `WRITE_SETTINGS` | Disable auto-brightness and adjust brightness ±25/255 |
| `CAMERA` | Live CameraX preview, object view, page reading, `"What is this"` |
| `READ_MEDIA_IMAGES` / `READ_EXTERNAL_STORAGE` (maxSdk 32) | User-picked gallery photo inspection & editing |
| `READ_CONTACTS` | Lookup phone number for `"Call <name>"` / `"Text <name>"` (always asks yes first) |
| `CALL_PHONE` / `ANSWER_PHONE_CALLS` / `READ_PHONE_STATE` | Confirmed calls and `"Attend the call"` / `"End the call"` via Telecom API |
| `SEND_SMS` | Confirmed SMS sending only |
| `SET_ALARM` / `SCHEDULE_EXACT_ALARM` | Reminders and alarms |
| `com.termux.permission.RUN_COMMAND` | Optional fallback ONLY when Shizuku is not running |
| `BIND_ACCESSIBILITY_SERVICE` | `GLOBAL_ACTION_HOME`, play media button, lock-screen fallback, and `"What's on the screen"` |
| `BIND_NOTIFICATION_LISTENER_SERVICE` | Read WhatsApp, Instagram, SMS, Gmail metadata locally |

## Companion App (`com.ultron.companion` — Phone 2 & Phone 3)
| Permission | Purpose |
|---|---|
| `INTERNET` | Loopback HTTP listener (`127.0.0.1:8765`) for paired Phone 1 commands |
| `FOREGROUND_SERVICE` / `FOREGROUND_SERVICE_SPECIAL_USE` | Keeps authenticated companion listener alive |
| `POST_NOTIFICATIONS` | Ongoing service notification |
| `ANSWER_PHONE_CALLS` / `READ_PHONE_STATE` | Answer / end calls on Phone 2 or Phone 3 |
| `MODIFY_AUDIO_SETTINGS` | Speakerphone and volume control |
| `WAKE_LOCK` | Wake screen only (stops at lock screen) |
