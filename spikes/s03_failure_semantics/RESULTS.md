# Spike S-03 / S-04 · Hook Failure Semantics & Latency

## Verified Hook Client Outputs (`run_spike_s03.js`)
Executed on Windows Node v24 (`node spikes/s03_failure_semantics/run_spike_s03.js`):

| Case | Condition | Exit | Output Decision | Cold-Start |
|---|---|---|---|---|
| Case 1 | Agent down, default `BRIDGE_FAIL_MODE` | `0` | `{"decision":"ask","reason":"Desktop agent not active"}` | `97 ms` |
| Case 2 | Agent down, `BRIDGE_FAIL_MODE=deny` | `0` | `{"decision":"deny","reason":"Desktop agent not active"}` | `94 ms` |
| Case 3 | Oversized stdin (> 1 MB), `failMode=deny` | `0` | `{"decision":"deny","reason":"Hook payload too large"}` | `97 ms` |
| Case 4 | Corrupt non-JSON IPC reply | `0` | `{"decision":"ask","reason":"Response parse error"}` | `192 ms` |

## Contract Scope & Host Modes (`[VERIFY]`)
- Documented Antigravity `PreToolUse` semantics (`antigravity integration.MD` §3.3):
  - `auto_approve`: verified in `spikes/s01_probe/probe.log`
  - `deny`: verified in `spikes/s01_probe/probe.log`
  - `ask`: replaces silent `"allow"` pass-through on failure/offline so Antigravity is explicitly asked to prompt rather than falling through silently under permissive modes; unattended runs can set `failMode: "deny"` in `%LOCALAPPDATA%\Bridge\config.json`.
- `.agents/hooks.json` matcher covers `run_command` only; non-terminal tools (`write_to_file`, MCP, browser actions) are not gated by `hook.js`.
- **[VERIFY]** Interactive host handling of `"ask"` vs `"force_ask"` across Antigravity presets (`Request Review`, `Default`, `Auto`, `Turbo`) and future Antigravity IDE updates must be re-verified directly from an interactive chat prompt whenever Antigravity updates.
