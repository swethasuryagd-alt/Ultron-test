# Setup Guide: Shizuku, Termux Fallback, Phone 2/3 Companion & Email OAuth

## 1. Shizuku (for `KEYCODE_SLEEP`, `KEYCODE_WAKEUP`, and `am force-stop`)
1. Install **Shizuku** from Google Play or GitHub.
2. Enable **Developer Options → Wireless Debugging** on your phone.
3. Pair and start Shizuku using Wireless Debugging (no root required).
4. Open **Ultron → Settings (fingerprint) → System Services & Shizuku → Request Shizuku** and grant permission.
5. Note: Ultron only ever runs allow-listed commands (`input keyevent 223/224`, `am force-stop <pkg>`, `echo ultron_ok`).

## 2. Termux `RUN_COMMAND` Fallback (Optional)
Used **only** when Shizuku is not running:
1. Install **Termux** (F-Droid / GitHub build).
2. In Termux, run:
   ```bash
   mkdir -p ~/.termux
   echo "allow-external-apps = true" >> ~/.termux/termux.properties
   termux-reload-settings
   ```
3. In Android Settings → Apps → Ultron → Permissions, enable the Termux `RUN_COMMAND` permission if prompted.

## 3. Phone 2 & Phone 3 Companion App Setup
1. Install `companion-debug.apk` on Phone 2 (and/or Phone 3).
2. Open **Ultron Companion** → tap **Request Call & Notification Permissions**.
3. Tap **Generate New Pairing Token** and note the token + port (`8765`).
4. Tap **Save & Start Companion Service**. The companion binds strictly to `127.0.0.1:8765` (loopback only) so unauthorized Wi-Fi devices cannot reach it.
5. Forward the port over ADB from your computer/hub (or use an encrypted local tunnel):
   ```bash
   adb -s <PHONE_2_SERIAL> forward tcp:8765 tcp:8765
   ```
6. On Phone 1, open **Ultron → Settings (fingerprint) → Phones**:
   - Paste Phone 2's ADB ID, endpoint `http://127.0.0.1:8765`, and the exact pairing token.
   - Tap **Save P2** then **Test P2**. The status dot turns green when authenticated.

## 4. Email OAuth Setup (Never Passwords)
1. Create an OAuth 2.0 Client ID in **Google Cloud Console** and enable the **Gmail API**.
2. Grant scopes `gmail.readonly` and `gmail.send` to obtain an OAuth access token.
3. Open **Ultron → Settings → Email (OAuth Only)** and enter your Client ID, email address, and OAuth access token (stored encrypted in Android Keystore).

## 5. On-Device Object Detection Model
Ultron bundles the official TensorFlow Lite **`efficientdet_lite0_detection_metadata_1.tflite`** model (`app/src/main/assets/models/object_detector.tflite`, 90 COCO classes including `dining table`, `person`, `cell phone`, `book`, `laptop`, `cup`).
- Confidence threshold defaults to `0.50`.
- Small objects (such as pencils and erasers) may be missed or labelled with low confidence.
- To swap in another SSD/EfficientDet PostProcess `.tflite` model, replace `app/src/main/assets/models/object_detector.tflite`.
