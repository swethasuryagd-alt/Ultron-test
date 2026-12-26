# Ultron Phone Tests (in order)

Install `dist/app-debug.apk` (or build with GitHub Actions `gradle assembleDebug`), grant permissions (Microphone, Notifications, Contacts, Phone, Media/Files), and allow the battery optimisation exemption prompt on first run.

1. **Hi gets a reply**
   - Verify the silent low-importance notification shows **`Ultron is listening`** (no sound, no start beep).
   - Say or type **`Hi`**.
   - Watch the red-and-yellow ring animate: **`Listening...` → `Heard you` → `Thinking` → `Speaking`**.
   - Confirm Ultron replies with a male voice within seconds (streaming before the full reply finishes).
   - Check the **Live Pipeline Trace** shows timestamped `Input`, `Route`, `Action`, the active mode (`NORMAL`), the exact model used (`gemini-3.5-flash-lite` or `gemini-3.5-flash`, never 2.5), and the HTTP status code.
   - If the Gemini API key is missing, confirm Ultron says once: **`Add your Gemini key in Ultron Settings.`**

2. **Increase volume changes the level and says it**
   - Say **`Increase volume`**.
   - Confirm the media volume increases on the phone (via ADB slot 1 if configured, plus local `AudioManager` on Phone 1).
   - Confirm Ultron reports the exact level — e.g. **`Volume is now at level 7 of 15.`** (never a percentage).
   - Also test **`What time is it`**, **`What is the date`**, and **`Battery level`** (answered immediately without calling Gemini).

3. **Enrol voice**
   - Open Ultron **Settings** (authenticate with fingerprint).
   - Tap **`Enrol my voice`** and say the 5 short phrases shown on screen.
   - Confirm SQLite profile status updates to **`Enrolled (5 samples, ...)`**.
   - Confirm **`Re-enrol`** overwrites the single owner profile cleanly.

4. **A command from another voice is ignored**
   - Have a different person speak a command near the mic.
   - Confirm the **Live Pipeline Trace** logs **`Security: [...] Ignored non-owner voice`**.
   - Confirm Ultron does **not** transcribe it, act on it, or reply.

5. **Close the app and check the mic still responds**
   - Confirm the silent **`Ultron is listening`** notification is visible.
   - **Swipe Ultron away from Recents** (close the app completely) and turn off the screen.
   - Wait 15 seconds and say **`What time is it`** or **`Ultron, what is 12 plus 15?`**.
   - Confirm Ultron still hears you, verifies your voice, and speaks the answer aloud.
   - Reboot once to confirm `BootReceiver` restarts listening automatically (if mic permission is granted).
   - Say **`Ultron, stop listening`** to stop the loop (and verify it also pauses at `<= 30%` battery when not charging).

6. **Settings asks for fingerprint**
   - Test every entry point: (a) top **gear icon**, (b) top **menu icon → Settings**, (c) bottom **Settings** tab, (d) voice command **`open settings`**, and (e) `adb shell am start -n com.ultron.assistant/.SettingsActivity`.
   - With no fingerprint enrolled: confirm it shows **`Add a fingerprint in your phone's security settings to open Ultron Settings.`** and stays closed.
   - With a fingerprint enrolled: fail once → confirm Settings stays closed and shows **`Fingerprint not recognised.`** Fail 5 times → confirm 30-second lockout.
   - Authenticate cleanly and verify **`Require fingerprint for Settings`** is ON by default.

7. **Attend the call**
   - In Settings, verify the owner's saved call message defaults to **`Please come to the canteen`** (also test updating it by voice: **`Set call message to I am busy right now`**).
   - Place an incoming call from another phone and say **`Attend the call`**.
   - Confirm Ultron answers, turns on speakerphone, speaks **`This is Surya's assistant. Surya is busy. Please call later.`** followed by the saved message, and ends the call.
   - Note: the caller hears the speakerphone voice, and call routing depends on the phone.

8. **Send a WhatsApp message with confirmation**
   - Enable **Ultron Send Helper** in Android Accessibility Settings.
   - Say **`Send a WhatsApp message to <contact name> saying hello`**.
   - Confirm Ultron shows a confirmation card and asks to confirm **before** sending.
   - Confirm sending (`Confirm` button or say **`Yes`** / **`Send it`**) and verify WhatsApp opens with the message and auto-taps Send via accessibility.
