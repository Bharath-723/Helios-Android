# HELIOS Android — Release & Publication Readiness Assessment

This document distinguishes **academic/engineering M9 project completion** from **public source repository publication readiness** and **production cloud deployment readiness**.

---

## 1. Completed M1–M9 Baseline Summary

- **Codebase & Architecture**: Complete across M1–M8 (`com.helios.mobile`, Room schema v3, CAHRA routing, 7 deterministic system tools, SHA-256 single-use two-phase confirmations, LiteRT-LM `0.16.1` CPU streaming, OkHttp SSE client, Firebase Auth/Firestore integration).
- **Regression Verification**:
  - **JVM Suite (`249/249` across `35` suites)**: Freshly executed and passing in Phase 3 (`.\gradlew.bat :app:testDebugUnitTest --offline --no-daemon`).
  - **Instrumented Suite (`32/32` across `11` suites)**: Reused frozen Phase 1 physical RMX3521 baseline (verified against identical `SOURCE_MANIFEST_SHA256` and `DEBUG_APK_SHA256`).
- **Evaluation Benchmark**: `100`-case synthetic dataset (`83/100` raw harness correctness, `95/100` evidence-reconciled correctness, `0` privacy violations, `0` duplicate side effects within evaluated scenarios).

---

## 2. Verified Capabilities vs. Known Defects & Limitations

- **Verified Capabilities**: Offline Room conversation persistence (`1,001` rows tested), local CPU inference streaming (`6.008–13.992 s` median), mid-decode cancellation (`~3.378 s`), two-phase confirmation `Deny`/`Approve` enforcement (`launch_app`, `clipboard_write`), seeded `EXECUTING` side-effect crash recovery to `UNCERTAIN_OUTCOME` without replay, idempotent transactional outbox recovery across `6` restarts, and live `network_status` offline isolation.
- **Known Defects**: `5` deterministic phrasing misses in `RuleBasedTaskPlanner` (`FN-DV-04`, `FN-DV-05`, `FN-NS-02`, `FN-NS-03`, `FN-NS-05`); `maxOutputTokens = null` allowing `181.358 s` unconstrained output on long prompts.
- **Experimental Limitations**: `~1,707.7 MiB` active CPU decode PSS; unavailable native tokenizer token counts; `UNAVAILABLE_WITHOUT_PRODUCTION_INSTRUMENTATION` isolated sub-operation timers; no energy rail instrumentation.

---

## 3. Production Deployment Blockers

1. **No GCP Billing Account (`BLOCKED`)**: Production Cloud Run deployment for `HELIOS-CLOUD-BACKEND` cannot be provisioned until billing is enabled on `<YOUR_FIREBASE_PROJECT_ID>`.
2. **Genuine Live Cloud E2E Evaluation (`BLOCKED`)**: Live authenticated Gemini inference over the local proxy was skipped when manual Firebase sign-in on RMX3521 was declined.
3. **Production Hardening Recommended Prior to Public Play Release**: Configure explicit `maxOutputTokens` budget, add `android:allowBackup="false"` (or strict exclusion rules for Room/auth storage), implement idle CPU engine eviction, add request-scoped sensitive-cloud UI consent, and complete production TLS backend deployment.

---

## 4. Public Repository Publication Readiness

- **Secret & PII Hygiene**: Inspected tracked files, untracked files, documentation, generated benchmark outputs, `app/schemas/`, and Git history:
  - Excluded via `.gitignore` and verified absent from publication files: `local.properties`, `app/google-services.json`, `.env*`, service-account JSONs, signing keystores, `.litertlm` weights, raw device DB backups, private chat transcripts, clipboard payloads, and private package lists.
  - Zero secret matches found in public benchmark artifacts and documentation (`LEAK_MATCHES=0`).
- **Frozen Experimental Provenance vs. Sanitized Publication Manifest**:
  - Original M9 experimental source manifest ([benchmarks/source_manifest.sha256](file:///D:/Projects/HELIOS-Android/benchmarks/source_manifest.sha256)) is preserved (`bf36d85ed9201d8c6c2a602d5056b9a0cb3261697f79948f6ae85f320d09b5f`, `192` files), alongside frozen `DATASET_SHA256 = 90df52afb44f2a938ecb74aa26f4cfc8213e37184cb5d81df724e288d0e2453d`, `DEBUG_APK_SHA256 = c2767bae7b59ebdf29fc95266e57430454c045c456cd75e419cab5a5cbd2cd78`, and `ANDROID_TEST_APK_SHA256 = d2b25c5b10b0fbe581ca2c6f2c87dd109c6a6f460972aeb53c6f90e8496a8fca`.
  - Pre-merge privacy housekeeping replaced the physical ADB serial (`<DEVICE_SERIAL>`) in `benchmarks/evaluation_protocol.md` (`52c964ea6f36db5af590f1869aaee7773e4136fb76a51dbfca8dfdceb6313f07` → `0d33d23b69707a884de868a17741f22136f75331ea844fe352219cbdd9aacec8`) and the project identifier (`<FIREBASE_PROJECT_ID>`) in `benchmarks/results/cloud_performance.csv` (new SHA-256 `3ad584a346abe3766413126c40430eb538f656bfa70afaa6730c70155ea114e5`), without changing any source code, benchmark expectations, or measured numeric values.
  - Sanitized publication manifest ([benchmarks/publication_manifest.sha256](file:///D:/Projects/HELIOS-Android/benchmarks/publication_manifest.sha256)): `2c139680ef55bdb605b6397b22b65d1b23a1995a989eb32446b367580e2ad2df` (`192` files; all `191` source/dataset/schema/test/Gradle files unchanged).

---

## 5. Final Release Recommendation

- **M9 Project Freeze & Documentation Closure**: **READY FOR APPROVAL** — all technical documentation, architecture diagrams, security threat model, experimental evaluation report, and regression/integrity checks are verified.
- **Public GitHub Source Sync**: **READY (awaiting explicit user commit/push authorization)** after reviewing untracked/modified file staging.
- **External End-User Production Launch**: **HOLD / NOT RECOMMENDED FOR GENERAL PRODUCTION** until the GCP Cloud Run backend is deployed, live Gemini E2E verification is completed, and `P0` local token-budget & planner phrasing fixes are delivered in a follow-up maintenance release.
