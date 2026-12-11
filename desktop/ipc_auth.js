/**
 * Shared Desktop Runtime Configuration & Local IPC Token Helper
 * Stores installation secrets and capability flags under %LOCALAPPDATA%\Bridge
 * (never committed to source control).
 */

const fs = require('fs');
const path = require('path');
const os = require('os');
const crypto = require('crypto');

const DEFAULT_CAPABILITIES = {
  approvals: true,
  lock: true,
  system_stats: true,
  notifications: true,
  // High-risk capabilities default OFF (explicit user opt-in in config.json or env):
  screenshot: false,
  stream_screen: false,
  camera: false,
  clipboard: false,
  clipboard_autosync: false,
  files: false,
  process_control: false,
  display_audio: false,
  toast_mirror: false
};

function getStateDir() {
  if (process.env.BRIDGE_STATE_DIR) {
    return path.resolve(process.env.BRIDGE_STATE_DIR);
  }
  if (process.platform === 'win32' && process.env.LOCALAPPDATA) {
    return path.join(process.env.LOCALAPPDATA, 'Bridge');
  }
  return path.join(os.homedir(), '.bridge');
}

function ensureStateDir() {
  const dir = getStateDir();
  if (!fs.existsSync(dir)) {
    fs.mkdirSync(dir, { recursive: true, mode: 0o700 });
  }
  return dir;
}

function getIpcTokenPath() {
  return path.join(getStateDir(), 'ipc.token');
}

function getUserConfigPath() {
  return path.join(getStateDir(), 'config.json');
}

function ensureIpcToken() {
  if (process.env.BRIDGE_IPC_TOKEN && process.env.BRIDGE_IPC_TOKEN.trim().length >= 32) {
    return process.env.BRIDGE_IPC_TOKEN.trim();
  }
  ensureStateDir();
  const tokPath = getIpcTokenPath();
  try {
    if (fs.existsSync(tokPath)) {
      const existing = fs.readFileSync(tokPath, 'utf8').trim();
      if (existing.length >= 32) return existing;
    }
  } catch {}
  const fresh = crypto.randomBytes(32).toString('hex');
  fs.writeFileSync(tokPath, fresh, { encoding: 'utf8', mode: 0o600 });
  return fresh;
}

function readIpcToken() {
  if (process.env.BRIDGE_IPC_TOKEN && process.env.BRIDGE_IPC_TOKEN.trim()) {
    return process.env.BRIDGE_IPC_TOKEN.trim();
  }
  try {
    const tokPath = getIpcTokenPath();
    if (fs.existsSync(tokPath)) {
      return fs.readFileSync(tokPath, 'utf8').trim();
    }
  } catch {}
  return '';
}

function parseBoolEnv(val) {
  if (typeof val !== 'string') return undefined;
  const v = val.trim().toLowerCase();
  if (v === '1' || v === 'true' || v === 'yes' || v === 'on') return true;
  if (v === '0' || v === 'false' || v === 'no' || v === 'off') return false;
  return undefined;
}

function loadRuntimeConfig() {
  ensureStateDir();
  const userCfgPath = getUserConfigPath();
  let userCfg = {};

  if (!fs.existsSync(userCfgPath)) {
    const initial = {
      relayUrl: '',
      authToken: '',
      deviceId: 'dev_laptop_' + crypto.randomBytes(4).toString('hex'),
      peerPhoneId: '',
      failMode: 'ask',
      capabilities: { ...DEFAULT_CAPABILITIES }
    };
    try {
      fs.writeFileSync(userCfgPath, JSON.stringify(initial, null, 2), { encoding: 'utf8', mode: 0o600 });
      userCfg = initial;
    } catch {}
  } else {
    try {
      userCfg = JSON.parse(fs.readFileSync(userCfgPath, 'utf8')) || {};
    } catch {}
  }

  // Optional local repo override only if user manually keeps bridge.config.json (gitignored)
  let localCfg = {};
  try {
    const repoCfgPath = path.join(__dirname, '..', 'bridge.config.json');
    if (fs.existsSync(repoCfgPath)) {
      localCfg = JSON.parse(fs.readFileSync(repoCfgPath, 'utf8')) || {};
    }
  } catch {}

  const caps = {
    ...DEFAULT_CAPABILITIES,
    ...(localCfg.capabilities || {}),
    ...(userCfg.capabilities || {})
  };

  for (const key of Object.keys(DEFAULT_CAPABILITIES)) {
    const envVal = parseBoolEnv(process.env['BRIDGE_CAP_' + key.toUpperCase()]);
    if (typeof envVal === 'boolean') caps[key] = envVal;
  }
  if (parseBoolEnv(process.env.BRIDGE_ENABLE_ALL_CAPS) === true) {
    for (const key of Object.keys(caps)) caps[key] = true;
  }

  return {
    stateDir: getStateDir(),
    configPath: userCfgPath,
    deviceId: (process.env.BRIDGE_DEVICE_ID || userCfg.deviceId || localCfg.deviceId || '').trim(),
    peerPhoneId: (process.env.BRIDGE_PHONE_ID || userCfg.peerPhoneId || localCfg.peerPhoneId || '').trim(),
    relayUrl: (process.env.BRIDGE_RELAY_URL || userCfg.relayUrl || localCfg.relayUrl || '').trim(),
    authToken: (process.env.BRIDGE_AUTH_TOKEN || userCfg.authToken || localCfg.authToken || '').trim(),
    failMode: (process.env.BRIDGE_FAIL_MODE || userCfg.failMode || localCfg.failMode || 'ask').trim().toLowerCase(),
    capabilities: caps
  };
}

module.exports = {
  DEFAULT_CAPABILITIES,
  getStateDir,
  ensureStateDir,
  getIpcTokenPath,
  getUserConfigPath,
  ensureIpcToken,
  readIpcToken,
  loadRuntimeConfig
};
