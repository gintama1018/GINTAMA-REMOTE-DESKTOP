/**
 * Authenticated Local IPC HTTP Server (Phase 0 -> Phase 3 modularized)
 * Binds strictly to 127.0.0.1 with Host, Origin, per-install token, and 1 MB body cap.
 */

const http = require('http');
const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const QRCode = require('qrcode');
const cryptoCore = require('./crypto_core');
const policyEngine = require('./policy_engine');
const auditLog = require('./audit_log');
const systemController = require('./system_controller');
const logger = require('./logger');
const { getUserConfigPath } = require('./ipc_auth');

const MAX_IPC_BODY_BYTES = 1024 * 1024;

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
      const raw = Buffer.concat(chunks).toString('utf8').replace(/^\uFEFF/, '');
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

/**
 * Create the local authenticated IPC HTTP server for hook, pairing, tray, and file drop calls.
 */
function createIpcServer(deps) {
  const {
    port,
    ipcToken,
    config,
    getDesktopKeys,
    pairingsMap,
    getActivePhoneId,
    getFailDeferDecision,
    isRelayReady,
    isPhoneOnline,
    isPaused,
    setPaused,
    getRelayWs,
    getActivePairing,
    setActivePairing,
    getPendingCount,
    handleHookInvocation,
    persistCapabilitiesConfig,
    syncCapabilitiesToPeers,
    sendToPeer,
    timingSafeEqualStr
  } = deps;

  const allowedHosts = new Set([`127.0.0.1:${port}`, `localhost:${port}`]);

  async function startQrPairingSession() {
    const relayWs = getRelayWs();
    if (!isRelayReady() || !relayWs || relayWs.readyState !== 1) {
      throw new Error('Relay is not connected yet');
    }
    const rid = 'tkt_' + crypto.randomBytes(8).toString('hex');
    const ticketRes = await new Promise((resolve, reject) => {
      const timer = setTimeout(() => reject(new Error('Ticket request timed out')), 6000);
      setActivePairing({ status: 'creating_ticket', _ticketResolve: (res) => { clearTimeout(timer); resolve(res); } });
      relayWs.send(JSON.stringify({ class: 'control', t: 'pair.create_ticket', rid }));
    });

    if (!ticketRes || !ticketRes.ticket) {
      throw new Error(ticketRes?.error || 'Failed to obtain pairing ticket');
    }

    const desktopKeys = getDesktopKeys();
    const psk = crypto.randomBytes(16).toString('hex');
    const cleanHttpRelay = config.relayUrl
      .replace(/^wss:\/\//, 'https://')
      .replace(/^ws:\/\//, 'http://')
      .replace(/\/v1\/connect$/, '');
    const qrUri = `bridge://pair?v=1&r=${encodeURIComponent(cleanHttpRelay)}&t=${encodeURIComponent(ticketRes.ticket)}&d=${encodeURIComponent(config.deviceId)}&k=${encodeURIComponent(desktopKeys.fp)}&efp=${encodeURIComponent(desktopKeys.e2eFp || '')}&s=${encodeURIComponent(psk)}&e=${ticketRes.expiresAt}`;
    const qrDataUrl = await QRCode.toDataURL(qrUri, { errorCorrectionLevel: 'M', margin: 2, width: 320 });
    const qrTerminal = await QRCode.toString(qrUri, { type: 'terminal', small: true });

    const sess = {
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
    setActivePairing(sess);
    logger.info('Pair', `Generated QR pairing ticket (${ticketRes.ticket.slice(0, 8)}...), expires in 5m`);
    return sess;
  }

  return http.createServer(async (req, res) => {
    if (req.headers.origin) {
      return sendJson(res, 403, { ok: false, error: 'Cross-origin requests rejected' });
    }
    const hostHdr = (req.headers.host || '').trim().toLowerCase();
    if (!allowedHosts.has(hostHdr)) {
      return sendJson(res, 403, { ok: false, error: 'Invalid Host header' });
    }
    const presentedTok = String(req.headers['x-bridge-ipc-token'] || '');
    if (!timingSafeEqualStr(presentedTok, ipcToken)) {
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
        if (err || !data?.filePath) {
          return sendJson(res, 400, { ok: false, error: err ? 'Invalid JSON' : 'Missing filePath' });
        }
        if (!config.capabilities.files || isPaused()) {
          return sendJson(res, 403, { ok: false, error: 'File transfer capability is disabled on desktop host' });
        }
        try {
          const targetFile = path.resolve(String(data.filePath));
          if (!fs.existsSync(targetFile)) {
            return sendJson(res, 404, { ok: false, error: 'File does not exist' });
          }
          const stat = fs.statSync(targetFile);
          if (stat.size > 15 * 1024 * 1024) {
            return sendJson(res, 400, { ok: false, error: 'File exceeds 15 MB limit' });
          }
          const targetPhone = getActivePhoneId();
          if (!isRelayReady() || !targetPhone || !pairingsMap[targetPhone] || !isPhoneOnline()) {
            return sendJson(res, 503, { ok: false, error: 'Paired phone is currently offline' });
          }
          const fileName = path.basename(targetFile);
          const fileBytes = fs.readFileSync(targetFile);
          const fileBase64 = fileBytes.toString('base64');
          const sent = sendToPeer(targetPhone, {
            t: 'file.receive',
            rid: 'fdrop_' + Date.now(),
            body: { fileName, fileSize: stat.size, fileBase64 }
          }, { cls: 'bulk', ttlS: 120 });

          if (!sent) return sendJson(res, 502, { ok: false, error: 'Relay socket error' });
          logger.info('FileTransfer', `Pushed file (${(stat.size / 1024).toFixed(1)} KB) to ${targetPhone}`);
          sendJson(res, 200, {
            ok: true,
            deviceName: pairingsMap[targetPhone]?.deviceName || 'Paired Phone',
            message: `Transferred ${fileName} to paired phone`
          });
        } catch (e) {
          sendJson(res, 500, { ok: false, error: e.message });
        }
      });
      return;
    }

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
      const activePairing = getActivePairing();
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
      const activePairing = getActivePairing();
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
      config.peerPhoneId = phoneId;
      try {
        const cfgPath = getUserConfigPath();
        if (fs.existsSync(cfgPath)) {
          const cur = JSON.parse(fs.readFileSync(cfgPath, 'utf8'));
          cur.peerPhoneId = phoneId;
          fs.writeFileSync(cfgPath, JSON.stringify(cur, null, 2), { mode: 0o600 });
        }
      } catch {}

      activePairing.status = 'confirming_relay';
      activePairing.psk = null;
      activePairing.kD2pB64 = null;
      activePairing.kP2dB64 = null;

      const relayWs = getRelayWs();
      if (relayWs && relayWs.readyState === 1) {
        relayWs.send(JSON.stringify({ class: 'control', t: 'pair.bind', ticket, peerId: phoneId }));
      }
      logger.info('Pair', `Confirmed pairing with ${phoneId} (${phoneName})`);
      sendJson(res, 200, { ok: true, status: 'confirming_relay', phoneId });
      return;
    }

    if (req.method === 'POST' && req.url === '/pair/abort') {
      const activePairing = getActivePairing();
      const relayWs = getRelayWs();
      if (activePairing && activePairing.ticket && relayWs && relayWs.readyState === 1) {
        relayWs.send(JSON.stringify({ class: 'control', t: 'pair.abort', ticket: activePairing.ticket, to: activePairing.phoneId || '' }));
      }
      setActivePairing(null);
      sendJson(res, 200, { ok: true });
      return;
    }

    if (req.method === 'POST' && req.url === '/pair/revoke') {
      readJsonBodyWithLimit(req, res, (err, body) => {
        const targetId = (body && body.phoneId) || getActivePhoneId();
        if (!targetId) return sendJson(res, 400, { ok: false, error: 'No paired device specified' });
        delete pairingsMap[targetId];
        cryptoCore.savePairings(pairingsMap);
        const relayWs = getRelayWs();
        if (relayWs && relayWs.readyState === 1) {
          relayWs.send(JSON.stringify({ class: 'control', t: 'pair.revoke', peerId: targetId, revokeDevice: true }));
        }
        if (config.peerPhoneId === targetId) config.peerPhoneId = '';
        logger.warn('Pair', `Revoked pairing for ${targetId}`);
        sendJson(res, 200, { ok: true, revoked: targetId });
      });
      return;
    }

    if (req.method === 'POST' && req.url === '/pause') {
      setPaused(true);
      systemController.stopAllStreams();
      logger.warn('Supervisor', 'Remote capabilities PAUSED by desktop user');
      sendJson(res, 200, { ok: true, paused: true });
      return;
    }

    if (req.method === 'POST' && req.url === '/resume') {
      setPaused(false);
      logger.info('Supervisor', 'Remote capabilities RESUMED');
      sendJson(res, 200, { ok: true, paused: false });
      return;
    }

    if (req.method === 'POST' && req.url === '/panic') {
      setPaused(true);
      systemController.stopAllStreams();
      systemController.stopSentryGuard();
      const clearedGrants = policyEngine.clearAllGrants();
      const relayWs = getRelayWs();
      for (const pid of Object.keys(pairingsMap)) {
        if (relayWs && relayWs.readyState === 1) {
          relayWs.send(JSON.stringify({ class: 'control', t: 'pair.revoke', peerId: pid, revokeDevice: true }));
        }
        delete pairingsMap[pid];
      }
      cryptoCore.savePairings(pairingsMap);
      systemController.lockScreen().catch(() => {});
      auditLog.appendAuditEvent({ type: 'security', actor: 'desktop', summary: `PANIC (cleared ${clearedGrants} grants, revoked all pairings)`, outcome: 'panic' });
      logger.warn('Security', 'PANIC invoked: all pairings revoked, temporary grants cleared, and workstation locked');
      sendJson(res, 200, { ok: true, message: 'All pairings revoked, grants cleared, and PC locked' });
      return;
    }

    if (req.method === 'POST' && req.url === '/capabilities') {
      readJsonBodyWithLimit(req, res, (err, body) => {
        if (err || !body || typeof body.capabilities !== 'object') {
          return sendJson(res, 400, { ok: false, error: 'Missing capabilities map' });
        }
        const updated = persistCapabilitiesConfig(body.capabilities);
        if (!updated.stream_screen && !updated.camera) systemController.stopAllStreams();
        if (!updated.camera) systemController.stopSentryGuard();
        auditLog.appendAuditEvent({ type: 'policy', actor: 'desktop', summary: 'Desktop capability policy updated', outcome: 'capabilities_updated' });
        syncCapabilitiesToPeers();
        logger.info('Policy', 'Updated capabilities via Tray/IPC');
        sendJson(res, 200, { ok: true, capabilities: updated });
      });
      return;
    }

    if (req.method === 'GET' && req.url === '/policy') {
      return sendJson(res, 200, { ok: true, policy: policyEngine.loadPolicyState(), capabilities: config.capabilities });
    }

    if (req.method === 'POST' && req.url === '/policy/revoke-grants') {
      const cleared = policyEngine.clearAllGrants();
      auditLog.appendAuditEvent({ type: 'policy', actor: 'desktop', summary: `Cleared ${cleared} temporary grants`, outcome: 'grants_cleared' });
      return sendJson(res, 200, { ok: true, cleared });
    }

    if (req.method === 'GET' && req.url === '/audit') {
      return sendJson(res, 200, { ok: true, ...auditLog.queryAuditEntries({ limit: 80 }) });
    }

    if (req.method === 'GET' && req.url === '/status') {
      const desktopKeys = getDesktopKeys();
      return sendJson(res, 200, {
        ok: true,
        deviceId: config.deviceId,
        keyFingerprint: desktopKeys ? desktopKeys.fp : '',
        e2eFingerprint: desktopKeys ? desktopKeys.e2eFp : '',
        relayConnected: isRelayReady(),
        phoneConnected: isPhoneOnline(),
        paused: isPaused(),
        deliveryGraceMs: config.deliveryGraceMs,
        peerPhoneId: getActivePhoneId(),
        pairedPhones: Object.values(pairingsMap).map(p => ({
          phoneId: p.phoneId,
          deviceName: p.deviceName,
          e2eEnabled: Boolean(p.kD2pB64 && p.kP2dB64),
          pairedAt: p.pairedAt
        })),
        pendingCount: getPendingCount(),
        capabilities: config.capabilities
      });
    }

    sendJson(res, 404, { ok: false, error: 'Not found' });
  });
}

module.exports = { createIpcServer };
