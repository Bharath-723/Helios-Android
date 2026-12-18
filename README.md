# HELIOS Android

**HELIOS** (*Hybrid Extensible Language Intelligence Operating System*) is a local-first, privacy-enforcing hybrid AI assistant for Android (`com.helios.mobile`) built with **Kotlin**, **Jetpack Compose**, **MVVM**, **Room (v3)**, **CAHRA** (*Context-Aware Hybrid Routing Agent*), **LiteRT-LM (`0.16.1` CPU)**, **Firebase Authentication / Cloud Firestore**, and an **OpenAI-compatible SSE cloud client**.

---

## Verified Project Capabilities

- **Presentation & State Management ([docs/ARCHITECTURE.md](docs/ARCHITECTURE.md))**: Material 3 Jetpack Compose UI (`HeliosScreen`), `ChatViewModel` (`StateFlow` + `collectAsStateWithLifecycle()`), generation-ownership cancellation safety, and a `50 ms` `StreamingTokenBatcher`.
- **CAHRA Privacy-Aware Routing (`DefaultCahraRouter`)**: Deterministically routes across `TOOL_EXECUTION`, `LOCAL_MODEL`, `CLOUD_MODEL`, `CLARIFICATION`, `INVALID_REQUEST`, and `UNSUPPORTED`, blocking `SENSITIVE` (without request-scoped consent) and `UNCLASSIFIED` prompts from cloud egress by default.
- **On-Device Inference (`LiteRtLmLocalModelExecutor`)**: Runs SHA-256 verified `.litertlm` weights (`gemma3-1b-it-int4.litertlm`) on **CPU (`Backend.CPU()`)** as the supported baseline (`Backend.GPU()` remains experimental/unsupported for production).
- **7 Deterministic Android System Tools**:
  - Read-only: `capability_info`, `device_info`, `battery_status`, `network_status`, `installed_apps`
  - Two-phase SHA-256 confirmation-gated (`120 s` TTL, single-use): `launch_app`, `clipboard_write`
- **Crash-Resilient Durability (`HeliosDatabase` v3)**: Write-ahead `execution_ledger`, `OnConflictStrategy.ABORT` parent protection, atomic `pending_assistant_responses` transactional outbox, and `StartupRecoveryCoordinator` non-replay reconciliation.
- **Firebase & Authenticated Cloud SSE**: Email/Password & Google Sign-In (`FirebaseAuthRepository`), owner-only Firestore rules (`users/{uid}`, `users/{uid}/settings/cloud_preferences`), and volatile RAM-only Firebase ID-token injection (`OkHttpCloudModelExecutor`) targeting the separate FastAPI Gemini proxy.

---

## Experimental Evaluation Summary (M9)

Detailed results and methodology live in [FINAL_EVALUATION_REPORT.md](benchmarks/reports/FINAL_EVALUATION_REPORT.md) and [benchmarks/results/](benchmarks/results/phase2_closure_summary.json):
- **Automated Regressions**: `249/249` JVM unit tests (`35` suites); `32/32` frozen Phase 1 Android instrumented tests (`11` suites) on Realme RMX3521.
- **100-Case Functional Benchmark (`JVM_HARNESS_SIMULATION` + Reconciled Evidence)**:
  - **`83/100` (`83.0%`)** unadjusted harness correctness (`88/100` / `88.0%` original primary routing accuracy, `60/63` / `95.24%` executable-task completion, `11/11` evaluated privacy-policy compliance, `0` duplicate side effects within evaluated tests).
  - **`95/100` (`95.0%`)** evidence-reconciled correctness (combining harness + targeted/recovery verification, not a 100-case physical-device experiment), retaining **`5/100`** confirmed `RuleBasedTaskPlanner` phrasing failures (`FN-DV-04`, `FN-DV-05`, `FN-NS-02`, `FN-NS-03`, `FN-NS-05`).
- **RMX3521 Device Performance (Snapdragon 680 / Android 14 / 8 GB RAM)**:
  - Read-only system tools (`7` registered tools total): `103.5–490.0 ms` median end-to-end ledger latency.
  - Local Gemma CPU inference: `1,987–2,129 ms` median first chunk, `6,008–13,992 ms` median total latency, `3.677–3.956 chunks/s` median (`tokenizerDecodeTok=null`, not `tok/s`), `~1,707.7 MiB` active decode PSS, `~3.378 s` cancellation settling, and a `181.358 s` / `699`-chunk long-output observation due to unset `maxOutputTokens`.
  - Genuine live cloud proxy & Cloud Run deployment: **`BLOCKED`** externally (skipped manual RMX3521 Firebase sign-in; no GCP billing account); mocked SSE fault suite passed `34/34` within the JVM suite (`249/249`).

---

## Documentation Index

| Document | Contents |
|---|---|
| [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) | System layers, 9 Mermaid sequence/state/flow diagrams, Room v3 & outbox design |
| [benchmarks/reports/FINAL_EVALUATION_REPORT.md](benchmarks/reports/FINAL_EVALUATION_REPORT.md) | Complete M9 methodology, comparative/latency/memory analysis, 12 future-work items |
| [docs/SECURITY.md](docs/SECURITY.md) | Privacy gates, credential isolation, confirmation binding, threat model |
| [docs/SETUP.md](docs/SETUP.md) | SDK setup, gitignored Firebase templates, model import, local proxy instructions |
| [docs/USER_GUIDE.md](docs/USER_GUIDE.md) | Supported prompts, header chips, confirmation UX, recovery banners |
| [docs/TESTING.md](docs/TESTING.md) | JVM/instrumented test commands, dataset validation, benchmark protocol |
| [docs/LIMITATIONS.md](docs/LIMITATIONS.md) | Known planner, memory, single-turn, telemetry, and cloud constraints |
| [docs/PROJECT_STATUS.md](docs/PROJECT_STATUS.md) | Complete M1–M9 milestone ledger |
| [docs/RELEASE_READINESS.md](docs/RELEASE_READINESS.md) | Freeze integrity, publication readiness, and deployment blocker assessment |

---

## Quick Start & Verification

```powershell
# 1. Copy gitignored local configs (never commit real secrets)
copy local.properties.example local.properties
copy app\google-services.json.example app\google-services.json

# 2. Build debug APK & run 249 JVM regression tests
.\gradlew.bat :app:assembleDebug :app:testDebugUnitTest --offline --no-daemon

# 3. Validate frozen M9 benchmark dataset & source manifest SHA-256
powershell -ExecutionPolicy Bypass -File benchmarks\scripts\validate_dataset.ps1
```

Licensed under the [MIT License](LICENSE).
