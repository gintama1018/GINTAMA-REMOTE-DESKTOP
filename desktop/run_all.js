/**
 * Bridge Launcher: Starts Local Relay (when URL points to loopback) and Desktop Agent.
 */

const crypto = require('crypto');
const { loadRuntimeConfig } = require('./ipc_auth');

console.log('========================================================');
console.log('   BRIDGE - Remote Antigravity & Laptop Companion       ');
console.log('========================================================\n');

const cfg = loadRuntimeConfig();
let relayUrl = cfg.relayUrl || 'ws://127.0.0.1:8765/v1/connect';

let isLocal = false;
try {
  const parsed = new URL(relayUrl.startsWith('http') || relayUrl.startsWith('ws') ? relayUrl : `wss://${relayUrl}`);
  isLocal = parsed.hostname === '127.0.0.1' || parsed.hostname === 'localhost' || parsed.hostname === '::1';
} catch {}

if (isLocal && !process.env.BRIDGE_AUTH_TOKEN) {
  // Supply a strong ephemeral/config token for local relay mode so server never starts open
  const localSecret = cfg.authToken && cfg.authToken.length >= 16
    ? cfg.authToken
    : crypto.randomBytes(32).toString('hex');
  process.env.BRIDGE_AUTH_TOKEN = localSecret;
}

if (isLocal) {
  console.log('[1/2] Starting Local Cloud Relay Server...');
  require('../relay/server.js');
} else {
  console.log(`[Cloud] Connecting to Cloud Relay: ${relayUrl}`);
}

setTimeout(() => {
  console.log('\n[2/2] Starting Desktop Agent...');
  require('./agent.js');
}, isLocal ? 1000 : 200);
