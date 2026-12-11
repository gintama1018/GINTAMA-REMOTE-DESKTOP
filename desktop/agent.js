/**
 * Bridge Desktop Agent (Modular Orchestrator)
 * Connects the authenticated Local IPC server, Approval State Machine,
 * Action Registry, E2EE Relay Transport, and OS Watchers.
 */

const os = require('os');
const crypto = require('crypto');
const fs = require('fs');
const { WebSocket } = require('ws');
const systemController = require('./system_controller');
const { DEFAULT_CAPABILITIES, ensureIpcToken, loadRuntimeConfig, getUserConfigPath } = require('./ipc_auth');
const cryptoCore = require('./crypto_core');
const logger = require('./logger');
const { createActionRegistry, dispatchActionRequest } = require('./action_registry');
const { createApprovalManager } = require('./approval_manager');
const { createIpcServer } = require('./ipc_server');

const LOCAL_IPC_PORT = Number(process.env.BRIDGE_IPC_PORT || 48484);
const APPROVAL_TIMEOUT_MS = 120000;
const DELIVERY_GRACE_MS = Number(process.env.BRIDGE_DELIVERY_GRACE_MS || 8000);
const ACTION_MAX_AGE_MS = 30000;
const ALLOW_PUSH_WAKE = process.env.BRIDGE_ALLOW_PUSH_WAIT === '1';

const IPC_TOKEN = ensureIpcToken();
const runtimeCfg = loadRuntimeConfig();
let desktopKeys = null;
const pairingsMap = cryptoCore.loadPairings();
const seqState = cryptoCore.loadSeqState();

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
let activePairing = null;
let seqCounter = Number(seqState.outbound || 0);
let streamSeqCounter = 0;
let lastSeenClipboard = '';
let isUpdatingClipboardFromPhone = false;
let reconnectTimer = null;
let reconnectAttempt = 0;

const decryptFailureTracker = new Map();
const seenMsgIds = [];
const seenMsgIdSet = new Set();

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

function persistCapabilitiesConfig(nextCaps) {
  const updated = {};
  for (const key of Object.keys(DEFAULT_CAPABILITIES)) {
    updated[key] = (nextCaps && Object.prototype.hasOwnProperty.call(nextCaps, key))
      ? Boolean(nextCaps[key])
      : Boolean(CONFIG.capabilities[key]);
  }
  CONFIG.capabilities = updated;
  try {
    const cfgPath = getUserConfigPath();
    let cur = {};
    if (fs.existsSync(cfgPath)) {
      cur = JSON.parse(fs.readFileSync(cfgPath, 'utf8')) || {};
    }
    cur.capabilities = updated;
    fs.writeFileSync(cfgPath, JSON.stringify(cur, null, 2), { encoding: 'utf8', mode: 0o600 });
  } catch (err) {
    logger.error('Policy', `Failed persisting capabilities: ${err.message}`);
  }
  return updated;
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
      v: 2, from: CONFIG.deviceId, to: toDeviceId, seq, cls, payloadObj, keyB64: peer.kD2pB64
    });
  } else {
    base.v = 1;
    base.payload = payloadObj;
  }

  return safeRelaySend(base);
}

function syncCapabilitiesToPeers() {
  if (!isRelayConnected || !isPhoneConnected) return;
  const target = getActivePhoneId();
  if (!target || !pairingsMap[target]) return;
  sendToPeer(target, {
    t: 'capabilities.sync',
    rid: 'caps_' + Date.now(),
    body: { capabilities: CONFIG.capabilities }
  }, { cls: 'interactive', ttlS: 30, noQueue: true });
}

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
      plainBytes: jpegBuf, from: CONFIG.deviceId, to: toDeviceId, seq: streamSeqCounter, streamTypeByte: streamByte, keyB64: peer.kD2pB64
    });
  }

  const metaBuf = Buffer.from(JSON.stringify({ from: CONFIG.deviceId, to: toDeviceId, seq: streamSeqCounter }), 'utf8');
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

const ACTION_REGISTRY = createActionRegistry({
  getCapabilities: () => CONFIG.capabilities,
  getDeviceId: () => CONFIG.deviceId,
  onClipboardWrittenFromPhone: (text) => {
    isUpdatingClipboardFromPhone = true;
    lastSeenClipboard = text;
    setTimeout(() => { isUpdatingClipboardFromPhone = false; }, 2500);
  }
});

const approvalManager = createApprovalManager({
  config: CONFIG,
  allowPushWake: ALLOW_PUSH_WAKE,
  pairingsMap,
  getActivePhoneId,
  getFailDeferDecision,
  isRelayReady: () => isRelayConnected && relayWs && relayWs.readyState === 1,
  isPhoneOnline: () => isPhoneConnected,
  sendToPeer,
  timingSafeEqualStr
});

const ipcServer = createIpcServer({
  port: LOCAL_IPC_PORT,
  ipcToken: IPC_TOKEN,
  config: CONFIG,
  getDesktopKeys: () => desktopKeys,
  pairingsMap,
  getActivePhoneId,
  getFailDeferDecision,
  isRelayReady: () => isRelayConnected && relayWs && relayWs.readyState === 1,
  isPhoneOnline: () => isPhoneConnected,
  isPaused: () => remoteActionsPaused,
  setPaused: (v) => { remoteActionsPaused = Boolean(v); },
  getRelayWs: () => relayWs,
  getActivePairing: () => activePairing,
  setActivePairing: (v) => { activePairing = v; },
  getPendingCount: () => approvalManager.pendingRequests.size,
  handleHookInvocation: approvalManager.handleHookInvocation,
  persistCapabilitiesConfig,
  syncCapabilitiesToPeers,
  sendToPeer,
  timingSafeEqualStr
});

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
      isRelayConnected = false;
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
      class: 'control', t: 'auth.response', v: 1, deviceId: CONFIG.deviceId,
      role: 'desktop', alg: 'ed25519', pubPem: desktopKeys.authPubPem, sig, enrollToken: CONFIG.authToken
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
      ws.send(JSON.stringify({ class: 'control', t: 'pair.sync_trusted', enrollToken: CONFIG.authToken, peers: trustedPeers }));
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
          myE2ePrivB64: desktopKeys.e2ePrivB64, peerE2ePubB64: b.phoneE2ePubB64,
          pskHex: activePairing.psk, ticket: activePairing.ticket, desktopId: CONFIG.deviceId, phoneId: b.phoneId
        });
        activePairing.kD2pB64 = sessKeys.kD2pB64;
        activePairing.kP2dB64 = sessKeys.kP2dB64;
      } catch (e) {
        activePairing.status = 'error';
        activePairing.error = 'E2EE key derivation failed: ' + e.message;
        return;
      }
    }

    activePairing.sas = cryptoCore.derivePairingSas(activePairing.psk, desktopKeys.authPubPem, b.phoneAuthPubPem, activePairing.ticket);
    activePairing.status = 'awaiting_sas';
    ws.send(JSON.stringify({
      class: 'control', t: 'pair.hello_ack', ticket: activePairing.ticket, to: b.phoneId,
      body: { desktopId: CONFIG.deviceId, desktopAuthPubPem: desktopKeys.authPubPem, desktopE2ePubB64: desktopKeys.e2ePubB64 || '', desktopName: os.hostname() }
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
    if (activePairing && activePairing.phoneId === msg.phoneId) activePairing.status = 'bound';
    isPhoneConnected = true;
    logger.info('Pair', `Relay confirmed binding with ${msg.phoneId}`);
    syncCapabilitiesToPeers();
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

function recordDecryptFailure(peerId) {
  const now = Date.now();
  const arr = (decryptFailureTracker.get(peerId) || []).filter(ts => now - ts <= 10 * 60 * 1000);
  arr.push(now);
  decryptFailureTracker.set(peerId, arr);
  if (arr.length >= 5) {
    remoteActionsPaused = true;
    systemController.stopAllStreams();
    logger.error('Security', `Poison threshold hit (${arr.length} AEAD failures in 10m from ${peerId}); remote actions QUARANTINED`);
  }
}

async function handleIncomingEnvelope(envelope) {
  if (envelope.class === 'ack') return;
  if (envelope.class === 'presence') {
    if (pairingsMap[envelope.device] || envelope.device === getActivePhoneId()) {
      isPhoneConnected = (envelope.status === 'online');
      logger.info('Presence', `Paired phone ${envelope.device} is ${envelope.status.toUpperCase()}`);
      if (isPhoneConnected) syncCapabilitiesToPeers();
      else systemController.stopAllStreams();
    }
    return;
  }

  const senderPeer = envelope.from && pairingsMap[envelope.from] ? pairingsMap[envelope.from] : null;
  if (!senderPeer) {
    logger.warn('Security', `Dropped message from unpaired/unknown sender: ${envelope.from}`);
    return;
  }

  const msgSeq = Number(envelope.seq);
  const prevHigh = Number(seqState.inboundHighest[envelope.from] || 0);
  if (!Number.isInteger(msgSeq) || msgSeq <= prevHigh) {
    logger.warn('Replay', `Rejected non-monotonic seq=${envelope.seq} <= ${prevHigh} from ${envelope.from}`);
    if (envelope.payload?.t === 'approval.decision' && envelope.payload?.rid) {
      approvalManager.sendApprovalAck(envelope.from, envelope.payload.rid, 'replay_seq');
    }
    return;
  }

  let payload = null;
  if (senderPeer.kP2dB64) {
    if (envelope.v !== 2 || !envelope.enc) {
      logger.warn('Security', `Rejected unencrypted v=${envelope.v} downgrade attempt from E2EE peer ${envelope.from}`);
      recordDecryptFailure(envelope.from);
      return;
    }
    try {
      payload = cryptoCore.decryptEnvelopePayload({
        v: envelope.v, from: envelope.from, to: envelope.to, seq: msgSeq,
        cls: envelope.class || 'interactive', enc: envelope.enc, keyB64: senderPeer.kP2dB64
      });
    } catch (decErr) {
      logger.warn('Security', `AEAD decrypt failed from ${envelope.from} (seq=${msgSeq}): ${decErr.message}`);
      recordDecryptFailure(envelope.from);
      return;
    }
  } else {
    payload = envelope.payload;
  }

  if (envelope.msg_id && !trackSeenMsgId(envelope.msg_id)) return;
  seqState.inboundHighest[envelope.from] = msgSeq;
  cryptoCore.saveSeqState(seqState);

  if (!payload || !payload.t) return;

  if (payload.t === 'approval.receipt') {
    approvalManager.handleApprovalReceipt(payload.rid);
  } else if (payload.t === 'stream.start') {
    const streamType = payload.body?.stream === 'camera' ? 'camera' : 'screen';
    const requiredCap = streamType === 'camera' ? 'camera' : 'stream_screen';
    if (remoteActionsPaused || !CONFIG.capabilities[requiredCap]) {
      sendToPeer(envelope.from, {
        t: 'action.result', rid: payload.rid || '',
        body: { ok: false, error: remoteActionsPaused ? 'Remote control is paused' : `Capability "${requiredCap}" disabled on desktop` }
      }, { cls: 'interactive', ttlS: 30 });
      return;
    }
    try {
      await systemController.startMediaStream(streamType, payload.body || {}, (jpegBuf) => sendBinaryStreamFrame(streamType, envelope.from, jpegBuf));
    } catch (err) {
      logger.error('Stream', `Failed to start ${streamType}: ${err.error || err.message}`);
    }
  } else if (payload.t === 'stream.heartbeat') {
    systemController.heartbeatMediaStream(payload.body?.stream === 'camera' ? 'camera' : 'screen');
  } else if (payload.t === 'stream.stop') {
    systemController.stopMediaStream(payload.body?.stream === 'camera' ? 'camera' : 'screen');
  } else if (payload.t === 'approval.decision') {
    approvalManager.handleApprovalDecision(envelope.from, payload);
  } else if (payload.t === 'action.request') {
    await dispatchActionRequest(ACTION_REGISTRY, envelope, payload, {
      isPaused: () => remoteActionsPaused,
      getCapabilities: () => CONFIG.capabilities,
      actionMaxAgeMs: ACTION_MAX_AGE_MS,
      sendToPeer
    });
  }
}

function handleSystemWakeRecovery(reason) {
  logger.info('Power', `Handling wake/resume recovery (${reason})`);
  approvalManager.expireStaleOnWake();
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
    const wallElapsed = nowWall - lastWall;
    const monoElapsed = Number((nowMono - lastMono) / 1000000n);
    lastWall = nowWall;
    lastMono = nowMono;
    if (wallElapsed > 45000 || Math.abs(wallElapsed - monoElapsed) > 30000) {
      handleSystemWakeRecovery(`clock_drift_${wallElapsed}ms`);
    }
  }, 15000);
}

function startKeepAlivePing() {
  if (!CONFIG.relayUrl.startsWith('wss://')) return;
  try {
    const parsed = new URL(CONFIG.relayUrl.replace(/^wss:/, 'https:'));
    const healthUrl = `${parsed.protocol}//${parsed.host}/healthz`;
    const httpMod = require(parsed.protocol === 'https:' ? 'https' : 'http');
    setInterval(() => {
      if (isRelayConnected) {
        const r = httpMod.get(healthUrl, { timeout: 5000 }, () => {});
        r.on('error', () => {});
      }
    }, 8 * 60 * 1000);
  } catch {}
}

function dispatchClipboardSyncText(text) {
  if (!CONFIG.capabilities.clipboard_autosync || remoteActionsPaused || isUpdatingClipboardFromPhone) return;
  const target = getActivePhoneId();
  if (!target || !isRelayConnected || !isPhoneConnected) return;
  if (!text || text === lastSeenClipboard || text.length > 100000) return;
  lastSeenClipboard = text;
  sendToPeer(target, { t: 'clipboard.sync', rid: 'clip_' + Date.now(), body: { text, source: 'desktop', timestamp: Date.now() } }, { cls: 'interactive', ttlS: 60 });
}

systemController.setSentryAlertCallback((alertData) => {
  const target = getActivePhoneId();
  if (!target || !CONFIG.capabilities.camera) return;
  sendToPeer(target, { t: 'sentry.alert', rid: 'sentry_' + Date.now(), body: alertData }, { cls: 'interactive', ttlS: 120, push: true });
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

  sendToPeer(target, { t: isToast ? 'laptop.toast' : 'laptop.event', rid: (isToast ? 'toast_' : 'lap_') + Date.now(), body: ev }, { cls: 'interactive', ttlS: isToast ? 90 : 300 });
});

function cleanupAndExit() {
  systemController.stopAllStreams();
  systemController.stopMonitorDaemon();
  systemController.stopSentryGuard();
  process.exit(0);
}

process.on('unhandledRejection', (reason) => logger.error('Process', `Unhandled Rejection: ${reason?.message || reason}`));
process.on('uncaughtException', (err) => {
  logger.error('Process', `Fatal Uncaught Exception: ${err.message}`);
  try { systemController.stopAllStreams(); systemController.stopMonitorDaemon(); systemController.stopSentryGuard(); } catch {}
  process.exit(1);
});
process.on('SIGINT', cleanupAndExit);
process.on('SIGTERM', cleanupAndExit);
process.on('exit', () => {
  try { systemController.stopAllStreams(); systemController.stopMonitorDaemon(); systemController.stopSentryGuard(); } catch {}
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
