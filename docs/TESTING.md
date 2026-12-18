# HELIOS Android — Testing & Benchmark Reproduction Guide

This guide documents all regression verification suites and M9 benchmark reproduction steps without mutating frozen source inputs.

---

## 1. JVM Unit Regression Suite (249 Tests Across 35 Suites)

```powershell
# Online or cached run
.\gradlew.bat :app:testDebugUnitTest --no-daemon

# Strict offline verification (matches M9 frozen gate)
.\gradlew.bat :app:testDebugUnitTest --offline --no-daemon
```

Test XML reports are generated under `app/build/test-results/testDebugUnitTest/`. Key suites include:
- **Benchmark & Routing**: `M9Phase1HarnessSmokeTest`, `DefaultCahraRouterTest`, `M9Phase1OfflineRoutingTest`, `DefaultAgentOrchestratorTest`, `RuleBasedTaskPlannerTest`
- **System Tools & Confirmations**: `SystemToolsPhase1Test`, `SystemToolsPhase2Test`, `SystemToolsPhase3Test`
- **Durability, Outbox & Races**: `M8Phase1VerificationAndRaceTest`, `M8Phase2LedgerAndRecoveryTest`, `M8Phase3PersistenceAndRecoveryTest`, `M8Phase3_1OutboxAndRecoveryTest`, `M9Phase1AckIntegrityTest`
- **Local LLM & Cloud SSE**: `LiteRtLmLocalModelExecutorTest`, `FileLocalModelRepositoryTest`, `OkHttpCloudModelExecutorTest`, `CloudConfigAndAuthTest`, `FirebaseCloudTokenIntegrationTest`, `CloudIntegrationEndToEndTest`

---

## 2. Physical Device Android Instrumented Suite (32 Tests Across 11 Suites)

> **Warning**: Running `:app:connectedDebugAndroidTest` uninstalls/reinstalls the app package and clears existing AndroidKeyStore / Room app data on the target device. Back up private device databases outside the Git tree before running instrumented tests.

```powershell
.\gradlew.bat :app:connectedDebugAndroidTest --no-daemon
```

*Frozen M9 Baseline Note*: Because `SOURCE_MANIFEST_SHA256` and `DEBUG_APK_SHA256` remained unchanged across Phase 2, Phase 2.1, and Phase 3, the `32/32` RMX3521 instrumented baseline from Phase 1 remains valid without disturbing device user state.

---

## 3. Dataset, Schema & Source Manifest Integrity Verification

Validate all 100 cases in [test_cases.json](file:///D:/Projects/HELIOS-Android/benchmarks/test_cases.json) against [test_cases.schema.json](file:///D:/Projects/HELIOS-Android/benchmarks/test_cases.schema.json) and verify frozen SHA-256 digests:

```powershell
powershell -ExecutionPolicy Bypass -File benchmarks/scripts/validate_dataset.ps1
```

Expected frozen hashes:
- `DATASET_SHA256 = 90df52afb44f2a938ecb74aa26f4cfc8213e37184cb5d81df724e288d0e2453d`
- `SCHEMA_SHA256 = 23ba8b4c23b7eedd695e4deb8f7ada76d6dab53e7e846671ae26da4607b0e845`
- `SOURCE_MANIFEST_SHA256 = bf36d85ed9201d8c6c2a602d5056b9a0cb3261697f79948f6ae85f320d09b5f` (`192` files)
- `DEBUG_APK_SHA256 = c2767bae7b59ebdf29fc95266e57430454c045c456cd75e419cab5a5cbd2cd78`

---

## 4. Reproducing M9 Experimental Artifacts

1. Review protocol rules in [evaluation_protocol.md](file:///D:/Projects/HELIOS-Android/benchmarks/evaluation_protocol.md) and metric equations in [metric_definitions.md](file:///D:/Projects/HELIOS-Android/benchmarks/metric_definitions.md).
2. Capture clean local CPU timings via streaming `adb logcat -v time HeliosLocalLlm:V HeliosLocalLlmUi:V *:S` rather than frequent `uiautomator dump` polling during inference.
3. Run `dumpsys meminfo com.helios.mobile` and `top -b -n 1` only in a **separate profiler pass** so OS inspection does not inflate inference latency.
4. Inspect generated sanitized outputs in [benchmarks/results/](file:///D:/Projects/HELIOS-Android/benchmarks/results/phase2_closure_summary.json) and the full write-up in [FINAL_EVALUATION_REPORT.md](file:///D:/Projects/HELIOS-Android/benchmarks/reports/FINAL_EVALUATION_REPORT.md).
