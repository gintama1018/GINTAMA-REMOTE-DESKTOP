/**
 * Bridge Remote - Phase 0 Security & Core Acceptance Tests (Updated for Phase 1 Relay Auth & Pairing)
 * Covers Audit Sections 12 (#1, #2, #3, #6, #7, #9) & Security Regression Invariants.
 */

const assert = require('assert');
const http = require('http');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const { spawn } = require('child_process');
const WebSocket = require('../relay/node_modules/ws');
const cryptoCore = require('../desktop/crypto_core');

const RELAY_TOKEN = 'test_secret_' + crypto.randomBytes(24).toString('hex');
const RELAY_PORT = 18775;
const IPC_PORT = 48585;
const TMP_STATE_DIR = path.join(__dirname, '_tmp_phase0_state');

function sleep(ms) {
  return new Promise(r => setTimeout(r, ms));
}

function httpReq(port, reqPath, method, headers = {}, bodyStr = null) {
  return new Promise((resolve, reject) => {
    const req = http.request({
      hostname: '127.0.0.1',
      port,
      path: reqPath,
      method,
      headers: {
        ...headers,
        ...(bodyStr != null ? { 'Content-Length': Buffer.byteLength(bodyStr) } : {})
      },
      timeout: 5000
    }, (res) => {
      let data = '';
      res.on('data', c => { data += c; });
      res.on('end', () => resolve({ status: res.statusCode, headers: res.headers, body: data }));
    });
    req.on('error', reject);
    if (bodyStr != null) req.write(bodyStr);
    req.end();
  });
}

function genEcdsaPair() {
  return crypto.generateKeyPairSync('ec', {
    namedCurve: 'prime256v1',
    publicKeyEncoding: { type: 'spki', format: 'pem' },
    privateKeyEncoding: { type: 'pkcs8', format: 'pem' }
  });
}

function signAuthChallenge(privPem, nonce, deviceId, role) {
  const msg = `BR1_AUTH|${nonce}|${deviceId}|${role}|1`;
  return crypto.sign('sha256', Buffer.from(msg, 'utf8'), crypto.createPrivateKey(privPem)).toString('base64');
}

function signDecisionAllow(privPem, rid, digest, expMs, phoneId) {
  const msg = `BR1_DEC|${rid}|${digest}|allow|${expMs}|${phoneId}`;
  return crypto.sign('sha256', Buffer.from(msg, 'utf8'), crypto.createPrivateKey(privPem)).toString('base64');
}

function connectAuthedWs(url, deviceId, role, keys, extraAuth = {}) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(url);
    const messages = [];
    const timer = setTimeout(() => reject(new Error('Auth timeout for ' + deviceId)), 5000);

    ws.on('message', (raw) => {
      let msg;
      try { msg = JSON.parse(raw.toString('utf8')); } catch { return; }
      messages.push(msg);

      if (msg.class === 'control' && msg.t === 'auth.challenge') {
        const sig = signAuthChallenge(keys.privateKey, msg.nonce, deviceId, role);
        ws.send(JSON.stringify({
          class: 'control',
          t: 'auth.response',
          v: 1,
          deviceId,
          role,
          alg: 'ecdsa-p256',
          pubPem: keys.publicKey,
          sig,
          ...extraAuth
        }));
      } else if (msg.class === 'control' && msg.t === 'auth.ok') {
        clearTimeout(timer);
        resolve({ ws, messages });
      }
    });
    ws.on('close', (code, reason) => {
      clearTimeout(timer);
      reject(new Error(`Closed ${code}: ${reason}`));
    });
    ws.on('error', (err) => {
      clearTimeout(timer);
      reject(err);
    });
  });
}

(async () => {
  fs.rmSync(TMP_STATE_DIR, { recursive: true, force: true });
  fs.mkdirSync(TMP_STATE_DIR, { recursive: true });
  const relayStateFile = path.join(TMP_STATE_DIR, 'relay_state.json');

  const relayProc = spawn('node', ['relay/server.js'], {
    env: {
      ...process.env,
      PORT: String(RELAY_PORT),
      BRIDGE_AUTH_TOKEN: RELAY_TOKEN,
      RELAY_STATE_FILE: relayStateFile
    }
  });

  await new Promise((resolve, reject) => {
    const t = setTimeout(() => reject(new Error('Relay boot timeout')), 5000);
    relayProc.stdout.on('data', d => {
      if (d.toString().includes('listening on')) { clearTimeout(t); resolve(); }
    });
    relayProc.stderr.on('data', d => process.stderr.write(d));
  });

  let agentProc = null;

  try {
    console.log('\n[1] Relay must reject unauthenticated & bad-signature WebSockets (C-01)');
    await new Promise((resolve) => {
      const wsBad = new WebSocket(`ws://127.0.0.1:${RELAY_PORT}/v1/connect`);
      wsBad.on('message', (d) => {
        const m = JSON.parse(d.toString());
        if (m.t === 'auth.challenge') {
          const k = genEcdsaPair();
          wsBad.send(JSON.stringify({
            class: 'control', t: 'auth.response', v: 1,
            deviceId: 'untrusted_dev', role: 'phone', alg: 'ecdsa-p256',
            pubPem: k.publicKey, sig: 'invalid_base64_sig'
          }));
        }
      });
      wsBad.on('close', (code) => {
        assert.strictEqual(code, 4003);
        resolve();
      });
    });

    await new Promise((resolve) => {
      const k = genEcdsaPair();
      const wsNoTok = new WebSocket(`ws://127.0.0.1:${RELAY_PORT}/v1/connect`);
      wsNoTok.on('message', (d) => {
        const m = JSON.parse(d.toString());
        if (m.t === 'auth.challenge') {
          wsNoTok.send(JSON.stringify({
            class: 'control', t: 'auth.response', v: 1,
            deviceId: 'rogue_phone', role: 'phone', alg: 'ecdsa-p256',
            pubPem: k.publicKey,
            sig: signAuthChallenge(k.privateKey, m.nonce, 'rogue_phone', 'phone'),
            enrollToken: 'wrong_token_value'
          }));
        }
      });
      wsNoTok.on('close', (code) => {
        assert.strictEqual(code, 4003);
        resolve();
      });
    });
    console.log('    PASSED');

    console.log('[2] Relay HTTP surface must not expose CORS *, HTML XSS, or device presence (M-07)');
    const health = await httpReq(RELAY_PORT, '/healthz', 'GET');
    assert.strictEqual(health.status, 200);
    assert.strictEqual(health.headers['access-control-allow-origin'], undefined);
    assert.deepStrictEqual(JSON.parse(health.body), { status: 'ok' });

    const root = await httpReq(RELAY_PORT, '/', 'GET', { Host: '<script>alert(1)</script>' });
    assert.strictEqual(root.status, 200);
    assert(!root.body.includes('<script>'), 'Must not reflect Host header into output');
    console.log('    PASSED');

    console.log('[3] Relay must overwrite spoofed "from" & reject offline action queueing (C-01, H-05)');
    const keysA = genEcdsaPair();
    const keysB = genEcdsaPair();
    const connA = await connectAuthedWs(`ws://127.0.0.1:${RELAY_PORT}/v1/connect`, 'dev_attacker', 'phone', keysA, { enrollToken: RELAY_TOKEN });
    const connB = await connectAuthedWs(`ws://127.0.0.1:${RELAY_PORT}/v1/connect`, 'dev_target', 'desktop', keysB, { enrollToken: RELAY_TOKEN });

    connB.ws.send(JSON.stringify({
      class: 'control', t: 'pair.trust_operator', peerId: 'dev_attacker', enrollToken: RELAY_TOKEN
    }));
    await sleep(150);

    connA.ws.send(JSON.stringify({
      v: 1, msg_id: 'spoof1', from: 'dev_phone_01', to: 'dev_target', seq: 1, class: 'interactive',
      payload: { t: 'approval.decision', rid: 'r1', body: { decision: 'deny' } }
    }));
    await sleep(200);
    const rxSpoof = connB.messages.find(m => m.msg_id === 'spoof1');
    assert(rxSpoof && rxSpoof.from === 'dev_attacker', 'Relay must stamp verified from ID');

    connA.ws.send(JSON.stringify({
      v: 1, msg_id: 'act_offline', from: 'dev_attacker', to: 'dev_offline_pc', seq: 2, class: 'interactive',
      payload: { t: 'action.request', rid: 'r_off', body: { action: 'lock', args: {} } }
    }));
    await sleep(200);
    const nack = connA.messages.find(m => m.msg_id === 'act_offline');
    assert(nack && nack.delivered === false && (nack.error || nack.reason), 'Offline/unpaired action must be rejected');
    connA.ws.close();
    connB.ws.close();
    console.log('    PASSED');

    console.log('[4] Desktop Agent Local IPC auth, Origin rejection & DNS-rebinding Host block (H-02)');
    const laptopId = 'dev_laptop_sec';
    agentProc = spawn('node', ['desktop/agent.js'], {
      env: {
        ...process.env,
        BRIDGE_STATE_DIR: TMP_STATE_DIR,
        BRIDGE_IPC_PORT: String(IPC_PORT),
        BRIDGE_RELAY_URL: `ws://127.0.0.1:${RELAY_PORT}/v1/connect`,
        BRIDGE_AUTH_TOKEN: RELAY_TOKEN,
        BRIDGE_DEVICE_ID: laptopId
      }
    });
    await new Promise((resolve, reject) => {
      const t = setTimeout(() => reject(new Error('Agent boot timeout')), 6000);
      agentProc.stdout.on('data', d => {
        if (d.toString().includes('Crypto-authenticated')) { clearTimeout(t); resolve(); }
      });
      agentProc.stderr.on('data', d => process.stderr.write(d));
    });

    const ipcTok = fs.readFileSync(path.join(TMP_STATE_DIR, 'ipc.token'), 'utf8').trim();
    assert(ipcTok.length >= 64, 'IPC token must be 256-bit hex');

    const rNoTok = await httpReq(IPC_PORT, '/status', 'GET', { Host: `127.0.0.1:${IPC_PORT}` });
    assert.strictEqual(rNoTok.status, 401);
    assert.strictEqual(rNoTok.headers['access-control-allow-origin'], undefined);

    const rOrigin = await httpReq(IPC_PORT, '/send-file', 'POST', {
      Host: `127.0.0.1:${IPC_PORT}`, Origin: 'https://evil.example', 'X-Bridge-IPC-Token': ipcTok
    }, '{}');
    assert.strictEqual(rOrigin.status, 403);

    const rBadHost = await httpReq(IPC_PORT, '/status', 'GET', {
      Host: 'evil.rebind:48585', 'X-Bridge-IPC-Token': ipcTok
    });
    assert.strictEqual(rBadHost.status, 403);

    const rOk = await httpReq(IPC_PORT, '/status', 'GET', {
      Host: `127.0.0.1:${IPC_PORT}`, 'X-Bridge-IPC-Token': ipcTok
    });
    assert.strictEqual(rOk.status, 200);
    console.log('    PASSED');

    console.log('[5] Desktop Agent capability gates, removed unlock/paste, digest/sig gate & single-use ack');
    // Pair test phone cleanly via QR pairing flow
    const pairStart = JSON.parse((await httpReq(IPC_PORT, '/pair/start', 'POST', {
      Host: `127.0.0.1:${IPC_PORT}`, 'X-Bridge-IPC-Token': ipcTok
    }, '{}')).body);
    assert(pairStart.ok && pairStart.qrUri);
    const parsedQr = new URL(pairStart.qrUri);
    const ticket = parsedQr.searchParams.get('t');

    const phoneId = 'dev_phone_sec_' + crypto.randomBytes(4).toString('hex');
    const phoneAuthKeys = genEcdsaPair();
    const phoneDecisionKeys = genEcdsaPair();
    const phoneConn = await connectAuthedWs(
      `ws://127.0.0.1:${RELAY_PORT}/v1/connect`, phoneId, 'phone', phoneAuthKeys, { pairingTicket: ticket }
    );
    phoneConn.ws.send(JSON.stringify({
      class: 'control',
      t: 'pair.hello',
      ticket,
      to: laptopId,
      body: {
        phoneId,
        deviceName: 'Phase0 Test Handset',
        phoneAuthPubPem: phoneAuthKeys.publicKey,
        phoneDecisionPubPem: phoneDecisionKeys.publicKey
      }
    }));
    await sleep(250);
    await httpReq(IPC_PORT, '/pair/confirm', 'POST', {
      Host: `127.0.0.1:${IPC_PORT}`, 'X-Bridge-IPC-Token': ipcTok
    }, '{}');
    phoneConn.ws.send(JSON.stringify({ class: 'control', t: 'pair.bind', ticket, peerId: laptopId }));
    await sleep(250);

    let seq = 1;
    async function sendActionAndWait(rid, action, args = {}, extraBody = {}) {
      phoneConn.ws.send(JSON.stringify({
        v: 1, msg_id: 'm_' + rid + '_' + Math.random(), from: phoneId, to: laptopId,
        seq: seq++, class: 'interactive', ttl_s: 30,
        payload: { t: 'action.request', rid, body: { action, args, ts: Date.now(), exp: Date.now() + 20000, ...extraBody } }
      }));
      for (let i = 0; i < 120; i++) {
        const hit = phoneConn.messages.find(m => m.payload && m.payload.t === 'action.result' && m.payload.rid === rid);
        if (hit) return hit.payload.body;
        await sleep(50);
      }
      throw new Error('Timed out waiting for action result ' + rid);
    }

    const resUnlock = await sendActionAndWait('u1', 'unlock', { pin: '1234' });
    assert.strictEqual(resUnlock.ok, false);
    assert(resUnlock.error.includes('Unknown or removed'));

    const resPaste = await sendActionAndWait('p1', 'paste_to_pc', { text: 'whoami' });
    assert.strictEqual(resPaste.ok, false);
    assert(resPaste.error.includes('Unknown or removed'));

    const resScreenDisabled = await sendActionAndWait('s1', 'screenshot');
    assert.strictEqual(resScreenDisabled.ok, false);
    assert(resScreenDisabled.error.includes('disabled'));

    const resExpired = await sendActionAndWait('e1', 'system_stats', {}, { exp: Date.now() - 5000 });
    assert.strictEqual(resExpired.ok, false);
    assert(resExpired.error.includes('expired'));

    const resStats = await sendActionAndWait('st1', 'system_stats');
    assert.strictEqual(resStats.ok, true);
    assert.strictEqual(resStats.stats.capabilities.camera, false);

    // Trigger remote approval via /hook -> test wrong-rid & ECDSA signed single-use ack + 128-bit rid
    const hookPromise = httpReq(IPC_PORT, '/hook', 'POST', {
      Host: `127.0.0.1:${IPC_PORT}`,
      'Content-Type': 'application/json',
      'X-Bridge-IPC-Token': ipcTok
    }, JSON.stringify({ toolCall: { name: 'run_command', args: { CommandLine: 'npm test' } }, cwd: process.cwd() }));

    await sleep(300);
    const aprReq = phoneConn.messages.find(m => m.payload && m.payload.t === 'approval.request');
    assert(aprReq && aprReq.payload.rid.length >= 36, 'rid must be 128-bit random (>=36 chars)');

    phoneConn.ws.send(JSON.stringify({
      v: 1, msg_id: 'bad_dec', from: phoneId, to: laptopId, seq: seq++, class: 'interactive',
      payload: { t: 'approval.decision', rid: 'req_wrong', body: { decision: 'allow' } }
    }));
    await sleep(150);
    const ackUnknown = phoneConn.messages.find(m => m.payload && m.payload.t === 'approval.ack' && m.payload.rid === 'req_wrong');
    assert(ackUnknown && ackUnknown.payload.body.state === 'unknown');

    const localDigest = cryptoCore.computeDecisionDigest({
      tool: aprReq.payload.body.tool,
      args: aprReq.payload.body.args,
      cwd: aprReq.payload.body.cwd,
      workspace: aprReq.payload.body.workspace,
      rid: aprReq.payload.rid
    });
    assert.strictEqual(localDigest, aprReq.payload.body.digest);

    const decSig = signDecisionAllow(
      phoneDecisionKeys.privateKey,
      aprReq.payload.rid,
      localDigest,
      aprReq.payload.body.exp,
      phoneId
    );
    phoneConn.ws.send(JSON.stringify({
      v: 1, msg_id: 'good_dec', from: phoneId, to: laptopId, seq: seq++, class: 'interactive',
      payload: {
        t: 'approval.decision',
        rid: aprReq.payload.rid,
        body: { decision: 'allow', digest: localDigest, exp: aprReq.payload.body.exp, sig: decSig }
      }
    }));
    const hookHttpRes = await hookPromise;
    assert.strictEqual(JSON.parse(hookHttpRes.body).decision, 'auto_approve');

    phoneConn.ws.send(JSON.stringify({
      v: 1, msg_id: 'replay_dec', from: phoneId, to: laptopId, seq: seq++, class: 'interactive',
      payload: {
        t: 'approval.decision',
        rid: aprReq.payload.rid,
        body: { decision: 'allow', digest: localDigest, exp: aprReq.payload.body.exp, sig: decSig }
      }
    }));
    await sleep(150);
    const acksForRid = phoneConn.messages.filter(m => m.payload && m.payload.t === 'approval.ack' && m.payload.rid === aprReq.payload.rid);
    assert.strictEqual(acksForRid[0].payload.body.state, 'accepted');
    assert.strictEqual(acksForRid[1].payload.body.state, 'unknown', 'Single-use rid must burn immediately');

    // Allowlist bypass defense: `git diff --output=evil` must NOT auto-approve!
    const gitBypass = httpReq(IPC_PORT, '/hook', 'POST', {
      Host: `127.0.0.1:${IPC_PORT}`,
      'Content-Type': 'application/json',
      'X-Bridge-IPC-Token': ipcTok
    }, JSON.stringify({ toolCall: { name: 'run_command', args: { CommandLine: 'git diff --output=evil.txt' } } }));
    await sleep(250);
    const bypassReq = phoneConn.messages.filter(m => m.payload && m.payload.t === 'approval.request').find(m => m.payload.body.command.includes('--output'));
    assert(bypassReq, 'git diff --output must be routed to phone for review, not auto-approved!');
    phoneConn.ws.send(JSON.stringify({
      v: 1, msg_id: 'deny_bypass', from: phoneId, to: laptopId, seq: seq++, class: 'interactive',
      payload: { t: 'approval.decision', rid: bypassReq.payload.rid, body: { decision: 'deny' } }
    }));
    const gitBypassRes = await gitBypass;
    assert.strictEqual(JSON.parse(gitBypassRes.body).decision, 'deny');

    phoneConn.ws.close();
    console.log('    PASSED');
    console.log('\nALL PHASE 0 SECURITY ACCEPTANCE TESTS PASSED!');
  } finally {
    if (agentProc) agentProc.kill();
    relayProc.kill();
    fs.rmSync(TMP_STATE_DIR, { recursive: true, force: true });
  }
})();
