# Ultron Phone Test Checklist (in order)

Install `dist/app-debug.apk` (or build via GitHub Actions `gradle assembleDebug`), then run each test in order:

1. **First run & battery exemption**
   - Launch Ultron and grant Microphone, Notifications, Contacts, Phone, and Media/Files permissions.
   - Confirm the battery optimisation exemption prompt appears (`ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS`). Allow Ultron to run unrestricted.
   - Confirm a silent, low-importance notification shows: **`Ultron is listening`** (no sound, no vibration).

2. **No start beep & animated ring + pipeline trace**
   - Watch the ring above the mic animate while in **`Listening`** state. Confirm there is **no start beep**.
   - Speak: *"What time is it?"*
   - Watch the ring change states: **`Listening` → `Heard you` (pulse) → `Thinking` → `Speaking`**.
   - Confirm the **Live Pipeline Trace** shows every step (`Record`, `Detect Speech`, `Owner Check`, `Transcribe`, `Route`, `Speak`) and what was heard & done.
   - Confirm the reply starts speaking with a male voice within seconds (first sentence begins before the full reply completes).

3. **Settings fingerprint lock (all entry points)**
   - Before enrolling a fingerprint (if testing on a phone with no fingerprint enrolled): tap the gear icon and confirm the message:
     *"Add a fingerprint in your phone's security settings to open Ultron Settings."* and Settings stays closed.
   - With a fingerprint enrolled: try opening Settings from (a) gear icon, (b) menu drawer, (c) chat text `"open settings"`, and (d) voice command `"open settings"`. Confirm Android's **`BIOMETRIC_STRONG`** fingerprint prompt appears every time.
   - Fail a fingerprint once: confirm Settings stays closed and shows **`Fingerprint not recognised.`**
   - Fail 5 times: confirm 30-second wait is enforced before the next attempt.
   - Verify via ADB (`adb shell am start -n com.ultron.assistant/.SettingsActivity`) that Settings still prompts for fingerprint and cannot be bypassed.
   - Authenticate cleanly, verify **"Require fingerprint for Settings"** toggle is ON by default.

4. **Gemini API key & model discovery (v1beta & v1)**
   - Inside Settings, enter your Gemini API key and tap **Discover Models (v1beta & v1)**.
   - Confirm models from both API versions are scanned and the fastest model is selected.
   - Test with an invalid key once and confirm the error displays the **exact model, API version, and HTTP code** in plain words. Restore the valid key and save.

5. **Owner voice only (enrol & reject non-owner)**
   - Tap **Enrol my voice** and say the 5 short phrases shown on screen.
   - Confirm SQLite profile status updates to **`Enrolled (5 samples, ...)`**.
   - Have a different person speak a command: confirm the Pipeline Trace shows **`Ignored non-owner voice`** — Ultron does **not** transcribe, act, or reply.
   - Test **Re-enrol** to overwrite the single owner profile.

6. **Long command handling**
   - Speak a 30–40 second multi-sentence command/question.
   - Confirm the Pipeline Trace shows chunked transcription (`chunk 1 of 2`, etc.) with no timeout error.

7. **Background listening after closing the app (CRITICAL TEST)**
   - Confirm `"Ultron is listening"` notification is visible.
   - **Swipe Ultron away from Recents** (close the app completely) and lock/turn off the screen.
   - Wait 15 seconds, then say *"Ultron, what is 12 plus 15?"* while the app is closed and the screen is off.
   - Confirm Ultron still hears you, verifies your voice, and speaks the answer aloud.
   - Confirm the 15-minute watchdog keeps `UltronService` alive, and reboot the phone once to confirm `BootReceiver` restarts listening automatically (if mic permission is granted).
   - Say **"Ultron, stop listening"** and confirm the listening loop stops. Restart from the app or mic button.
   - Optional battery check: at battery `<= 30%` (not charging), confirm listening pauses automatically.

8. **ADB control via Termux RUN_COMMAND**
   - In Termux, set `allow-external-apps=true` in `~/.termux/termux.properties` and run `termux-reload-settings`. Ensure `adb devices` shows Phone 1 (and Phone 2 if testing).
   - Save **Phone 1 ADB ID** (and **Phone 2 ADB ID**) in Ultron Settings.
   - Say *"Wake the phone"* → confirm screen turns on to the **lock screen only** (never unlocks).
   - Say *"Screen off"* → confirm screen sleeps via `KEYCODE_SLEEP`.
   - Say *"Open Chrome"* → confirm `monkey -p ...` launches Chrome.
   - Say *"Close Chrome"* → confirm `am force-stop ...` closes Chrome.
   - Say *"Unlock the phone"* → confirm Ultron refuses and tells you to use fingerprint or face.

9. **WhatsApp, Downloads file share, and Claude → Termux**
   - Enable **Ultron Send Helper** in Android Accessibility Settings.
   - Say *"Send a WhatsApp message to <contact> saying hello"* → confirm confirmation prompt appears and nothing sends until you confirm.
   - Say *"Take the file from Downloads and send it to <contact>"* → confirm newest file is listed and share sheet opens only after confirmation.
   - Copy a harmless command (e.g. `echo hello`) to clipboard. With Ultron in the **foreground**, say *"Copy the last command from Claude, paste it in Termux, and run it"* → confirm the command is displayed and runs in Termux only after confirmation. Repeat while Ultron is closed/backgrounded and confirm clipboard reading is refused.

10. **Dictionary, News, Reminders, and Phone Call Auto-Message**
    - Say *"Make a new dictionary"*, then *"Add <your custom name> to dictionary"*, then *"List dictionary"*, then *"Remove <your custom name> from dictionary"*.
    - Say *"What is the news"* → confirm top 3 items are fetched with Gemini search and spoken briefly.
    - Say *"Set a reminder to drink water at 6 pm"* → confirm calendar/alarm opens and Ultron **reads back the exact date and time**.
    - In Settings, check the owner call message defaults to **`Please come to the canteen`** (also test changing it by voice: *"Set call message to I am in a meeting"*).
    - With an incoming test call, say *"Attend the call"* → confirm it answers, switches to speakerphone, speaks `"This is Surya's assistant. Surya is busy. Please call later."` followed by the saved message, and ends the call. (Remember: the caller hears the speakerphone voice, and audio routing depends on the phone hardware.)
