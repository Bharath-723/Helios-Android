# HELIOS Android

**HELIOS** (*Hybrid Extensible Language Intelligence Operating System*) is a privacy-first hybrid AI assistant for Android built with **Kotlin**, **Jetpack Compose**, **MVVM**, **Room**, **CAHRA** (*Context-Aware Hybrid Routing Agent*), **LiteRT-LM** on-device inference, **Firebase Authentication / Cloud Firestore**, and an **OpenAI-compatible SSE cloud client**.

---

## Architecture Overview

- **Presentation (`presentation/`)**: Jetpack Compose Material 3 conversation UI (`HeliosScreen`), `ChatViewModel` (`StateFlow` + lifecycle-aware collection + 50 ms `StreamingTokenBatcher`), `AuthDialog`, `CloudSettingsDialog`, and `LocalModelManagerDialog`.
- **Agent & Routing (`domain/agent/`)**:
  - **Deterministic Orchestration (`DefaultAgentOrchestrator`)**: Request validation -> rule-based intent classification/planning -> allowlisted execution policy -> result verification.
  - **CAHRA Privacy-Aware Router (`DefaultCahraRouter`)**: Selects `TOOL_EXECUTION`, `LOCAL_MODEL`, or `CLOUD_MODEL` (fail-closed for `SENSITIVE` and `UNCLASSIFIED` prompts unless explicitly permitted; signed-out cloud calls are blocked).
- **Local Persistence & On-Device LLM (`data/local/`)**:
  - **Room (`HeliosDatabase`)**: Offline-first local storage for chat history with versioned schema JSONs in `app/schemas/`.
  - **LiteRT-LM (`LiteRtLmLocalModelExecutor`)**: On-device streaming inference with user-imported `.litertlm` model files validated via SHA-256 checksum.
- **Firebase Auth, Firestore & Cloud SSE (`data/auth/`, `data/firestore/`, `data/remote/cloud/`)**:
  - Email/Password and Credential Manager Google Sign-In via Firebase Authentication (`AuthRepository`).
  - User profile & cloud preferences (`users/{uid}` and `users/{uid}/settings/cloud_preferences`) stored in Firestore database `default` protected by strict owner-only [firestore.rules](firestore.rules).
  - OpenAI-compatible `POST /v1/chat/completions` streaming client (`OkHttpCloudModelExecutor`) attaching Firebase ID tokens strictly in RAM.

---

## Security & Privacy Guarantees

- **Zero server secrets in the APK or repository**: Gemini API keys and backend credentials belong exclusively in the separate backend proxy, never in Android code, `BuildConfig`, resources, or properties.
- **Volatile ID tokens**: Firebase ID tokens are retrieved on demand in RAM via `SessionCloudAccessTokenProvider` and cleared on sign-out — never written to Room, `Properties`, `SavedStateHandle`, or logs.
- **HTTPS-only in release builds**: [CloudEndpointConfig](app/src/main/java/com/helios/mobile/domain/cloud/CloudEndpointConfig.kt) rejects cleartext HTTP for all remote hosts; loopback HTTP (`127.0.0.1` / `localhost`) is allowed only in debug builds via [app/src/debug/res/xml/network_security_config.xml](app/src/debug/res/xml/network_security_config.xml) for USB `adb reverse` testing.
- **Conservative CAHRA privacy policy**: Cloud processing and `UNCLASSIFIED` cloud routing are disabled by default.

---

## Local Development Setup

### 1. Android SDK Configuration

Copy the template and configure your local Android SDK path (already gitignored):

```bash
cp local.properties.example local.properties
```

### 2. Firebase Configuration (`google-services.json`)

Actual Firebase project configuration (`app/google-services.json`) is excluded from this public repository.

1. Create or open a Firebase project in the [Firebase Console](https://console.firebase.google.com/) and register Android package `com.helios.mobile` (add your debug/release SHA-1 and SHA-256 fingerprints for Google Sign-In).
2. Enable **Email/Password** and **Google** providers under Firebase Authentication.
3. Enable Cloud Firestore (`default` database) and deploy [firestore.rules](firestore.rules).
4. Download `google-services.json` from Firebase Console (or copy [app/google-services.json.example](app/google-services.json.example) with your project values) into `app/google-services.json` (gitignored).

### 3. On-Device Model Setup (Optional)

Model weights (`.litertlm`, e.g., Gemma 3 1B IT INT4) are not bundled in Git or the APK. Import a verified `.litertlm` file at runtime through the **Model** manager dialog in the app using Android's system file picker (`ACTION_OPEN_DOCUMENT`).

### 4. Cloud Backend Proxy Setup (Optional)

To test cloud inference:
1. Run an OpenAI-compatible SSE backend supporting Firebase ID-token Bearer verification (`POST /v1/chat/completions`).
2. For debug USB testing, forward the local port (`adb reverse tcp:8080 tcp:8080`) or deploy your backend over **HTTPS**.
3. Open **Cloud** settings in the app, enter your backend URL (`https://...` in release, or `http://127.0.0.1:<port>` in debug), model ID, and opt in to cloud routing policies.

---

## Build & Test Commands

```bash
# Debug APK build and JVM unit tests
./gradlew :app:assembleDebug :app:testDebugUnitTest --no-daemon

# Instrumented tests (with connected Android device / emulator)
./gradlew :app:connectedDebugAndroidTest --no-daemon

# Firestore Security Rules emulator tests
cd firebase-rules-tests
npm install
npx firebase-tools emulators:exec --only firestore "npm test"
```

---

## License

Licensed under the [MIT License](LICENSE).
