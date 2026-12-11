#!/usr/bin/env node
/**
 * Bridge Antigravity PreToolUse Hook Client (Phase 0 Security Hardened)
 *
 * Reads Antigravity tool payload from stdin, forwards with per-install
 * X-Bridge-IPC-Token header to 127.0.0.1:48484/hook, and prints decision JSON.
 */

const http = require('http');
const { readIpcToken, loadRuntimeConfig } = require('./ipc_auth');

let responded = false;
function getFailDecision() {
  const mode = (process.env.BRIDGE_FAIL_MODE || loadRuntimeConfig().failMode || 'ask').toLowerCase();
  if (mode === 'deny') return 'deny';
  if (mode === 'allow') return 'allow';
  return 'ask';
}

function finish(decisionObj) {
  if (responded) return;
  responded = true;
  try {
    process.stdout.write(JSON.stringify(decisionObj));
  } catch {}
  process.exit(0);
}

function sendToAgent(stdinData) {
  const failDecision = getFailDecision();
  const deadlineTimeout = setTimeout(() => {
    finish({ decision: failDecision, reason: 'Hook client deadline reached' });
  }, 125000);

  const ipcToken = readIpcToken();
  const body = stdinData || '{}';
  const req = http.request({
    hostname: '127.0.0.1',
    port: Number(process.env.BRIDGE_IPC_PORT || 48484),
    path: '/hook',
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'Content-Length': Buffer.byteLength(body),
      'X-Bridge-IPC-Token': ipcToken
    },
    timeout: 122000
  }, (res) => {
    let responseBody = '';
    res.on('data', chunk => { responseBody += chunk; });
    res.on('end', () => {
      clearTimeout(deadlineTimeout);
      try {
        const json = JSON.parse(responseBody);
        if (json.decision === 'auto_approve') {
          finish({ decision: 'auto_approve', reason: json.reason || 'Approved remotely' });
        } else if (json.decision === 'deny') {
          finish({ decision: 'deny', reason: json.reason || 'Denied remotely' });
        } else if (json.decision === 'ask' || json.decision === 'force_ask' || json.decision === 'allow') {
          finish({ decision: json.decision, reason: json.reason || 'Deferred to local prompt' });
        } else {
          finish({ decision: failDecision, reason: json.reason || 'Deferred to local prompt' });
        }
      } catch {
        finish({ decision: failDecision, reason: 'Response parse error' });
      }
    });
  });

  req.on('timeout', () => {
    clearTimeout(deadlineTimeout);
    req.destroy();
    finish({ decision: failDecision, reason: 'Desktop agent IPC timeout' });
  });

  req.on('error', () => {
    clearTimeout(deadlineTimeout);
    finish({ decision: failDecision, reason: 'Desktop agent not active' });
  });

  req.write(body);
  req.end();
}

function main() {
  const chunks = [];
  let totalBytes = 0;
  let started = false;
  const MAX_STDIN_BYTES = 1024 * 1024;

  process.stdin.on('data', chunk => {
    totalBytes += chunk.length;
    if (totalBytes <= MAX_STDIN_BYTES) {
      chunks.push(chunk);
    }
  });
  process.stdin.on('end', () => {
    if (started) return;
    started = true;
    if (totalBytes > MAX_STDIN_BYTES) {
      return finish({ decision: getFailDecision(), reason: 'Hook payload too large' });
    }
    sendToAgent(Buffer.concat(chunks).toString('utf8').replace(/^\uFEFF/, ''));
  });
  process.stdin.on('error', () => {
    finish({ decision: getFailDecision(), reason: 'Hook stdin error' });
  });
  process.stdin.resume();
}

main();
