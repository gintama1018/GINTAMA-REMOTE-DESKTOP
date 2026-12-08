#!/usr/bin/env node
/**
 * Bridge Antigravity PreToolUse Hook Client
 * 
 * Invoked by Antigravity on tool execution.
 * Reads stdin asynchronously -> forwards to Desktop Agent via local IPC -> prints decision to stdout.
 * Guarantees safe fail-safe defer ("allow" pass-through to local policy) on any error.
 */

const http = require('http');

let responded = false;
function finish(decisionObj) {
  if (responded) return;
  responded = true;
  try {
    process.stdout.write(JSON.stringify(decisionObj));
  } catch {}
  process.exit(0);
}

function sendToAgent(stdinData) {
  const deadlineTimeout = setTimeout(() => {
    finish({ decision: 'allow', reason: 'Hook client deadline reached' });
  }, 125000);

  const body = stdinData || '{}';
  const req = http.request({
    hostname: '127.0.0.1',
    port: 48484,
    path: '/hook',
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'Content-Length': Buffer.byteLength(body)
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
        } else if (json.decision === 'ask' || json.decision === 'force_ask') {
          finish({ decision: json.decision, reason: json.reason || 'Prompting on laptop' });
        } else {
          // Defer / pass-through to Antigravity local permission policy
          finish({ decision: 'allow', reason: json.reason || 'Deferred to local policy' });
        }
      } catch (err) {
        finish({ decision: 'allow', reason: 'Response parse error' });
      }
    });
  });

  req.on('timeout', () => {
    clearTimeout(deadlineTimeout);
    req.destroy();
    finish({ decision: 'allow', reason: 'Desktop agent IPC timeout' });
  });

  req.on('error', () => {
    clearTimeout(deadlineTimeout);
    // Desktop Agent not running: pass-through to Antigravity local policy
    finish({ decision: 'allow', reason: 'Desktop agent not active' });
  });

  req.write(body);
  req.end();
}

function main() {
  const chunks = [];
  let started = false;

  process.stdin.on('data', chunk => chunks.push(chunk));
  process.stdin.on('end', () => {
    if (started) return;
    started = true;
    sendToAgent(Buffer.concat(chunks).toString('utf8'));
  });
  process.stdin.on('error', () => {
    finish({ decision: 'allow', reason: 'Hook stdin error' });
  });
  process.stdin.resume();
}

main();
