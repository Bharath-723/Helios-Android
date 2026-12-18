# HELIOS Android — System Architecture

**HELIOS** (*Hybrid Extensible Language Intelligence Operating System*) is a local-first, privacy-enforcing hybrid AI assistant for Android (`com.helios.mobile`). Its architecture separates pure domain policies and orchestration from Android framework gateways, durable Room storage, on-device LiteRT-LM execution, and Firebase-authenticated remote Gemini inference.

---

## 1. Overall System Architecture

```mermaid
flowchart TD
    subgraph UI["Presentation Layer (Jetpack Compose + MVVM)"]
        HS["HeliosScreen / Dialogs"]
        CVM["ChatViewModel (StateFlow + Generation Ownership)"]
        AVM["AuthViewModel"]
        LVM["LocalModelViewModel"]
        CSVM["CloudSettingsViewModel"]
        STB["StreamingTokenBatcher (50 ms)"]
        HS --> CVM
        HS --> AVM
        HS --> LVM
        HS --> CSVM
        CVM --> STB
    end

    subgraph Domain["Domain & Orchestration Layer (Pure Kotlin)"]
        AO["DefaultAgentOrchestrator"]
        TP["RuleBasedTaskPlanner"]
        RA["RuleBasedRequestAnalyzer + OfflineDirectiveParser"]
        CR["DefaultCahraRouter"]
        TEA["DefaultToolExecutionAdapter"]
        EP["DefaultExecutionPolicy"]
        AC["InMemoryExecutionApprovalCoordinator"]
        RV["DefaultResultVerifier / DefaultModelResultVerifier"]
        SR["StartupRecoveryCoordinator"]
        AO --> TP
        AO --> RA
        AO --> CR
        AO --> TEA
        AO --> RV
        TEA --> EP
        TEA --> AC
        TEA --> RV
        CVM --> AO
        CVM --> SR
    end

    subgraph Data["Data & Execution Layer"]
        ROOM["HeliosDatabase (Room v3: chat_messages, task_executions, step_executions, pending_assistant_responses)"]
        LRE["LiteRtLmLocalModelExecutor + DefaultLiteRtEngineSession (LiteRT-LM 0.16.1 CPU)"]
        FMR["FileLocalModelRepository (SHA-256 + SAF Import)"]
        OKC["OkHttpCloudModelExecutor (OpenAI-Compatible SSE)"]
        AUTH["FirebaseAuthRepository + SessionCloudAccessTokenProvider"]
        FS["FirebaseUserProfileRepository + AndroidFirestoreGateway (default DB)"]
        SYS["AndroidSystemToolsGateway (Build, Battery, Connectivity, PackageManager, Clipboard)"]
    end

    subgraph External["External & OS Boundaries"]
        OS["Android Framework & App Private Storage"]
        FA["Firebase Auth & Cloud Firestore"]
        BE["HELIOS FastAPI Backend (POST /v1/chat/completions) -> Gemini API"]
    end

    CVM --> ROOM
    AO --> ROOM
    TEA --> ROOM
    SR --> ROOM
    AO --> LRE
    LRE --> FMR
    AO --> OKC
    OKC --> AUTH
    CSVM --> FS
    AVM --> AUTH
    TEA --> SYS
    SYS --> OS
    FMR --> OS
    AUTH --> FA
    FS --> FA
    OKC --> BE
```

### Key Architectural Boundaries
- **Manual Dependency Injection (`AppContainer`)**: All gateways, Room DAOs, coordinators, executors, and repositories are wired explicitly in `AppContainer` (`app/src/main/java/com/helios/mobile/data/di/AppContainer.kt`) without Hilt/Dagger runtime overhead.
- **Presentation (`presentation/`)**: Uses Material 3 Compose (`HeliosScreen`, `AuthDialog`, `LocalModelManagerDialog`, `CloudSettingsDialog`), lifecycle-aware `collectAsStateWithLifecycle()`, immutable `ChatUiState`, stable `LazyColumn` keys, `rememberSaveable` draft input, and `StreamingTokenBatcher` (immediate first-token display, 50 ms subsequent batching).
- **Domain (`domain/`)**: Pure Kotlin interfaces and deterministic engines (`RuleBasedTaskPlanner`, `RuleBasedRequestAnalyzer`, `DefaultCahraRouter`, `DefaultAgentOrchestrator`, `DefaultToolExecutionAdapter`, `DefaultExecutionPolicy`, `InMemoryExecutionApprovalCoordinator`, `DefaultResultVerifier`, `DefaultModelResultVerifier`, `StartupRecoveryCoordinator`) have zero Android framework imports.
- **Data (`data/`)**: Implements Room v3 DAOs and transactions (`ChatRepositoryImpl`, `TaskExecutionRepositoryImpl`), on-device model storage and LiteRT-LM session management (`FileLocalModelRepository`, `LiteRtLmLocalModelExecutor`, `DefaultLiteRtEngineSession`), OkHttp SSE cloud streaming (`OkHttpCloudModelExecutor`, `OpenAiSseParser`), Firebase Auth / Credential Manager / Firestore gateways, and `AndroidSystemToolsGateway`.

---

## 2. End-to-End Request Execution Flow

```mermaid
sequenceDiagram
    actor User
    participant UI as HeliosScreen
    participant VM as ChatViewModel
    participant Repo as ChatRepository (Room)
    participant Orch as DefaultAgentOrchestrator
    participant Plan as RuleBasedTaskPlanner
    participant CAHRA as DefaultCahraRouter
    participant Exec as Tool / Model Executor
    participant Ledger as TaskExecutionRepository

    User->>UI: Enter prompt & tap Send
    UI->>VM: sendMessage(draftText)
    Note over VM: Synchronously assign generationId; reserve _isProcessing = true
    VM->>Repo: saveMessage(userMessage)
    VM->>Orch: execute(AgentRequest)
    Orch->>Ledger: recordPlanningStarted(requestId)
    Orch->>Plan: plan(effectiveRequest)
    Orch->>CAHRA: route(RoutingRequest, RoutingContext)
    alt TOOL_EXECUTION (read-only or confirmed)
        Orch->>Exec: ToolExecutionAdapter.executePlan(...)
    else LOCAL_MODEL or CLOUD_MODEL
        Orch->>Exec: executeStreaming(request)
        loop Streaming chunks
            Exec-->>Orch: ModelStreamEvent.TokenChunk
            Orch-->>VM: AgentProgress.ModelTokenDelta
            VM-->>UI: Batched StreamingResponseState (50 ms)
        end
    end
    Exec-->>Orch: Verified result
    Orch->>Ledger: commitCompletedWithPendingResponse(assistantMsg)
    Orch-->>VM: AgentProgress.Completed(result)
    VM->>Ledger: flushPendingResponseToChat(requestId)
    Ledger-->>Repo: Atomic chat_messages insert + outbox delete
    VM-->>UI: Clear streaming bubble & show persisted message
```

---

## 3. CAHRA Privacy-Aware Routing Decisions

`RuleBasedRequestAnalyzer` works with `OfflineDirectiveParser` to classify each request into `PrivacyLevel` (`PUBLIC`, `STANDARD`, `UNCLASSIFIED`, `SENSITIVE`), `TaskComplexity` (`TRIVIAL`, `SIMPLE`, `COMPLEX`), `estimatedContextTokens` (`~4 chars/token`), and `explicitOfflineOnly`. `DefaultCahraRouter` enforces deterministic, privacy-first selection:

```mermaid
flowchart TD
    Start["RoutingRequest + RoutingContext"] --> Blank{"rawText.isBlank()?"}
    Blank -- "Yes" --> R_UNSUP_BLANK["UNSUPPORTED (NO_ELIGIBLE_ROUTE)"]
    Blank -- "No" --> Clar{"needsClarification?"}
    Clar -- "Yes" --> R_CLAR["CLARIFICATION"]
    Clar -- "No" --> ToolCheck{"hasMatchingTool && preferDeterministicTools?"}
    ToolCheck -- "Yes" --> R_TOOL["TOOL_EXECUTION (no model fallback)"]
    ToolCheck -- "No" --> EvalBoth["Evaluate LOCAL_MODEL & CLOUD_MODEL eligibility"]

    EvalBoth --> PrivGate{"Privacy Gate (CLOUD_MODEL): SENSITIVE without USER_EXPLICIT_CONSENT, or UNCLASSIFIED without allowUnclassifiedInCloud?"}
    PrivGate -- "Blocked" --> CloudNo["Mark CLOUD_MODEL Rejected (PRIVACY_RESTRICTION)"]
    PrivGate -- "Allowed" --> NetOffline{"explicitOfflineOnly or !allowCloudProcessing or Network Unavailable?"}
    NetOffline -- "Yes" --> CloudNo2["Mark CLOUD_MODEL Rejected"]
    NetOffline -- "No" --> CloudCap["Check Cloud availability, complexity, maxContextTokens, latency"]

    CloudNo --> RouteSelect
    CloudNo2 --> RouteSelect
    CloudCap --> RouteSelect

    RouteSelect{"Selection Policy"}
    RouteSelect -- "COMPLEX && cloudEligible" --> PickCloud["Select CLOUD_MODEL (fallback = LOCAL_MODEL if eligible)"]
    RouteSelect -- "!COMPLEX && localEligible" --> PickLocal["Select LOCAL_MODEL (fallback = CLOUD_MODEL if eligible)"]
    RouteSelect -- "localEligible only" --> PickLocal2["Select LOCAL_MODEL"]
    RouteSelect -- "cloudEligible only" --> PickCloud2["Select CLOUD_MODEL"]
    RouteSelect -- "Neither eligible" --> PickUnsup["Select UNSUPPORTED"]
```

---

## 4. Local Inference Lifecycle (`LiteRT-LM 0.16.1` CPU)

`LiteRtLmLocalModelExecutor` enforces strict single-engine mutex isolation (`lifecycleMutex` and `generationMutex`), atomic cancellation awaiting native stream completion, and SHA-256 verified `.litertlm` model loading.

```mermaid
stateDiagram-v2
    [*] --> NoModelOrUnloaded
    NoModelOrUnloaded --> Importing: "FileLocalModelRepository.importModel (SAF)"
    Importing --> ValidatedStored: "SHA-256 & header verified"
    ValidatedStored --> LoadingCpu: "load(CPU) under lifecycleMutex"
    LoadingCpu --> Ready: "Engine + Conversation initialized (event=engine_loaded)"
    LoadingCpu --> LoadFailed: "Init exception / OOM -> cleanup"
    Ready --> Generating: "executeStreaming() under generationMutex"
    Generating --> Ready: "Completed (event=inference_complete)"
    Generating --> Cancelling: "Coroutine cancel / cancelCurrentRequest()"
    Cancelling --> Ready: "cancelProcess() + await nativeFinished (NonCancellable)"
    Generating --> LoadFailed: "Fatal backend error -> cancel + close session"
    Ready --> Unloaded: "unload() closes Conversation then Engine"
    Unloaded --> LoadingCpu: "Explicit user load"
```

Note on observed runtime configuration: In M6–M9 baselines, `AppContainer` invokes CPU inference (`Backend.CPU()`) with `maxNumTokens = null` and `DefaultLiteRtEngineSession` invokes `ConversationConfig()` (`maxOutputToken = null`). GPU (`Adreno 610` / `Backend.GPU()`) remains an isolated experimental option excluded from the supported production baseline.

---

## 5. Authenticated Cloud Inference (OpenAI-Compatible SSE -> Gemini Proxy)

```mermaid
sequenceDiagram
    participant Orch as DefaultAgentOrchestrator
    participant CloudExec as OkHttpCloudModelExecutor
    participant Tok as SessionCloudAccessTokenProvider
    participant Auth as FirebaseAuthRepository
    participant Net as OkHttp + EventSource
    participant BE as FastAPI Backend (/v1/chat/completions)
    participant Gemini as Google Gemini API

    Orch->>CloudExec: availability() + executeStreaming(request)
    CloudExec->>Tok: acquireAccessToken(requestId)
    Tok->>Auth: getIdToken(forceRefresh = false)
    Auth-->>Tok: Short-lived Firebase ID token (RAM only)
    Tok-->>CloudExec: CloudAuthResult.Authorized
    CloudExec->>Net: POST /v1/chat/completions (Authorization: Bearer <RAM token>)
    Net->>BE: Authenticated HTTPS (or debug loopback ADB reverse)
    BE->>BE: Verify Firebase ID token + enforce Firestore rate limit/lease
    BE->>Gemini: generate_content_stream()
    loop Streamed tokens
        Gemini-->>BE: Text delta
        BE-->>Net: OpenAI-compatible SSE chunk (data: {...})
        Net-->>CloudExec: onEvent -> ModelStreamEvent.TokenChunk
    end
    BE-->>Net: data: [DONE]
    CloudExec-->>Orch: ModelStreamEvent.Completed
    Note over CloudExec,Tok: Pre-stream HTTP 401 triggers 1 forced token refresh retry. Post-partial failures fail cleanly with 0 retries.
```

---

## 6. Two-Phase Confirmation-Gated Tool Execution

Non-idempotent system actions (`launch_app`, `clipboard_write`) never rely on planner self-authorization (`PlanningResult` confirmation flags are untrusted). Instead, trusted `AgentTool.riskLevel` and `AgentTool.requiresConfirmation` force a two-phase approval cycle:

```mermaid
sequenceDiagram
    participant VM as ChatViewModel
    participant Orch as DefaultAgentOrchestrator
    participant Adapter as DefaultToolExecutionAdapter
    participant Coord as InMemoryExecutionApprovalCoordinator
    participant Ledger as TaskExecutionRepository
    participant UI as HeliosScreen
    participant Tool as LaunchAppTool / ClipboardWriteTool

    Orch->>Adapter: executePlanOrRequestConfirmation(...)
    Adapter->>Adapter: Inspect trusted tool.requiresConfirmation
    Adapter->>Coord: registerPending(PendingConfirmation + SHA-256 inputDigest)
    Adapter->>Ledger: recordAwaitingConfirmation(...)
    Adapter-->>VM: AgentProgress.ConfirmationRequired
    VM-->>UI: Render confirmation card (Approve button & Deny)

    alt User taps Deny or cancels
        UI->>VM: denyPendingConfirmation()
        VM->>Coord: cancel(confirmationId)
        VM->>Ledger: markCancelled("USER_DENIED")
    else User taps Approve
        UI->>VM: approvePendingConfirmation()
        VM->>Coord: approveFromUser(confirmationId, requestId, stepId, toolId)
        Coord-->>VM: Single-use ExecutionApprovalToken
        VM->>Orch: executeConfirmed(pending, token)
        Orch->>Adapter: executeConfirmedStep(pending, token)
        Adapter->>Coord: consumeAuthorizedApproval(requestId, step, tool)
        Adapter->>Ledger: beginWriteAheadExecution(NON_IDEMPOTENT_SIDE_EFFECT)
        Adapter->>Tool: execute(stepId, input)
        Tool-->>Adapter: ToolResult (verified by DefaultResultVerifier)
        Adapter->>Ledger: commitCompletedWithPendingResponse(...)
    end
```

---

## 7. Execution Ledger State Transitions (`ExecutionStateMachine`)

Every tracked request persists lifecycle transitions in `task_executions` and `step_executions` (Room schema v3). Terminal states (`COMPLETED`, `PARTIAL_FAILURE`, `FAILED`, `CANCELLED`, `INTERRUPTED`, `UNCERTAIN_OUTCOME`) are strictly immutable.

```mermaid
stateDiagram-v2
    [*] --> PLANNING: "recordPlanningStarted()"
    PLANNING --> AWAITING_CONFIRMATION: "requiresConfirmation == true"
    PLANNING --> EXECUTING: "beginWriteAheadExecution()"
    PLANNING --> COMPLETED: "Direct/no-tool completion"
    PLANNING --> FAILED
    PLANNING --> CANCELLED
    PLANNING --> INTERRUPTED: "Startup recovery from dead process"

    AWAITING_CONFIRMATION --> EXECUTING: "Valid single-use token consumed"
    AWAITING_CONFIRMATION --> CANCELLED: "User Deny, superseded, or startup recovery"
    AWAITING_CONFIRMATION --> FAILED

    EXECUTING --> COMPLETED: "Verified success + atomic outbox commit"
    EXECUTING --> PARTIAL_FAILURE: "Multi-step partial completion"
    EXECUTING --> FAILED: "Read-only or pre-side-effect failure"
    EXECUTING --> CANCELLED: "Cooperative cancellation"
    EXECUTING --> INTERRUPTED: "Startup recovery (READ_ONLY_IDEMPOTENT)"
    EXECUTING --> UNCERTAIN_OUTCOME: "Startup recovery or post-exec DB fail (NON_IDEMPOTENT_SIDE_EFFECT)"
```

---

## 8. Transactional Outbox Persistence & Content-Verified Recovery

Assistant messages are written atomically alongside terminal task completion inside Room v3 (`pending_assistant_responses` has foreign key `request_id` → `task_executions.request_id` with `ON DELETE CASCADE`, and parent `TaskExecutionDao.insertTask` uses `OnConflictStrategy.ABORT` so duplicate inserts never cascade-delete child steps or outbox rows).

```mermaid
flowchart TD
    ExecDone["Verified Execution Success (Tool or Model)"] --> Tx["Room @Transaction: commitCompletedWithPendingResponse"]
    Tx --> T1["Update task_executions -> COMPLETED"]
    Tx --> T2["Insert pending_assistant_responses (deterministic id: assistant-requestId)"]
    T1 --> AckCheck{"Transaction acknowledged cleanly?"}
    T2 --> AckCheck
    AckCheck -- "Yes" --> Flush["flushPendingResponseToChat(requestId)"]
    AckCheck -- "No (Exception)" --> Reconcile["reconcileCompletedOutcome(requestId, expectedText)"]
    Reconcile -- "ExactMatch (text, role, userMessageId match)" --> Flush
    Reconcile -- "ConflictingDurableRecord / Missing" --> FailDurable["Report DURABLE_STATE_FAILURE (no overwrite / no silent rerun)"]
    Flush --> TxFlush["Room @Transaction: saveMessageIfAbsent(content-verified) + delete pending row"]
    TxFlush --> Persisted["Chat screen observes chat_messages via Room Flow"]
    TxFlush -- "Write fails" --> Banner["Preserve pending row + UI Retry Save without re-running tool/model"]
```

---

## 9. Process Termination, Generation Ownership & Startup Recovery

```mermaid
flowchart TD
    Boot["App Process Launch -> ChatViewModel.init()"] --> Guard{"StartupRecoveryCoordinator.reconcileOnStartup() (completedOnce / activeInProcessRequestIds)"}
    Guard --> Scan["Query task_executions WHERE status IN (PLANNING, AWAITING_CONFIRMATION, EXECUTING)"]
    Scan --> Empty{"Any stranded rows?"}
    Empty -- "Yes" --> ReconcileRow{"Evaluate ExecutionStateMachine.reconcileOnStartup()"}
    ReconcileRow -- "PLANNING" --> SetInt["Mark INTERRUPTED (never auto-replay)"]
    ReconcileRow -- "AWAITING_CONFIRMATION" --> SetCanc["Mark CANCELLED (in-memory token lost on kill)"]
    ReconcileRow -- "EXECUTING + READ_ONLY" --> SetInt2["Mark INTERRUPTED (safe to show recovery notice)"]
    ReconcileRow -- "EXECUTING + NON_IDEMPOTENT" --> SetUnc["Mark UNCERTAIN_OUTCOME (manual inspection; auto-retry disabled)"]
    Empty -- "No" --> OutboxScan["getPendingResponsesSnapshot()"]
    SetInt --> OutboxScan
    SetCanc --> OutboxScan
    SetInt2 --> OutboxScan
    SetUnc --> OutboxScan
    OutboxScan --> Claim{"claimAutoFlushAttempt(requestId) (max once per OS process startup)"}
    Claim -- "Allowed" --> FlushOutbox["Flush pending response atomically into chat_messages"]
    Claim -- "Already attempted" --> Done["Skip automatic loop; leave manual Retry if needed"]
```
