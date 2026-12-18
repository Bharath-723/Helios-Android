# HELIOS Android — Developer Setup Guide

This guide covers building, configuring, and running **HELIOS Android** (`com.helios.mobile`) locally without exposing private credentials.

---

## 1. Prerequisites

- **Android Studio**: Ladybug / Narwhal or newer supporting **AGP `9.2.1`** and **Gradle `9.4.1`**
- **JDK**: Java 17+ toolchain matching Android Gradle Plugin `9.2.1`
- **Kotlin / Toolchain Versions** (pinned in [gradle/libs.versions.toml](file:///D:/Projects/HELIOS-Android/gradle/libs.versions.toml)):
  - AGP `9.2.1`, Kotlin `2.2.10`, KSP `2.3.15`, Compose BOM `2026.12.00`, Room `2.8.5`, LiteRT-LM `0.16.1`, OkHttp `5.5.1`, Firebase BoM `34.19.0`
- **Target Hardware / Emulator**: Android 8.0+ (`minSdk = 26`, `targetSdk = 36`); physical reference device tested: Realme RMX3521 (Android 14 / API 34, 8 GB RAM, `arm64-v8a`).

---

## 2. Repository Configuration (Gitignored Secrets)

1. **Android SDK Path (`local.properties`)**:
   Copy [local.properties.example](file:///D:/Projects/HELIOS-Android/local.properties.example) to `local.properties` (gitignored) and point `sdk.dir` to your local Android SDK.
2. **Firebase Project Config (`app/google-services.json`)**:
   - Create or use your Firebase project (replace `<YOUR_FIREBASE_PROJECT_ID>` and `<YOUR_ANDROID_APP_ID>` placeholders).
   - Register package `com.helios.mobile` and add your debug/release SHA-1 and SHA-256 signing fingerprints in Firebase Console (required for Google Sign-In).
   - Enable **Email/Password** and **Google** authentication providers.
   - Enable **Cloud Firestore** (database ID `default`) and deploy [firestore.rules](file:///D:/Projects/HELIOS-Android/firestore.rules).
   - Download `google-services.json` from Firebase Console (or fill [app/google-services.json.example](file:///D:/Projects/HELIOS-Android/app/google-services.json.example)) and save as `app/google-services.json` (gitignored).

---

## 3. Build & Installation

```powershell
# Build debug APK
.\gradlew.bat :app:assembleDebug --no-daemon

# Install onto USB-connected device (with ADB debugging enabled)
adb install -r app\build\outputs\apk\debug\app-debug.apk
```

Offline cached builds:
```powershell
.\gradlew.bat :app:assembleDebug --offline --no-daemon
```

---

## 4. On-Device Local Model Setup (Supported CPU Baseline)

HELIOS does **not** bundle `.litertlm` model weights inside Git or the APK.

1. Obtain `gemma3-1b-it-int4.litertlm` independently (`584,417,280` bytes; expected SHA-256 `1325ae366d31950f137c9c357b9fa89448b76998180c08ceaca78bba98be`) and place it in device Downloads or accessible storage.
2. Open HELIOS → tap the **`Model`** header chip → **`Import Model`** (uses Android Storage Access Framework `ACTION_OPEN_DOCUMENT`).
3. HELIOS verifies the **SHA-256 checksum**, copies the model into app-private `files/models/`, and displays **`Model: Installed`**.
4. Tap **`Load CPU Model`** (`Model: CPU Ready`).
   > **Note**: **CPU (`Backend.CPU()`) is the sole supported baseline.** Any GPU backend toggle (`Backend.GPU()`) is experimental only and not recommended for production use on Adreno 610 / Snapdragon 680.

---

## 5. Authenticated Local Cloud Backend Setup (Optional)

Permanent Gemini API keys live strictly in the separate FastAPI proxy (`HELIOS-CLOUD-BACKEND`), never in HELIOS Android.

1. In your backend directory, set placeholder environment variables in `.env` (never commit `.env`):
   - `HELIOS_GEMINI_API_KEY=<YOUR_GEMINI_API_KEY>`
   - Firebase Admin / ADC credentials for `<YOUR_FIREBASE_PROJECT_ID>`
2. Start the FastAPI backend locally on port `8080` and verify `GET http://127.0.0.1:8080/health` returns `HTTP 200`.
3. Map USB port forwarding to the connected Android device:
   ```powershell
   adb reverse tcp:8080 tcp:8080
   adb reverse --list
   ```
4. Ensure the Android device has active internet (`Wi-Fi` or cellular `VALIDATED`), sign in via **`Account: Sign in`** in HELIOS, open **`Cloud`**, set Base URL to `http://127.0.0.1:8080` (debug builds only; release builds require `https://<YOUR_CLOUD_DOMAIN>`), Model ID to `gemini-3.5-flash-lite` (or configured backend model), and explicitly enable **Cloud** policies as desired.
