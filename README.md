# Bridge Remote

Bridge Remote is an out-of-band remote approval companion and workstation control bridge for Google Antigravity (`run_command` `PreToolUse` hook). When an agent requests shell execution permission, Bridge routes the prompt over an outbound cryptographically authenticated WebSocket relay to your paired Android smartphone, binds a canonical SHA-256 command digest, gates `Allow` behind a per-use hardware Android KeyStore ECDSA signature (`BiometricPrompt.CryptoObject`), and verifies every decision on the desktop before executing.

---

## Implementation Status Matrix

| Capability | Status | Details |
|---|---|---|
| Cryptographic Device Identity | Implemented (Phase 1) | Desktop Ed25519 + Phone KeyStore ECDSA P-256 (`bridge_relay_auth_v1`); Relay challenge-response `BR1_AUTH` & public key pinning |
| QR + 6-Digit SAS Pairing | Implemented (Phase 1) | `bridge://pair` ticket + HKDF-SHA-256 6-digit SAS mutual confirmation; Relay enforces paired-only routing & device revocation |
| Biometric Hardware Decision Binding | Implemented (Phase 1) | Independent SHA-256 canonical JSON digest + `BiometricPrompt.CryptoObject` ECDSA P-256 per-use signature (`bridge_decision_sign_v1`), monotonic `seq`, single-use `rid`, and `BridgeOutbox` |
| Desktop Schema & Tray Supervisor | Implemented (Phase 1) | Declarative `ACTION_REGISTRY` input schemas, redacted rotating logger (`%LOCALAPPDATA%\Bridge\logs\bridge.log`), and `BridgeTray.exe` with Panic & QR pairing dialog |
| Local IPC Auth & Origin Lock | Implemented (Phase 0) | Loopback `127.0.0.1:48484` guarded by `%LOCALAPPDATA%\Bridge\ipc.token`, Host check, no CORS, 1 MB cap |
| Desktop Capability Flags | Implemented (Phase 0) | `approvals`, `lock`, `system_stats`, `notifications` ON; `camera`/files/clipboard/process default OFF |
| Continuous Live Video Streaming | Implemented | Binary `BRMS` frames over WS + loopback HTTP `LocalMjpegServer` (gated by capability flags & pairing) |
| Windows OS & Toast Alerts | Implemented | `BridgeMonitor.exe` emits lock/unlock/power + optional Windows 11 toast notifications |
| Spike S-03 Failure Modes | Partial | `hook.js` defaults to `"ask"` (`"deny"` optional); host mode matrix in `spikes/s03_failure_semantics/RESULTS.md` |
| E2E XChaCha20-Poly1305 Payload | Implemented (Phase 2) | X25519 key agreement + HKDF-SHA-256 + `XChaCha20-Poly1305` AEAD across JSON envelopes & encrypted `BRMS` live video frames (`lazysodium-android` + `libsodium-wrappers`), with downgrade rejection & 5-failure poison quarantine |
| Battery, Wake & Fast Defer | Implemented (Phase 2) | 8s `approval.receipt` fast pocket-deferral (`approval.cancel`), Android `Balanced` 4-min keepalive mode, `targetSdk 35` FGS `onTimeout` handling, `WorkManager` + `BootReceiver`, battery/autostart helper, & content-free FCM wake dispatch |
| Native Windows Event Watchers | Implemented (Phase 2) | `bridge_native.exe` (`EnumWindows` apps, native battery/display) & `BridgeMonitor` `AddClipboardFormatListener` (`WM_CLIPBOARDUPDATE` skipping password-manager `ExcludeClipboardContentFromMonitorProcessing`) replace hot-path PowerShell/polling |
| Policy, Scoped Grants & Audit | Implemented (Phase 3) | On-device + host command risk classifier (`policy_engine.js` / `CommandRiskClassifier.java`), biometric-gated 10m workspace-scoped grants, auto-deny rules, SHA-256 hash-chained `audit.jsonl`, & live `BridgeTray` / Android capability banners |
| Release Engineering, CI & Modular Agent | Implemented (Phase 3) | Split `desktop/agent.js` into `action_registry.js`, `approval_manager.js`, `ipc_server.js`; enabled Android R8/ProGuard (`minifyEnabled true`, `shrinkResources true`) + signing config; added GitHub Actions CI & Windows per-user installer/packager (`installer/`) |
| Kotlin Compose UI Rewrite | Implemented (Phase 3) | Native Kotlin + Jetpack Compose Material 3 (`BridgeViewModel` + `StateFlow` + `BridgeHistoryDb` SQLite audit store) replacing the legacy WebView + `@JavascriptInterface` surface |

---

## 1. Architecture Overview

1. **Antigravity Hook Client (`desktop/hook.js`):** Invoked by `.agents/hooks.json` (`matcher: "run_command"`). Authenticates to `127.0.0.1:48484/hook` using `%LOCALAPPDATA%\Bridge\ipc.token` and emits `{ decision: "auto_approve" | "deny" | "ask" }`.
2. **Desktop Agent & Trust Core (`desktop/agent.js`, `approval_manager.js`, `ipc_server.js`, `action_registry.js`, `policy_engine.js`, `audit_log.js`, `crypto_core.js`, `logger.js`):** Maintains persistent Ed25519 identity (`%LOCALAPPDATA%\Bridge\keys.json`), paired phone public keys (`pairings.json`), monotonic sequence counters (`seq_state.json`), canonical JSON SHA-256 request digests, ECDSA decision verification, schema-validated `ACTION_REGISTRY`, command risk & scoped grant evaluation, tamper-evident hash-chained `audit.jsonl`, and structured redacted logging.
3. **Desktop Supervisor & Pair CLI (`desktop/BridgeTray.cs`, `desktop/pair_cli.js`):** Native WinForms system tray app (`BridgeTray.exe`) managing `agent.js`, displaying green/amber/red connectivity status, rendering QR + 6-digit SAS pairing dialogs, Pause/Resume controls, log access, and Panic (revoke all + lock PC).
4. **Cloud Relay (`relay/server.js`):** Enforces WebSocket `auth.challenge`/`auth.response` signatures, public-key pinning, IP auth throttling, mutual `pairings` enforcement for both JSON envelopes and binary `BRMS` frames, and server-stamped `from`.
5. **Android Companion (`android/`):** Native Kotlin Jetpack Compose Material 3 UI (`MainActivity.kt`, `BridgeViewModel.kt`, `BridgeHistoryDb.kt`) backed by `BridgeService.java`, `Phase1Crypto.java` (dual hardware KeyStore EC P-256 keys + X25519/XChaCha20), `BridgeOutbox.java`, multi-request monotonic approval queue, Google Code Scanner QR reader, and `BiometricPrompt.CryptoObject` signing — zero WebView / `@JavascriptInterface` surface.

---

## 2. Quick Setup (Windows + Android)

Requires **Node.js >= 20** (tested on Node 20 LTS & 24), **.NET Framework 4.x `csc.exe`** on Windows for native helpers, and **JDK 17 + Android SDK 35** for APK builds.

### Step 1: Install Dependencies & Build Native Windows Helpers
```powershell
npm --prefix relay install
npm --prefix desktop install
.\desktop\build_native.bat
```
*(Compiles `desktop/bridge_native.exe`, `desktop/volume_control.exe`, `desktop/BridgeMonitor.exe`, `desktop/BridgeDropZone.exe`, and `desktop/BridgeTray.exe` using .NET Framework `csc.exe`.)*

### Step 2: Start Relay & Desktop Tray Supervisor
Set a 32+ char operator secret on the Relay (`BRIDGE_AUTH_TOKEN`) and in `%LOCALAPPDATA%\Bridge\config.json` (see [`bridge.config.example.json`](bridge.config.example.json)) for initial Desktop enrollment:
```powershell
# Launch Tray Supervisor (manages desktop/agent.js automatically)
.\desktop\BridgeTray.exe

# Or install per-user to %LOCALAPPDATA%\BridgeApp with Start Menu + Startup integration:
powershell -ExecutionPolicy Bypass -File .\installer\install_bridge.ps1
```
Or pair from terminal via authenticated Local IPC:
```powershell
node desktop\pair_cli.js
```

### Step 3: Build Android APK & Pair via QR + 6-Digit SAS
Build Debug or R8-Minified Release APKs cleanly with Gradle:
```powershell
gradle -p android assembleDebug
gradle -p android assembleRelease
```
*(To sign release builds, create gitignored `android/keystore.properties` or set `BRIDGE_KEYSTORE_PATH`, `BRIDGE_KEYSTORE_PASS`, `BRIDGE_KEY_ALIAS`, and `BRIDGE_KEY_PASS`.)*
Output APKs: `android/app/build/outputs/apk/debug/app-debug.apk` and `android/app/build/outputs/apk/release/`.
Open **Settings -> Scan QR** (or paste the `bridge://pair?...` URI and tap **Pair**), verify both screens show the exact same 6-digit SAS code, and tap **Confirm Matches**.

---

## 3. Antigravity Hook Setup
`.agents/hooks.json` in this workspace invokes `node desktop/hook.js` on `PreToolUse` (`run_command`). Non-terminal tools (`write_to_file`, MCP, browser actions) are not gated unless added cleanly to matcher policies and supported by tests.

---

## 4. Security Verification Suites
Run all Phase 0–3 security, policy/audit, and S-03 failure semantics suites:
```powershell
node tests\phase0_security.test.js
node tests\phase1_trust_core.test.js
node tests\phase2_privacy_power.test.js
node tests\phase3_policy_audit.test.js
node spikes\s03_failure_semantics\run_spike_s03.js
```

## 5. License
MIT — see [LICENSE](LICENSE).
