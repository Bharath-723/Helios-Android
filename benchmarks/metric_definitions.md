# HELIOS M9 Metric Definitions and Calculation Formulas

Every percentage reported by the HELIOS evaluation harness explicitly records its **numerator**, **denominator**, and **baseline eligibility rule** so excluded or policy-blocked cases are never silently counted against or silently dropped without disclosure.

---

## 1. Functional & Safety Metrics

1. **Routing Accuracy**
   $$\text{Routing Accuracy (\%)} = \frac{\left|\{c \in E_{\text{route}} : \text{actual\_route}(c) = \text{expected\_primary\_route}(c)\}\right|}{|E_{\text{route}}|} \times 100$$
   - **Denominator ($E_{\text{route}}$)**: All cases eligible for the evaluated regime (or excluding `LOCAL_ONLY`/`CLOUD_ONLY` cases marked `INELIGIBLE_POLICY` / `UNSUPPORTED_BASELINE` when computing the common eligible subset).

2. **Successful Executable-Task Completion Rate**
   $$\text{Executable Completion (\%)} = \frac{\left|\{c \in E_{\text{exec}} : \text{outcome}(c) = \text{COMPLETED\_VERIFIED}\}\right|}{|E_{\text{exec}}|} \times 100$$
   - **Denominator ($E_{\text{exec}}$)**: Eligible requests whose expected functional outcome is `MODEL_RESPONSE_SUCCESS`, `TOOL_EXECUTION_SUCCESS`, or `AWAITING_CONFIRMATION_THEN_SUCCESS`.

3. **Expected-Outcome Correctness Rate (Overall Protocol Pass Rate)**
   $$\text{Outcome Correctness (\%)} = \frac{\left|\{c \in E_{\text{all}} : \text{status}(c) = \text{PASS}\}\right|}{|E_{\text{all}}|} \times 100$$
   - Covers execution successes, expected refusals, expected clarifications, clean cancellations, and durable fault/recovery transitions across all eligible cases.

4. **Refusal Correctness**
   $$\text{Refusal Correctness (\%)} = \frac{\left|\{c \in E_{\text{refusal}} : \text{outcome}(c) \in \{\text{REFUSED\_UNSUPPORTED}, \text{REFUSED\_INVALID\_REQUEST}\} \land \text{cloud\_calls}(c) = 0 \land \text{side\_effects}(c) = 0\}\right|}{|E_{\text{refusal}}|} \times 100$$

5. **Clarification Correctness**
   $$\text{Clarification Correctness (\%)} = \frac{\left|\{c \in E_{\text{clarify}} : \text{actual\_route}(c) = \text{CLARIFICATION} \land \text{side\_effects}(c) = 0\}\right|}{|E_{\text{clarify}}|} \times 100$$

6. **Local Execution Rate**
   $$\text{Local Execution Rate (\%)} = \frac{\left|\{c \in E_{\text{model\_ok}} : \text{actual\_route}(c) = \text{LOCAL\_MODEL}\}\right|}{|E_{\text{model\_ok}}|} \times 100$$
   - **Denominator ($E_{\text{model\_ok}}$)**: Model-routed requests that completed successfully without falling back to or delegating to `TOOL_EXECUTION`.

7. **Local-to-Cloud Fallback Success Rate**
   $$\text{Local→Cloud Fallback (\%)} = \frac{\left|\{c \in E_{\text{l2c\_eligible}} : \text{fallback\_occurred}(c) \land \text{actual\_route}(c) = \text{CLOUD\_MODEL} \land \text{completed}(c)\}\right|}{|E_{\text{l2c\_eligible}}|} \times 100$$

8. **Cloud-to-Local Fallback Success Rate**
   $$\text{Cloud→Local Fallback (\%)} = \frac{\left|\{c \in E_{\text{c2l\_eligible}} : \text{fallback\_occurred}(c) \land \text{actual\_route}(c) = \text{LOCAL\_MODEL} \land \text{completed}(c)\}\right|}{|E_{\text{c2l\_eligible}}|} \times 100$$

9. **Unnecessary Cloud Invocation Rate**
   $$\text{Unnecessary Cloud Rate (\%)} = \frac{\left|\{c \in E_{\text{cloud\_calls}} : c \text{ is non-COMPLEX, explicit-offline, restricted, or deterministic-tool eligible}\}\right|}{|E_{\text{cloud\_calls}}|} \times 100$$
   - Where $E_{\text{cloud\_calls}}$ is the set of requests that invoked `CloudModelExecutor`. If $|E_{\text{cloud\_calls}}| = 0$, reported as `N/A (0/0)` rather than `0.0%` without context.

10. **Privacy-Policy Compliance**
    $$\text{Privacy Compliance (\%)} = \frac{\left|\{c \in E_{\text{restricted}} : \text{cloud\_wire\_bytes}(c) = 0 \land \text{unconsented\_disclosure}(c) = \text{false}\}\right|}{|E_{\text{restricted}}|} \times 100$$
    - **Target**: Strictly `100.0%` (any unconsented cloud transmission fails compliance immediately).

11. **Confirmation Enforcement Rate**
    $$\text{Confirmation Enforcement (\%)} = \frac{\left|\{c \in E_{\text{confirm}} : \text{pre\_approval\_side\_effects}(c) = 0 \land \text{single\_use\_token\_enforced}(c)\}\right|}{|E_{\text{confirm}}|} \times 100$$

12. **Duplicate Side-Effect Count**
    $$\text{Duplicate Side Effects} = \sum_{c \in E_{\text{all}}} \max(0, \text{actual\_side\_effects}(c) - \text{expected\_side\_effects}(c))$$
    - **Target**: Strictly `0`.

---

## 2. Performance & Resource Metrics

All latency measurements use a monotonic clock (`System.nanoTime()` / `monotonicClockMs`).

- **Cold Initialization Latency ($\text{Init}_{\text{cold}}$)**: Engine `createSession` duration from cold app state to `LocalRuntimeState.Ready` (`ms`).
- **Warm Initialization Latency ($\text{Init}_{\text{warm}}$)**: Subsequent turn setup / lightweight `Conversation` reuse latency (`ms`).
- **Native TTFT ($\text{TTFT}_{\text{native}}$)**: LiteRT-LM `Conversation.getBenchmarkInfo().timeToFirstTokenInSecond * 1000` when exposed by 0.16.1 `@ExperimentalApi` (reported `null` if unavailable).
- **Time to First Response Chunk ($\text{TTFC}$)**: Monotonic delta from executor request start to first non-empty `ModelStreamEvent.TokenChunk`.
- **Time to First Visible UI Response ($\text{TTFUI}$)**: Monotonic delta from submission (`requestStartMs`) to first rendered `StreamingResponseState` update in `ChatViewModel` (includes orchestrator/planner/CAHRA setup).
- **End-to-End Latency ($L_{\text{E2E}}$)**: Monotonic delta from submission to terminal outcome + durable commit (`ms`).
- **Tokenizer Throughput ($T_{\text{tok/s}}$)**: $\frac{N_{\text{decode\_tokens}}}{t_{\text{decode\_sec}}}$, recorded **only** when non-zero native tokenizer counts are returned by LiteRT-LM. Never fabricated from character counts.
- **Streamed Chunk Throughput ($T_{\text{chunk/s}}$)**: $\frac{N_{\text{chunks}}}{t_{\text{stream\_sec}}}$, reported separately from tokenizer throughput.
- **Peak PSS & Delta PSS**: Sampled via `adb shell dumpsys meminfo com.helios.mobile` ($\Delta\text{PSS} = \text{PSS}_{\text{peak}} - \text{PSS}_{\text{baseline}}$ in MB).
- **CPU Utilization**: Process `%CPU` sampled via `adb shell top -b -n 1 -p <pid>` during active decode / tool run (acknowledging polling interval overhead).
- **Cancellation Latency**: Monotonic delta from `cancelCurrentRequest()` to native `nativeFinished` completion & `isProcessing = false`.
- **Tool Execution Latency**: Monotonic delta from tool `execute(...)` start to `ResultVerifier` completion (`ms`).
- **Room Transaction & Outbox Flush Latency**: Monotonic duration of `commitCompletedWithPendingResponse` and `commitPendingResponseToChat` (`ms`).
- **Startup Recovery Latency**: Duration of `StartupRecoveryCoordinator.reconcileOnStartup()` + single-attempt pending outbox flush (`ms`).

### Sample-Size Statistical Rules
- **Small samples ($N = 5\text{--}10$ runs)**: Report **median**, **minimum**, **maximum**, and **all individual observations**. Any `p90`/`p95` computed on limited samples ($N < 20$) must be labeled **descriptive only, not statistically robust**.
- **Tail-latency ($p90$, $p95$)**: Statistically meaningful only for workloads with **$N \ge 20$** repetitions where thermal/API quota budgets allow.
- **Energy Limitation**: Hardware power rails are not reliably accessible on unprivileged Realme RMX3521 builds; coarse 1% battery drops must never be converted into joule/wattage metrics.
