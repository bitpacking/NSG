> 中文版 README：[README.zh-CN.md](README.zh-CN.md)

# NSG - Nikon Smart GNSS (Complete Android Implementation)

A SnapBridge alternative that feeds GPS coordinates from your phone into Nikon Z-series cameras over Bluetooth smart-device mode, so your photos are automatically geotagged.

This project is based on [hurui200320/nsg](https://github.com/hurui200320/nsg) and **completes the Android implementation** (the original author only shipped an Android PoC plus an ESP32 solution). The pairing-protocol reverse engineering comes from [gkoh/furble](https://github.com/gkoh/furble).

> Background: cameras sold in some regions ship with GPS disabled by firmware, and SnapBridge is unstable and battery-hungry. This project turns a ~~spare~~ Android phone into a dedicated GPS device for your camera.

> This repository was forked at version 1.0.1. Later versions are developed with an LLM (Deepseek V4.1 Flash). Since I don't know Android development well enough to rigorously review the code, I don't plan to submit pull requests upstream.

---

## Features

### 1. Automatic SnapBridge DeviceID recovery (core feature)

Once a camera has been paired with SnapBridge, it only accepts SnapBridge's device identity. This app recovers that identity mathematically, so you can **switch freely between this app and SnapBridge without deleting any pairing records**.

The recovery algorithm lives in its own project, [snapbridge-id-extractor](https://github.com/HowenXu/snapbridge-id-extractor) (full explanation and source included). When you tap "Pair New Camera" and the camera already has a pairing record, the app runs that algorithm automatically and connects (progress is shown in the log panel).

### 2. Automatic device-name spoofing

The app auto-generates a device name in SnapBridge's exact format (`Android_<model>_<random>`), so the name shown on the camera matches the SnapBridge style.

### 3. Real GPS injection

- Location (GPS + network) is enabled after connecting; coordinates and accuracy are packed into Nikon GEO payloads written to the camera;
- Battery-aware: coordinates are sent to the camera at the user-configured interval;
- Location is requested only right before each send.

### 4. Background operation and low power

- Foreground service + `START_STICKY`, auto-restart after task removal;
- Requests battery-optimization exemption at startup;
- Keeps running in the background after connecting, sending GNSS coordinates at the user-configured interval or on demand;
- Once the user exits the app, it no longer runs in the background.

### 5. Saved-camera management

- Multiple cameras supported; per-camera actions: Connect, Auto-Extract ID, Set Default, Delete;
- With multiple cameras, pick the "default at startup" one;
- Startup auto-connect keeps waiting for the selected/default camera while the service is running.

### 6. UI and localization

- The main screen is split into status / position / actions sections; logs are merged into the top-right menu;
- The three-dot menu opens the "Settings" page for adjusting the app;
- Language follows the system: Chinese for Chinese locales, English otherwise.

### 7. Compatibility

- Minimum **Android 7 (API 24)** — an old spare phone works great;
- Verified devices: ~~**Huawei Mate 40 Pro**, **Huawei MatePad Pro 10.8**,~~ **OPPO Find X8s**;
- Camera tested: ~~**Nikon Z7 II**~~ **Nikon D850 only**; in theory any ~~Z~~ camera supporting SnapBridge smart-device mode.
- Currently only Bluetooth-mode support is implemented: Z-mount mirrorless cameras and some last-generation DSLRs with Bluetooth.
- If you run into connection problems or any other bugs, or have improvement
  suggestions, please open an issue. I check them periodically.

---

## Usage

### 1. Install

Download the APK (`NSG-v<version>-release.apk`) from [Releases](https://github.com/bitpacking/nsg/releases). On first launch, allow:

- Location permission, including background location;
- Bluetooth permission (to connect);
- Notification permission (foreground service), and allow "lock-screen notifications" in the app's notification settings;
- Battery-optimization exemption (tap "Allow" in the system dialog);
- In app management, set the battery/energy behavior to "unrestricted" / "allow full background activity" (option names vary by phone brand);
- Allow auto-start / associated start for the app in the system app settings (option names vary by brand).

Background location permission: without it, the app cannot obtain a location when started in the background from the quick-settings tile.

### 2. Camera already paired with SnapBridge (most common)

1. Open the app and tap "Pair New Camera";
2. Select your camera from the list;
3. If the camera has a pairing record, the app auto-recovers the SnapBridge DeviceID (progress is shown in the log panel);
4. On success it connects and the status becomes "Ready";
5. Afterwards use "Connect Saved" for quick connects — switching with SnapBridge needs **no pairing deletion**.

> If you run into connection problems, try deleting the pairing record on the camera and unpairing the camera in your phone's Bluetooth settings before reconnecting.

### 3. Brand-new camera

Tap "Pair New Camera", select it, and confirm the system Bluetooth pairing dialog.

### 4. Geotagging

Once connected (status "Ready"), the camera LCD shows a GPS indicator/coordinates, and photos you take carry EXIF location data.

### 5. Background use

After connecting you can go back to the home screen; the app keeps the connection alive via the foreground service and keeps injecting GNSS coordinates. If you swipe the app away it will restart itself in the background, provided auto-start is allowed in system settings. To stop the app for good, choose "Exit app" inside the app.

On some phones, swiping the app away force-stops all of its processes (forceStopPackage), including the foreground service, so the app cannot keep running in the background. You can lock the app in the recent-tasks screen to keep it from being swiped away, or start it from the "Send GNSS" quick-settings tile: the app then posts a foreground notification and does not appear in the recent-tasks list, so it cannot be swiped away by accident.

### 6. Settings

`⋮` (top-right) → "Settings":

- **Chime & sending**: the phone plays a sound after a successful send; you can choose the auto-send interval;
- **Bluetooth scanning & battery**: after the camera disconnects (e.g. the camera is powered off) the app keeps scanning to reconnect; this option pauses scanning once the battery drops below the set level.

Advanced settings (normally no changes needed):

- **Camera-side device name**: the controller name shown on the camera (auto-generated by default, usually no need to change);
- **Fixed device ID**: SnapBridge's full 16-hex identity. Auto-filled after a successful recovery, usually no need to change manually.

Note: if you connect the camera with a classic-Bluetooth-less ESP32 build (e.g. ESP32-S3), you can set its device ID to the one extracted here, letting the ESP32 pose as the phone when talking to the camera.

---

### 7. Other notes

~~Nikon DSLRs (D850) seem to draw noticeably more power when Bluetooth is enabled and the app pushes GNSS coordinates: the camera always drops the Bluetooth link when it sleeps, and every reconnect wakes it up (the top LCD and button backlights come on), which is likely one of the causes of the fast battery drain. The manual GNSS send experience was therefore improved.~~

The camera drops the Bluetooth link when it enters sleep, and the flags in the BLE advertising manufacturer data mark that the camera is in deep sleep. Reconnecting at that point wakes the camera. To save power, the current strategy stops sending coordinates while the camera is detected as asleep, and resumes normally once the camera wakes up.

If you do need to wake the camera, enable the "Wake camera while asleep" option in Settings.

The camera's Bluetooth options also include something like "send while camera is off", which keeps Bluetooth on even when the camera is powered off; set it as needed.

### 8. Version history

- v1.0.0
    * Complete Android implementation as an alternative to Nikon SnapBridge: feeds the phone's GPS coordinates into Nikon Z-series cameras over Bluetooth smart-device mode.
    * Pair a new camera and reconnect saved cameras over BLE + classic Bluetooth.
    * Injects real GPS (GPS + network location) via a low-power foreground service.
    * Automatically recovers SnapBridge's device ID, so switching between this app and SnapBridge needs no pairing deletion.
    * Bilingual UI (Chinese/English) that follows the system language.
    * Requires Android 7 (API 24) or later; tested on Huawei Mate 40 Pro and Huawei MatePad Pro 10.8 with a Nikon Z7 II.

- v1.0.1
    * Localization refactor: inline L10n replaced with standard Android string resources (res/values + values-zh), following the system language for Chinese/English switching.
    * Otherwise the same feature baseline as v1.0.0.
    * Signed with a new key, so an in-place update may fail; uninstall the old version before installing this one.

- v1.1.0
    * Renamed the app to "Nikon Smart GNSS / 尼康智能GNSS" and replaced GPS-related wording in the UI with the more accurate GNSS.
    * Added an app icon (generated with ChatGPT Image2).
    * Redesigned the UI (similar to the iOS version): the main screen uses grouped cards with only a "Send GNSS Coordinates Now" button; other actions moved into the top-right menu.
    * GNSS fixes are now requested only right before each coordinate send.
    * Plays a chime after a successful send.
    * Configurable auto-send interval.
    * Bluetooth reconnect scanning now alternates 5 s on / 5 s off, can pause at low battery, and reconnect logic after a DSLR's Bluetooth drops has been improved.
    * Added an explicit Exit entry; after exiting, the app no longer auto-starts.
    * The notification's "Disconnect" action is now "Send now", and an "Exit app" action was added.

- v1.2.0
    * Improved connection stability.
    * Detects camera sleep; while the camera is asleep, GNSS data is no longer sent to avoid waking it (configurable).
    * Reads the camera battery level and shows it in the banner notification.
    * Shows the app version in Settings.
    * Reads the camera name, serial number, firmware version, and model on connect and logs them.
    * Adds a "Send GNSS" quick-settings tile that can be placed in the system quick settings.
    * Adds camera clock calibration.
    * Fixes several issues.

- v1.2.1
    * Adds feedback for the camera clock calibration.
    * Miscellaneous improvements and fixes.

- v1.2.2
    * Adds an immediate GNSS update after connecting, configurable in Settings.
    * Pairs as a new device when SnapBridge is not installed (the camera must be on its connect-to-new-device screen).
    * Improves waking a sleeping camera.
    * Miscellaneous improvements.

## Known issues

- Currently only Bluetooth-mode support is implemented: Z-mount mirrorless cameras and some last-generation DSLRs with Bluetooth (D850).
- **Do not clear SnapBridge's data or reinstall it**: it would generate a new device identity and you'd need to re-run the auto-recovery;
- Nikon camera LCD has a firmware-level bug displaying fractional minutes (e.g. `51.002'` shown as `51.2'`), but the EXIF coordinates written to photos are correct (see the original project).
- ~~The app has no custom icon~~ — the author is too lazy to make one 😋. If you would like to contribute one, please open an [issue](https://github.com/HowenXu/nsg/issues).
- ~~DSLRs are slow to be found by BLE scanning for a long while after falling asleep.~~ After entering sleep the camera goes silent immediately and only starts advertising again, in bursts, after some time.

## Release builds (CI)

Release APKs are built and published by GitHub Actions.

**How it works**

- Pushing a tag matching `v*` triggers `.github/workflows/release.yml`.
- The workflow decodes the release keystore from repository secrets (the keystore itself is never committed) and runs `./gradlew assembleRelease`, which signs the APK via `signingConfigs.release` fed by `KEYSTORE_PATH` / `KEYSTORE_PASSWORD` / `KEY_ALIAS` / `KEY_PASSWORD` env vars. Signing is enabled only when `NSG_SIGN_RELEASE=true` (set by the release workflow's job env, so other CI jobs and fork PRs without secrets still build unsigned).
- Gradle names the release APK `NSG-v<version>-release.apk`; the workflow verifies it with `apksigner verify` and `zipalign -c` and attaches it to the GitHub Release for that tag.

Local `assembleRelease` builds are always unsigned by design — no keystore setup needed, any clean checkout builds. Every APK is named `NSG-v<version>-<buildType>.apk` (e.g. `NSG-v1.2.2-release.apk`, `NSG-v1.2.2-debug.apk`), so a local release build keeps `-release` in its name but remains unsigned until you sign it. Unsigned APKs cannot be installed directly (`adb install` rejects them); to smoke-test a local release build, sign it yourself:

**Option A — sign the unsigned APK with your own keystore**

```bash
cd android
./gradlew assembleRelease
VERSION=$(grep -m1 -oP 'versionName = "\K[^"]+' app/build.gradle.kts)
APK="app/build/outputs/apk/release/NSG-v${VERSION}-release.apk"
zipalign -p -f 4 "$APK" app-aligned.apk
apksigner sign --ks /path/to/your.keystore --ks-pass pass:STOREPASS --ks-key-alias ALIAS --key-pass pass:KEYPASS --out nsg-local.apk app-aligned.apk
apksigner verify --print-certs nsg-local.apk
adb install nsg-local.apk
```

(`zipalign`/`apksigner` live in the Android SDK build-tools, e.g. `$ANDROID_HOME/build-tools/36.0.0/`.)

**Option B — reproduce the CI signing path with a throwaway test key**

```bash
keytool -genkeypair -keystore /tmp/test.keystore -alias test -keyalg RSA -keysize 2048 -validity 3650 \
  -storepass test123 -keypass test123 -dname "CN=test"
cd android
NSG_SIGN_RELEASE=true KEYSTORE_PATH=/tmp/test.keystore KEYSTORE_PASSWORD=test123 KEY_ALIAS=test KEY_PASSWORD=test123 \
  ./gradlew assembleRelease
# -> app/build/outputs/apk/release/NSG-v<version>-release.apk (signed)
```

Manually dispatched workflow runs (`workflow_dispatch`) also build, verify, and sign, but upload the APK as a workflow artifact instead of publishing a GitHub Release.

**Required repository secrets**

Configure these in **Settings -> Secrets and variables -> Actions**. If any are missing the workflow fails before building instead of publishing a bad APK:

| Secret | Meaning |
| --- | --- |
| `KEYSTORE_BASE64` | Base64 of the release `.keystore`/`.jks` file |
| `KEYSTORE_PASSWORD` | Keystore password |
| `KEY_ALIAS` | Key alias |
| `KEY_PASSWORD` | Key password |

**Releasing**

1. Bump `versionCode`/`versionName` in `app/build.gradle.kts`.
2. Create and push a tag: `git tag v1.0.1 && git push origin v1.0.1`.
3. Download the signed `NSG-v<version>-release.apk` from the generated GitHub Release.
