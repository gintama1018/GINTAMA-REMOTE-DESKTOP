/**
 * Bridge Policy Engine (Phase 3)
 * - Deterministic command risk classifier (high / medium / low + highlighted tokens)
 * - Workspace boundary detection
 * - Time-boxed scoped grants (never permits high-risk or chained commands)
 * - Auto-deny rules with persistence under %LOCALAPPDATA%\Bridge\policy.json
 */

const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { getStateDir, ensureStateDir } = require('./ipc_auth');

const MAX_GRANT_MINUTES = 60;
const MIN_GRANT_MINUTES = 1;
const MAX_GRANTS = 50;
const MAX_DENY_RULES = 100;

const HIGH_RISK_RULES = [
  { id: 'destructive_rm', label: 'Recursive/forced deletion', re: /\brm\s+-[a-z]*r[a-z]*f|\brm\s+-[a-z]*f[a-z]*r|\bdel\s+\/[sfq]|\brmdir\s+\/s|\brd\s+\/s|remove-item\b[^\n]*-recurse[^\n]*-force|remove-item\b[^\n]*-force[^\n]*-recurse/i },
  { id: 'disk_wipe', label: 'Disk format / partition modification', re: /\b(format|diskpart|fdisk|mkfs|dd)\b|\bcipher\s+\/w\b/i },
  { id: 'remote_exec', label: 'Remote download-and-execute', re: /(curl|wget|iwr|invoke-webrequest|invoke-restmethod)[^\n|]*\|\s*(sh|bash|zsh|pwsh|powershell|cmd|iex|invoke-expression)|powershell[^\n]*\s-(enc|encodedcommand)\b/i },
  { id: 'lolbin', label: 'Encoded/living-off-the-land execution', re: /\b(certutil\s+-urlcache|mshta|bitsadmin|regsvr32|rundll32\s+javascript:)\b/i },
  { id: 'priv_persist', label: 'Privilege, firewall, registry, or task persistence', re: /\b(reg\s+(add|delete)|net\s+(user|localgroup)|netsh\s+advfirewall|schtasks\s+\/create|sc\s+(create|delete|config)|bcdedit|runas|sudo|chmod\s+777|chown\s+root)\b/i },
  { id: 'git_destructive', label: 'Destructive Git history overwrite', re: /\bgit\s+(push\s+[^\n]*(--force|-f\b|--force-with-lease)|reset\s+--hard|clean\s+-[a-z]*f)/i }
];

const MEDIUM_RISK_RULES = [
  { id: 'pkg_install', label: 'Package installation or system tool', re: /\b(npm\s+(install|i|add|uninstall)|pip\s+install|pnpm\s+(add|install)|yarn\s+add|winget\s+(install|uninstall)|choco\s+(install|uninstall))\b/i },
  { id: 'net_egress', label: 'Network transfer / remote shell', re: /\b(curl|wget|ssh|scp|sftp|rsync|invoke-webrequest|invoke-restmethod|iwr|nc|ncat)\b/i },
  { id: 'proc_kill', label: 'Process or service termination', re: /\b(taskkill|kill\b|stop-process|stop-service|restart-service)\b/i },
  { id: 'inline_eval', label: 'Inline shell/script evaluation', re: /\b(node|python|python3|ruby|perl)\s+-[ec]\b|\b(cmd|powershell|pwsh)\s+(\/c|-c|-command)\b/i },
  { id: 'shell_chain', label: 'Chained or redirected shell syntax', re: /[;&|`]|\$\(|>>?|<\s*\S/ }
];

function normalizeForPathCompare(p) {
  if (!p || typeof p !== 'string') return '';
  let resolved = path.win32.normalize(p.trim());
  if (process.platform === 'win32' || /^[a-zA-Z]:/.test(resolved)) {
    resolved = resolved.toLowerCase().replace(/\//g, '\\');
  } else {
    resolved = path.posix.normalize(p.trim());
  }
  return resolved.replace(/[\\/]+$/, '');
}

function isChildOrEqualPath(candidate, root) {
  const c = normalizeForPathCompare(candidate);
  const r = normalizeForPathCompare(root);
  if (!c || !r) return false;
  if (c === r) return true;
  const sep = r.includes('\\') ? '\\' : '/';
  return c.startsWith(r + sep);
}

/**
 * Inspect command text + cwd against workspace root to detect outside-workspace targets.
 */
function detectOutsideWorkspace({ command = '', cwd = '', workspace = '' }) {
  if (!workspace || !workspace.trim()) return false;
  if (cwd && cwd.trim() && !isChildOrEqualPath(cwd, workspace)) {
    return true;
  }
  if (/(?:^|[\s"'=])\.\.[\\/]/.test(command)) {
    return true;
  }
  // Check explicit Windows drive paths or POSIX root paths referenced inside command
  const winPaths = command.match(/[a-zA-Z]:\\[^\s"';|&<>)]+/g) || [];
  for (const wp of winPaths) {
    if (!isChildOrEqualPath(wp, workspace)) return true;
  }
  const posixPaths = command.match(/(?:^|\s)(\/(?:etc|usr|var|root|home|opt|tmp|mnt|c)\/[^\s"';|&<>)]*)/g) || [];
  for (const rawP of posixPaths) {
    const cleaned = rawP.trim();
    if (!isChildOrEqualPath(cleaned, workspace)) return true;
  }
  return false;
}

/**
 * Tokenize simple shell command into unchained argv tokens for grant prefix derivation.
 */
function extractSafePrefixTokens(command) {
  const raw = String(command || '').trim();
  if (!raw || /[\r\n\0]/.test(raw) || /[;&|`$<>()]/.test(raw)) {
    return [];
  }
  const tokens = raw.match(/"[^"]*"|'[^']*'|\S+/g) || [];
  return tokens.map(t => t.replace(/^["']|["']$/g, ''));
}

/**
 * Derive a deterministic benign prefix pattern (e.g. "npm test" or "git status")
 * eligible for time-boxed grants. Returns empty string if command is unsafe/chained.
 */
function deriveGrantPrefix(command) {
  const tokens = extractSafePrefixTokens(command);
  if (tokens.length === 0) return '';
  if (tokens.some(t => /^(-e|-c|\/c|-command|-enc|-encodedcommand)$/i.test(t))) {
    return '';
  }
  const bin = path.basename(tokens[0]).toLowerCase();
  if (tokens.length >= 2 && /^(git|npm|pnpm|yarn|node|python|pip|cargo|go|dotnet|gradle|gradle\.bat|adb)$/i.test(bin)) {
    return `${tokens[0]} ${tokens[1]}`.toLowerCase();
  }
  return tokens[0].toLowerCase();
}

/**
 * Classify a tool invocation into { level, score, reasons, highlights, outsideWorkspace, grantEligible, grantPrefix }.
 */
function analyzeCommandRisk({ tool = 'run_command', command = '', args = {}, cwd = '', workspace = '' }) {
  const cmd = String(command || args?.CommandLine || '').trim();
  const reasons = [];
  const highlights = [];
  let score = 10;

  for (const rule of HIGH_RISK_RULES) {
    const m = cmd.match(rule.re);
    if (m) {
      score = Math.max(score, 85);
      reasons.push(rule.label);
      if (m[0]) highlights.push(m[0].trim().slice(0, 48));
    }
  }

  for (const rule of MEDIUM_RISK_RULES) {
    const m = cmd.match(rule.re);
    if (m) {
      score = Math.max(score, score >= 85 ? score : 45);
      reasons.push(rule.label);
      if (m[0]) highlights.push(m[0].trim().slice(0, 48));
    }
  }

  const outsideWorkspace = detectOutsideWorkspace({ command: cmd, cwd, workspace });
  if (outsideWorkspace) {
    score = Math.max(score, score >= 85 ? score : 55);
    reasons.push('References path outside workspace');
  }

  if (tool && tool !== 'run_command') {
    score = Math.max(score, 40);
    reasons.push(`Tool invocation: ${tool}`);
  }

  const level = score >= 70 ? 'high' : (score >= 35 ? 'medium' : 'low');
  const grantPrefix = deriveGrantPrefix(cmd);
  const grantEligible = tool === 'run_command' && level !== 'high' && Boolean(grantPrefix) && !outsideWorkspace;

  return {
    level,
    score: Math.min(100, score),
    reasons: Array.from(new Set(reasons)),
    highlights: Array.from(new Set(highlights)),
    outsideWorkspace,
    grantEligible,
    grantPrefix
  };
}

function getPolicyPath() {
  return path.join(getStateDir(), 'policy.json');
}

function loadPolicyState() {
  const p = getPolicyPath();
  const empty = { grants: [], denyRules: [] };
  if (!fs.existsSync(p)) return empty;
  try {
    const parsed = JSON.parse(fs.readFileSync(p, 'utf8'));
    const now = Date.now();
    return {
      grants: Array.isArray(parsed.grants) ? parsed.grants.filter(g => g && g.expiresAt > now) : [],
      denyRules: Array.isArray(parsed.denyRules) ? parsed.denyRules.filter(r => r && r.pattern) : []
    };
  } catch {
    return empty;
  }
}

function savePolicyState(state) {
  ensureStateDir();
  const p = getPolicyPath();
  const tmp = `${p}.${process.pid}.${Date.now()}.tmp`;
  const clean = {
    grants: (state.grants || []).slice(-MAX_GRANTS),
    denyRules: (state.denyRules || []).slice(-MAX_DENY_RULES)
  };
  fs.writeFileSync(tmp, JSON.stringify(clean, null, 2), { encoding: 'utf8', mode: 0o600 });
  fs.renameSync(tmp, p);
}

function matchesPattern(cmdLower, tokens, patternLower, matchType) {
  if (!patternLower) return false;
  if (matchType === 'exact') {
    return cmdLower === patternLower;
  }
  if (cmdLower === patternLower) return true;
  if (cmdLower.startsWith(patternLower + ' ')) return true;
  if (tokens.length > 0 && tokens[0].toLowerCase() === patternLower) return true;
  return false;
}

/**
 * Evaluate auto-deny rules first, then active time-boxed grants.
 * Grants NEVER match high-risk or shell-chained commands.
 */
function evaluatePolicy({ tool = 'run_command', command = '', cwd = '', workspace = '', risk }) {
  const state = loadPolicyState();
  const now = Date.now();
  const cmd = String(command || '').trim();
  const cmdLower = cmd.toLowerCase();
  const tokens = extractSafePrefixTokens(cmd);
  const analysis = risk || analyzeCommandRisk({ tool, command: cmd, cwd, workspace });

  // 1. Check Auto-Deny rules (exact substring or prefix)
  for (const rule of state.denyRules) {
    const pat = String(rule.pattern || '').trim().toLowerCase();
    if (!pat) continue;
    const hit = rule.matchType === 'substring'
      ? cmdLower.includes(pat)
      : matchesPattern(cmdLower, tokens, pat, rule.matchType || 'prefix');
    if (hit) {
      return { action: 'deny', rule, risk: analysis };
    }
  }

  // 2. Active scoped time-boxed grants (ONLY for non-high risk & unchained commands)
  if (analysis.level === 'high' || tokens.length === 0 || analysis.outsideWorkspace) {
    return { action: 'prompt', risk: analysis };
  }

  let dirty = false;
  const validGrants = [];
  let matchedGrant = null;
  for (const grant of state.grants) {
    if (!grant || grant.expiresAt <= now) {
      dirty = true;
      continue;
    }
    validGrants.push(grant);
    if (matchedGrant) continue;
    if (grant.workspace && workspace && normalizeForPathCompare(grant.workspace) !== normalizeForPathCompare(workspace)) {
      continue;
    }
    if (grant.workspace && !workspace) {
      continue;
    }
    if (matchesPattern(cmdLower, tokens, String(grant.pattern || '').toLowerCase(), grant.scope || 'prefix')) {
      grant.usesCount = (grant.usesCount || 0) + 1;
      grant.lastUsedAt = now;
      dirty = true;
      matchedGrant = grant;
    }
  }

  if (dirty) {
    savePolicyState({ ...state, grants: validGrants });
  }

  if (matchedGrant) {
    return { action: 'auto_approve', grant: matchedGrant, risk: analysis };
  }

  return { action: 'prompt', risk: analysis };
}

/**
 * Create a time-boxed scoped grant strictly after biometric Allow verification.
 */
function createScopedGrant({ pattern, scope = 'prefix', workspace = '', minutes = 10, createdBy = 'phone', risk }) {
  const analysis = risk || analyzeCommandRisk({ command: pattern, workspace });
  if (analysis.level === 'high' || analysis.outsideWorkspace) {
    throw new Error('High-risk or out-of-workspace commands cannot receive time-boxed grants');
  }
  const cleanTokens = extractSafePrefixTokens(pattern);
  if (cleanTokens.length === 0) {
    throw new Error('Cannot create grant for chained or empty command');
  }

  const mins = Math.max(MIN_GRANT_MINUTES, Math.min(MAX_GRANT_MINUTES, Math.round(Number(minutes) || 10)));
  const cleanPattern = scope === 'exact'
    ? cleanTokens.join(' ').toLowerCase()
    : deriveGrantPrefix(pattern);

  if (!cleanPattern) {
    throw new Error('Unable to derive safe grant prefix');
  }

  const state = loadPolicyState();
  const now = Date.now();
  const grant = {
    id: 'gr_' + crypto.randomBytes(6).toString('hex'),
    pattern: cleanPattern,
    scope: scope === 'exact' ? 'exact' : 'prefix',
    workspace: workspace ? String(workspace).trim() : '',
    minutes: mins,
    createdAt: now,
    expiresAt: now + mins * 60 * 1000,
    createdBy,
    usesCount: 0
  };

  // Replace identical existing pattern+workspace+scope to keep list concise
  const filtered = state.grants.filter(g => !(
    g.pattern === grant.pattern &&
    g.scope === grant.scope &&
    normalizeForPathCompare(g.workspace) === normalizeForPathCompare(grant.workspace)
  ));
  filtered.push(grant);
  savePolicyState({ ...state, grants: filtered });
  return grant;
}

function addDenyRule({ pattern, matchType = 'prefix', note = '' }) {
  const clean = String(pattern || '').trim();
  if (!clean || clean.length < 2 || clean.length > 200) {
    throw new Error('Deny pattern must be between 2 and 200 characters');
  }
  const allowedType = ['prefix', 'exact', 'substring'].includes(matchType) ? matchType : 'prefix';
  const state = loadPolicyState();
  const rule = {
    id: 'dr_' + crypto.randomBytes(6).toString('hex'),
    pattern: clean,
    matchType: allowedType,
    note: String(note || '').slice(0, 120),
    createdAt: Date.now()
  };
  const filtered = state.denyRules.filter(r => !(r.pattern.toLowerCase() === clean.toLowerCase() && r.matchType === allowedType));
  filtered.push(rule);
  savePolicyState({ ...state, denyRules: filtered });
  return rule;
}

function removeDenyRule(id) {
  const state = loadPolicyState();
  const next = state.denyRules.filter(r => r.id !== id);
  const removed = next.length !== state.denyRules.length;
  if (removed) savePolicyState({ ...state, denyRules: next });
  return removed;
}

function revokeGrant(id) {
  const state = loadPolicyState();
  const next = state.grants.filter(g => g.id !== id);
  const removed = next.length !== state.grants.length;
  if (removed) savePolicyState({ ...state, grants: next });
  return removed;
}

function clearAllGrants() {
  const state = loadPolicyState();
  const count = state.grants.length;
  savePolicyState({ ...state, grants: [] });
  return count;
}

module.exports = {
  MAX_GRANT_MINUTES,
  analyzeCommandRisk,
  deriveGrantPrefix,
  detectOutsideWorkspace,
  loadPolicyState,
  evaluatePolicy,
  createScopedGrant,
  addDenyRule,
  removeDenyRule,
  revokeGrant,
  clearAllGrants
};
