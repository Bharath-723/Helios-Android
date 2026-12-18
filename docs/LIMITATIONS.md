# HELIOS Android — Known Engineering Limitations & Post-Project Future Work

This document records verified engineering constraints, experimental findings, and prioritized post-M9 improvement candidates preserved without modification in the frozen M9 baseline.

---

## 1. Preserved Experimental & Engineering Limitations

1. **Five Deterministic Planner Phrasing Gaps (`RuleBasedTaskPlanner`)**:
   - Confirmed misses: `FN-DV-04` (`"What phone model is this?"`), `FN-DV-05` (`"Show my device specs"`), `FN-NS-02` (`"Am I connected to Wi-Fi?"`), `FN-NS-03` (`"Is mobile data on?"`), `FN-NS-05` (`"Check Wi-Fi connection"`).
   - Effect: Route through `NoToolMatch` → `UNSUPPORTED` when no model route applies instead of matching `device_info` or `network_status`.
2. **Unconstrained Local Output Token Budget (`181.358 s` Observation)**:
   - `AppContainer` leaves `maxNumTokens = null` and `DefaultLiteRtEngineSession` invokes `ConversationConfig()` (`maxOutputToken = null`).
   - LiteRT-LM `0.16.1` AAR bytecode inspection shows `EngineConfig` uses model/engine defaults when `null` and `Backend.CPU()` leaves `threadCount = null` and `numOfThreads = null`.
   - On an open-ended Markdown comparison prompt on RMX3521, unconstrained decode produced `699` streamed chunks (`3,187` chars) in `181,358 ms` at normal decode throughput (`3.914 chunks/s`).
3. **High Local Inference Memory Footprint**:
   - Active CPU decode reaches `TOTAL PSS = 1,748,707 KB` (`~1,707.7 MiB`), `RSS = 1,760,112 KB`, and `SwapPSS = 83,614 KB` (`408%` CPU across 8 Snapdragon 680 cores).
4. **Cancellation Settling Delay (`~3.378 s`)**:
   - Cancelling active CPU decode takes `~3,378 ms` post-tap (`3,539 ms` UI total) while `DefaultLiteRtEngineSession` awaits native termination.
5. **Single-Turn Inference Only**:
   - Both `LiteRtLmLocalModelExecutor` (`request.rawText`) and `OkHttpCloudModelExecutor` (`listOf(OpenAiChatMessage(USER, trimmedPrompt))`) transmit only the current turn without prior conversation history.
6. **Missing Sensitive-Cloud Consent UI**:
   - No UI control sets request-scoped `RoutingConstraints.allowSensitiveCloud` (`AuthorizationSource.USER_EXPLICIT_CONSENT`); `SENSITIVE` prompts remain strictly local-only.
7. **One-Way Firestore Cloud Preference Sync**:
   - `CloudSettingsViewModel` persists preferences via `saveCloudPreferences()`, while app startup/sign-in does not automatically hydrate local `CloudEndpointConfig` from `getCloudPreferences()`.
8. **Unavailable Native Tokenizer & Isolated Sub-Operation Telemetry**:
   - LiteRT-LM `0.16.1` returned `tokenizerPrefillTok=null` and `tokenizerDecodeTok=null`; only chunk rates (`3.677–3.956 chunks/s`) are reported.
   - Frozen production sources emit no isolated `System.nanoTime()` telemetry for individual Room commits, outbox flushes, startup reconciliation, or post-approval tool steps.
9. **Experimental GPU Backend**:
   - `Backend.GPU()` on Adreno 610 is retained only as an isolated evaluation option and is **not** a supported production baseline.
10. **No Calibrated Hardware Energy Measurements**:
    - Unprivileged Android 14 builds on RMX3521 do not expose calibrated power-rail telemetry; battery percentages (`1%` steps) are never converted to joules or watts.
11. **Genuine Cloud & Cloud Run External Blockers**:
    - Live Gemini comparative/latency testing is `BLOCKED` on RMX3521 (Firebase session signed out; manual sign-in skipped), and Cloud Run deployment is `BLOCKED` by an unconfigured GCP billing account.

---

## 2. Post-Project Future Work Roadmap (Not Implemented in M9)

| Priority | Item | Motivation | Affected Components |
|---|---|---|---|
| **P0** | Bounded local response generation | Prevent multi-minute unconstrained turns | `AppContainer`, `DefaultLiteRtEngineSession`, `LocalModelSpec` |
| **P0** | Expanded deterministic planner phrasing | Resolve the 5 tool-matching gaps | `RuleBasedTaskPlanner` |
| **P1** | Local model idle-memory optimization | Reclaim `~1.21–1.71 GiB` PSS when idle | `LiteRtLmLocalModelExecutor`, lifecycle hooks |
| **P1** | Faster cancellation responsiveness | Cut `~3.38 s` cancel settling time | `DefaultLiteRtEngineSession` |
| **P1** | Bounded multi-turn conversation context | Support follow-up dialogue coherently | `AgentOrchestrator`, local & cloud executors |
| **P1** | Request-scoped sensitive-cloud opt-in UI | Enable explicit user consent per turn | `HeliosScreen`, `ChatUiState`, `ChatViewModel` |
| **P2** | Bidirectional Firestore preferences sync | Restore user cloud preferences on sign-in | `CloudSettingsViewModel`, `FirebaseUserProfileRepository` |
| **P2** | Integrated fault injection in `BenchmarkHarnessRunner` | Automate all 100/100 harness cases in 1 pass | `BenchmarkHarnessRunner`, `BenchmarkModels` |
| **P2** | Isolated `System.nanoTime()` telemetry hooks | Measure isolated Room/tool sub-ms latencies | `ToolExecutionAdapter`, `TaskExecutionRepositoryImpl` |
| **P2** | Genuine Gemini comparative benchmark | Capture live Local vs. Cloud rubric scores | `OkHttpCloudModelExecutor`, `benchmarks/results/` |
| **P2** | Production Cloud Run deployment | Replace dev USB `adb reverse` proxy | `HELIOS-CLOUD-BACKEND`, GCP Cloud Run |
| **P3** | Multi-device & ODPM/Monsoon energy study | Validate on flagship SoCs and calibrate Wh/token | Multi-device lab harness |
