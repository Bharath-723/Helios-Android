# HELIOS Android — User Guide

**HELIOS** runs hybrid AI and deterministic Android system tools locally on your phone with transparent routing, two-phase confirmation, and crash-safe persistence.

---

## 1. Status Header Chips

- **`Account`**: Shows `Sign in` when signed out or your signed-in identity. Tap to sign in via Email/Password or Google (Credential Manager), trigger password reset, or sign out (signing out immediately clears in-memory cloud tokens).
- **`Model`**: Manage local Gemma 3 1B IT INT4 (`gemma3-1b-it-int4.litertlm`): import from Android file picker (SHA-256 verified), load onto **CPU** (`CPU Ready`), or unload to free ~`1.1–1.6 GiB` of RAM.
- **`Cloud`**: Configure your external FastAPI backend URL (`https://...` in release, `http://127.0.0.1:8080` over USB `adb reverse` in debug), model identifier, timeouts, **Allow cloud processing**, and **Allow unclassified prompts in cloud**. Both cloud toggles are **Off** by default.

---

## 2. Supported Capabilities & Example Prompts

### Deterministic System Tools (`100–500 ms`, Zero Cloud Transmission)
| Capability | Working Example Prompts | Confirmation Required? |
|---|---|---|
| Assistant capabilities | `"What can you do?"`, `"What are your capabilities"` | No (Read-only) |
| Device information | `"Show my device information"`, `"Show my Android version"` | No (Read-only) |
| Battery status | `"What is my battery status?"`, `"What is my battery level?"`, `"Is my phone charging?"` | No (Read-only) |
| Network connectivity | `"What is my network status?"`, `"Is Wi-Fi connected?"` | No (Read-only) |
| Installed launcher apps | `"Show installed apps"`, `"List installed apps"` | No (Read-only, Local-only) |
| Copy to clipboard | `"Copy Hello World to clipboard"`, `"Copy to clipboard: Meet at 14:30"` | **Yes (`Approve & Copy` / `Deny`)** |
| Launch app | `"Open Settings"`, `"Launch Calculator"`, `"Open com.example.app"` | **Yes (`Approve & Launch` / `Deny`)** |

### Local & Hybrid AI Generation
- **General / Simple prompts**: Route to local CPU Gemma when loaded (e.g., `"What causes ocean tides on Earth?"`, `"Explain what RAM does in a smartphone."`).
- **Explicit Offline Mode**: Prefix any prompt with `"Answer offline: ..."`, `"Offline only: ..."`, or `"Use the local model: ..."` to forbid cloud routing regardless of network state.
- **Complex Reasoning / Cloud**: When Cloud is signed in, configured, enabled, online, and permitted by policy, complex analytical prompts route to your Gemini proxy and fall back at most once if eligible.

---

## 3. Known Unsupported Requests & Clarification Behavior

- **Clarifications**: Short ambiguous prompts (`"status"`, `"copy"`, `"open"`, or app queries matching multiple packages) ask for clarification without guessing or executing side effects.
- **Unsupported Actions**: Requests outside current tool scope (e.g., `"Read my notifications"`, `"Set an alarm"`, compound commands like `"Open YouTube and play music"`, missing apps, or clipboard payloads `>4,000` characters) are safely declined.
- **Planner Phrasing Note**: Rephrase unsupported wording variants like `"What phone model is this?"` → `"What is my device model?"`, `"Am I connected to Wi-Fi?"` → `"Is Wi-Fi connected?"`, or `"Is mobile data on?"` → `"Is mobile data connected?"`.

---

## 4. Troubleshooting & Crash Recovery

- **Recovery Banners**: If the OS terminates HELIOS mid-task or storage fails after an action:
  - **`UNCERTAIN SIDE EFFECT`**: Shown if termination happened while a non-idempotent action (`launch_app`, `clipboard_write`) was `EXECUTING`. HELIOS **never auto-replays** the action; verify manually and tap **Dismiss**.
  - **Pending Outbox Retry**: If execution succeeded but saving the reply failed, tap **Retry Save** to flush the stored response cleanly without re-running the tool or AI model.
- **Slow or Very Long Local Reply**: Unconstrained local prompts (`maxOutputTokens` unset in baseline) can generate long outputs (`~4 chunks/s`); tap **Cancel** at any time (`~3.4 s` settling time) to abort cleanly without saving partial text.
- **Clearing Model RAM**: Tap the **`Model`** chip → **`Unload`** when finished with local AI to reclaim over `1.1 GiB` of memory.
