# Ultron — Personal AI Assistant for Surya

Kotlin + WebView (`assets/ultron.html`) personal AI assistant (`com.ultron.assistant`, Android 8.0 / API 26+) plus paired companion app (`com.ultron.companion`) for Phone 2 and Phone 3.

## Privacy & Safety Guarantees (Never Built)
- **No phone unlock** by any method (PIN, password, pattern, voice, camera, or face). `"Wake the phone"` sends only `KEYCODE_WAKEUP` and stops at the lock screen.
- **No analytics, ads, or crash-reporting SDKs.**
- **No uploads** other than explicit owner-requested Gemini calls, search words, or photo/page/email requests after `"yes"`.
- **Owner voice filtering**: audio is checked against your local 5-sample voice profile before transcription. Non-matching audio is dropped and logged in Trace as `"Voice not recognised, ignored"`.
- **No face recognition**: `"Best photo of me"` ranks owner-selected photos purely by sharpness and lighting.
- **No arbitrary shell execution** exposed to JavaScript (`UltronJsBridge` is strictly typed and allow-listed).
- **Emergency Wipe** stops listening first and removes only Ultron's local data — never the owner's gallery or other apps.

## Build
```bash
gradle assembleDebug
# or with the Gradle wrapper:
./gradlew assembleDebug
```
Outputs:
- `app/build/outputs/apk/debug/app-debug.apk`
- `companion/build/outputs/apk/debug/companion-debug.apk`

## Documentation
- [Permissions List](docs/PERMISSIONS.md)
- [Shizuku, Termux Fallback, Phone 2/3 Companion & OAuth Setup](docs/SETUP_SHIZUKU_AND_COMPANION.md)
- [Features Status: Works vs Needs Extra Setup](docs/FEATURES_STATUS.md)

## Phone Test Checklist (in order)
1. `"Hi"` gets a greeting within about one second.
2. `"Increase volume"` changes the level and reports it.
3. `"Turn off the screen"` turns the screen off.
4. `"Open Instagram"` opens Instagram.
5. A question gets a Gemini answer, with the model (`gemini-3.5-flash-lite` or `gemini-3.5-flash`) shown in Trace.
6. A voice that is not the owner's gets no reply, and Trace shows `"Voice not recognised, ignored"`.
7. Settings asks for a fingerprint (`BIOMETRIC_STRONG`) before it opens.
8. Tapping each mode tile changes tile, orb, and mic colours smoothly; tapping the active tile returns to normal.
9. `"Search Google for ..."` runs while another command is given.
10. `"What is this"` asks `"Sending this photo to Gemini. Say yes to continue."` before uploading.
11. The object view draws boxes and labels from the bundled on-device TFLite model (`efficientdet_lite0`).
12. `"Attend the call on Phone 2"` works after the companion app is installed, permitted, and paired.
