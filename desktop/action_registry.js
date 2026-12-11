/**
 * Desktop Action Registry, Schema Validator & Safe Allowlist (Phase 1 -> Phase 3 modularized)
 */

const policyEngine = require('./policy_engine');
const auditLog = require('./audit_log');
const systemController = require('./system_controller');

/**
 * Validate and clamp action request arguments strictly against a declarative schema.
 */
function validateArgs(schema, rawArgs) {
  const args = (rawArgs && typeof rawArgs === 'object' && !Array.isArray(rawArgs)) ? rawArgs : {};
  const clean = {};
  if (!schema) return clean;
  for (const [key, rule] of Object.entries(schema)) {
    const val = args[key];
    if (val === undefined || val === null) {
      if (rule.required) throw new Error(`Missing required arg "${key}"`);
      if (rule.default !== undefined) clean[key] = rule.default;
      continue;
    }
    if (rule.type === 'int') {
      const n = Number(val);
      if (!Number.isFinite(n)) throw new Error(`Invalid number "${key}"`);
      clean[key] = Math.max(rule.min, Math.min(rule.max, Math.round(n)));
    } else if (rule.type === 'boolean') {
      clean[key] = Boolean(val);
    } else if (rule.type === 'string') {
      if (typeof val !== 'string') throw new Error(`Invalid string "${key}"`);
      if (val.length > rule.maxLength) throw new Error(`"${key}" exceeds ${rule.maxLength} chars`);
      clean[key] = val;
    }
  }
  return clean;
}

/**
 * Exact argv allowlist for zero-risk read-only commands.
 */
function isSafeReadOnlyCommand(toolName, args) {
  if (toolName !== 'run_command') return false;
  const raw = typeof args?.CommandLine === 'string' ? args.CommandLine.trim() : '';
  if (!raw || /[;&|`$<>()\r\n"'\\*?~]/.test(raw)) return false;

  const tokens = raw.split(/\s+/).filter(Boolean);
  if (tokens.length === 0) return false;
  const bin = tokens[0].toLowerCase();

  if (bin === 'git' && tokens.length >= 2) {
    const sub = tokens[1].toLowerCase();
    const rest = tokens.slice(2);
    if (sub === 'status') return rest.every(t => ['-s', '--short', '-b', '--branch', '--porcelain'].includes(t));
    if (sub === 'diff') return rest.every(t => ['--stat', '--name-only', '--name-status', '--staged', '--cached'].includes(t));
    if (sub === 'log') return rest.every(t => /^(-n\d+|--max-count=\d+|--oneline|--stat)$/.test(t));
    return false;
  }
  if (bin === 'tasklist') return tokens.slice(1).every(t => /^(\/fo|table|csv|\/nh)$/i.test(t));
  if (bin === 'where.exe') return tokens.length === 2 && /^[a-zA-Z0-9._-]+$/.test(tokens[1]);
  return false;
}

const QUIET_AUDIT_ACTIONS = new Set([
  'system_stats',
  'peek',
  'get_volume',
  'sentry_status',
  'get_audit_log',
  'get_policy',
  'list_apps'
]);

/**
 * Build the schema-validated action dispatch registry bound to live agent runtime hooks.
 */
function createActionRegistry(deps) {
  const { getCapabilities, getDeviceId, onClipboardWrittenFromPhone } = deps;

  return {
    lock: { cap: 'lock', schema: {}, run: () => systemController.lockScreen() },
    system_stats: {
      cap: 'system_stats',
      schema: {},
      run: async () => {
        const res = await systemController.getSystemStats();
        if (res && res.stats) {
          res.stats.capabilities = getCapabilities();
          res.stats.deviceId = getDeviceId();
        }
        return res;
      }
    },
    sleep_display: { cap: 'display_audio', schema: {}, run: () => systemController.sleepDisplay() },
    wake_display: { cap: 'display_audio', schema: {}, run: () => systemController.wakeDisplay() },
    toggle_mute: { cap: 'display_audio', schema: {}, run: () => systemController.toggleMute() },
    get_volume: { cap: 'display_audio', schema: {}, run: () => systemController.getVolumeState() },
    adjust_volume: { cap: 'display_audio', schema: { isUp: { type: 'boolean', required: true } }, run: (a) => systemController.adjustVolume(a.isUp) },
    set_volume: { cap: 'display_audio', schema: { percent: { type: 'int', min: 0, max: 100, required: true } }, run: (a) => systemController.setVolume(a.percent) },
    list_apps: { cap: 'process_control', schema: {}, run: () => systemController.listRunningApps() },
    close_app: {
      cap: 'process_control',
      schema: { pid: { type: 'int', min: 5, max: 4194304, required: true }, force: { type: 'boolean', default: false } },
      run: (a) => systemController.closeApp(a.pid, a.force)
    },
    screenshot: {
      cap: 'screenshot',
      schema: { maxWidth: { type: 'int', min: 320, max: 1280, default: 1024 }, quality: { type: 'int', min: 25, max: 85, default: 65 } },
      run: (a) => systemController.takeScreenshot(a.maxWidth, a.quality)
    },
    peek: {
      cap: 'screenshot',
      schema: { maxWidth: { type: 'int', min: 320, max: 1280, default: 720 }, quality: { type: 'int', min: 25, max: 85, default: 45 } },
      run: (a) => systemController.takeScreenshot(a.maxWidth, a.quality)
    },
    get_clipboard: { cap: 'clipboard', schema: {}, run: () => systemController.getClipboard() },
    set_clipboard: {
      cap: 'clipboard',
      schema: { text: { type: 'string', maxLength: 100000, required: true } },
      run: async (a) => {
        if (onClipboardWrittenFromPhone) onClipboardWrittenFromPhone(a.text);
        return systemController.setClipboard(a.text);
      }
    },
    save_file: {
      cap: 'files',
      schema: { name: { type: 'string', maxLength: 200, required: true }, base64: { type: 'string', maxLength: 12000000, required: true } },
      run: (a) => systemController.saveFile(a.name, a.base64)
    },
    list_pc_files: { cap: 'files', schema: {}, run: () => systemController.listPcFiles() },
    get_pc_file: { cap: 'files', schema: { name: { type: 'string', maxLength: 200, required: true } }, run: (a) => systemController.getPcFile(a.name) },
    sentry_peek: { cap: 'camera', schema: {}, run: () => systemController.getStealthCamPeek() },
    sentry_start: { cap: 'camera', schema: { threshold: { type: 'int', min: 60, max: 350, default: 110 } }, run: (a) => systemController.startSentryGuard(a.threshold) },
    sentry_stop: { cap: 'camera', schema: {}, run: () => systemController.stopSentryGuard() },
    sentry_status: {
      cap: 'approvals',
      schema: {},
      run: () => ({
        ok: true,
        armed: systemController.isSentryArmed(),
        cameraEnabled: Boolean(getCapabilities().camera),
        message: systemController.isSentryArmed() ? 'Sentry Armed' : 'Sentry Disarmed'
      })
    },
    get_audit_log: {
      cap: 'approvals',
      schema: { limit: { type: 'int', min: 1, max: 100, default: 50 }, filter: { type: 'string', maxLength: 100, default: '' } },
      run: (a) => ({ ok: true, audit: auditLog.queryAuditEntries(a) })
    },
    get_policy: {
      cap: 'approvals',
      schema: {},
      run: () => ({ ok: true, policy: policyEngine.loadPolicyState(), capabilities: getCapabilities() })
    },
    add_deny_rule: {
      cap: 'approvals',
      schema: {
        pattern: { type: 'string', maxLength: 200, required: true },
        matchType: { type: 'string', maxLength: 20, default: 'prefix' },
        note: { type: 'string', maxLength: 120, default: '' }
      },
      run: (a) => {
        const rule = policyEngine.addDenyRule(a);
        auditLog.appendAuditEvent({ type: 'policy', actor: 'phone', summary: `Added deny rule: ${rule.pattern}`, outcome: 'deny_rule_added' });
        return { ok: true, rule, policy: policyEngine.loadPolicyState() };
      }
    },
    remove_deny_rule: {
      cap: 'approvals',
      schema: { id: { type: 'string', maxLength: 64, required: true } },
      run: (a) => {
        const removed = policyEngine.removeDenyRule(a.id);
        if (removed) auditLog.appendAuditEvent({ type: 'policy', actor: 'phone', summary: `Removed deny rule ${a.id}`, outcome: 'deny_rule_removed' });
        return { ok: true, removed, policy: policyEngine.loadPolicyState() };
      }
    },
    revoke_grant: {
      cap: 'approvals',
      schema: { id: { type: 'string', maxLength: 64, required: true } },
      run: (a) => {
        const removed = policyEngine.revokeGrant(a.id);
        if (removed) auditLog.appendAuditEvent({ type: 'policy', actor: 'phone', summary: `Revoked grant ${a.id}`, outcome: 'grant_revoked' });
        return { ok: true, removed, policy: policyEngine.loadPolicyState() };
      }
    }
  };
}

/**
 * Execute an action.request envelope against pause/replay/capability/schema gates and record audit trail.
 */
async function dispatchActionRequest(registry, envelope, payload, deps) {
  const { isPaused, getCapabilities, actionMaxAgeMs, sendToPeer } = deps;
  const action = payload.body?.action;
  const rawArgs = payload.body?.args || {};
  const rid = payload.rid;
  const exp = Number(payload.body?.exp || 0);
  const caps = getCapabilities();

  let result = { ok: false, error: `Unknown or removed action: ${action}` };

  if (isPaused() && action !== 'lock' && action !== 'system_stats') {
    result = { ok: false, error: 'Remote actions are paused on workstation' };
  } else if (exp > 0 && Date.now() > exp) {
    result = { ok: false, error: 'Stale action request expired' };
  } else if (payload.body?.ts && Math.abs(Date.now() - Number(payload.body.ts)) > actionMaxAgeMs && exp === 0) {
    result = { ok: false, error: 'Action outside replay window' };
  } else if (action && Object.prototype.hasOwnProperty.call(registry, action)) {
    const entry = registry[action];
    if (!caps[entry.cap]) {
      result = { ok: false, error: `Capability "${entry.cap}" disabled on desktop host` };
      auditLog.appendAuditEvent({ type: 'action', rid, actor: envelope.from, summary: `Blocked action: ${action} (${entry.cap}=false)`, outcome: 'capability_blocked' });
    } else {
      try {
        const validArgs = validateArgs(entry.schema, rawArgs);
        result = await entry.run(validArgs);
        if (!QUIET_AUDIT_ACTIONS.has(action)) {
          auditLog.appendAuditEvent({ type: 'action', rid, actor: envelope.from, summary: `Action: ${action}`, outcome: result?.ok === false ? 'action_failed' : 'action_executed' });
        }
      } catch (err) {
        result = { ok: false, error: err.message || String(err) };
      }
    }
  }

  sendToPeer(envelope.from, { t: 'action.result', rid, body: result }, { cls: 'interactive', ttlS: 60 });
}

module.exports = {
  validateArgs,
  isSafeReadOnlyCommand,
  createActionRegistry,
  dispatchActionRequest
};
