/**
 * Structured Redacted Rotating Logger
 * Writes sanitized operational events to %LOCALAPPDATA%\Bridge\logs\bridge.log
 * with rotation at 2 MB (keeps 3 backup archives).
 */

const fs = require('fs');
const path = require('path');
const { getStateDir } = require('./ipc_auth');

const MAX_LOG_BYTES = 2 * 1024 * 1024;
const MAX_ARCHIVES = 3;
const logDir = path.join(getStateDir(), 'logs');
const logFile = path.join(logDir, 'bridge.log');

function redactSecrets(text) {
  let s = String(text || '');
  s = s.replace(/(bearer\s+[a-z0-9._-]+|x-bridge-token["':\s]+[^\s"',}]+|token[=:\s]+[^\s"',}]+|password[=:\s]+[^\s"',}]+|br_sec_[^\s"',}]+)/gi, '[REDACTED]');
  return s;
}

function rotateIfNeeded() {
  try {
    if (!fs.existsSync(logFile)) return;
    const stat = fs.statSync(logFile);
    if (stat.size < MAX_LOG_BYTES) return;
    for (let i = MAX_ARCHIVES; i >= 1; i--) {
      const src = i === 1 ? logFile : `${logFile}.${i - 1}`;
      const dst = `${logFile}.${i}`;
      if (fs.existsSync(src)) {
        try { fs.renameSync(src, dst); } catch {}
      }
    }
  } catch {}
}

function writeEntry(level, component, message, meta) {
  const safeMsg = redactSecrets(message);
  const ts = new Date().toISOString();
  const entry = {
    ts,
    level,
    component,
    msg: safeMsg,
    ...(meta ? { meta: JSON.parse(redactSecrets(JSON.stringify(meta))) } : {})
  };

  if (level === 'error' || level === 'warn') {
    console[level === 'error' ? 'error' : 'warn'](`[${component}] ${safeMsg}`);
  } else {
    console.log(`[${component}] ${safeMsg}`);
  }

  try {
    if (!fs.existsSync(logDir)) fs.mkdirSync(logDir, { recursive: true, mode: 0o700 });
    rotateIfNeeded();
    fs.appendFileSync(logFile, JSON.stringify(entry) + '\n', { encoding: 'utf8', mode: 0o600 });
  } catch {}
}

module.exports = {
  logDir,
  logFile,
  redactSecrets,
  info: (comp, msg, meta) => writeEntry('info', comp, msg, meta),
  warn: (comp, msg, meta) => writeEntry('warn', comp, msg, meta),
  error: (comp, msg, meta) => writeEntry('error', comp, msg, meta)
};
