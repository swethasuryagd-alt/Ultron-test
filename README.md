# Ultron — Personal Voice Assistant (`com.ultron.assistant`)

Kotlin + WebView personal Android voice assistant (API 26+) with a male voice, owner voice-profile verification, background `AudioRecord` foreground listening, biometric-locked Settings, Gemini streaming replies (never 2.5 models), two-phone ADB control via Termux `RUN_COMMAND`, WhatsApp confirmation messaging, Downloads file sharing, custom dictionary, reminders, and speakerphone call attendance.

## Build

```bash
gradle assembleDebug
```

Or push to GitHub to run `.github/workflows/android.yml` and download `ultron-debug-apk`.

## Replacing the Frontend HTML

`Ultron-frontend-v15.html` was not attached during generation, so `app/src/main/assets/ultron.html` implements the black, gold (`#FFD400`), and red (`#FF2430`) neon layout wired to `window.UltronAndroid` (`send`, `setMode`, `startService`, `openSettings`, `action`). You can replace `app/src/main/assets/ultron.html` directly once you have the file.
