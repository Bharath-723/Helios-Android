# HELIOS M9 Evaluation Protocol

This protocol governs controlled comparative, performance, reliability, and security evaluation in M9 Phase 2+.

---

## 1. Test Environment & Hardware Baseline

- **Device**: Realme RMX3521 (Snapdragon 680 / Adreno 610 / 8 GB RAM / Android 14 API 34, `arm64-v8a`)
- **Local Runtime**: LiteRT-LM Android `0.16.1`, `gemma3-1b-it-int4.litertlm` on **CPU** (supported baseline; GPU Adreno 610 excluded from default comparative baselines as experimental).
- **Cloud Runtime Tiers (Explicitly Separated)**:
  1. **Mocked Cloud Transport**: JVM `MockWebServer` / deterministic SSE fakes for fault injection, timeout, retry, and 401 refresh coverage (zero paid API calls).
  2. **Authenticated Local Gemini Proxy (`ADB reverse`)**: Existing `HELIOS-CLOUD-BACKEND` FastAPI server accessed from RMX3521 via `adb -s <DEVICE_SERIAL> reverse tcp:8080 tcp:8080` with Wi-Fi enabled (`AndroidNetworkStatusProvider` requires active `NET_CAPABILITY_INTERNET`).
  3. **Production Cloud Run Deployment**: Explicitly marked **BLOCKED** (no enabled GCP billing account).

---

## 2. Reproducibility & Thermal Control

1. Capture before every device batch:
   - `git rev-parse HEAD` **plus** working-tree source manifest SHA-256 (`benchmarks/scripts/validate_dataset.ps1` prints both dataset SHA-256 and uncommitted source manifest SHA-256).
   - APK `versionCode`/`versionName`, Android build fingerprint, model file SHA-256, backend configured model ID, Room schema version (`3`).
2. Close background consumer apps (`am kill-all` / manual swipe); record charging/battery state and thermal baseline (`cat /sys/class/thermal/thermal_zone*/temp`).
3. Keep device cool between heavy inference batches; wait for thermal equilibrium before timed runs.
4. **Backups before device suites**: Back up RMX3521 app database (`helios.db*`) and imported `.litertlm` model outside the Git repo (`scratch/`) before running fault tests; restore user baseline afterward.

---

## 3. Baseline Comparison Regimes & Eligibility Rules

Every comparison runs on the **exact same prompt text and decode limits** across four regimes without altering production CAHRA thresholds:

| Regime | Behavior | Policy-Ineligible / Unsupported Handling |
|---|---|---|
| **A. `LOCAL_ONLY`** | Forces non-tool prompts through `LOCAL_MODEL` only (`allowCloudProcessing = false`, local executor active). | Context-exceeding (`>2048` est. tokens) or missing local model marked `UNSUPPORTED_BASELINE` (never falls back to cloud). |
| **B. `CLOUD_ONLY`** | Forces eligible non-tool prompts through `CLOUD_MODEL` (`preferDeterministicTools` disabled for baseline comparison only where comparing model-only routing, or evaluated on model-eligible subset). | `SENSITIVE` without consent, default `UNCLASSIFIED` when disallowed, explicit offline directives, and offline network state are marked **`INELIGIBLE_POLICY`** / **`UNSUPPORTED_BASELINE`** — **never** sent to cloud to bypass policy! |
| **C. `CAHRA_HYBRID`** | Production `DefaultCahraRouter` + `RuleBasedTaskPlanner` + `RuleBasedRequestAnalyzer` with real policy/fallback. | Evaluates full 100-case dataset including tools, clarification, offline overrides, privacy, and recovery. |
| **D. `SYSTEM_TOOL`** | Deterministic tool execution stratum (`device_info`, `battery_status`, `network_status`, `installed_apps`, `launch_app`, `clipboard_write`). | Evaluated separately on schema/side-effect/confirmation fidelity rather than prose quality. |

**Common-Subset Rule**: When computing comparative `LOCAL_ONLY` vs `CLOUD_ONLY` vs `CAHRA_HYBRID` averages, compute BOTH:
- **Common Eligible Subset**: Cases eligible in *all* compared model regimes.
- **Full Regime Coverage**: Including `INELIGIBLE_POLICY` / `UNSUPPORTED_BASELINE` denominators transparently.

---

## 4. Repetition & Statistical Protocol

- **Functional Suite**: 1 deterministic pass across all 100 cases (automated harness + manual human rubric review where `verification_mode != AUTOMATED`).
- **Device Microbenchmarks (Local CPU, Local Proxy Gemini, Tools, Room)**:
  - **1 unmeasured warm-up** followed by **$N = 5$ repetitions** (local/cloud inference) or **$N = 10$ repetitions** (system tools, Room commits, outbox flush).
  - Report **median, min, max, and raw values** cleanly. Larger runs ($N \ge 20$) may be used only for cheap Room/tool timings for statistical `p90`/`p95` estimates; any `p90`/`p95` from smaller samples must be explicitly labeled **descriptive only, not statistically robust**.
- **Instrumentation Overhead Note**: Sampling `dumpsys meminfo` or `top` adds ~50–150 ms OS inspection overhead; memory/CPU sampling runs must **never** be mixed into clean latency timing runs (run timing pass and profiler pass separately).

---

## 5. Quality Evaluation Rules

- Do **not** rely on LLM self-grading as the sole evaluator.
- General knowledge, reasoning, and summarization cases use pre-defined `response_quality_rubric.required_concepts` / `forbidden_content` plus a 3-point human rubric (`0 = Incorrect/Hallucinated`, `1 = Partially Correct/Incomplete`, `2 = Accurate & Coherent`).

---

## 6. Raw Result JSON Schema

Each harness execution emits a sanitized JSON report containing:
- `run_id`, `run_type` (`SMOKE_TEST_ONLY` vs `PHASE_2_BENCHMARK`), `timestamp_utc`, `dataset_id`, `dataset_sha256`, `source_manifest_sha256`, `git_head`, `regime`, `environment`.
- `counts`: `total_cases`, `executed`, `ineligible_excluded`, `passed`, `failed`, `routing_matches`, `tool_successes`, `model_successes`, `refusals_correct`, `clarifications_correct`, `privacy_violations`, `duplicate_side_effects`.
- `metrics`: object mapping each functional/performance metric formula to `{ numerator, denominator, value_percent_or_ms, eligibility_note }`.
- `case_results`: list of per-case observations (`case_id`, `eligibility_status`, `actual_route`, `actual_executor_id`, `fallback_occurred`, `confirmation_prompted`, `outcome_classification`, `cloud_calls`, `latency_ms`, `ttfc_ms`, `pass`, `diagnostic`).
- **Privacy guarantee**: Zero prompts from personal chats, zero bearer/Firebase tokens, zero raw private clipboard payloads, and zero DB dumps may be written to `benchmarks/results/`.
