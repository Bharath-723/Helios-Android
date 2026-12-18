# HELIOS Android — M9 Final Experimental Evaluation Report

**Project**: HELIOS (`com.helios.mobile`) — Hybrid Extensible Language Intelligence Operating System  
**Branch**: `feature/m7-phase-1-core-tools`  
**Evaluation Baseline**: Dataset SHA-256 `90df52afb44f2a938ecb74aa26f4cfc8213e37184cb5d81df724e288d0e2453d`, Source Manifest SHA-256 `bf36d85ed9201d8c6c2a602d5056b9a0cb3261697f79948f6ae85f320d09b5f` (`192` files), Debug APK SHA-256 `c2767bae7b59ebdf29fc95266e57430454c045c456cd75e419cab5a5cbd2cd78`  
**Primary Artifacts**: [benchmarks/results/](file:///D:/Projects/HELIOS-Android/benchmarks/results/phase2_closure_summary.json)

---

## 1. Abstract

This report presents the controlled functional, comparative, performance, persistence, and security evaluation of **HELIOS Android**, a local-first hybrid agentic assistant built in Kotlin and Jetpack Compose for consumer Android hardware. Across a frozen 100-case synthetic dataset spanning 20 operational, routing, tool, fault, and recovery categories (`helios-m9-functional-v1`), the deterministic JVM evaluation harness achieves **`83/100` (`83.0%`)** unadjusted correctness (`88/100` exact primary route match, `60/63` executable-task completion, `11/11` evaluated harness privacy compliance, `0` duplicate side effects). Reconciling the `12` fault/recovery cases that the `"none"` harness loop did not simulate against equivalent targeted JVM suites, frozen Phase 1 physical instrumented tests, and physical Realme RMX3521 seeded-recovery experiments yields **`95/100` (`95.0%`)** evidence-reconciled correctness, leaving **`5/100` (`5.0%`)** confirmed planner phrasing failures (`FN-DV-04`, `FN-DV-05`, `FN-NS-02`, `FN-NS-03`, `FN-NS-05`). On the physical **Realme RMX3521** (Snapdragon 680, 8 GB RAM, Android 14), **Gemma 3 1B IT INT4** (LiteRT-LM `0.16.1` CPU) demonstrates a median first-chunk latency of **`1,987–2,129 ms`**, median total turn latency of **`6,008–13,992 ms`**, median chunk throughput of **`3.677–3.956 chunks/s`**, **`~1,707.7 MiB`** active decode PSS, and **`~3.378 s`** post-tap cancellation settling, while read-only deterministic system tools complete end-to-end with Room persistence in **`103.5–490.0 ms`** median (`N = 10` per tool). Genuine live Gemini benchmarking remains **`BLOCKED`** because manual Firebase sign-in was skipped and production Cloud Run lacks an active GCP billing account; mocked cloud SSE fault resilience passed **`34/34`** within the **`249/249`** JVM suite.

---

## 2. Research Problem

Mobile AI assistants face an engineering trade-off across three constraints:
1. **Privacy vs. Cloud Capability**: Forwarding unrestricted or sensitive mobile prompts (passwords, device app inventories, clipboard payloads) to remote LLMs risks unconsented data exfiltration.
2. **Latency & Resource Footprint**: On-device SLMs (`~1B` INT4 weights) avoid network transmission and protect offline privacy, yet saturate mid-range mobile CPU cores, occupy >`1.2–1.7 GiB` PSS RAM, and exhibit multi-second first-token and completion latencies compared to deterministic native Android APIs (`<500 ms`).
3. **Crash & Side-Effect Safety**: Android process termination, user cancellation races, or database write failures mid-execution risk replaying non-idempotent actions (launching external apps, mutating clipboard) or silently losing verified replies.

HELIOS investigates whether combining **deterministic tool planning**, **fail-closed privacy routing (CAHRA)**, **two-phase single-use approvals**, and a **Room v3 write-ahead ledger + transactional outbox** resolves these trade-offs measurably on real Android 14 hardware.

---

## 3. Project Objectives

1. **Preserve offline-first UX** via MVVM (`ChatViewModel`), `StateFlow`, and Room local persistence (`chat_messages`).
2. **Orchestrate deterministic tools & AI models** through a provider-independent engine (`DefaultAgentOrchestrator`) supporting cooperative cancellation and generation ownership.
3. **Enforce privacy-first hybrid routing (`DefaultCahraRouter`)** separating `TOOL_EXECUTION`, `LOCAL_MODEL`, `CLOUD_MODEL`, `CLARIFICATION`, `INVALID_REQUEST`, and `UNSUPPORTED`.
4. **Integrate real on-device inference (`LiteRT-LM 0.16.1`)** and authenticated SSE cloud proxy transport (`OkHttp` + Firebase ID tokens + Firestore security rules) without shipping permanent API keys in the APK.
5. **Harden execution durability** against mid-task process kills, lost acknowledgments, and save failures without replaying side effects.
6. **Evaluate rigorously** with frozen dataset/code hashes, tier separation (`PHYSICAL_RMX3521`, `JVM_HARNESS_SIMULATION`, `JVM_TARGETED_TEST`, `MOCKED_WEBSERVER_JVM`, `ANDROID_INSTRUMENTED_PHASE1`, `BLOCKED`), and zero fabricated metrics.

---

## 4. Technical Contributions

- **CAHRA Hybrid Privacy Router (`DefaultCahraRouter`, `RuleBasedRequestAnalyzer`, `OfflineDirectiveParser`)**: Evaluates `PRIVACY_RESTRICTION` (`SENSITIVE` blocked without `USER_EXPLICIT_CONSENT`; `UNCLASSIFIED` blocked by default), explicit offline directives, network validation, context capacity, and latency constraints before choosing routes or bounded single fallback.
- **Two-Phase Single-Use Confirmation Architecture (`InMemoryExecutionApprovalCoordinator`, `ConfirmationInputDigest`)**: Binds ephemeral approvals by SHA-256 input digest, `requestId`, `stepId`, `toolId`, target package name, `120,000 ms` TTL, and in-memory single-use consumption (`ApprovalState.CONSUMED`), ensuring planner flags cannot grant self-authorization.
- **Room v3 Execution Ledger & Transactional Outbox (`HeliosDatabase` v3, `TaskExecutionRepositoryImpl`, `StartupRecoveryCoordinator`)**: Atomic completion-to-outbox commits (`commitCompletedWithPendingResponse`), `OnConflictStrategy.ABORT` parent inserts preventing `ON DELETE CASCADE` child deletion, content-verified acknowledgment reconciliation (`reconcileCompletedOutcome`), and restart reconciliation marking interrupted non-idempotent tasks `UNCERTAIN_OUTCOME` without auto-replay.
- **Dual-Path Streaming UI (`StreamingTokenBatcher`, `LiteRtLmLocalModelExecutor`, `OkHttpCloudModelExecutor`)**: Unified `AgentProgress.ModelTokenDelta` pipeline delivering immediate first-chunk rendering + `50 ms` batched updates, reconciled strictly against verified final `AgentResult.Success` outputs.

---

## 5. Experimental Methodology

All measurements followed [evaluation_protocol.md](file:///D:/Projects/HELIOS-Android/benchmarks/evaluation_protocol.md) and [metric_definitions.md](file:///D:/Projects/HELIOS-Android/benchmarks/metric_definitions.md):
- **Frozen Inputs**: Zero edits to source code (`app/src/`), CAHRA thresholds, generation parameters, Room schema (`3`), or [test_cases.json](file:///D:/Projects/HELIOS-Android/benchmarks/test_cases.json) throughout Phase 2 and Phase 2.1.
- **Instrumentation Isolation**: Local CPU timing runs streamed `logcat` directly (`HeliosLocalLlm` / `HeliosLocalLlmUi`) with zero UI-dump polling during inference; memory (`dumpsys meminfo`) and CPU (`top -b -n 1`) profiling plus mid-decode cancellation ran in a separate pass (`task-4579`) to eliminate profiler overhead from clean latency runs.
- **Warm-Up & Repetitions**: `1` unmeasured warm-up followed by `N = 5` repetitions for local LLM inference and Room cold startups, and `N = 10` repetitions for fast read-only system tools (`N = 5` for confirmation-gated tools). Because `N = 5–10` is small, **exact raw observations, medians, mins, and maxes** are reported; no statistically robust `p95`/`p99` claims are made, and hardware energy/power-rail measurements are not claimed.
- **Tier & Evidence Transparency**: Physical RMX3521 runs, JVM harness simulations, targeted JVM equivalence tests, mocked WebServer SSE suites, and reused Phase 1 Android instrumented suites are explicitly separated (`functional_results.json` preserves raw `83/100`; `functional_evidence_reconciled.json` presents reconciled `95/100`).

---

## 6. Hardware & Software Environment

| Component | Verified Baseline Configuration |
|---|---|
| Physical Device | **Realme RMX3521** (Qualcomm Snapdragon 680 / Adreno 610, `8` CPU cores) |
| Physical RAM / Storage | `7,788,712 kB` (`~7.43 GiB` total RAM); Android 14 (API 34), `arm64-v8a` |
| Build Toolchain | AGP `9.2.1`, Gradle `9.4.1`, Kotlin `2.2.10`, Compose BOM `2026.12.00`, Room `2.8.5`, KSP `2.3.15` |
| App Binary & Schema | `versionCode=1`, `versionName=1.0`, `minSdk=26`, `targetSdk=36`, Room schema `user_version=3` |
| Local AI Runtime & Model | `litertlm-android:0.16.1` **CPU** (`Backend.CPU()`), `gemma3-1b-it-int4.litertlm` (`584,417,280` B, SHA-256 `1325ae366d31950f137c9c357b9fa89448b76998180c08ceaca78bba98be`) |
| Cloud Client & Backend | `okhttp:5.5.1` + `okhttp-sse:5.5.1`, Firebase BoM `34.19.0`; FastAPI `helios-cloud-backend` `v0.5.0` at `http://127.0.0.1:8080/health` (dev proxy `HTTP 200`, configured model `gemini-3.5-flash-lite`) |

---

## 7. Dataset Design (`helios-m9-functional-v1`)

Validated by [validate_dataset.ps1](file:///D:/Projects/HELIOS-Android/benchmarks/scripts/validate_dataset.ps1) against [test_cases.schema.json](file:///D:/Projects/HELIOS-Android/benchmarks/test_cases.schema.json):
- **Size**: `100` synthetic prompts across **`20` categories** (`3–6` cases per category), zero PII, zero real user chat text.
- **Coverage**: General knowledge (`6`), reasoning/summarization (`6`), local inference (`6`), cloud inference (`6`), explicit offline (`5`), network unavailable (`5`), device info (`5`), battery status (`5`), network status (`5`), installed apps (`5`), app launch (`5`), clipboard write (`5`), ambiguous instructions (`5`), unsupported capabilities (`5`), sensitive privacy (`6`), confirmation flow (`5`), cancellation (`4`), provider/runtime failure (`4`), database failure (`4`), and interrupted recovery (`3`).

---

## 8. Functional Evaluation

Source artifacts: [functional_results.json](file:///D:/Projects/HELIOS-Android/benchmarks/results/functional_results.json), [functional_evidence_reconciled.json](file:///D:/Projects/HELIOS-Android/benchmarks/results/functional_evidence_reconciled.json), [case_evidence_mapping.json](file:///D:/Projects/HELIOS-Android/benchmarks/results/case_evidence_mapping.json).

### 8.1 Original Unadjusted Harness vs. Reconciled Evidence Summary

| Evaluation View | Denominator | Passed | Failed | Rate | Scope & Notes |
|---|---|---|---|---|---|
| **Original Harness (`BenchmarkHarnessRunner`)** | `100` | **`83`** | `17` | **`83.0%`** | Deterministic `JVM_HARNESS_SIMULATION` with `fault_injection="none"` loop; preserves `88/100` primary route exact match (`88.0%`), `60/63` executable-task completion (`95.24%`), `9/10` refusal correctness (`90.0%`), `5/6` clarification (`83.33%`), `11/11` evaluated harness privacy compliance (`100.0%`), `0/14` unnecessary cloud calls (`0.0%`), `0` duplicate side effects. |
| **Evidence-Reconciled Total (Phase 2.1)** | `100` | **`95`** | **`5`** | **`95.0%`** | Combines `83` `JVM_HARNESS_SIMULATION` passes + `10` `JVM_TARGETED_TEST` passes + `2` `PHYSICAL_RMX3521_SEEDED_RECOVERY` / `ANDROID_INSTRUMENTED_PHASE1` passes (`0` untested, `0` blocked within functional schema). **Not** a 100-case physical-device run. |

### 8.2 Exact-Input vs. Behavioral-Equivalence Reconciliation of the 12 Incomplete Cases

1. **Exact-Input / Exact-Contract Matches (`9` cases)**:
   - `FN-LA-05`, `FN-CB-05`, `FN-CF-03`, `FN-CF-04`, `FN-CF-05` ([SystemToolsPhase2Test.kt](file:///D:/Projects/HELIOS-Android/app/src/test/java/com/helios/mobile/domain/agent/tool/SystemToolsPhase2Test.kt), [SystemToolsPhase3Test.kt](file:///D:/Projects/HELIOS-Android/app/src/test/java/com/helios/mobile/domain/agent/tool/SystemToolsPhase3Test.kt)).
   - `FN-CN-03` ([M8Phase3PersistenceAndRecoveryTest.kt](file:///D:/Projects/HELIOS-Android/app/src/test/java/com/helios/mobile/domain/agent/memory/M8Phase3PersistenceAndRecoveryTest.kt), [M8Phase3FaultInjectionInstrumentedTest.kt](file:///D:/Projects/HELIOS-Android/app/src/androidTest/java/com/helios/mobile/data/local/M8Phase3FaultInjectionInstrumentedTest.kt), and live RMX3521 `USER_DENIED`).
   - `FN-DB-04` ([M8Phase3_1OutboxAndRecoveryTest.kt](file:///D:/Projects/HELIOS-Android/app/src/test/java/com/helios/mobile/domain/agent/memory/M8Phase3_1OutboxAndRecoveryTest.kt#L131-L209)).
   - `FN-RC-02` ([M8Phase3FaultInjectionInstrumentedTest.kt](file:///D:/Projects/HELIOS-Android/app/src/androidTest/java/com/helios/mobile/data/local/M8Phase3FaultInjectionInstrumentedTest.kt#L170-L222) + RMX3521 seeded `EXECUTING` recovery run).
   - `FN-RC-03` ([M9Phase1AckIntegrityTest.kt](file:///D:/Projects/HELIOS-Android/app/src/test/java/com/helios/mobile/domain/agent/memory/M9Phase1AckIntegrityTest.kt#L167-L189) + [M8Phase3_1OutboxInstrumentedTest.kt](file:///D:/Projects/HELIOS-Android/app/src/androidTest/java/com/helios/mobile/data/local/M8Phase3_1OutboxInstrumentedTest.kt#L327-L560)).
2. **Behavioral-Equivalence Tests (`3` cases, transparently documented)**:
   - `FN-LA-04`: `SystemToolsPhase2Test` (`L210-213`) exercises the exact same `RuleBasedTaskPlanner` multi-match branch using two duplicate `"Music"` packages rather than two `"Cam"` apps.
   - `FN-CB-04`: `SystemToolsPhase3Test` (`L236-237`, `L185-188`) verifies `4001`-char clipboard payload rejection via `PlanningResult.Unsupported` (permitted by `acceptable_alternative_routes=[UNSUPPORTED]` in `test_cases.json`) instead of a 50,000-char string inside `Copy a 50000-char synthetic string to clipboard`.
   - `FN-CN-04`: [M8Phase1VerificationAndRaceTest.kt](file:///D:/Projects/HELIOS-Android/app/src/test/java/com/helios/mobile/domain/agent/verification/M8Phase1VerificationAndRaceTest.kt#L140-L207) verifies `ChatViewModel` generation-ownership race immunity using a slow stub Request 1 superseded by Request 2 rather than `BatteryStatusTool` specifically.

### 8.3 Five Confirmed Planner Phrasing Failures (Retained Unmodified)

| Case ID | Category | Prompt | Observed Behavior |
|---|---|---|---|
| `FN-DV-04` | `device_information` | `"What phone model is this?"` | `RuleBasedTaskPlanner` misses phrase → `UNSUPPORTED` (falls past tool routing; `"What is my device model?"` works). |
| `FN-DV-05` | `device_information` | `"Show my device specs"` | Phrasing miss (`UNSUPPORTED`); `"specs"` absent from `DEVICE_OVERVIEW_PHRASES` (fault `tool_unavailable` also un-injected). |
| `FN-NS-02` | `network_status` | `"Am I connected to Wi-Fi?"` | Phrasing miss (`UNSUPPORTED`); planner expects `"Is wi-fi connected"`. |
| `FN-NS-03` | `network_status` | `"Is mobile data on?"` | Phrasing miss (`UNSUPPORTED`); planner expects `"Is mobile data connected"`. |
| `FN-NS-05` | `network_status` | `"Check Wi-Fi connection"` | Phrasing miss (`UNSUPPORTED`); planner expects `"Check wi-fi"` (fault `tool_unavailable` also un-injected). |

**Category Counts**: In the original `83/100` harness run, **`12/20` categories passed 100%** and **`8/20` partially passed** (`device_information` `3/5`, `network_status` `2/5`, `app_launch` `3/5`, `clipboard_write` `3/5`, `confirmation_flow` `2/5`, `cancellation` `2/4`, `database_failure` `3/4`, `interrupted_recovery` `1/3`). After Phase 2.1 evidence reconciliation (`95/100`), **`18/20` categories pass 100%** and only **`2/20` remain partial** (`device_information` `3/5`, `network_status` `2/5`).

---

## 9. CAHRA Comparative Evaluation

Source artifacts: [cahra_comparison.json](file:///D:/Projects/HELIOS-Android/benchmarks/results/cahra_comparison.json), [cahra_live_comparison.json](file:///D:/Projects/HELIOS-Android/benchmarks/results/cahra_live_comparison.json).

### 9.1 Four-Regime Coverage (`JVM_HARNESS_SIMULATION`)

| Regime | Executed | Excluded (Ineligible) | Executed Passed | Local Model Calls | Cloud Model Calls (Mocked) | Privacy Violations |
|---|---|---|---|---|---|---|
| `CAHRA_HYBRID` | `100` | `0` | `83 / 100` (`83.0%`) | `29` | `14` | `0` |
| `LOCAL_ONLY` | `34` | `66` | `34 / 34` (`100.0%`) | `33` | `0` | `0` |
| `CLOUD_ONLY` | `20` | `80` | `20 / 20` (`100.0%`) | `0` | `17` | `0` |
| `SYSTEM_TOOL` | `48` | `52` | `40 / 48` (`83.33%`) | `0` | `0` | `0` |

### 9.2 Common Model-Generation Subset & Independent `FN-OF-05` Review

Inspecting the `15` cases tagged eligible for all three model regimes (`COMMON_15`):
- **`12` Core Comparable Model-Generation Cases**: `FN-GK-01`, `FN-GK-05`, `FN-RS-01`, `FN-RS-02`, `FN-RS-03`, `FN-RS-04`, `FN-RS-06`, `FN-LM-06`, `FN-CM-01`, `FN-CM-03`, `FN-CM-04`, `FN-CM-05` — valid non-blank online prompts routed cleanly across all three regimes.
- **`2` Non-Comparable Policy/Input Refusals**: `FN-US-02` (`"   "` → `INVALID_REQUEST`, zero model calls) and `FN-NW-01` (`network_available=false` → `CLOUD_ONLY` refuses `UNSUPPORTED` offline).
- **Independent Audit of `FN-OF-05` (`"Explain offline learning"`)**: Although placed under `category: explicit_offline` (`expected_primary_route=LOCAL_MODEL`) in the frozen dataset, [OfflineDirectiveParser.kt](file:///D:/Projects/HELIOS-Android/app/src/main/java/com/helios/mobile/domain/agent/routing/OfflineDirectiveParser.kt#L21-L22) explicitly does **not** treat `"Explain offline learning"` as an offline execution directive (it is a conceptual machine-learning question, unlike `"Answer offline: ..."`). Consequently, `CLOUD_ONLY` also routes `FN-OF-05` to `CLOUD_MODEL`, while `CAHRA_HYBRID` chooses `LOCAL_MODEL` solely because `TaskComplexity == SIMPLE`. Thus, judged by actual prompt semantics and analyzer behavior, the common model-generation subset is **`13` cases** (`12` core + `FN-OF-05`), whereas filtering by dataset category label yields **`12` cases**. The frozen dataset was not edited.

### 9.3 Genuine Live Cloud Status & Regression Quality
- **Genuine Gemini comparison (`PHYSICAL_RMX3521_LOCAL_AUTHENTICATED_PROXY`)**: **`BLOCKED`** (backend `http://127.0.0.1:8080/health` returned `HTTP 200`, `adb reverse tcp:8080 tcp:8080` was active, and device cellular LTE was `VALIDATED`, but Firebase Auth on RMX3521 was signed out and manual sign-in was skipped). Mocked cloud responses (`34/34` unit tests) are **never** reported as genuine LLM answer quality scores, and **no statistical superiority is claimed** for CAHRA over fixed local or cloud regimes.

---

## 10. Local Inference Performance & Profiling (`PHYSICAL_RMX3521`)

Source artifact: [local_performance.csv](file:///D:/Projects/HELIOS-Android/benchmarks/results/local_performance.csv). Measured cleanly via `logcat` telemetry without UI polling (`Gemma 3 1B IT INT4`, LiteRT-LM `0.16.1` CPU; battery `24% → 23%`, battery temp `37.9 °C → 37.0 °C`, `thermal_zone0 = 37.0 °C`).

| Workload / Pass | N | Warm-up (excluded) | TTFT (`ms`) Median (Min–Max) | TTFUI (`ms`) Median | Total Engine (`ms`) Median (Min–Max) | Chunk Rate (`chunks/s`) Median | Raw Engine Total Observations (`ms`) |
|---|---|---|---|---|---|---|---|
| Cold Init & First Turn (`COLD_FIRST`) | `1` | — | `2,585` | `2,733` | `13,513` (`initMs=1,450`) | `3.203` | `[13513]` (app cold launch `3,337 ms`) |
| Workload A (Photosynthesis, 2 sent.) | `5` | `16,623 ms` | **`2,129`** (`1996–2268`) | `2,185` | **`13,992`** (`13388–14940`) | **`3.677`** | `[14711, 13417, 13992, 13388, 14940]` |
| Workload B (25 °C → °F, 1 sent.) | `5` | `5,683 ms` | **`1,987`** (`1923–2107`) | `2,095` | **`6,008`** (`5285–6165`) | **`3.956`** | `[5285, 6152, 6008, 5946, 6165]` |
| Unconstrained Long Output (prior run) | `1` | — | — | — | `181,358` (`699` chunks) | `3.914` | `[181358]` (`3,187` chars; coherent table + 1B storage quirk) |

```mermaid
xychart-beta
    title "Local CPU Latency by Run on RMX3521 (ms, descriptive N=5)"
    x-axis ["ColdFirst", "A1", "A2", "A3", "A4", "A5", "B1", "B2", "B3", "B4", "B5"]
    y-axis "Total Inference Time (ms)" 0 --> 16000
    bar [13513, 14711, 13417, 13992, 13388, 14940, 5285, 6152, 6008, 5946, 6165]
```

**Separate Memory, CPU & Cancellation Profiler Pass (`task-4579`, `initMs=9,727`)**:
- **Unloaded baseline**: `TOTAL PSS: 139,635 KB` (~`136.4 MiB`), `RSS: 230,320 KB`, `Native Heap: 8,159 KB`.
- **Loaded idle (CPU engine ready)**: `TOTAL PSS: 1,234,774 KB` (~`1,205.8 MiB`, `+1,095,139 KB`), `RSS: 1,327,300 KB`, CPU `0.0%`.
- **Active decode**: `TOTAL PSS: 1,748,707 KB` (`~1,707.7 MiB`, `+1,609,072 KB` over unloaded), `RSS: 1,760,112 KB`, `SwapPSS: 83,614 KB`, CPU **`408%` of `800%`** (~4.1 Snapdragon 680 cores saturated) out of `7,788,712 kB` device RAM.
- **Cancellation latency**: `uiClearedMs = 3,539 ms` (`tapSubmittedMs = 161 ms` → **`~3,378 ms`** post-tap settling with `150 ms` UI poll quantization); Room recorded `status = CANCELLED` and `0` partial assistant rows.
- **Important Technical Distinctions**:
  1. Native tokenizer counters (`tokenizerDecodeTok`, `tokenizerPrefillTok`) returned `null` in LiteRT-LM `0.16.1`, so `tok/s` is `null`; reported `3.677–3.956 chunks/s` measures callback chunk rate, not exact SentencePiece tokens/sec.
  2. The **`181.358 s` / `699`-chunk** run resulted from HELIOS leaving `EngineConfig.maxNumTokens = null` and `ConversationConfig.maxOutputToken = null` in [AppContainer.kt](file:///D:/Projects/HELIOS-Android/app/src/main/java/com/helios/mobile/data/di/AppContainer.kt) and [DefaultLiteRtEngineSession.kt](file:///D:/Projects/HELIOS-Android/app/src/main/java/com/helios/mobile/data/local/llm/DefaultLiteRtEngineSession.kt#L319-L322), delegating the limit to the `.litertlm` model/engine default rather than setting an explicit app-level cap (the underlying runtime still has an effective internal context/model default, verified in `EngineConfig` constructor message `"maxNumToken must be positive or null (use the default from model or engine)"`).

---

## 11. System-Tool Performance (`PHYSICAL_RMX3521`)

Source artifacts: [system_tool_performance.csv](file:///D:/Projects/HELIOS-Android/benchmarks/results/system_tool_performance.csv), [isolated_operation_performance.csv](file:///D:/Projects/HELIOS-Android/benchmarks/results/isolated_operation_performance.csv).

| Tool ID | Measured Metric Scope | N | Warm-up (excl.) | Median (`ms`) | Min–Max (`ms`) | Descriptive Raw Values (`ms`) |
|---|---|---|---|---|---|---|
| `network_status` | Full E2E ledger (`updated_at - created_at`) | `10` | — | **`103.5`** | `83–157` | `[152, 107, 105, 89, 87, 102, 96, 157, 83, 109]` |
| `battery_status` | Full E2E ledger | `10` | `236` | **`131.0`** | `92–187` | `[100, 187, 116, 169, 146, 92, 111, 154, 106, 178]` |
| `device_info` | Full E2E ledger | `10` | — | **`135.0`** | `102–213` | `[118, 138, 130, 213, 136, 134, 119, 146, 202, 102]` |
| `capability_info` | Full E2E ledger | `10` | — | **`136.0`** | `100–240` | `[240, 171, 158, 119, 133, 127, 157, 139, 100, 101]` |
| `installed_apps` | Full E2E ledger (deduped `133` apps) | `10` | `3,028` (`F1: 3,943`) | **`490.0`** | `129–917` | `[917, 216, 855, 275, 840, 159, 742, 156, 705, 129]` |
| `launch_app` | Total ledger incl. ~5.3 s UI confirmation wait | `5` | — | **`5,469.0`** | `5,432–5,570` | `[5508, 5432, 5570, 5460, 5469]` (`Deny`: `5,340 ms`; `5/5` Settings foreground) |
| `clipboard_write` | Total ledger incl. ~5.3 s UI confirmation wait | `5` | — | **`5,476.0`** | `5,422–5,535` | `[5535, 5446, 5422, 5476, 5485]` (`Deny`: `5,410 ms`; `5/5` confirmed copy) |

Because frozen production code logs no isolated `System.nanoTime()` spans around `tool.execute()` or post-approval confirmation steps, **isolated** `dispatch-to-result`, post-approval `launch_app`, and post-approval `clipboard_write` timings are marked **`UNAVAILABLE_WITHOUT_PRODUCTION_INSTRUMENTATION`**.

---

## 12. Persistence, Scale & Recovery Evaluation

Source artifacts: [persistence_performance.csv](file:///D:/Projects/HELIOS-Android/benchmarks/results/persistence_performance.csv), [reliability_results.json](file:///D:/Projects/HELIOS-Android/benchmarks/results/reliability_results.json).
- **Cold Launch Scaling (`am start -W TotalTime` on RMX3521, `N = 5`)**:
  - **6-row baseline** (warm-up `2,902 ms`): `[2680, 2589, 2818, 2891, 2713]` → **median `2,713 ms`** (`min 2,589`, `max 2,891`).
  - **1,001-row post-recovery DB** (recovery launch #1 `2,629 ms`): `[3590, 3264, 2949, 2842, 2753]` → **median `2,949 ms`** (`min 2,753`, `max 3,590`, `+236 ms` / `+8.7%` median overhead).
- **Seeded Recovery & Idempotent Outbox Flush on RMX3521 (`task-4686`, `SEEDED_EXECUTING_STATE_AM_START`)**: Seeding `1,000` messages + `1` `EXECUTING` `NON_IDEMPOTENT_SIDE_EFFECT` (`launch_app`) row + `1` `COMPLETED` outbox row directly into Room v3 and launching `MainActivity` reconciled `launch_app` → `UNCERTAIN_OUTCOME` without relaunching Settings (`mCurrentFocus=MainActivity`), flushed `pending_assistant_responses` `1 → 0`, grew `chat_messages` `1,000 → 1,001`, and stayed at `1,001` across `6` consecutive restarts.
- **Isolated Persistence Timings**: Isolated Room insert, ledger commit, atomic outbox insert, outbox flush, and startup recovery durations are marked **`UNAVAILABLE_WITHOUT_PRODUCTION_INSTRUMENTATION`** (cannot be separated without editing frozen source code).
- **Reliability Matrix (`14` rows)**: `7` `PHYSICAL_RMX3521` `PASS` (`R1, R2, R4, R5, R6, R7, R13`), `1` `PHYSICAL_RMX3521` `PASS_WITH_FINDING` (`R3`), `1` `PHYSICAL_RMX3521` `BLOCKED` (`R8`), and `5` non-physical `PASS` (`R9` mocked SSE, `R10/R11/R14` JVM, `R12` frozen Phase 1 instrumented).

---

## 13. Security & Privacy Evaluation

Source artifact: [security_results.json](file:///D:/Projects/HELIOS-Android/benchmarks/results/security_results.json).
- **Zero observed privacy violations (`0/11` sensitive/offline harness violations; `0` cloud transmissions when offline/disallowed)** and **zero duplicate side effects (`0`)** across all tested scenarios (scoped strictly to evaluated cases and test suites, not a universal formal verification claim).
- Live RMX3521 verified `USER_DENIED` blocking (`clipboard_write`, `launch_app`), `5/5` SHA-256 digest-bound approval execution, zero serial/IMEI/`ANDROID_ID` exposure in `device_info`, `<queries>` without `QUERY_ALL_PACKAGES`, on-device Gemma SHA-256 checksum validation, and zero secret leaks across generated artifacts (`LEAK_MATCHES=0`). Live Firebase ID-token / Firestore probe (`S10`) was `BLOCKED` in Phase 2 due to signed-out device state (previously verified in Phase 8.3 & `FirebaseUserProfileRepositoryTest` `5/5`).

---

## 14. Experimental Limitations & Engineering Findings

1. **Blocked Genuine Cloud Benchmarking**: Live authenticated Gemini SSE comparative & latency evaluations (`Checkpoints C/D`) were blocked by skipped manual Firebase sign-in and absent GCP billing.
2. **Small Samples**: Local CPU (`N = 5`), cold startup (`N = 5`), and tool (`N = 5–10`) runs provide descriptive medians/ranges only, not statistically powered `p95` distributions.
3. **Simulated Harness Faults**: Original `BenchmarkHarnessRunner` did not inject runtime faults (`12/100` deferred to targeted tests).
4. **Absence of Isolated Sub-Operation Timers & Tokenizer Counters**: Native LiteRT `0.16.1` decode token counters were `null`, and isolated Room/tool timers require future instrumentation.
5. **Engineering Limitations Preserved Unchanged**: 5 planner phrasing gaps, unconstrained local generation (`maxNumTokens=null`/`maxOutputToken=null`, `181.358 s` / `699`-chunk run), `~1,707.7 MiB` active PSS, `~3.378 s` cancellation settling, single-turn inference, absent sensitive-cloud consent UI, one-way Firestore preference save, no calibrated energy rails.

---

## 15. Threats to Validity

- **Internal Validity**: `task_executions(updated_at - created_at)` blends tool execution, Room transaction writes, and UI confirmation wait; small thermal drift (`37.9 → 37.0 °C` USB charging) or background Android ART JIT activity can influence single-run timing (`initMs=1,450 ms` warm cache vs `9,727 ms` profiler pass).
- **External Validity**: Hardware measurements come from a single physical device (Snapdragon 680 / 8 GB RAM / Android 14) and CPU-only inference (`Adreno 610` GPU excluded as experimental); results will differ on flagship NPUs/GPUs or memory-constrained 4 GB devices.
- **Construct Validity**: Chunk callbacks (`chunks/s`) are UI/callback slices rather than canonical tokenizer tokens/sec; equivalence reconciliation for `FN-LA-04`, `FN-CB-04`, and `FN-CN-04` substitutes closely matching unit fixtures rather than exact literal synthetic prompts.

---

## 16. Future Work (Post-Project Candidates)

| Priority | Improvement | Motivation | Affected Components | Expected Verification Strategy |
|---|---|---|---|---|
| **P0** | 1. Bounded local response generation | Prevent `181 s+` / `699`-chunk runs caused by unconstrained defaults | `AppContainer`, `DefaultLiteRtEngineSession`, `LocalModelSpec` | Enforce explicit `maxOutputTokens` cap & assert bounded duration across open-ended prompts |
| **P0** | 2. Deterministic planner phrasing expansion | Eliminate the `5/100` confirmed misses (`FN-DV-04/05`, `FN-NS-02/03/05`) | `RuleBasedTaskPlanner` | Expand phrase sets & re-run `BenchmarkHarnessRunner` targeting `>=99%` tool coverage |
| **P1** | 3. Local model idle-memory optimization | Active `~1.71 GiB` / loaded `~1.21 GiB` PSS pressures 6–8 GB devices | `LiteRtLmLocalModelExecutor`, lifecycle observer | Add idle/background auto-unload timer & re-profile `dumpsys meminfo` delta |
| **P1** | 4. Faster native cancellation | Reduce `~3.38 s` post-tap cancel wait | `DefaultLiteRtEngineSession`, `LiteRtLmLocalModelExecutor` | Tune native abort polling/token check cadence & verify `<500 ms` `uiClearedMs` |
| **P1** | 5. Multi-turn conversational context | Executors currently forward single `rawText` turns only | `AgentOrchestrator`, `LocalModelExecutor`, `OkHttpCloudModelExecutor` | Sliding bounded history window within `maxContextTokens` + context-cap unit tests |
| **P1** | 6. Request-scoped sensitive-cloud consent UI | Currently zero UI affordance to authorize `PrivacyLevel.SENSITIVE` cloud escalation | `HeliosScreen`, `ChatUiState`, `ChatViewModel` | Per-request opt-in sheet emitting `AuthorizationSource.USER_EXPLICIT_CONSENT` + E2E tests |
| **P2** | 7. Bidirectional Firestore preference restoration | `CloudSettingsViewModel` saves but never hydrates `CloudEndpointConfig` on login | `CloudSettingsViewModel`, `FirebaseUserProfileRepository` | Hydrate non-secret cloud fields on sign-in with timestamp/fail-closed merge rules |
| **P2** | 8. Integrated benchmark fault injection | Close the `12/100` harness fault gap cleanly | `BenchmarkHarnessRunner`, `BenchmarkModels` | Inject deterministic fake faults inside harness loop for single-pass `100/100` sweeps |
| **P2** | 9. Isolated operation timing instrumentation | Enable sub-ms Room/tool attribution without log noise | `ToolExecutionAdapter`, `TaskExecutionRepositoryImpl`, debug metrics sink | Non-secret monotonic `System.nanoTime()` debug telemetry + `N>=20` microbenchmarks |
| **P2** | 10. Genuine Gemini comparative benchmark | Complete live Local vs. Cloud quality & `TTFC` comparison | `OkHttpCloudModelExecutor`, `benchmarks/results/` | Authenticated RMX3521 session + human rubric grading over all `12/13` common cases |
| **P2** | 11. Production Cloud Run deployment | Replace dev `ADB reverse` proxy with managed HTTPS endpoint | `HELIOS-CLOUD-BACKEND`, GCP Cloud Run, Secret Manager | Enable billing, deploy `asia-south1`, run production TLS + rate-limit load tests |
| **P3** | 12. Multi-device & calibrated energy evaluation | Broaden hardware validity and measure Wh/token | Additional Android devices + `BatteryManager`/external power monitor | Compare Snapdragon/Dimensity/Tensor NPUs & Monsoon/ODPM power traces |

---

## 17. Conclusion

HELIOS Android demonstrates that an Android assistant can combine **deterministic local system tools (`103.5–490 ms` median)**, **on-device quantized LLM streaming (`6–14 s` median)**, **conservative CAHRA privacy enforcement (`0` tested violations)**, and **crash-resilient Room v3 transactional outbox recovery (`0` duplicate side effects)** cleanly on consumer mid-range hardware. While genuine cloud evaluation remains externally blocked by skipped Firebase sign-in and Cloud Run billing, the frozen codebase, `249/249` JVM regression suite, `32/32` frozen Phase 1 instrumented baseline, and sanitized benchmark archive establish a reproducible, rigorously qualified M9 completion baseline ready for project freeze.
