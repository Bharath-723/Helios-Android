# HELIOS Benchmark Artifacts (`benchmarks/`)

Sanitized evaluation dataset, schema, protocol, validation scripts, and Phase 2+ output locations for **HELIOS Android (Milestone M9)**.

## Directory Layout

- [`test_cases.schema.json`](test_cases.schema.json) — JSON Schema validating the 100-case synthetic dataset.
- [`test_cases.json`](test_cases.json) — Frozen 100-case synthetic functional evaluation suite spanning all 20 HELIOS capability, routing, fault, and recovery categories.
- [`evaluation_protocol.md`](evaluation_protocol.md) — Controlled RMX3521 execution procedures, CAHRA baseline comparisons, thermal/warm-up controls, and raw result format.
- [`metric_definitions.md`](metric_definitions.md) — Exact numerator/denominator definitions for functional accuracy, privacy compliance, and monotonic performance metrics.
- `scripts/validate_dataset.ps1` — PowerShell validator verifying dataset schema compliance, 100-case coverage, category counts, synthetic-only safety, dataset SHA-256, and working-tree source manifest SHA-256.
- `results/` — Directory for sanitized aggregate/smoke-test JSON outputs (never raw private device logs or credentials).
- `reports/` — Directory for M9 evaluation summary reports.

## Source & Kotlin Harness Files

Test-only Kotlin benchmark harness & smoke runner live in the JVM test source set (without altering production routing logic):
- `app/src/test/java/com/helios/mobile/benchmark/BenchmarkModels.kt`
- `app/src/test/java/com/helios/mobile/benchmark/BenchmarkHarnessRunner.kt`
- `app/src/test/java/com/helios/mobile/benchmark/M9Phase1HarnessSmokeTest.kt`

## Verification & Validation Commands

```powershell
# 1. Validate test_cases.json schema invariants + compute dataset & source manifest SHA-256
powershell -ExecutionPolicy Bypass -File benchmarks/scripts/validate_dataset.ps1

# 2. Run M9 Phase 1 harness smoke test + full JVM regression suite
.\gradlew.bat :app:testDebugUnitTest --no-daemon --offline
```

## Privacy & Git Hygiene Exclusions

- Never store Firebase ID tokens, bearer credentials, Gemini API keys, `google-services.json`, `.litertlm` weights, or real Room database backups under `benchmarks/`.
- Local scratch backups and raw ADB dumps belong outside the repository (ignored by `.gitignore` patterns such as `*.log`, `*.litertlm`, `.env*`).
