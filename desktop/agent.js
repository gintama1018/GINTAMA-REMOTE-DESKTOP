/**
 * Bridge Desktop Agent (Phase 1 - Trust Core)
 *
 * Security & Reliability Invariants:
 * - Ed25519 challenge-response auth on Relay + paired-device public key pinning
 * - Strictly verifies hardware-backed ECDSA P-256 signatures & digests on every Allow decision
 * - Persistent per-peer monotonic seq replay rejection + single-use 128-bit rid
 * - Schema-validated action registry + desktop capability policy gates
 * - Authenticated Local IPC (token + Host + no Origin) + pairing & panic endpoints for Tray/CLI
 * - Structured redacted rotating file logger (%LOCALAPPDATA%\Bridge\logs\bridge.log)
 */

const http = require('http');
const os = require('os');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const { WebSocket } = require('ws');
const QRCode = require('qrcode');
const systemController = require('./system_controller');
const { ensureIpcToken, loadRuntimeConfig, getUserConfigPath } = require('./ipc_auth');
const cryptoCore = require('./crypto_core');
const logger = require('./logger');

const LOCAL_IPC_PORT = Number(process.env.BRIDGE_IPC_PORT || 48484);
const MAX_IPC_BODY_BYTES = 1024 * 1024;
const APPROVAL_TIMEOUT_MS = 120000;
const DELIVERY_GRACE_MS = Number(process.env.BRIDGE_DELIVERY_GRACE_MS || 8000);
const ACTION_MAX_AGE_MS = 30000;
const ALLOW_PUSH_WAKE = process.env.BRIDGE_ALLOW_PUSH_WAIT === '1';

const IPC_TOKEN = ensureIpcToken();
const runtimeCfg = loadRuntimeConfig();
let desktopKeys = null;
let pairingsMap = cryptoCore.loadPairings();
let seqState = cryptoCore.loadSeqState();

function normalizeRelayUrl(input) {
  let url = (input || '').trim();
  if (!url) url = 'ws://127.0.0.1:8765/v1/connect';
  url = url.replace(/\/+$/, '');
  if (url.endsWith('/v1/connect')) {
    url = url.substring(0, url.length - '/v1/connect'.length);
  }
  if (url.startsWith('https://')) url = 'wss://' + url.substring(8);
  else if (url.startsWith('http://')) url = 'ws://' + url.substring(7);
  else if (!url.startsWith('ws://') && !url.startsWith('wss://')) {
    url = (url.includes('127.0.0.1') || url.includes('localhost')) ? ('ws://' + url) : ('wss://' + url);
  }
  return `${url}/v1/connect`;
}

const CONFIG = {
  deviceId: runtimeCfg.deviceId || '',
  peerPhoneId: runtimeCfg.peerPhoneId || '',
  relayUrl: normalizeRelayUrl(runtimeCfg.relayUrl || 'ws://127.0.0.1:8765/v1/connect'),
  authToken: runtimeCfg.authToken || '',
  failMode: runtimeCfg.failMode || 'ask',
  capabilities: runtimeCfg.capabilities,
  approvalTimeoutMs: APPROVAL_TIMEOUT_MS,
  deliveryGraceMs: DELIVERY_GRACE_MS
};

let relayWs = null;
let isRelayConnected = false;
let isPhoneConnected = false;
let remoteActionsPaused = false;
const pendingRequests = new Map(); // rid -> { resolve, digest, deadlineNs, timeoutTimer, deliveryTimer, delivered, targetPhone }
const decryptFailureTracker = new Map(); // peerId -> [timestampsMs]
const seenMsgIds = [];
const seenMsgIdSet = new Set();
let seqCounter = Number(seqState.outbound || 0);
let lastSeenClipboard = '';
let isUpdatingClipboardFromPhone = false;

// Active QR Pairing State
let activePairing = null;
// { ticket, psk, qrUri, qrDataUrl, status: 'awaiting_phone'|'awaiting_sas'|'bound'|'error', expiresAt, phoneId, phoneName, phoneAuthPubPem, phoneDecisionPubPem, sas, error, _ticketResolve }

function nextOutboundSeq() {
  seqCounter++;
  seqState.outbound = seqCounter;
  try { cryptoCore.saveSeqState(seqState); } catch {}
  return seqCounter;
}

function getActivePhoneId() {
  if (CONFIG.peerPhoneId && pairingsMap[CONFIG.peerPhoneId]) {
    return CONFIG.peerPhoneId;
  }
  const ids = Object.keys(pairingsMap);
  return ids.length > 0 ? ids[0] : (CONFIG.peerPhoneId || '');
}

function getFailDeferDecision() {
  if (CONFIG.failMode === 'deny') return 'deny';
  if (CONFIG.failMode === 'allow') return 'allow';
  return 'ask';
}

function trackSeenMsgId(msgId) {
  if (!msgId || typeof msgId !== 'string') return false;
  if (seenMsgIdSet.has(msgId)) return false;
  seenMsgIdSet.add(msgId);
  seenMsgIds.push(msgId);
  if (seenMsgIds.length > 500) {
    seenMsgIdSet.delete(seenMsgIds.shift());
  }
  return true;
}

function timingSafeEqualStr(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || !a || !b) return false;
  const bufA = Buffer.from(a, 'utf8');
  const bufB = Buffer.from(b, 'utf8');
  if (bufA.length !== bufB.length) return false;
  return crypto.timingSafeEqual(bufA, bufB);
}

// Strict read-only argv allowlist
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

function getMimeType(filePath) {
  const ext = path.extname(filePath).toLowerCase();
  const map = {
    '.png': 'image/png', '.jpg': 'image/jpeg', '.jpeg': 'image/jpeg',
    '.gif': 'image/gif', '.webp': 'image/webp', '.mp4': 'video/mp4',
    '.mkv': 'video/x-matroska', '.mp3': 'audio/mpeg', '.wav': 'audio/wav',
    '.pdf': 'application/pdf', '.txt': 'text/plain', '.zip': 'application/zip',
    '.tar': 'application/x-tar', '.gz': 'application/gzip', '.json': 'application/json'
  };
  return map[ext] || 'application/octet-stream';
}

// ==========================================
// 1. Authenticated Local IPC Server
// ==========================================
const ALLOWED_HOSTS = new Set([`127.0.0.1:${LOCAL_IPC_PORT}`, `localhost:${LOCAL_IPC_PORT}`]);

function readJsonBodyWithLimit(req, res, onParsed) {
  let size = 0;
  const chunks = [];
  let aborted = false;

  req.on('data', (chunk) => {
    if (aborted) return;
    size += chunk.length;
    if (size > MAX_IPC_BODY_BYTES) {
      aborted = true;
      res.writeHead(413, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ ok: false, error: 'Payload exceeds 1 MB limit' }));
      req.destroy();
      return;
    }
    chunks.push(chunk);
  });

  req.on('end', () => {
    if (aborted) return;
    try {
      const raw = Buffer.concat(chunks).toString('utf8');
      onParsed(null, raw ? JSON.parse(raw) : {});
    } catch (err) {
      onParsed(err);
    }
  });
}

function sendJson(res, statusCode, obj) {
  res.writeHead(statusCode, { 'Content-Type': 'application/json' });
  res.end(JSON.stringify(obj));
}

async function startQrPairingSession() {
  if (!isRelayConnected || !relayWs || relayWs.readyState !== 1) {
    throw new Error('Relay is not connected yet');
  }
  const rid = 'tkt_' + crypto.randomBytes(8).toString('hex');
  const ticketRes = await new Promise((resolve, reject) => {
    const timer = setTimeout(() => reject(new Error('Ticket request timed out')), 6000);
    activePairing = { status: 'creating_ticket', _ticketResolve: (res) => { clearTimeout(timer); resolve(res); } };
    relayWs.send(JSON.stringify({ class: 'control', t: 'pair.create_ticket', rid }));
  });

  if (!ticketRes || !ticketRes.ticket) {
    throw new Error(ticketRes?.error || 'Failed to obtain pairing ticket');
  }

  const psk = crypto.randomBytes(16).toString('hex');
  const cleanHttpRelay = CONFIG.relayUrl
    .replace(/^wss:\/\//, 'https://')
    .replace(/^ws:\/\//, 'http://')
    .replace(/\/v1\/connect$/, '');
  const qrUri = `bridge://pair?v=1&r=${encodeURIComponent(cleanHttpRelay)}&t=${encodeURIComponent(ticketRes.ticket)}&d=${encodeURIComponent(CONFIG.deviceId)}&k=${encodeURIComponent(desktopKeys.fp)}&efp=${encodeURIComponent(desktopKeys.e2eFp || '')}&s=${encodeURIComponent(psk)}&e=${ticketRes.expiresAt}`;
  const qrDataUrl = await QRCode.toDataURL(qrUri, { errorCorrectionLevel: 'M', margin: 2, width: 320 });
  const qrTerminal = await QRCode.toString(qrUri, { type: 'terminal', small: true });

  activePairing = {
    ticket: ticketRes.ticket,
    psk,
    qrUri,
    qrDataUrl,
    qrTerminal,
    status: 'awaiting_phone',
    expiresAt: ticketRes.expiresAt,
    phoneId: null,
    phoneName: null,
    phoneAuthPubPem: null,
    phoneDecisionPubPem: null,
    phoneE2ePubB64: null,
    kD2pB64: null,
    kP2dB64: null,
    sas: null,
    error: null
  };

  logger.info('Pair', `Generated QR pairing ticket (${ticketRes.ticket.slice(0, 8)}...), expires in 5m`);
  return activePairing;
}

const ipcServer = http.createServer(async (req, res) => {
  if (req.headers.origin) {
    return sendJson(res, 403, { ok: false, error: 'Cross-origin requests rejected' });
  }
  const hostHdr = (req.headers.host || '').trim().toLowerCase();
  if (!ALLOWED_HOSTS.has(hostHdr)) {
    return sendJson(res, 403, { ok: false, error: 'Invalid Host header' });
  }
  const presentedTok = String(req.headers['x-bridge-ipc-token'] || '');
  if (!timingSafeEqualStr(presentedTok, IPC_TOKEN)) {
    return sendJson(res, 401, { ok: false, error: 'Unauthorized local IPC call' });
  }

  if (req.method === 'POST' && req.url === '/hook') {
    readJsonBodyWithLimit(req, res, (err, payload) => {
      if (err) {
        return sendJson(res, 200, { decision: getFailDeferDecision(), reason: 'Desktop agent IPC parse error' });
      }
      handleHookInvocation(payload, (decisionJson) => sendJson(res, 200, decisionJson));
    });
    return;
  }

  if (req.method === 'POST' && req.url === '/send-file') {
    readJsonBodyWithLimit(req, res, (err, data) => {
      if (err) return sendJson(res, 400, { ok: false, error: 'Invalid JSON' });
      if (!CONFIG.capabilities.files || remoteActionsPaused) {
        return sendJson(res, 403, { ok: false, error: 'File transfer capability is disabled or paused' });
      }
      const targetPhone = getActivePhoneId();
      if (!targetPhone || !pairingsMap[targetPhone]) {
        return sendJson(res, 403, { ok: false, error: 'No cryptographically paired phone available' });
      }
      try {
        const targetPath = typeof data.filePath === 'string' ? data.filePath : '';
        if (!targetPath || !fs.existsSync(targetPath)) {
          return sendJson(res, 400, { ok: false, error: 'File does not exist' });
        }
        if (!isRelayConnected || !relayWs) return sendJson(res, 503, { ok: false, error: 'Cloud Relay offline' });
        if (!isPhoneConnected) return sendJson(res, 503, { ok: false, error: 'Paired phone is offline' });

        const stat = fs.statSync(targetPath);
        if (stat.isDirectory()) return sendJson(res, 400, { ok: false, error: 'Directories unsupported; zip first.' });
        if (stat.size > 8 * 1024 * 1024) return sendJson(res, 400, { ok: false, error: 'Exceeds 8 MB safety limit.' });

        const fileName = path.basename(targetPath);
        const buffer = fs.readFileSync(targetPath);
        const sent = sendToPeer(targetPhone, {
          t: 'file.transfer',
          rid: 'file_' + crypto.randomBytes(8).toString('hex'),
          body: {
            fileName,
            fileSize: stat.size,
            mimeType: getMimeType(targetPath),
            fileBase64: buffer.toString('base64')
          }
        }, { cls: 'interactive', ttlS: 120 });
        if (!sent) return sendJson(res, 503, { ok: false, error: 'Relay socket not ready.' });
        logger.info('FileTransfer', `Pushed file (${(stat.size / 1024).toFixed(1)} KB) to ${targetPhone}`);
        sendJson(res, 200, {
          ok: true,
          fileName,
          fileSize: stat.size,
          sizeMb: (stat.size / (1024 * 1024)).toFixed(2),
          message: `Transferred ${fileName} to paired phone`
        });
      } catch (e) {
        sendJson(res, 500, { ok: false, error: e.message });
      }
    });
    return;
  }

  // Pairing & Supervisor Control Endpoints (Local Authenticated IPC only)
  if (req.method === 'POST' && req.url === '/pair/start') {
    try {
      const p = await startQrPairingSession();
      sendJson(res, 200, { ok: true, status: p.status, qrUri: p.qrUri, qrDataUrl: p.qrDataUrl, qrTerminal: p.qrTerminal, expiresAt: p.expiresAt });
    } catch (e) {
      sendJson(res, 400, { ok: false, error: e.message });
    }
    return;
  }

  if (req.method === 'GET' && req.url === '/pair/state') {
    if (!activePairing) return sendJson(res, 200, { ok: true, status: 'idle' });
    sendJson(res, 200, {
      ok: true,
      status: activePairing.status,
      qrUri: activePairing.qrUri,
      qrDataUrl: activePairing.qrDataUrl,
      sas: activePairing.sas,
      phoneId: activePairing.phoneId,
      phoneName: activePairing.phoneName,
      expiresAt: activePairing.expiresAt,
      error: activePairing.error
    });
    return;
  }

  if (req.method === 'POST' && req.url === '/pair/confirm') {
    if (!activePairing || activePairing.status !== 'awaiting_sas') {
      return sendJson(res, 400, { ok: false, error: 'No active SAS awaiting confirmation' });
    }
    const { ticket, phoneId, phoneName, phoneAuthPubPem, phoneDecisionPubPem, phoneE2ePubB64, kD2pB64, kP2dB64 } = activePairing;
    pairingsMap[phoneId] = {
      phoneId,
      deviceName: phoneName || 'Android Phone',
      phoneAuthPubPem,
      phoneDecisionPubPem,
      phoneE2ePubB64: phoneE2ePubB64 || null,
      kD2pB64: kD2pB64 || null,
      kP2dB64: kP2dB64 || null,
      pairedAt: Date.now()
    };
    cryptoCore.savePairings(pairingsMap);
    CONFIG.peerPhoneId = phoneId;
    try {
      const cfgPath = getUserConfigPath();
      if (fs.existsSync(cfgPath)) {
        const cur = JSON.parse(fs.readFileSync(cfgPath, 'utf8'));
        cur.peerPhoneId = phoneId;
        fs.writeFileSync(cfgPath, JSON.stringify(cur, null, 2), { mode: 0o600 });
      }
    } catch {}

    activePairing.status = 'confirming_relay';
    activePairing.psk = null; // Destroy ephemeral secret immediately
    activePairing.kD2pB64 = null;
    activePairing.kP2dB64 = null;

    if (relayWs && relayWs.readyState === 1) {
      relayWs.send(JSON.stringify({ class: 'control', t: 'pair.bind', ticket, peerId: phoneId }));
    }
    logger.info('Pair', `Confirmed pairing with ${phoneId} (${phoneName})`);
    sendJson(res, 200, { ok: true, phoneId, phoneName });
    return;
  }

  if (req.method === 'POST' && req.url === '/pair/abort') {
    if (activePairing && activePairing.ticket && relayWs && relayWs.readyState === 1) {
      relayWs.send(JSON.stringify({ class: 'control', t: 'pair.abort', ticket: activePairing.ticket, to: activePairing.phoneId || '' }));
    }
    activePairing = null;
    sendJson(res, 200, { ok: true });
    return;
  }

  if (req.method === 'POST' && req.url === '/pair/revoke') {
    readJsonBodyWithLimit(req, res, (err, body) => {
      const targetId = (body && body.phoneId) || getActivePhoneId();
      if (!targetId) return sendJson(res, 400, { ok: false, error: 'No paired device specified' });
      delete pairingsMap[targetId];
      cryptoCore.savePairings(pairingsMap);
      if (relayWs && relayWs.readyState === 1) {
        relayWs.send(JSON.stringify({ class: 'control', t: 'pair.revoke', peerId: targetId, revokeDevice: true }));
      }
      if (CONFIG.peerPhoneId === targetId) CONFIG.peerPhoneId = '';
      logger.warn('Pair', `Revoked pairing for ${targetId}`);
      sendJson(res, 200, { ok: true, revoked: targetId });
    });
    return;
  }

  if (req.method === 'POST' && req.url === '/pause') {
    remoteActionsPaused = true;
    systemController.stopAllStreams();
    logger.warn('Supervisor', 'Remote capabilities PAUSED by desktop user');
    sendJson(res, 200, { ok: true, paused: true });
    return;
  }

  if (req.method === 'POST' && req.url === '/resume') {
    remoteActionsPaused = false;
    logger.info('Supervisor', 'Remote capabilities RESUMED');
    sendJson(res, 200, { ok: true, paused: false });
    return;
  }

  if (req.method === 'POST' && req.url === '/panic') {
    remoteActionsPaused = true;
    systemController.stopAllStreams();
    systemController.stopSentryGuard();
    for (const pid of Object.keys(pairingsMap)) {
      if (relayWs && relayWs.readyState === 1) {
        relayWs.send(JSON.stringify({ class: 'control', t: 'pair.revoke', peerId: pid, revokeDevice: true }));
      }
      delete pairingsMap[pid];
    }
    cryptoCore.savePairings(pairingsMap);
    systemController.lockScreen().catch(() => {});
    logger.warn('Security', 'PANIC invoked: all pairings revoked and workstation locked');
    sendJson(res, 200, { ok: true, message: 'All pairings revoked and PC locked' });
    return;
  }

  if (req.method === 'GET' && req.url === '/status') {
    return sendJson(res, 200, {
      ok: true,
      deviceId: CONFIG.deviceId,
      keyFingerprint: desktopKeys ? desktopKeys.fp : '',
      e2eFingerprint: desktopKeys ? desktopKeys.e2eFp : '',
      relayConnected: isRelayConnected,
      phoneConnected: isPhoneConnected,
      paused: remoteActionsPaused,
      deliveryGraceMs: CONFIG.deliveryGraceMs,
      peerPhoneId: getActivePhoneId(),
      pairedPhones: Object.values(pairingsMap).map(p => ({
        phoneId: p.phoneId,
        deviceName: p.deviceName,
        e2eEnabled: Boolean(p.kD2pB64 && p.kP2dB64),
        pairedAt: p.pairedAt
      })),
      pendingCount: pendingRequests.size,
      capabilities: CONFIG.capabilities
    });
  }

  sendJson(res, 404, { ok: false, error: 'Not found' });
});

function handleHookInvocation(payload, callback) {
  const toolName = payload.toolCall?.name || 'unknown';
  const args = payload.toolCall?.args || {};
  const cwd = payload.cwd || '';
  const workspace = payload.workspacePaths?.[0] || '';
  const command = args.CommandLine || JSON.stringify(args);

  logger.info('Hook', `Intercepted tool=${toolName}`, { command });

  if (isSafeReadOnlyCommand(toolName, args)) {
    logger.info('Hook', 'Auto-approved read-only allowlisted command');
    return callback({ decision: 'auto_approve', reason: 'Read-only allowlisted command' });
  }

  const targetPhone = getActivePhoneId();
  if (!isRelayConnected || !relayWs || relayWs.readyState !== 1) {
    logger.warn('Hook', `Relay offline -> failMode=${CONFIG.failMode}`);
    return callback({ decision: getFailDeferDecision(), reason: 'Remote bridge offline' });
  }
  if (!targetPhone || !pairingsMap[targetPhone]) {
    logger.warn('Hook', `No paired phone configured -> failMode=${CONFIG.failMode}`);
    return callback({ decision: getFailDeferDecision(), reason: 'No paired phone' });
  }
  if (!isPhoneConnected && !ALLOW_PUSH_WAKE) {
    logger.warn('Hook', `Phone offline -> failMode=${CONFIG.failMode}`);
    return callback({ decision: getFailDeferDecision(), reason: 'Phone offline' });
  }

  const rid = 'req_' + crypto.randomBytes(16).toString('hex');
  const deadlineNs = process.hrtime.bigint() + BigInt(CONFIG.approvalTimeoutMs) * 1000000n;
  const expMs = Date.now() + CONFIG.approvalTimeoutMs;

  const digest = cryptoCore.computeDecisionDigest({
    tool: toolName,
    args,
    cwd,
    workspace,
    rid
  });

  const payloadBody = {
    t: 'approval.request',
    rid,
    body: {
      digest,
      exp: expMs,
      tool: toolName,
      command,
      args,
      cwd,
      workspace,
      conversation: payload.conversationId || '',
      remaining_ms: CONFIG.approvalTimeoutMs
    }
  };

  let deliveryTimer = null;
  if (CONFIG.deliveryGraceMs > 0) {
    deliveryTimer = setTimeout(() => {
      const item = pendingRequests.get(rid);
      if (item && !item.delivered) {
        pendingRequests.delete(rid);
        if (item.timeoutTimer) clearTimeout(item.timeoutTimer);
        logger.warn('Hook', `No phone receipt within ${CONFIG.deliveryGraceMs}ms for ${rid.slice(0, 12)} -> failing open safely (${CONFIG.failMode})`);
        callback({ decision: getFailDeferDecision(), reason: `Phone unresponsive (${Math.round(CONFIG.deliveryGraceMs / 1000)}s delivery receipt timeout)` });
        sendToPeer(targetPhone, {
          t: 'approval.cancel',
          rid,
          body: { reason: 'no_receipt' }
        }, { cls: 'control', ttlS: 30, noQueue: true });
      }
    }, CONFIG.deliveryGraceMs);
  }

  const timeoutTimer = setTimeout(() => {
    const item = pendingRequests.get(rid);
    if (item) {
      pendingRequests.delete(rid);
      if (item.deliveryTimer) clearTimeout(item.deliveryTimer);
      logger.warn('Hook', `Request ${rid.slice(0, 12)} expired -> failMode=${CONFIG.failMode}`);
      callback({ decision: getFailDeferDecision(), reason: 'Remote approval timed out' });
      sendToPeer(targetPhone, { t: 'approval.expired', rid }, { cls: 'control', ttlS: 30 });
    }
  }, CONFIG.approvalTimeoutMs);

  pendingRequests.set(rid, {
    resolve: callback,
    digest,
    deadlineNs,
    timeoutTimer,
    deliveryTimer,
    delivered: false,
    targetPhone
  });

  const sent = sendToPeer(targetPhone, payloadBody, {
    cls: 'interactive',
    ttlS: Math.round(CONFIG.approvalTimeoutMs / 1000),
    push: true
  });

  if (!sent) {
    clearTimeout(timeoutTimer);
    if (deliveryTimer) clearTimeout(deliveryTimer);
    pendingRequests.delete(rid);
    return callback({ decision: getFailDeferDecision(), reason: 'Failed to send over relay' });
  }
}

function safeRelaySend(obj) {
  if (!isRelayConnected || !relayWs || relayWs.readyState !== 1) return false;
  try {
    relayWs.send(JSON.stringify(obj));
    return true;
  } catch {
    return false;
  }
}

function sendToPeer(toDeviceId, payloadObj, opts = {}) {
  if (!toDeviceId) return false;
  const cls = opts.cls || 'interactive';
  const ttlS = opts.ttlS || 60;
  const msgId = opts.msgId || ('msg_' + crypto.randomUUID());
  const seq = nextOutboundSeq();
  const peer = pairingsMap[toDeviceId];

  const base = {
    msg_id: msgId,
    from: CONFIG.deviceId,
    to: toDeviceId,
    seq,
    class: cls,
    ttl_s: ttlS,
    ...(opts.push ? { push: true } : {}),
    ...(opts.noQueue ? { no_queue: true } : {})
  };

  if (peer && peer.kD2pB64) {
    base.v = 2;
    base.enc = cryptoCore.encryptEnvelopePayload({
      v: 2,
      from: CONFIG.deviceId,
      to: toDeviceId,
      seq,
      cls,
      payloadObj,
      keyB64: peer.kD2pB64
    });
  } else {
    base.v = 1;
    base.payload = payloadObj;
  }

  return safeRelaySend(base);
}

let streamSeqCounter = 0;
function sendBinaryStreamFrame(streamType, toDeviceId, jpegBuf) {
  if (!isRelayConnected || !isPhoneConnected || !relayWs || relayWs.readyState !== 1) return false;
  if (relayWs.bufferedAmount > 256 * 1024) return false;

  streamSeqCounter++;
  const peer = pairingsMap[toDeviceId];
  const streamByte = streamType === 'camera' ? 0x02 : 0x01;
  let bodyBuf = jpegBuf;
  let encFlag = 0x00;

  if (peer && peer.kD2pB64) {
    encFlag = 0x01;
    bodyBuf = cryptoCore.encryptStreamBytes({
      plainBytes: jpegBuf,
      from: CONFIG.deviceId,
      to: toDeviceId,
      seq: streamSeqCounter,
      streamTypeByte: streamByte,
      keyB64: peer.kD2pB64
    });
  }

  const metaBuf = Buffer.from(JSON.stringify({
    from: CONFIG.deviceId,
    to: toDeviceId,
    seq: streamSeqCounter
  }), 'utf8');

  const header = Buffer.allocUnsafe(8);
  header[0] = 0x42; header[1] = 0x52; header[2] = 0x4D; header[3] = 0x53;
  header[4] = streamByte;
  header[5] = encFlag;
  header.writeUInt16BE(metaBuf.length, 6);

  try {
    relayWs.send(Buffer.concat([header, metaBuf, bodyBuf]), { binary: true });
    return true;
  } catch {
    return false;
  }
}

// ==========================================
// 2. Relay WebSocket Client with Challenge-Response
// ==========================================
let reconnectTimer = null;
let reconnectAttempt = 0;

function scheduleReconnect(minDelayMs = 0) {
  if (reconnectTimer) return;
  const exp = Math.min(25000, 1500 * Math.pow(1.5, Math.min(reconnectAttempt, 6)));
  const delay = Math.max(minDelayMs, Math.round(exp) + Math.floor(Math.random() * 800));
  reconnectAttempt++;
  reconnectTimer = setTimeout(() => {
    reconnectTimer = null;
    connectToRelay();
  }, delay);
}

function connectToRelay() {
  if (reconnectTimer) {
    clearTimeout(reconnectTimer);
    reconnectTimer = null;
  }

  try {
    const ws = new WebSocket(CONFIG.relayUrl, { perMessageDeflate: false });
    let pingInterval = null;
    let isAlive = true;

    ws.on('pong', () => { isAlive = true; });

    ws.onopen = () => {
      if (relayWs && relayWs !== ws) {
        try { relayWs.terminate(); } catch {}
      }
      relayWs = ws;
      isRelayConnected = false; // Flipped to true strictly on auth.ok
      isPhoneConnected = false;

      if (pingInterval) clearInterval(pingInterval);
      pingInterval = setInterval(() => {
        if (ws.readyState !== 1) return;
        if (!isAlive) {
          clearInterval(pingInterval);
          try { ws.terminate(); } catch {}
          return;
        }
        isAlive = false;
        try { ws.ping(); } catch {}
      }, 20000);
    };

    ws.onmessage = (event) => {
      isAlive = true;
      try {
        const msg = JSON.parse(event.data);
        if (msg && msg.class === 'control' && typeof msg.t === 'string') {
          handleControlMessage(ws, msg);
          return;
        }
        if (isRelayConnected) {
          handleIncomingEnvelope(msg);
        }
      } catch {}
    };

    ws.onclose = (ev) => {
      if (pingInterval) clearInterval(pingInterval);
      if (relayWs === ws || relayWs === null) {
        isRelayConnected = false;
        isPhoneConnected = false;
        relayWs = null;
        systemController.stopAllStreams();
        if (ev && ev.code === 4002) {
          logger.warn('Relay', 'Displaced by duplicate desktop instance (4002); backing off 15s');
          scheduleReconnect(15000);
        } else if (ev && ev.code === 4003) {
          logger.error('Relay', `Auth failed (${ev.reason || '4003'}); retrying in 10s`);
          scheduleReconnect(10000);
        } else {
          scheduleReconnect();
        }
      }
    };

    ws.onerror = (err) => {
      if (err && err.message) logger.warn('Relay', `Socket error: ${err.message}`);
    };
  } catch (err) {
    logger.error('Relay', `Connect exception: ${err.message}`);
    isRelayConnected = false;
    isPhoneConnected = false;
    systemController.stopAllStreams();
    scheduleReconnect();
  }
}

function handleControlMessage(ws, msg) {
  if (msg.t === 'auth.challenge') {
    const sig = cryptoCore.signRelayChallenge(desktopKeys.authPrivPem, msg.nonce, CONFIG.deviceId, 'desktop');
    ws.send(JSON.stringify({
      class: 'control',
      t: 'auth.response',
      v: 1,
      deviceId: CONFIG.deviceId,
      role: 'desktop',
      alg: 'ed25519',
      pubPem: desktopKeys.authPubPem,
      sig,
      enrollToken: CONFIG.authToken
    }));
    return;
  }

  if (msg.t === 'auth.ok') {
    isRelayConnected = true;
    reconnectAttempt = 0;
    logger.info('Relay', `Crypto-authenticated as ${CONFIG.deviceId} (fp: ${desktopKeys.fp.slice(0, 12)})`);
    const trustedPeers = Object.values(pairingsMap)
      .filter(p => p && p.phoneId && p.phoneAuthPubPem)
      .map(p => ({ phoneId: p.phoneId, phoneAuthPubPem: p.phoneAuthPubPem }));
    if (trustedPeers.length > 0 && CONFIG.authToken) {
      ws.send(JSON.stringify({
        class: 'control',
        t: 'pair.sync_trusted',
        enrollToken: CONFIG.authToken,
        peers: trustedPeers
      }));
    }
    return;
  }

  if (msg.t === 'pair.ticket') {
    if (activePairing && activePairing._ticketResolve) {
      const fn = activePairing._ticketResolve;
      activePairing._ticketResolve = null;
      fn(msg);
    }
    return;
  }

  if (msg.t === 'pair.error') {
    if (activePairing && activePairing._ticketResolve) {
      const fn = activePairing._ticketResolve;
      activePairing._ticketResolve = null;
      fn({ error: msg.error });
    } else if (activePairing) {
      activePairing.status = 'error';
      activePairing.error = msg.error || 'Pairing failed';
    }
    return;
  }

  if (msg.t === 'pair.hello') {
    if (!activePairing || activePairing.ticket !== msg.ticket) return;
    const b = msg.body || {};
    if (!b.phoneId || !b.phoneAuthPubPem || !b.phoneDecisionPubPem) {
      activePairing.status = 'error';
      activePairing.error = 'Malformed pair.hello payload';
      return;
    }
    activePairing.phoneId = b.phoneId;
    activePairing.phoneName = b.deviceName || 'Android Phone';
    activePairing.phoneAuthPubPem = b.phoneAuthPubPem;
    activePairing.phoneDecisionPubPem = b.phoneDecisionPubPem;
    activePairing.phoneE2ePubB64 = b.phoneE2ePubB64 || null;

    if (b.phoneE2ePubB64 && desktopKeys.e2ePrivB64) {
      try {
        const sessKeys = cryptoCore.deriveE2eeSessionKeys({
          myE2ePrivB64: desktopKeys.e2ePrivB64,
          peerE2ePubB64: b.phoneE2ePubB64,
          pskHex: activePairing.psk,
          ticket: activePairing.ticket,
          desktopId: CONFIG.deviceId,
          phoneId: b.phoneId
        });
        activePairing.kD2pB64 = sessKeys.kD2pB64;
        activePairing.kP2dB64 = sessKeys.kP2dB64;
      } catch (e) {
        activePairing.status = 'error';
        activePairing.error = 'E2EE key derivation failed: ' + e.message;
        return;
      }
    }

    activePairing.sas = cryptoCore.derivePairingSas(
      activePairing.psk,
      desktopKeys.authPubPem,
      b.phoneAuthPubPem,
      activePairing.ticket
    );
    activePairing.status = 'awaiting_sas';

    ws.send(JSON.stringify({
      class: 'control',
      t: 'pair.hello_ack',
      ticket: activePairing.ticket,
      to: b.phoneId,
      body: {
        desktopId: CONFIG.deviceId,
        desktopAuthPubPem: desktopKeys.authPubPem,
        desktopE2ePubB64: desktopKeys.e2ePubB64 || '',
        desktopName: os.hostname()
      }
    }));
    logger.info('Pair', `Phone ${b.phoneId} connected (E2EE=${Boolean(activePairing.kD2pB64)}); SAS ready (${activePairing.sas})`);
    return;
  }

  if (msg.t === 'pair.abort') {
    if (activePairing && activePairing.ticket === msg.ticket) {
      activePairing.status = 'aborted';
      activePairing.error = 'Aborted by phone';
    }
    return;
  }

  if (msg.t === 'pair.bound') {
    if (activePairing && activePairing.phoneId === msg.phoneId) {
      activePairing.status = 'bound';
    }
    isPhoneConnected = true;
    logger.info('Pair', `Relay confirmed binding with ${msg.phoneId}`);
    return;
  }

  if (msg.t === 'pair.revoked') {
    const target = msg.peerId || msg.by;
    if (target && pairingsMap[target]) {
      delete pairingsMap[target];
      cryptoCore.savePairings(pairingsMap);
    }
    if (target === getActivePhoneId()) isPhoneConnected = false;
    logger.warn('Pair', `Pairing revoked (${target || 'unknown'})`);
  }
}

// ==========================================
// 3. Schema-Validated Action Registry & Envelopes
// ==========================================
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

const ACTION_REGISTRY = {
  lock: { cap: 'lock', schema: {}, run: () => systemController.lockScreen() },
  system_stats: {
    cap: 'system_stats',
    schema: {},
    run: async () => {
      const res = await systemController.getSystemStats();
      if (res && res.stats) {
        res.stats.capabilities = CONFIG.capabilities;
        res.stats.deviceId = CONFIG.deviceId;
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
  set_clipboard: { cap: 'clipboard', schema: { text: { type: 'string', maxLength: 100000, required: true } }, run: async (a) => {
    isUpdatingClipboardFromPhone = true;
    lastSeenClipboard = a.text;
    const r = await systemController.setClipboard(a.text);
    setTimeout(() => { isUpdatingClipboardFromPhone = false; }, 2500);
    return r;
  }},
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
      cameraEnabled: Boolean(CONFIG.capabilities.camera),
      message: systemController.isSentryArmed() ? 'Sentry Armed' : 'Sentry Disarmed'
    })
  }
};

function sendApprovalAck(toDeviceId, rid, state) {
  sendToPeer(toDeviceId, { t: 'approval.ack', rid, body: { state } }, { cls: 'control', ttlS: 30 });
}

function recordDecryptFailure(peerId) {
  const now = Date.now();
  const windowMs = 10 * 60 * 1000;
  const arr = (decryptFailureTracker.get(peerId) || []).filter(ts => now - ts <= windowMs);
  arr.push(now);
  decryptFailureTracker.set(peerId, arr);
  if (arr.length >= 5) {
    remoteActionsPaused = true;
    systemController.stopAllStreams();
    logger.error('Security', `Poison threshold hit (${arr.length} AEAD failures in 10m from ${peerId}); remote actions QUARANTINED`);
  }
}

async function handleIncomingEnvelope(envelope) {
  if (envelope.class === 'ack') {
    return;
  }
  if (envelope.class === 'presence') {
    if (pairingsMap[envelope.device] || envelope.device === getActivePhoneId()) {
      isPhoneConnected = (envelope.status === 'online');
      logger.info('Presence', `Paired phone ${envelope.device} is ${envelope.status.toUpperCase()}`);
      if (!isPhoneConnected) systemController.stopAllStreams();
    }
    return;
  }

  // Step 1: Must originate from an explicitly paired phone in our pinned keyring
  const senderPeer = envelope.from && pairingsMap[envelope.from] ? pairingsMap[envelope.from] : null;
  if (!senderPeer) {
    logger.warn('Security', `Dropped message from unpaired/unknown sender: ${envelope.from}`);
    return;
  }

  // Step 2: Check monotonic seq BEFORE updating highest_seq (update ONLY after AEAD verifies!)
  const msgSeq = Number(envelope.seq);
  const prevHigh = Number(seqState.inboundHighest[envelope.from] || 0);
  if (!Number.isInteger(msgSeq) || msgSeq <= prevHigh) {
    logger.warn('Replay', `Rejected non-monotonic seq=${envelope.seq} <= ${prevHigh} from ${envelope.from}`);
    if (envelope.payload?.t === 'approval.decision' && envelope.payload?.rid) {
      sendApprovalAck(envelope.from, envelope.payload.rid, 'replay_seq');
    }
    return;
  }

  // Step 3: E2EE Decrypt & AAD Verify when session key is established (reject plaintext downgrades!)
  let payload = null;
  if (senderPeer.kP2dB64) {
    if (envelope.v !== 2 || !envelope.enc) {
      logger.warn('Security', `Rejected unencrypted v=${envelope.v} downgrade attempt from E2EE peer ${envelope.from}`);
      recordDecryptFailure(envelope.from);
      return;
    }
    try {
      payload = cryptoCore.decryptEnvelopePayload({
        v: envelope.v,
        from: envelope.from,
        to: envelope.to,
        seq: msgSeq,
        cls: envelope.class || 'interactive',
        enc: envelope.enc,
        keyB64: senderPeer.kP2dB64
      });
    } catch (decErr) {
      logger.warn('Security', `AEAD decrypt failed from ${envelope.from} (seq=${msgSeq}): ${decErr.message}`);
      recordDecryptFailure(envelope.from);
      return;
    }
  } else {
    payload = envelope.payload;
  }

  if (envelope.msg_id && !trackSeenMsgId(envelope.msg_id)) {
    return;
  }

  // Persist monotonic high watermark only AFTER cryptographic verification succeeded
  seqState.inboundHighest[envelope.from] = msgSeq;
  cryptoCore.saveSeqState(seqState);

  if (!payload || !payload.t) return;

  if (payload.t === 'approval.receipt' && payload.rid) {
    const item = pendingRequests.get(payload.rid);
    if (item && !item.delivered) {
      item.delivered = true;
      if (item.deliveryTimer) {
        clearTimeout(item.deliveryTimer);
        item.deliveryTimer = null;
      }
      logger.info('Approval', `Phone receipt confirmed for ${payload.rid.slice(0, 12)}`);
    }
    return;
  }

  if (payload.t === 'stream.start') {
    const streamType = payload.body?.stream === 'camera' ? 'camera' : 'screen';
    const requiredCap = streamType === 'camera' ? 'camera' : 'stream_screen';
    if (remoteActionsPaused || !CONFIG.capabilities[requiredCap]) {
      sendToPeer(envelope.from, {
        t: 'action.result',
        rid: payload.rid || '',
        body: { ok: false, error: remoteActionsPaused ? 'Remote control is paused' : `Capability "${requiredCap}" disabled on desktop` }
      }, { cls: 'interactive', ttlS: 30 });
      return;
    }
    try {
      await systemController.startMediaStream(streamType, payload.body || {}, (jpegBuf) => {
        sendBinaryStreamFrame(streamType, envelope.from, jpegBuf);
      });
    } catch (err) {
      logger.error('Stream', `Failed to start ${streamType}: ${err.error || err.message}`);
    }
    return;
  }

  if (payload.t === 'stream.heartbeat') {
    systemController.heartbeatMediaStream(payload.body?.stream === 'camera' ? 'camera' : 'screen');
    return;
  }
  if (payload.t === 'stream.stop') {
    systemController.stopMediaStream(payload.body?.stream === 'camera' ? 'camera' : 'screen');
    return;
  }

  // Strictly verified cryptographic approval decisions (PROTOCOL_SPEC §7)
  if (payload.t === 'approval.decision') {
    const rid = payload.rid;
    const body = payload.body || {};
    const decision = body.decision;

    if (!rid || (decision !== 'allow' && decision !== 'deny')) {
      return sendApprovalAck(envelope.from, rid || '', 'invalid');
    }

    const item = pendingRequests.get(rid);
    if (!item) {
      return sendApprovalAck(envelope.from, rid, 'unknown');
    }

    // Burn single-use rid immediately
    pendingRequests.delete(rid);
    if (item.timeoutTimer) clearTimeout(item.timeoutTimer);
    if (item.deliveryTimer) clearTimeout(item.deliveryTimer);

    if (process.hrtime.bigint() > item.deadlineNs || (body.exp && Date.now() > Number(body.exp))) {
      item.resolve({ decision: getFailDeferDecision(), reason: 'Approval expired' });
      logger.warn('Approval', `Expired approval decision for ${rid.slice(0, 12)}`);
      return sendApprovalAck(envelope.from, rid, 'expired');
    }

    if (decision === 'deny') {
      item.resolve({ decision: 'deny', reason: 'Denied remotely from paired phone' });
      logger.info('Approval', `Denied request ${rid.slice(0, 12)}`);
      return sendApprovalAck(envelope.from, rid, 'accepted');
    }

    // Allow MUST verify phone digest AND per-use hardware ECDSA signature!
    if (!timingSafeEqualStr(String(body.digest || ''), item.digest)) {
      logger.warn('Security', `Digest mismatch on Allow for ${rid.slice(0, 12)}!`);
      item.resolve({ decision: getFailDeferDecision(), reason: 'Digest mismatch rejected' });
      return sendApprovalAck(envelope.from, rid, 'digest_mismatch');
    }

    const validSig = cryptoCore.verifyDecisionSignature({
      rid,
      digest: item.digest,
      decision: 'allow',
      expMs: body.exp,
      phoneId: envelope.from,
      sigB64: body.sig,
      phoneDecisionPubPem: senderPeer.phoneDecisionPubPem
    });

    if (!validSig) {
      logger.warn('Security', `Invalid or missing hardware biometric signature on Allow for ${rid.slice(0, 12)}!`);
      item.resolve({ decision: getFailDeferDecision(), reason: 'Invalid biometric cryptographic signature' });
      return sendApprovalAck(envelope.from, rid, 'bad_sig');
    }

    item.resolve({ decision: 'auto_approve', reason: 'Biometric ECDSA verified approval' });
    logger.info('Approval', `Verified cryptographic Allow for ${rid.slice(0, 12)}`);
    return sendApprovalAck(envelope.from, rid, 'accepted');
  }

  if (payload.t === 'action.request') {
    const action = payload.body?.action;
    const rawArgs = payload.body?.args || {};
    const rid = payload.rid;
    const exp = Number(payload.body?.exp || 0);

    let result = { ok: false, error: `Unknown or removed action: ${action}` };

    if (remoteActionsPaused && action !== 'lock' && action !== 'system_stats') {
      result = { ok: false, error: 'Remote actions are paused on workstation' };
    } else if (exp > 0 && Date.now() > exp) {
      result = { ok: false, error: 'Stale action request expired' };
    } else if (payload.body?.ts && Math.abs(Date.now() - Number(payload.body.ts)) > ACTION_MAX_AGE_MS && exp === 0) {
      result = { ok: false, error: 'Action outside replay window' };
    } else if (action && Object.prototype.hasOwnProperty.call(ACTION_REGISTRY, action)) {
      const entry = ACTION_REGISTRY[action];
      if (!CONFIG.capabilities[entry.cap]) {
        result = { ok: false, error: `Capability "${entry.cap}" disabled on desktop host` };
      } else {
        try {
          const validArgs = validateArgs(entry.schema, rawArgs);
          result = await entry.run(validArgs);
        } catch (err) {
          result = { ok: false, error: err.message || String(err) };
        }
      }
    }

    sendToPeer(envelope.from, { t: 'action.result', rid, body: result }, { cls: 'interactive', ttlS: 60 });
  }
}

// ==========================================
// 4. Sleep Watchdog, Event-Driven Watchers & Startup
// ==========================================
function handleSystemWakeRecovery(reason) {
  logger.info('Power', `Handling wake/resume recovery (${reason})`);
  const nowNs = process.hrtime.bigint();
  for (const [rid, item] of pendingRequests.entries()) {
    if (nowNs > item.deadlineNs) {
      pendingRequests.delete(rid);
      if (item.timeoutTimer) clearTimeout(item.timeoutTimer);
      if (item.deliveryTimer) clearTimeout(item.deliveryTimer);
      item.resolve({ decision: getFailDeferDecision(), reason: 'Approval expired while PC slept' });
    }
  }
  if (relayWs) {
    try { relayWs.terminate(); } catch {}
    relayWs = null;
  }
  isRelayConnected = false;
  isPhoneConnected = false;
  connectToRelay();
}

function startSleepDriftWatchdog() {
  let lastWall = Date.now();
  let lastMono = process.hrtime.bigint();
  setInterval(() => {
    const nowWall = Date.now();
    const nowMono = process.hrtime.bigint();
    const wallDelta = nowWall - lastWall;
    const monoDelta = Number((nowMono - lastMono) / 1000000n);
    lastWall = nowWall;
    lastMono = nowMono;
    // If wall clock or tick interval jumped significantly, OS resumed from sleep/Standby
    if (Math.abs(wallDelta - 5000) > 15000 || Math.abs(monoDelta - 5000) > 15000) {
      handleSystemWakeRecovery(`clock_jump wall=${wallDelta}ms`);
    }
  }, 5000).unref();
}

function startKeepAlivePing() {
  if (process.env.BRIDGE_KEEPALIVE_HEALTHZ !== '1') return;
  const https = require('https');
  const healthUrl = CONFIG.relayUrl
    .replace('wss://', 'https://')
    .replace('ws://', 'http://')
    .replace(/\/v1\/connect.*$/, '/healthz');

  setInterval(() => {
    https.get(healthUrl, (res) => res.resume()).on('error', () => {});
  }, 10 * 60 * 1000);
}

process.on('unhandledRejection', (reason) => {
  logger.error('Process', `Unhandled Rejection: ${reason?.message || reason}`);
});
process.on('uncaughtException', (err) => {
  logger.error('Process', `Fatal Uncaught Exception: ${err.message}`);
  try {
    systemController.stopAllStreams();
    systemController.stopMonitorDaemon();
    systemController.stopSentryGuard();
  } catch {}
  process.exit(1);
});

function dispatchClipboardSyncText(text) {
  if (!CONFIG.capabilities.clipboard_autosync || remoteActionsPaused || isUpdatingClipboardFromPhone) return;
  const target = getActivePhoneId();
  if (!target || !isRelayConnected || !isPhoneConnected) return;
  if (!text || text === lastSeenClipboard || text.length > 100000) return;
  lastSeenClipboard = text;
  sendToPeer(target, {
    t: 'clipboard.sync',
    rid: 'clip_' + Date.now(),
    body: { text, source: 'desktop', timestamp: Date.now() }
  }, { cls: 'interactive', ttlS: 60 });
}

systemController.setSentryAlertCallback((alertData) => {
  const target = getActivePhoneId();
  if (!target || !CONFIG.capabilities.camera) return;
  sendToPeer(target, {
    t: 'sentry.alert',
    rid: 'sentry_' + Date.now(),
    body: alertData
  }, { cls: 'interactive', ttlS: 120, push: true });
});

systemController.startMonitorDaemon((ev) => {
  if (!ev || !ev.event) return;
  if (ev.kind === 'monitor_ready') {
    logger.info('Monitor', ev.body);
    return;
  }
  if (ev.event === 'clipboard.changed') {
    dispatchClipboardSyncText(ev.text);
    return;
  }
  if (ev.event === 'laptop.state' && ev.kind === 'awake') {
    handleSystemWakeRecovery('os_power_resume');
  }
  const target = getActivePhoneId();
  if (!target) return;
  const isToast = ev.event === 'windows.toast';
  if (isToast && !CONFIG.capabilities.toast_mirror) return;
  if (!isToast && !CONFIG.capabilities.notifications) return;

  sendToPeer(target, {
    t: isToast ? 'laptop.toast' : 'laptop.event',
    rid: (isToast ? 'toast_' : 'lap_') + Date.now(),
    body: ev
  }, { cls: 'interactive', ttlS: isToast ? 90 : 300 });
});

function cleanupAndExit() {
  systemController.stopAllStreams();
  systemController.stopMonitorDaemon();
  systemController.stopSentryGuard();
  process.exit(0);
}
process.on('SIGINT', cleanupAndExit);
process.on('SIGTERM', cleanupAndExit);
process.on('exit', () => {
  systemController.stopAllStreams();
  systemController.stopMonitorDaemon();
  systemController.stopSentryGuard();
});

(async function bootstrap() {
  await cryptoCore.initCrypto();
  desktopKeys = cryptoCore.ensureDesktopKeys();
  if (!CONFIG.deviceId) {
    CONFIG.deviceId = 'dev_laptop_' + desktopKeys.fp.slice(0, 8);
  }
  ipcServer.listen(LOCAL_IPC_PORT, '127.0.0.1', () => {
    logger.info('IPC', `Authenticated Local IPC listening on 127.0.0.1:${LOCAL_IPC_PORT}`);
  });
  connectToRelay();
  startSleepDriftWatchdog();
  startKeepAlivePing();
})();
