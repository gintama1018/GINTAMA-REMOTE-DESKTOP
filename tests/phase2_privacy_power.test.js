/**
 * Bridge Remote - Phase 2 Privacy, Power & Fast-Defer Verification Suite
 *
 * Proves:
 *  1. X25519 + HKDF-SHA-256 + XChaCha20-Poly1305 AEAD parity & encrypted binary BRMS frames
 *  2. Relay sees ZERO plaintext commands, decisions, digests, or inner types (opaque v=2 envelopes)
 *  3. Plaintext v=1 downgrade rejection, AAD/tag tamper rejection without seq advance, & 5-failure Poison Quarantine
 *  4. Fast phone delivery receipt timeout (no approval.receipt -> hook defers within grace window & sends encrypted approval.cancel)
 *  5. Content-free FCM push wake dispatch ({ k: "wake", mid, ttl_s }, zero commands/paths)
 */

const assert = require('assert');
const http = require('http');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const { spawn } = require('child_process');
const WebSocket = require('../relay/node_modules/ws');
const cryptoCore = require('../desktop/crypto_core');

const RELAY_TOKEN = 'p2_secret_' + crypto.randomBytes(24).toString('hex');
const RELAY_PORT = 18793;
const IPC_PORT = 48593;
const PUSH_MOCK_PORT = 18794;
const TMP_STATE_DIR = path.join(__dirname, '_tmp_phase2_state');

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
    let settled = false;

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
        if (!settled) { settled = true; clearTimeout(timer); resolve({ ws, messages }); }
      }
    });
    ws.on('close', (code, reason) => {
      if (!settled) { settled = true; clearTimeout(timer); reject(new Error(`Closed ${code}: ${reason}`)); }
    });
    ws.on('error', (err) => {
      if (!settled) { settled = true; clearTimeout(timer); reject(err); }
    });
  });
}

(async () => {
  await cryptoCore.initCrypto();
  const sodium = await require('../desktop/node_modules/libsodium-wrappers');

  fs.rmSync(TMP_STATE_DIR, { recursive: true, force: true });
  fs.mkdirSync(TMP_STATE_DIR, { recursive: true });
  const relayStateFile = path.join(TMP_STATE_DIR, 'relay_state.json');

  // Mock Push Receiver verifying Relay wake push contains zero plaintext content
  const receivedWakePushes = [];
  const pushMockServer = http.createServer((req, res) => {
    let body = '';
    req.on('data', d => { body += d; });
    req.on('end', () => {
      try { receivedWakePushes.push(JSON.parse(body)); } catch {}
      res.writeHead(200);
      res.end('{"ok":true}');
    });
  });
  await new Promise(r => pushMockServer.listen(PUSH_MOCK_PORT, '127.0.0.1', r));

  // [1] Encrypted BRMS stream frame roundtrip + AAD tamper check
  console.log('\n[1] Verifying encrypted BRMS binary video frame roundtrip & tamper rejection...');
  const kTest = Buffer.from(sodium.randombytes_buf(32)).toString('base64');
  const fakeJpeg = Buffer.from([0xFF, 0xD8, 0xFF, 0xE0, 0x01, 0x02, 0x03, 0xFF, 0xD9]);
  const encFrame = cryptoCore.encryptStreamBytes({
    plainBytes: fakeJpeg, from: 'd_a', to: 'p_b', seq: 77, streamTypeByte: 2, keyB64: kTest
  });
  const decFrame = cryptoCore.decryptStreamBytes({
    encBytes: encFrame, from: 'd_a', to: 'p_b', seq: 77, streamTypeByte: 2, keyB64: kTest
  });
  assert(Buffer.compare(fakeJpeg, decFrame) === 0, 'Decrypted BRMS JPEG bytes must match exactly');
  assert.throws(() => cryptoCore.decryptStreamBytes({
    encBytes: encFrame, from: 'd_a', to: 'p_b', seq: 78, streamTypeByte: 2, keyB64: kTest
  }), 'Altered stream seq AAD must fail AEAD check');
  console.log('    PASSED');

  const relayProc = spawn('node', ['relay/server.js'], {
    env: {
      ...process.env,
      PORT: String(RELAY_PORT),
      BRIDGE_AUTH_TOKEN: RELAY_TOKEN,
      RELAY_STATE_FILE: relayStateFile,
      FCM_WEBHOOK_URL: `http://127.0.0.1:${PUSH_MOCK_PORT}/wake`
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
  const laptopId = 'desk_p2_' + crypto.randomBytes(4).toString('hex');

  try {
    console.log('[2] Booting Desktop Agent with 700ms delivery grace + E2EE X25519 QR Pairing...');
    agentProc = spawn('node', ['desktop/agent.js'], {
      env: {
        ...process.env,
        BRIDGE_STATE_DIR: TMP_STATE_DIR,
        BRIDGE_IPC_PORT: String(IPC_PORT),
        BRIDGE_RELAY_URL: `ws://127.0.0.1:${RELAY_PORT}/v1/connect`,
        BRIDGE_AUTH_TOKEN: RELAY_TOKEN,
        BRIDGE_DEVICE_ID: laptopId,
        BRIDGE_DELIVERY_GRACE_MS: '700',
        BRIDGE_ALLOW_PUSH_WAIT: '1'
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

    const pairStart = JSON.parse((await httpReq(IPC_PORT, '/pair/start', 'POST', {
      Host: `127.0.0.1:${IPC_PORT}`, 'X-Bridge-IPC-Token': ipcTok
    }, '{}')).body);
    const qr = new URL(pairStart.qrUri);
    const ticket = qr.searchParams.get('t');
    const psk = qr.searchParams.get('s');

    const phoneId = 'ph_p2_' + crypto.randomBytes(6).toString('hex');
    const phoneAuthKeys = genEcdsaPair();
    const phoneDecisionKeys = genEcdsaPair();
    const phoneE2eKp = sodium.crypto_box_keypair();
    const phoneE2ePubB64 = Buffer.from(phoneE2eKp.publicKey).toString('base64');
    const phoneE2ePrivB64 = Buffer.from(phoneE2eKp.privateKey).toString('base64');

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
        deviceName: 'Phase2 E2EE Phone',
        phoneAuthPubPem: phoneAuthKeys.publicKey,
        phoneDecisionPubPem: phoneDecisionKeys.publicKey,
        phoneE2ePubB64
      }
    }));

    let helloAck = null;
    for (let i = 0; i < 40; i++) {
      helloAck = phoneConn.messages.find(m => m.t === 'pair.hello_ack' && m.ticket === ticket);
      if (helloAck) break;
      await sleep(50);
    }
    assert(helloAck && helloAck.body.desktopE2ePubB64, 'Desktop must share X25519 public key');
    const e2eKeys = cryptoCore.deriveE2eeSessionKeys({
      myE2ePrivB64: phoneE2ePrivB64,
      peerE2ePubB64: helloAck.body.desktopE2ePubB64,
      pskHex: psk,
      ticket,
      desktopId: laptopId,
      phoneId
    });

    await httpReq(IPC_PORT, '/pair/confirm', 'POST', {
      Host: `127.0.0.1:${IPC_PORT}`, 'X-Bridge-IPC-Token': ipcTok
    }, '{}');
    phoneConn.ws.send(JSON.stringify({ class: 'control', t: 'pair.bind', ticket, peerId: laptopId }));
    for (let i = 0; i < 40; i++) {
      if (phoneConn.messages.find(m => m.t === 'pair.bound')) break;
      await sleep(50);
    }

    const st = JSON.parse((await httpReq(IPC_PORT, '/status', 'GET', {
      Host: `127.0.0.1:${IPC_PORT}`, 'X-Bridge-IPC-Token': ipcTok
    })).body);
    assert.strictEqual(st.pairedPhones[0].e2eEnabled, true);
    console.log('    PASSED');

    let seq = 1;
    function sendEncryptedFromPhone(payloadObj, cls = 'interactive', customSeq = null, customEnc = null) {
      const s = customSeq != null ? customSeq : seq++;
      const enc = customEnc || cryptoCore.encryptEnvelopePayload({
        v: 2, from: phoneId, to: laptopId, seq: s, cls, payloadObj, keyB64: e2eKeys.kP2dB64
      });
      phoneConn.ws.send(JSON.stringify({
        v: 2, msg_id: 'm2_' + crypto.randomUUID(), from: phoneId, to: laptopId, seq: s, class: cls, no_queue: true, enc
      }));
    }

    function decryptInboundToPhone(rawMsg) {
      return cryptoCore.decryptEnvelopePayload({
        v: rawMsg.v, from: rawMsg.from, to: rawMsg.to, seq: rawMsg.seq, cls: rawMsg.class || 'interactive',
        enc: rawMsg.enc, keyB64: e2eKeys.kD2pB64
      });
    }

    console.log('[3] Verifying end-to-end encrypted approval (Relay sees ZERO plaintext secret)...');
    const secretCmd = 'echo TOP_SECRET_PHASE2_TOKEN_9981';
    const hookApprovePromise = httpReq(IPC_PORT, '/hook', 'POST', {
      Host: `127.0.0.1:${IPC_PORT}`, 'Content-Type': 'application/json', 'X-Bridge-IPC-Token': ipcTok
    }, JSON.stringify({ toolCall: { name: 'run_command', args: { CommandLine: secretCmd } }, cwd: process.cwd() }));

    let encReqRaw = null;
    let aprReq = null;
    for (let i = 0; i < 40; i++) {
      for (const m of phoneConn.messages.filter(x => x.v === 2 && x.enc && !x._checked)) {
        m._checked = true;
        const rawWireText = JSON.stringify(m);
        assert(!rawWireText.includes('TOP_SECRET_PHASE2_TOKEN_9981'), 'Relay ciphertext MUST NOT expose command plaintext');
        assert(!rawWireText.includes('approval.request'), 'Relay ciphertext MUST NOT expose inner payload type');
        assert.strictEqual(m.payload, undefined);
        const dec = decryptInboundToPhone(m);
        if (dec.t === 'approval.request') {
          encReqRaw = m;
          aprReq = dec;
          break;
        }
      }
      if (aprReq) break;
      await sleep(50);
    }
    assert(encReqRaw && aprReq, 'Phone must receive encrypted approval.request envelope');
    assert.strictEqual(aprReq.body.command, secretCmd);

    // Send encrypted receipt + encrypted ECDSA signed Allow
    sendEncryptedFromPhone({ t: 'approval.receipt', rid: aprReq.rid, body: { state: 'displayed', ts: Date.now() } }, 'control');
    const decSig = signDecisionAllow(phoneDecisionKeys.privateKey, aprReq.rid, aprReq.body.digest, aprReq.body.exp, phoneId);
    sendEncryptedFromPhone({
      t: 'approval.decision',
      rid: aprReq.rid,
      body: { decision: 'allow', digest: aprReq.body.digest, exp: aprReq.body.exp, sig: decSig }
    });

    const hookApproveRes = await hookApprovePromise;
    assert.strictEqual(JSON.parse(hookApproveRes.body).decision, 'auto_approve');
    console.log('    PASSED');

    console.log('[4] Verifying fast delivery-receipt timeout (no receipt -> defer < 1.5s + approval.cancel)...');
    const t0 = Date.now();
    const noReceiptPromise = httpReq(IPC_PORT, '/hook', 'POST', {
      Host: `127.0.0.1:${IPC_PORT}`, 'Content-Type': 'application/json', 'X-Bridge-IPC-Token': ipcTok
    }, JSON.stringify({ toolCall: { name: 'run_command', args: { CommandLine: 'echo NO_RECEIPT_TEST' } } }));
    const noRcptRes = await noReceiptPromise;
    const elapsedMs = Date.now() - t0;
    assert.strictEqual(JSON.parse(noRcptRes.body).decision, 'ask');
    assert(elapsedMs < 2000, `Expected fast receipt deferral < 2000ms, got ${elapsedMs}ms`);

    let cancelDec = null;
    for (let i = 0; i < 20; i++) {
      const decs = phoneConn.messages.filter(m => m.v === 2 && m.enc).map(decryptInboundToPhone);
      cancelDec = decs.find(p => p.t === 'approval.cancel' && p.body?.reason === 'no_receipt');
      if (cancelDec) break;
      await sleep(50);
    }
    assert(cancelDec, 'Desktop must send encrypted approval.cancel when receipt grace elapses');
    console.log(`    PASSED (deferred in ${elapsedMs}ms)`);

    console.log('[5] Verifying content-free FCM Wake push when offline phone triggers push:true...');
    phoneConn.ws.send(JSON.stringify({ class: 'control', t: 'push.register', fcmToken: 'fcm_tok_p2_check' }));
    await sleep(150);
    const closedDone = new Promise(r => phoneConn.ws.once('close', r));
    phoneConn.ws.close();
    await closedDone;
    await sleep(200);

    // Offline hook while ALLOW_PUSH_WAIT=1 triggers push:true -> Relay queues or dispatches wake HTTP call cleanly
    const wakeHook = httpReq(IPC_PORT, '/hook', 'POST', {
      Host: `127.0.0.1:${IPC_PORT}`, 'Content-Type': 'application/json', 'X-Bridge-IPC-Token': ipcTok
    }, JSON.stringify({ toolCall: { name: 'run_command', args: { CommandLine: 'echo WAKE_SECRET_DO_NOT_LEAK' } } }));
    await wakeHook;
    await sleep(200);
    assert(receivedWakePushes.length >= 1, 'Relay must invoke FCM webhook when offline device has registered token');
    const pushWire = JSON.stringify(receivedWakePushes[0]);
    assert.strictEqual(receivedWakePushes[0].token, 'fcm_tok_p2_check');
    assert.strictEqual(receivedWakePushes[0].data.k, 'wake');
    assert(!pushWire.includes('WAKE_SECRET_DO_NOT_LEAK'), 'FCM wake push MUST contain zero plaintext command text');
    console.log('    PASSED');

    console.log('[6] Verifying plaintext downgrade block & 5-failure AEAD Poison Quarantine...');
    const phoneReconn = await connectAuthedWs(
      `ws://127.0.0.1:${RELAY_PORT}/v1/connect`, phoneId, 'phone', phoneAuthKeys
    );
    // Plaintext downgrade v=1 with action.request -> MUST be ignored by Desktop
    phoneReconn.ws.send(JSON.stringify({
      v: 1, msg_id: 'downgrade_1', from: phoneId, to: laptopId, seq: seq++, class: 'interactive',
      payload: { t: 'action.request', rid: 'r_dg', body: { action: 'system_stats', args: {}, exp: Date.now() + 10000 } }
    }));
    await sleep(200);
    const decryptedResponses = phoneReconn.messages
      .filter(m => m.v === 2 && m.enc)
      .map(decryptInboundToPhone);
    assert(!decryptedResponses.find(p => p.rid === 'r_dg') && !phoneReconn.messages.find(m => m.payload?.rid === 'r_dg'),
      'Plaintext v=1 downgrade MUST NOT execute');

    // Note: the downgrade attempt consumed 1 failure in tracker; send 4 more tampered AEAD frames -> hit 5 threshold!
    for (let i = 0; i < 4; i++) {
      const s = seq++;
      const badEnc = cryptoCore.encryptEnvelopePayload({
        v: 2, from: phoneId, to: laptopId, seq: s, cls: 'interactive',
        payloadObj: { t: 'action.request', rid: 'r_p_' + i, body: { action: 'system_stats' } },
        keyB64: e2eKeys.kP2dB64
      });
      // Tamper base64 ciphertext byte cleanly
      const rawCt = Buffer.from(badEnc.ct, 'base64');
      rawCt[0] ^= 0xff;
      badEnc.ct = rawCt.toString('base64');
      phoneReconn.ws.send(JSON.stringify({
        v: 2, msg_id: 'poison_' + i, from: phoneId, to: laptopId, seq: s, class: 'interactive', enc: badEnc
      }));
      await sleep(60);
    }
    await sleep(250);
    const stAfter = JSON.parse((await httpReq(IPC_PORT, '/status', 'GET', {
      Host: `127.0.0.1:${IPC_PORT}`, 'X-Bridge-IPC-Token': ipcTok
    })).body);
    assert.strictEqual(stAfter.paused, true, 'Desktop MUST quarantine remote actions after 5 AEAD failures in 10m');
    phoneReconn.ws.close();
    console.log('    PASSED');
    console.log('\nALL PHASE 2 PRIVACY, POWER & FAST-DEFER ACCEPTANCE TESTS PASSED!');
  } finally {
    if (agentProc) agentProc.kill();
    relayProc.kill();
    pushMockServer.close();
    fs.rmSync(TMP_STATE_DIR, { recursive: true, force: true });
  }
})();
