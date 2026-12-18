# HELIOS Android — Security & Privacy Architecture

This document defines the security controls, privacy guarantees, trust boundaries, and threat model implemented in HELIOS (`com.helios.mobile`).

> **Scope Statement**: Within all evaluated test suites (`249/249` JVM regression tests, `32/32` frozen Phase 1 Android instrumented tests, and physical RMX3521 security/recovery runs), **zero privacy violations and zero duplicate side effects were observed**. These measurements reflect behavior within tested scenarios rather than a formal mathematical proof covering untested runtime paths.

---

## 1. Privacy & Routing Controls (CAHRA)

1. **Conservative Classification (`RuleBasedRequestAnalyzer`)**:
   - Classifies explicit marker matches (such as passwords, OTPs, secrets, Aadhaar, PAN card, credit card, medical terms) and privacy-sensitive tools (`installed_apps`, `launch_app`, `clipboard_write`) as `PrivacyLevel.SENSITIVE`.
   - Prompts without sensitive markers default conservatively to `PrivacyLevel.UNCLASSIFIED` rather than assuming public safety.
   - `RuleBasedRequestAnalyzer` is explicitly documented as a heuristic starter classifier, not an exhaustive DLP/PII detector.
2. **Fail-Closed Cloud Policy (`DefaultCahraRouter`)**:
   - `CloudEndpointConfig` keeps cloud routing disabled by default (`cloudEnabled = false`, `allowCloudProcessing = false`, `allowUnclassifiedInCloud = false`).
   - `PrivacyLevel.UNCLASSIFIED` is prohibited from `CLOUD_MODEL` unless the user explicitly enables `allowUnclassifiedInCloud`.
   - `PrivacyLevel.SENSITIVE` is strictly blocked from `CLOUD_MODEL` unless a request-scoped `SensitiveCloudAuthorization` with `source = USER_EXPLICIT_CONSENT` and matching `authorizedRequestId == request.id` is present (and the UI currently does not expose a bypass switch, keeping sensitive prompts local-only).
3. **Explicit Offline Directives (`OfflineDirectiveParser`)**:
   - Leading unquoted directives such as `"Answer offline: ..."` or `"Use the local model: ..."` set `explicitOfflineOnly = true`, forcing `CLOUD_MODEL` rejection (`EXPLICIT_OFFLINE_DIRECTIVE`) before availability or network checks.

---

## 2. Authentication & Credential Hygiene

- **No Permanent Provider Keys in APK**: Permanent Gemini API keys and GCP service-account credentials never exist inside `HELIOS-Android` source files, `BuildConfig`, XML resources, Room, or `SharedPreferences`. All Gemini API requests pass through the external FastAPI backend.
- **Firebase Authentication (`FirebaseAuthRepository`)**: Supports Email/Password and Google Sign-In via AndroidX Credential Manager (`1.6.0`).
- **Volatile ID Tokens (`SessionCloudAccessTokenProvider`)**: Firebase ID tokens are acquired lazily in RAM (`getIdToken`) per request, checked for expiry (`expiresAtEpochMs`), never written to disk/Room/SavedStateHandle/logs, redacted from error strings (`sanitizeErrorDetail`), and cleared from RAM on sign-out.
- **TLS & Cleartext Policy**: Release builds enforce HTTPS-only cloud endpoints in `CloudEndpointConfig`; `http://127.0.0.1` / `localhost` is permitted exclusively in debug builds via `app/src/debug/res/xml/network_security_config.xml` for USB `adb reverse` testing.
- **Cloud Firestore Rules ([firestore.rules](file:///D:/Projects/HELIOS-Android/firestore.rules))**: Restrict `users/{uid}` and `users/{uid}/settings/cloud_preferences` strictly to `request.auth != null && request.auth.uid == uid`, enforcing field validation and disallowing cross-user access.

---

## 3. Confirmation Tokens, Side-Effect Protection & Replay Prevention

1. **No Planner Self-Authorization**: `DefaultToolExecutionAdapter` ignores any planner-supplied approval flags and derives confirmation requirements exclusively from trusted `AgentTool.riskLevel` and `AgentTool.requiresConfirmation`.
2. **Identity-Bound Ephemeral Tokens (`InMemoryExecutionApprovalCoordinator`)**:
   - Every `PendingConfirmation` computes a SHA-256 `ConfirmationInputDigest` binding canonical `toolId`, target `packageName`/`activityName`, and clipboard text payload length/contents without storing the raw secret in `ExecutionApprovalToken`.
   - `approveFromUser(...)` verifies `confirmationId`, `requestId`, `stepId`, `toolId`, and expiry (`DEFAULT_APPROVAL_TTL_MS = 120_000 ms`, bounded `MAX_TRACKED_ENTRIES = 64` store).
   - `consumeAuthorizedApproval(...)` transitions `ApprovalState` to `CONSUMED` inside a synchronized lock: tokens are strictly **single-use** and cleared across process restarts.
3. **Write-Ahead & Recovery Restrictions (`TaskExecutionRepositoryImpl`, `ExecutionStateMachine`)**:
   - Before executing a confirmed non-idempotent tool (`launch_app`, `clipboard_write`), `beginWriteAheadExecution` writes `EXECUTING` (`NON_IDEMPOTENT_SIDE_EFFECT`) to Room. If the pre-execution database write fails, execution is aborted fail-closed (`0` side effects).
   - Parent inserts in `TaskExecutionDao.insertTask` use `OnConflictStrategy.ABORT` so duplicate inserts never cascade-delete `step_executions` or `pending_assistant_responses`.
   - On startup, `StartupRecoveryCoordinator` marks abandoned `AWAITING_CONFIRMATION` rows `CANCELLED`, abandoned `PLANNING`/`EXECUTING (READ_ONLY_IDEMPOTENT)` rows `INTERRUPTED`, and abandoned `EXECUTING (NON_IDEMPOTENT_SIDE_EFFECT)` rows `UNCERTAIN_OUTCOME` — **never automatically replaying tools or model calls**.
4. **Content-Verified Idempotency**: `reconcileCompletedOutcome` verifies matching `status == COMPLETED`, `userMessageId`, `messageId == assistant-${requestId}`, `role`, and `responseText` before recovering a lost transaction acknowledgment.
5. **Bounded Retention & Sanitized Diagnostics**: `TaskExecutionDao.pruneEligibleTerminalTasks` preserves un-dismissed recovery notices and every task referenced by `pending_assistant_responses`. `LedgerSanitizer.sanitizeSummary` truncates to 160 chars, and raw clipboard payloads, prompts, tokens, and model replies are excluded from execution-ledger summaries and logs.

---

## 4. Android Manifest Permissions & Package Visibility

Verified in [AndroidManifest.xml](file:///D:/Projects/HELIOS-Android/app/src/main/AndroidManifest.xml):
- **Declared Permissions**: Only `android.permission.INTERNET` and `android.permission.ACCESS_NETWORK_STATE` (no `QUERY_ALL_PACKAGES`, contacts, SMS, location, camera, or microphone permissions).
- **Scoped `<queries>` Declaration**: Narrow `ACTION_MAIN` + `CATEGORY_LAUNCHER` intent filter so `InstalledAppsTool` discovers user launchable apps only.
- **Optional Native Libraries**: `libvndksupport.so` (`required="false"`) and `libOpenCL.so` (`required="false"`).
- **Local Model Integrity (`FileLocalModelRepository`)**: Imported `.litertlm` files are copied to app-private storage (`files/models/`) and verified against expected **SHA-256 checksums** (`gemma3-1b-it-int4.litertlm`).

---

## 5. Threat Model Summary

| Asset | Trust Boundary | Threat | Mitigation in Code | Residual Risk |
|---|---|---|---|---|
| User prompts & private text | Device ↔ Cloud Network | Unconsented transmission of PII/sensitive prompts to Gemini | CAHRA privacy gates (`SENSITIVE`/`UNCLASSIFIED` blocked by default), `OfflineDirectiveParser`, HTTPS release enforcement | Heuristic keyword analyzer is not a full DLP scanner (`UNCLASSIFIED` opt-in shifts responsibility to user) |
| Device actions (`launch_app`, `clipboard_write`) | Planner / UI ↔ OS APIs | Prompt injection or replay launching unintended apps or overwriting clipboard | Trusted `AgentTool.requiresConfirmation`, SHA-256 `ConfirmationInputDigest`, 120s TTL, single-use token, foreground/post-kill no-replay | User clicking Approve carelessly after inspecting card |
| Firebase ID tokens | App RAM ↔ Disk / Logs | Token extraction via logs, Room backups, or disk prefs | RAM-only `SessionCloudAccessTokenProvider`, `sanitizeErrorDetail`, expiry checks | Compromised/rooted device runtime memory inspection |
| Gemini API key | Android APK ↔ FastAPI Backend | Reverse-engineering permanent API key from APK | Backend-only secret isolation (`HELIOS-CLOUD-BACKEND`) | Backend compromise remains managed on server side |
| Clipboard / Chat integrity | App Process ↔ SQLite Storage | Duplicate side effects or lost replies across `force-stop`/crash | Room v3 write-ahead `EXECUTING`, `UNCERTAIN_OUTCOME` recovery, atomic transactional outbox + content check | `android:allowBackup="true"` on Android unless backup rules exclude sensitive data on production release hardening |
