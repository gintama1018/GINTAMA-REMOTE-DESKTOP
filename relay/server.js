/**
 * Bridge Cloud Relay Server (Phase 1 - Trust Core)
 *
 * Security Invariants:
 * - Challenge-Response device authentication (Ed25519 / ECDSA P-256 public key pinning)
 * - New device enrollment requires BRIDGE_AUTH_TOKEN (desktop) or valid pairing ticket (phone)
 * - Pinned public keys cannot be overwritten on reconnect (prevents deviceId hijacking)
 * - Relay maintains mutual pairing table & strictly routes only between paired devices
 * - Unconditionally stamps envelope.from & BRMS meta.from with verified deviceId
 * - Bounded payloads, bounded offline queues (4 MB / 40 items), never queues actions/decisions
 */

const http = require('http');
const https = require('https');
const fs = require('fs');
const path = require('path');
const { WebSocketServer, WebSocket } = require('ws');
const crypto = require('crypto');

const PORT = Number(process.env.PORT || 8765);
const RELAY_AUTH_TOKEN = (process.env.BRIDGE_AUTH_TOKEN || '').trim();
const RELAY_STATE_FILE = process.env.RELAY_STATE_FILE
  ? path.resolve(process.env.RELAY_STATE_FILE)
  : path.join(__dirname, '.relay_state.json');

const MAX_PAYLOAD_BYTES = 12 * 1024 * 1024;
const MAX_STREAM_FRAME_BYTES = 1536 * 1024;
const MAX_QUEUE_DEPTH = 40;
const MAX_QUEUE_BYTES_PER_DEVICE = 4 * 1024 * 1024;
const MAX_SOCKETS_PER_IP = 12;
const MAX_FAILED_AUTH_PER_IP = 30;
const AUTH_FAILURE_WINDOW_MS = 2 * 60 * 1000;
const AUTH_TIMEOUT_MS = 8000;
const DEVICE_ID_RE = /^[a-zA-Z0-9_-]{3,64}$/;

const ALLOWED_ROLES = new Set(['desktop', 'phone']);
const ALLOWED_ALGS = new Set(['ed25519', 'ecdsa-p256']);
const NON_QUEUEABLE_TYPES = new Set([
  'action.request',
  'stream.start',
  'stream.heartbeat',
  'stream.stop',
  'approval.decision'
]);

if (!RELAY_AUTH_TOKEN || RELAY_AUTH_TOKEN.length < 16) {
  console.warn('[Relay] ⚠️ WARNING: BRIDGE_AUTH_TOKEN missing or < 16 chars; new operator enrollments will be rejected until set.');
}

const devices = new Map(); // deviceId -> { ws, lastSeen, role, ip }
const registeredDevices = new Map(); // deviceId -> { role, alg, pubPem, revoked, enrolledAt }
const pairings = new Map(); // deviceId -> Set<peerDeviceId>
const pairingTickets = new Map(); // ticket -> { desktopId, expiresAt, used, redeemedPhoneId }
const pendingPairChannels = new Map(); // ticket -> { desktopId, phoneId, desktopBound, phoneBound, expiresAt }
const messageQueues = new Map(); // deviceId -> { bytes, items }
const ipSocketCounts = new Map(); // ip -> count
const ipAuthFailures = new Map(); // ip -> { count, resetAt }
const pushTokens = new Map(); // deviceId -> { fcmToken, updatedAt }

const FCM_WEBHOOK_URL = (process.env.FCM_WEBHOOK_URL || '').trim();
const FCM_LEGACY_KEY = (process.env.FCM_SERVER_KEY || '').trim();

function loadPersistentState() {
  try {
    if (!fs.existsSync(RELAY_STATE_FILE)) return;
    const raw = JSON.parse(fs.readFileSync(RELAY_STATE_FILE, 'utf8'));
    if (raw && Array.isArray(raw.devices)) {
      for (const d of raw.devices) {
        if (d && d.deviceId && d.pubPem) {
          registeredDevices.set(d.deviceId, {
            role: d.role,
            alg: d.alg,
            pubPem: d.pubPem,
            revoked: Boolean(d.revoked),
            enrolledAt: d.enrolledAt || Date.now()
          });
        }
      }
    }
    if (raw && raw.pairings && typeof raw.pairings === 'object') {
      for (const [devId, peers] of Object.entries(raw.pairings)) {
        if (Array.isArray(peers)) {
          pairings.set(devId, new Set(peers));
        }
      }
    }
    if (raw && raw.pushTokens && typeof raw.pushTokens === 'object') {
      for (const [devId, rec] of Object.entries(raw.pushTokens)) {
        if (rec && typeof rec.fcmToken === 'string' && rec.fcmToken) {
          pushTokens.set(devId, rec);
        }
      }
    }
  } catch (err) {
    console.warn('[Relay] Failed loading state file:', err.message);
  }
}

function savePersistentState() {
  try {
    const outDevices = [];
    registeredDevices.forEach((rec, deviceId) => {
      outDevices.push({ deviceId, ...rec });
    });
    const outPairings = {};
    pairings.forEach((set, devId) => {
      outPairings[devId] = Array.from(set);
    });
    const outPush = {};
    pushTokens.forEach((rec, devId) => {
      outPush[devId] = rec;
    });
    const payloadStr = JSON.stringify({ devices: outDevices, pairings: outPairings, pushTokens: outPush }, null, 2);
    const tmp = `${RELAY_STATE_FILE}.${process.hrtime.bigint()}.tmp`;
    fs.writeFileSync(tmp, payloadStr, { mode: 0o600 });
    try {
      fs.renameSync(tmp, RELAY_STATE_FILE);
    } catch (renameErr) {
      if (renameErr && (renameErr.code === 'EPERM' || renameErr.code === 'EBUSY' || renameErr.code === 'EACCES')) {
        try { fs.writeFileSync(RELAY_STATE_FILE, payloadStr, { mode: 0o600 }); } finally { try { fs.unlinkSync(tmp); } catch { } }
      } else {
        try { fs.unlinkSync(tmp); } catch { }
        throw renameErr;
      }
    }
  } catch (err) {
    console.warn('[Relay] Failed persisting state:', err.message);
  }
}

loadPersistentState();

function timingSafeMatchToken(candidate) {
  if (!RELAY_AUTH_TOKEN || RELAY_AUTH_TOKEN.length < 16) return false;
  if (typeof candidate !== 'string' || !candidate) return false;
  const a = Buffer.from(candidate.trim(), 'utf8');
  const b = Buffer.from(RELAY_AUTH_TOKEN, 'utf8');
  if (a.length !== b.length) return false;
  return crypto.timingSafeEqual(a, b);
}

function extractHttpToken(req) {
  const headerTok = req.headers && req.headers['x-bridge-token'];
  if (typeof headerTok === 'string' && headerTok.trim()) return headerTok.trim();
  const auth = req.headers && req.headers['authorization'];
  if (typeof auth === 'string' && auth.startsWith('Bearer ')) return auth.slice(7).trim();
  return '';
}

function getClientIp(req) {
  const fwd = req.headers && req.headers['x-forwarded-for'];
  if (typeof fwd === 'string' && fwd.trim()) return fwd.split(',')[0].trim();
  return (req.socket && req.socket.remoteAddress) || 'unknown';
}

function trackIpSocket(ip, delta) {
  const next = Math.max(0, (ipSocketCounts.get(ip) || 0) + delta);
  if (next === 0) ipSocketCounts.delete(ip);
  else ipSocketCounts.set(ip, next);
}

function isIpAuthBlocked(ip) {
  const rec = ipAuthFailures.get(ip);
  if (!rec) return false;
  if (Date.now() > rec.resetAt) {
    ipAuthFailures.delete(ip);
    return false;
  }
  return rec.count >= MAX_FAILED_AUTH_PER_IP;
}

function recordAuthFailure(ip) {
  const now = Date.now();
  const rec = ipAuthFailures.get(ip);
  if (!rec || now > rec.resetAt) {
    ipAuthFailures.set(ip, { count: 1, resetAt: now + AUTH_FAILURE_WINDOW_MS });
  } else {
    rec.count++;
  }
}

function addPairing(devA, devB) {
  if (!devA || !devB || devA === devB) return;
  if (!pairings.has(devA)) pairings.set(devA, new Set());
  if (!pairings.has(devB)) pairings.set(devB, new Set());
  pairings.get(devA).add(devB);
  pairings.get(devB).add(devA);
  savePersistentState();
}

function removePairing(devA, devB) {
  if (pairings.has(devA)) pairings.get(devA).delete(devB);
  if (pairings.has(devB)) pairings.get(devB).delete(devA);
  savePersistentState();
}

function isPaired(devA, devB) {
  const set = pairings.get(devA);
  return Boolean(set && set.has(devB));
}

function getPairedList(devId) {
  const set = pairings.get(devId);
  return set ? Array.from(set) : [];
}

function verifyDeviceSignature(alg, pubPem, messageStr, sigB64) {
  try {
    if (!ALLOWED_ALGS.has(alg)) return false;
    if (typeof pubPem !== 'string' || pubPem.length > 2048 || !pubPem.includes('BEGIN PUBLIC KEY')) return false;
    if (typeof sigB64 !== 'string' || !sigB64 || sigB64.length > 512) return false;
    const keyObj = crypto.createPublicKey(pubPem);
    const sigBuf = Buffer.from(sigB64, 'base64');
    const msgBuf = Buffer.from(messageStr, 'utf8');
    if (alg === 'ed25519') {
      return crypto.verify(null, msgBuf, keyObj, sigBuf);
    }
    return crypto.verify('sha256', msgBuf, keyObj, sigBuf);
  } catch {
    return false;
  }
}

const server = http.createServer((req, res) => {
  res.setHeader('Content-Type', 'application/json; charset=utf-8');
  res.setHeader('X-Content-Type-Options', 'nosniff');
  res.setHeader('Cache-Control', 'no-store');

  const url = new URL(req.url || '/', 'http://127.0.0.1');

  if (req.method === 'GET' && (url.pathname === '/' || url.pathname === '')) {
    res.writeHead(200);
    return res.end(JSON.stringify({ service: 'bridge-relay', status: 'ok', phase: 1 }));
  }

  if (req.method === 'GET' && url.pathname === '/healthz') {
    res.writeHead(200);
    return res.end(JSON.stringify({ status: 'ok' }));
  }

  function readJson(callback) {
    let body = '';
    let size = 0;
    let aborted = false;
    req.on('data', chunk => {
      if (aborted) return;
      size += chunk.length;
      if (size > 65536) {
        aborted = true;
        return callback(new Error('Payload too large'));
      }
      body += chunk;
    });
    req.on('end', () => {
      if (aborted) return;
      try {
        callback(null, body ? JSON.parse(body) : {});
      } catch (err) {
        callback(err);
      }
    });
  }

  // Create pairing ticket (requires operator BRIDGE_AUTH_TOKEN or desktop signature)
  if (req.method === 'POST' && url.pathname === '/v1/tickets') {
    if (!timingSafeMatchToken(extractHttpToken(req))) {
      res.writeHead(401);
      return res.end(JSON.stringify({ error: 'Unauthorized' }));
    }
    readJson((err, data) => {
      if (err) {
        res.writeHead(400);
        return res.end(JSON.stringify({ error: 'Invalid JSON' }));
      }
      const desktopId = typeof data.desktopId === 'string' && DEVICE_ID_RE.test(data.desktopId)
        ? data.desktopId : null;
      if (!desktopId) {
        res.writeHead(400);
        return res.end(JSON.stringify({ error: 'Valid desktopId required' }));
      }
      const ticket = crypto.randomBytes(16).toString('hex');
      const expiresAt = Date.now() + 5 * 60 * 1000;
      pairingTickets.set(ticket, { desktopId, expiresAt, used: false, redeemedPhoneId: null });
      res.writeHead(200);
      res.end(JSON.stringify({ ticket, desktopId, expiresAt }));
    });
    return;
  }

  res.writeHead(404);
  res.end(JSON.stringify({ error: 'Not found' }));
});

const wss = new WebSocketServer({
  noServer: true,
  maxPayload: MAX_PAYLOAD_BYTES,
  perMessageDeflate: false
});

function rejectUpgrade(socket, statusCode, statusText) {
  try {
    socket.write(`HTTP/1.1 ${statusCode} ${statusText}\r\nConnection: close\r\n\r\n`);
  } catch { }
  try { socket.destroy(); } catch { }
}

server.on('upgrade', (req, socket, head) => {
  const url = new URL(req.url || '/', 'http://127.0.0.1');
  if (url.pathname !== '/v1/connect') {
    return rejectUpgrade(socket, 404, 'Not Found');
  }
  const clientIp = getClientIp(req);
  if (isIpAuthBlocked(clientIp)) {
    return rejectUpgrade(socket, 429, 'Too Many Auth Failures');
  }
  if ((ipSocketCounts.get(clientIp) || 0) >= MAX_SOCKETS_PER_IP) {
    return rejectUpgrade(socket, 429, 'Too Many Connections');
  }

  wss.handleUpgrade(req, socket, head, (ws) => {
    wss.emit('connection', ws, req, { clientIp });
  });
});

wss.on('connection', (ws, req, meta) => {
  const { clientIp } = meta;
  trackIpSocket(clientIp, 1);

  ws.isAlive = true;
  ws.authenticated = false;
  ws.deviceId = null;
  ws.role = null;
  ws.authNonce = crypto.randomBytes(32).toString('base64');

  ws.on('pong', () => { ws.isAlive = true; });

  // Issue cryptographic challenge immediately
  safeSend(ws, {
    class: 'control',
    t: 'auth.challenge',
    v: 1,
    nonce: ws.authNonce,
    serverTs: Date.now()
  });

  const authTimer = setTimeout(() => {
    if (!ws.authenticated) {
      recordAuthFailure(clientIp);
      try { ws.close(4003, 'Authentication timeout'); } catch { }
      setTimeout(() => { try { ws.terminate(); } catch { } }, 1500).unref();
    }
  }, AUTH_TIMEOUT_MS);

  ws.on('message', (data, isBinary) => {
    ws.isAlive = true;

    if (!ws.authenticated) {
      if (isBinary) {
        recordAuthFailure(clientIp);
        clearTimeout(authTimer);
        ws.close(4003, 'Binary rejected before auth');
        return;
      }
      handleAuthResponse(ws, data.toString('utf8'), clientIp, authTimer);
      return;
    }

    const dev = devices.get(ws.deviceId);
    if (dev && dev.ws === ws) dev.lastSeen = Date.now();

    if (isBinary) {
      handleBinaryStreamFrame(ws.deviceId, data);
      return;
    }

    try {
      const msg = JSON.parse(data.toString('utf8'));
      if (msg && msg.class === 'control' && typeof msg.t === 'string') {
        handleControlMessage(ws, msg);
        return;
      }
      handleEnvelope(ws.deviceId, msg, ws);
    } catch {
      console.error(`[Relay] Invalid JSON message from ${ws.deviceId}`);
    }
  });

  ws.on('close', () => {
    clearTimeout(authTimer);
    trackIpSocket(clientIp, -1);
    if (!ws.deviceId) return;
    console.log(`[Relay] Device disconnected: ${ws.deviceId}`);
    const curr = devices.get(ws.deviceId);
    if (curr && curr.ws === ws) {
      curr.ws = null;
      curr.lastSeen = Date.now();
      broadcastPresenceToPaired(ws.deviceId, 'offline');
    }
  });

  ws.on('error', (err) => {
    console.error(`[Relay] WebSocket error on ${ws.deviceId || clientIp}:`, err.message);
  });
});

function handleAuthResponse(ws, rawJson, clientIp, authTimer) {
  let msg;
  try {
    msg = JSON.parse(rawJson);
  } catch {
    recordAuthFailure(clientIp);
    clearTimeout(authTimer);
    ws.close(4003, 'Invalid auth payload');
    return;
  }

  if (!msg || msg.class !== 'control' || msg.t !== 'auth.response' || msg.v !== 1) {
    recordAuthFailure(clientIp);
    clearTimeout(authTimer);
    ws.close(4003, 'Expected auth.response');
    return;
  }

  const deviceId = typeof msg.deviceId === 'string' ? msg.deviceId.trim() : '';
  const role = typeof msg.role === 'string' ? msg.role.trim() : '';
  const alg = typeof msg.alg === 'string' ? msg.alg.trim() : '';
  const pubPem = typeof msg.pubPem === 'string' ? msg.pubPem : '';
  const sig = typeof msg.sig === 'string' ? msg.sig : '';

  if (!DEVICE_ID_RE.test(deviceId) || !ALLOWED_ROLES.has(role) || !ALLOWED_ALGS.has(alg)) {
    recordAuthFailure(clientIp);
    clearTimeout(authTimer);
    ws.close(4003, 'Invalid device identity fields');
    return;
  }

  const expectedMsg = `BR1_AUTH|${ws.authNonce}|${deviceId}|${role}|1`;
  if (!verifyDeviceSignature(alg, pubPem, expectedMsg, sig)) {
    recordAuthFailure(clientIp);
    clearTimeout(authTimer);
    ws.close(4003, 'Invalid cryptographic challenge signature');
    return;
  }

  const existingReg = registeredDevices.get(deviceId);
  const ticketId = typeof msg.pairingTicket === 'string' ? msg.pairingTicket.trim() : '';
  if (existingReg) {
    if (existingReg.revoked) {
      clearTimeout(authTimer);
      ws.close(4003, 'Device has been revoked');
      return;
    }
    if (existingReg.pubPem !== pubPem || existingReg.role !== role) {
      recordAuthFailure(clientIp);
      clearTimeout(authTimer);
      ws.close(4003, 'Key mismatch for registered deviceId');
      return;
    }
    if (role === 'phone' && ticketId) {
      const tRec = pairingTickets.get(ticketId);
      if (tRec && !tRec.used && Date.now() <= tRec.expiresAt && (!tRec.redeemedPhoneId || tRec.redeemedPhoneId === deviceId)) {
        tRec.redeemedPhoneId = deviceId;
        pendingPairChannels.set(ticketId, {
          desktopId: tRec.desktopId,
          phoneId: deviceId,
          desktopBound: false,
          phoneBound: false,
          expiresAt: tRec.expiresAt
        });
      }
    }
  } else {
    // New enrollment must supply either operator BRIDGE_AUTH_TOKEN OR valid QR pairing ticket
    const enrollToken = typeof msg.enrollToken === 'string' ? msg.enrollToken : '';
    const hasValidOperatorToken = timingSafeMatchToken(enrollToken);

    if (hasValidOperatorToken) {
      registeredDevices.set(deviceId, { role, alg, pubPem, revoked: false, enrolledAt: Date.now() });
      savePersistentState();
    } else if (role === 'phone' && ticketId) {
      const tRec = pairingTickets.get(ticketId);
      if (!tRec || tRec.used || Date.now() > tRec.expiresAt || (tRec.redeemedPhoneId && tRec.redeemedPhoneId !== deviceId)) {
        recordAuthFailure(clientIp);
        clearTimeout(authTimer);
        ws.close(4003, 'Pairing ticket expired or invalid');
        return;
      }
      tRec.redeemedPhoneId = deviceId;
      registeredDevices.set(deviceId, { role: 'phone', alg, pubPem, revoked: false, enrolledAt: Date.now() });
      pendingPairChannels.set(ticketId, {
        desktopId: tRec.desktopId,
        phoneId: deviceId,
        desktopBound: false,
        phoneBound: false,
        expiresAt: tRec.expiresAt
      });
      savePersistentState();
    } else {
      recordAuthFailure(clientIp);
      clearTimeout(authTimer);
      ws.close(4003, 'Enrollment token or valid pairing ticket required');
      return;
    }
  }

  clearTimeout(authTimer);
  ipAuthFailures.delete(clientIp);
  ws.authenticated = true;
  ws.deviceId = deviceId;
  ws.role = role;

  const existingSock = devices.get(deviceId);
  if (existingSock && existingSock.ws && existingSock.ws !== ws) {
    try { existingSock.ws.close(4002, 'Newer connection opened'); } catch { }
  }

  devices.set(deviceId, { ws, role, ip: clientIp, lastSeen: Date.now() });
  console.log(`[Relay] Crypto-authenticated ${deviceId} (${role}, ${alg})`);

  const pairedPeers = getPairedList(deviceId);
  safeSend(ws, {
    class: 'control',
    t: 'auth.ok',
    v: 1,
    deviceId,
    role,
    pairedPeers
  });

  broadcastPresenceToPaired(deviceId, 'online');

  for (const peerId of pairedPeers) {
    const pInfo = devices.get(peerId);
    if (pInfo && pInfo.ws && pInfo.ws.readyState === WebSocket.OPEN) {
      safeSend(ws, {
        class: 'presence',
        device: peerId,
        status: 'online',
        timestamp: Date.now()
      });
    }
  }

  deliverQueue(deviceId, ws);
}

function handleControlMessage(ws, msg) {
  const fromId = ws.deviceId;

  if (msg.t === 'pair.create_ticket') {
    if (ws.role !== 'desktop') {
      return safeSend(ws, { class: 'control', t: 'pair.error', error: 'Only desktop can create pairing tickets' });
    }
    const ticket = crypto.randomBytes(16).toString('hex');
    const expiresAt = Date.now() + 5 * 60 * 1000;
    pairingTickets.set(ticket, { desktopId: fromId, expiresAt, used: false, redeemedPhoneId: null });
    safeSend(ws, { class: 'control', t: 'pair.ticket', rid: msg.rid || '', ticket, desktopId: fromId, expiresAt });
    return;
  }

  if (msg.t === 'pair.hello' || msg.t === 'pair.hello_ack' || msg.t === 'pair.abort') {
    const ticket = typeof msg.ticket === 'string' ? msg.ticket.trim() : '';
    const targetId = typeof msg.to === 'string' ? msg.to.trim() : '';
    let chan = pendingPairChannels.get(ticket);
    if (!chan && msg.t === 'pair.hello' && ws.role === 'phone') {
      const tRec = pairingTickets.get(ticket);
      if (tRec && !tRec.used && Date.now() <= tRec.expiresAt && tRec.desktopId === targetId
        && (!tRec.redeemedPhoneId || tRec.redeemedPhoneId === fromId)) {
        tRec.redeemedPhoneId = fromId;
        chan = {
          desktopId: tRec.desktopId,
          phoneId: fromId,
          desktopBound: false,
          phoneBound: false,
          expiresAt: tRec.expiresAt
        };
        pendingPairChannels.set(ticket, chan);
      }
    }
    if (!chan || Date.now() > chan.expiresAt) {
      return safeSend(ws, { class: 'control', t: 'pair.error', error: 'Pairing channel expired' });
    }
    const validDirection =
      (fromId === chan.phoneId && targetId === chan.desktopId) ||
      (fromId === chan.desktopId && targetId === chan.phoneId);
    if (!validDirection) return;

    if (msg.t === 'pair.abort') {
      const tRec = pairingTickets.get(ticket);
      if (tRec) tRec.used = true;
      pendingPairChannels.delete(ticket);
    }

    const peer = devices.get(targetId);
    if (peer && peer.ws && peer.ws.readyState === WebSocket.OPEN) {
      safeSend(peer.ws, {
        class: 'control',
        t: msg.t,
        ticket,
        from: fromId,
        to: targetId,
        body: msg.body || {}
      });
    }
    return;
  }

  if (msg.t === 'pair.bind') {
    const ticket = typeof msg.ticket === 'string' ? msg.ticket.trim() : '';
    const peerId = typeof msg.peerId === 'string' ? msg.peerId.trim() : '';
    const chan = pendingPairChannels.get(ticket);
    if (!chan || Date.now() > chan.expiresAt) {
      return safeSend(ws, { class: 'control', t: 'pair.error', error: 'Pairing session expired' });
    }
    if (fromId === chan.desktopId && peerId === chan.phoneId) chan.desktopBound = true;
    else if (fromId === chan.phoneId && peerId === chan.desktopId) chan.phoneBound = true;
    else return;

    if (chan.desktopBound && chan.phoneBound) {
      const tRec = pairingTickets.get(ticket);
      if (tRec) tRec.used = true;
      pendingPairChannels.delete(ticket);
      addPairing(chan.desktopId, chan.phoneId);

      const dSock = devices.get(chan.desktopId)?.ws;
      const pSock = devices.get(chan.phoneId)?.ws;
      if (dSock) {
        safeSend(dSock, { class: 'control', t: 'pair.bound', desktopId: chan.desktopId, phoneId: chan.phoneId });
        safeSend(dSock, { class: 'presence', device: chan.phoneId, status: pSock ? 'online' : 'offline', timestamp: Date.now() });
      }
      if (pSock) {
        safeSend(pSock, { class: 'control', t: 'pair.bound', desktopId: chan.desktopId, phoneId: chan.phoneId });
        safeSend(pSock, { class: 'presence', device: chan.desktopId, status: dSock ? 'online' : 'offline', timestamp: Date.now() });
      }
    }
    return;
  }

  if (msg.t === 'pair.trust_operator') {
    // Explicit solo/test operator trust bind: requires operator BRIDGE_AUTH_TOKEN + desktop identity
    if (ws.role !== 'desktop' || !timingSafeMatchToken(msg.enrollToken)) {
      return safeSend(ws, { class: 'control', t: 'pair.error', error: 'Operator token required for manual trust bind' });
    }
    const peerId = typeof msg.peerId === 'string' ? msg.peerId.trim() : '';
    if (!DEVICE_ID_RE.test(peerId) || peerId === fromId) return;
    addPairing(fromId, peerId);
    safeSend(ws, { class: 'control', t: 'pair.bound', desktopId: fromId, phoneId: peerId });
    const pSock = devices.get(peerId)?.ws;
    if (pSock && pSock.readyState === WebSocket.OPEN) {
      safeSend(pSock, { class: 'control', t: 'pair.bound', desktopId: fromId, phoneId: peerId });
      safeSend(pSock, { class: 'presence', device: fromId, status: 'online', timestamp: Date.now() });
      safeSend(ws, { class: 'presence', device: peerId, status: 'online', timestamp: Date.now() });
    }
    return;
  }

  if (msg.t === 'pair.revoke') {
    const peerId = typeof msg.peerId === 'string' ? msg.peerId.trim() : '';
    if (!DEVICE_ID_RE.test(peerId)) return;
    if (!isPaired(fromId, peerId) && fromId !== peerId) return;

    removePairing(fromId, peerId);
    if (msg.revokeDevice && ws.role === 'desktop') {
      const targetReg = registeredDevices.get(peerId);
      if (targetReg && targetReg.role === 'phone') {
        targetReg.revoked = true;
        savePersistentState();
      }
    }
    const peerInfo = devices.get(peerId);
    if (peerInfo && peerInfo.ws && peerInfo.ws.readyState === WebSocket.OPEN) {
      safeSend(peerInfo.ws, { class: 'control', t: 'pair.revoked', by: fromId });
      if (msg.revokeDevice) {
        try { peerInfo.ws.close(4003, 'Pairing revoked by owner'); } catch { }
      }
    }
    safeSend(ws, { class: 'control', t: 'pair.revoked', peerId });
    return;
  }

  if (msg.t === 'pair.sync_trusted') {
    // Rehydrates paired phones after Render Free ephemeral restart (desktop operator auth required)
    if (ws.role !== 'desktop' || !timingSafeMatchToken(msg.enrollToken)) {
      return;
    }
    const list = Array.isArray(msg.peers) ? msg.peers.slice(0, 10) : [];
    let restored = 0;
    for (const p of list) {
      const peerId = typeof p?.phoneId === 'string' ? p.phoneId.trim() : '';
      const pubPem = typeof p?.phoneAuthPubPem === 'string' ? p.phoneAuthPubPem : '';
      if (!DEVICE_ID_RE.test(peerId) || peerId === fromId || !pubPem.includes('BEGIN PUBLIC KEY')) continue;
      const existing = registeredDevices.get(peerId);
      if (existing) {
        if (existing.revoked || existing.pubPem !== pubPem || existing.role !== 'phone') continue;
      } else {
        registeredDevices.set(peerId, { role: 'phone', alg: 'ecdsa-p256', pubPem, revoked: false, enrolledAt: Date.now() });
      }
      addPairing(fromId, peerId);
      const pSock = devices.get(peerId)?.ws;
      if (pSock && pSock.readyState === WebSocket.OPEN) {
        safeSend(ws, { class: 'presence', device: peerId, status: 'online', timestamp: Date.now() });
        safeSend(pSock, { class: 'presence', device: fromId, status: 'online', timestamp: Date.now() });
      }
      restored++;
    }
    if (restored > 0) savePersistentState();
    return;
  }

  if (msg.t === 'push.register') {
    if (ws.role !== 'phone') return;
    const fcmToken = typeof msg.fcmToken === 'string' ? msg.fcmToken.trim() : '';
    if (!fcmToken || fcmToken.length > 512) {
      pushTokens.delete(fromId);
    } else {
      pushTokens.set(fromId, { fcmToken, updatedAt: Date.now() });
    }
    savePersistentState();
    safeSend(ws, { class: 'control', t: 'push.registered', registered: Boolean(fcmToken) });
  }
}

function maybeDispatchFcmWake(targetId, msgId, ttlS) {
  const rec = pushTokens.get(targetId);
  if (!rec || !rec.fcmToken) return false;
  const wakePayload = { k: 'wake', mid: String(msgId || ''), ttl_s: Math.max(5, Math.min(Number(ttlS) || 120, 300)) };

  // Never include plaintext commands or identities in wake pushes (PROTOCOL_SPEC §9)
  if (FCM_WEBHOOK_URL) {
    try {
      const u = new URL(FCM_WEBHOOK_URL);
      const client = u.protocol === 'http:' ? http : https;
      const bodyStr = JSON.stringify({ token: rec.fcmToken, data: wakePayload });
      const req = client.request(u, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(bodyStr) },
        timeout: 4000
      }, (res) => res.resume());
      req.on('error', () => { });
      req.write(bodyStr);
      req.end();
      return true;
    } catch { }
  } else if (FCM_LEGACY_KEY) {
    try {
      const bodyStr = JSON.stringify({ to: rec.fcmToken, priority: 'high', time_to_live: wakePayload.ttl_s, data: wakePayload });
      const req = https.request('https://fcm.googleapis.com/fcm/send', {
        method: 'POST',
        headers: {
          'Authorization': `key=${FCM_LEGACY_KEY}`,
          'Content-Type': 'application/json',
          'Content-Length': Buffer.byteLength(bodyStr)
        },
        timeout: 4000
      }, (res) => res.resume());
      req.on('error', () => { });
      req.write(bodyStr);
      req.end();
      return true;
    } catch { }
  }
  return false;
}

function safeSend(ws, payloadObj) {
  if (!ws || ws.readyState !== WebSocket.OPEN) return false;
  try {
    ws.send(JSON.stringify(payloadObj));
    return true;
  } catch {
    return false;
  }
}

function handleBinaryStreamFrame(fromDeviceId, buffer) {
  try {
    if (!Buffer.isBuffer(buffer) || buffer.length < 10 || buffer.length > MAX_STREAM_FRAME_BYTES) return;
    if (buffer[0] !== 0x42 || buffer[1] !== 0x52 || buffer[2] !== 0x4d || buffer[3] !== 0x53) return;
    const metaLen = buffer.readUInt16BE(6);
    if (metaLen > 1024 || 8 + metaLen >= buffer.length) return;
    const meta = JSON.parse(buffer.subarray(8, 8 + metaLen).toString('utf8'));
    const targetId = typeof meta.to === 'string' ? meta.to.trim() : '';
    if (!DEVICE_ID_RE.test(targetId) || targetId === fromDeviceId) return;

    // Enforce pairing table strictly for live media streams
    if (!isPaired(fromDeviceId, targetId)) return;

    const recipient = devices.get(targetId);
    if (!recipient || !recipient.ws || recipient.ws.readyState !== WebSocket.OPEN) return;
    if (recipient.ws.bufferedAmount > 512 * 1024) return;

    const cleanMetaBuf = Buffer.from(JSON.stringify({
      from: fromDeviceId,
      to: targetId,
      seq: Number(meta.seq) || 0
    }), 'utf8');
    const hdr = Buffer.allocUnsafe(8);
    buffer.copy(hdr, 0, 0, 6);
    hdr.writeUInt16BE(cleanMetaBuf.length, 6);
    recipient.ws.send(Buffer.concat([hdr, cleanMetaBuf, buffer.subarray(8 + metaLen)]), { binary: true });
  } catch { }
}

function validateEnvelope(env) {
  if (!env || typeof env !== 'object' || Array.isArray(env)) return false;
  if (env.v !== 1 && env.v !== 2) return false;
  if (typeof env.msg_id !== 'string' || env.msg_id.length === 0 || env.msg_id.length > 128) return false;
  if (typeof env.to !== 'string' || !DEVICE_ID_RE.test(env.to)) return false;
  if (env.v === 2) {
    // End-to-End Encrypted envelope: Relay must NEVER require or inspect plaintext payload
    if (!env.enc || typeof env.enc !== 'object') return false;
    if (env.enc.alg !== 'xchacha20-poly1305') return false;
    if (typeof env.enc.n !== 'string' || env.enc.n.length === 0 || env.enc.n.length > 64) return false;
    if (typeof env.enc.ct !== 'string' || env.enc.ct.length === 0) return false;
    return true;
  }
  if (!env.payload || typeof env.payload !== 'object' || typeof env.payload.t !== 'string') return false;
  if (env.payload.t.length === 0 || env.payload.t.length > 64) return false;
  return true;
}

function handleEnvelope(fromDeviceId, envelope, senderWs) {
  if (!validateEnvelope(envelope)) {
    safeSend(senderWs, { class: 'ack', delivered: false, error: 'Invalid envelope schema' });
    return;
  }

  const targetId = envelope.to.trim();
  if (targetId === fromDeviceId) return;

  // Enforce Relay pairing table: block routing between unpaired devices!
  if (!isPaired(fromDeviceId, targetId)) {
    safeSend(senderWs, {
      class: 'ack',
      msg_id: envelope.msg_id,
      delivered: false,
      queued: false,
      error: 'Devices are not paired'
    });
    return;
  }

  envelope.from = fromDeviceId;

  const recipient = devices.get(targetId);
  if (recipient && recipient.ws && recipient.ws.readyState === WebSocket.OPEN) {
    if (safeSend(recipient.ws, envelope)) {
      safeSend(senderWs, { class: 'ack', msg_id: envelope.msg_id, delivered: true });
      return;
    }
  }

  const payloadType = envelope.payload ? envelope.payload.t : '';
  if (envelope.no_queue === true || (payloadType && NON_QUEUEABLE_TYPES.has(payloadType))) {
    safeSend(senderWs, {
      class: 'ack',
      msg_id: envelope.msg_id,
      delivered: false,
      queued: false,
      error: 'Target device offline'
    });
    return;
  }

  if (envelope.push === true) {
    maybeDispatchFcmWake(targetId, envelope.msg_id, envelope.ttl_s);
  }

  const now = Date.now();
  const serialized = JSON.stringify(envelope);
  const sizeBytes = Buffer.byteLength(serialized, 'utf8');
  if (sizeBytes > MAX_QUEUE_BYTES_PER_DEVICE) {
    safeSend(senderWs, { class: 'ack', msg_id: envelope.msg_id, delivered: false, queued: false, error: 'Message too large' });
    return;
  }

  let qRec = messageQueues.get(targetId);
  if (!qRec) {
    qRec = { bytes: 0, items: [] };
    messageQueues.set(targetId, qRec);
  }
  qRec.items = qRec.items.filter(item => item.expiresAt > now);
  qRec.bytes = qRec.items.reduce((acc, item) => acc + item.sizeBytes, 0);

  while (qRec.items.length >= MAX_QUEUE_DEPTH || (qRec.bytes + sizeBytes) > MAX_QUEUE_BYTES_PER_DEVICE) {
    const evicted = qRec.items.shift();
    if (!evicted) break;
    qRec.bytes = Math.max(0, qRec.bytes - evicted.sizeBytes);
  }

  const ttlSec = Math.max(5, Math.min(Number(envelope.ttl_s) || 120, 300));
  qRec.items.push({ msg_id: envelope.msg_id, envelope, sizeBytes, expiresAt: now + ttlSec * 1000 });
  qRec.bytes += sizeBytes;

  safeSend(senderWs, { class: 'ack', msg_id: envelope.msg_id, delivered: false, queued: true });
}

function deliverQueue(deviceId, ws) {
  const qRec = messageQueues.get(deviceId);
  if (!qRec || qRec.items.length === 0) return;

  const now = Date.now();
  const remaining = [];
  let remainingBytes = 0;

  for (let i = 0; i < qRec.items.length; i++) {
    const item = qRec.items[i];
    if (item.expiresAt <= now) continue;
    if (ws.readyState === WebSocket.OPEN && safeSend(ws, item.envelope)) {
      continue;
    }
    remaining.push(item);
    remainingBytes += item.sizeBytes;
  }
  if (remaining.length === 0) messageQueues.delete(deviceId);
  else messageQueues.set(deviceId, { items: remaining, bytes: remainingBytes });
}

function broadcastPresenceToPaired(deviceId, status) {
  for (const peerId of getPairedList(deviceId)) {
    const info = devices.get(peerId);
    if (info && info.ws && info.ws.readyState === WebSocket.OPEN) {
      safeSend(info.ws, {
        class: 'presence',
        device: deviceId,
        status,
        timestamp: Date.now()
      });
    }
  }
}

setInterval(() => {
  const now = Date.now();

  wss.clients.forEach((ws) => {
    if (ws.isAlive === false) return ws.terminate();
    ws.isAlive = false;
    try { ws.ping(); } catch { }
  });

  pairingTickets.forEach((rec, key) => {
    if (rec.expiresAt <= now || rec.used) pairingTickets.delete(key);
  });
  pendingPairChannels.forEach((chan, key) => {
    if (chan.expiresAt <= now) pendingPairChannels.delete(key);
  });
  ipAuthFailures.forEach((rec, ip) => {
    if (rec.resetAt <= now) ipAuthFailures.delete(ip);
  });
  messageQueues.forEach((qRec, devId) => {
    const fresh = qRec.items.filter(item => item.expiresAt > now);
    if (fresh.length === 0) messageQueues.delete(devId);
    else if (fresh.length !== qRec.items.length) {
      messageQueues.set(devId, { items: fresh, bytes: fresh.reduce((acc, item) => acc + item.sizeBytes, 0) });
    }
  });
}, 25000);

server.listen(PORT, '0.0.0.0', () => {
  console.log(`===============================================`);
  console.log(` Bridge Cloud Relay (Phase 1) listening on ${PORT} `);
  console.log(` Auth: Challenge-Response + Pairing Enforcement   `);
  console.log(`===============================================`);
});
