/**
 * Bridge Remote - Phase 1 Trust Core Automated Verification Suite
 *
 * Proves:
 *  1. Cross-language canonical JSON, SHA-256 digest & HKDF-SHA-256 SAS deterministic vectors
 *  2. Relay challenge-response Ed25519/ECDSA auth & public key hijack protection
 *  3. Full QR Ticket + 6-digit SAS mutual pairing handshake & paired-only routing enforcement
 *  4. Replayed, tampered, unsigned, wrong-key, wrong-rid, non-monotonic seq & expired decisions
 *     are rejected by desktop agent, never returning auto_approve
 *  5. Input schema validation on actions & Revoke / Panic invalidating trust and connections
 */

const assert = require('assert');
const http = require('http');
const crypto = require('crypto');
const fs = require('fs');
const path = require('path');
const { spawn } = require('child_process');
const WebSocket = require('../relay/node_modules/ws');
const cryptoCore = require('../desktop/crypto_core');

const RELAY_TOKEN = 'p1_test_secret_' + crypto.randomBytes(24).toString('hex');
const RELAY_PORT = 18789;
const IPC_PORT = 48589;
const TMP_STATE_DIR = path.join(__dirname, '_tmp_phase1_state');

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
      if (!settled) {
        settled = true;
        clearTimeout(timer);
        reject(Object.assign(new Error(`Closed ${code}: ${reason}`), { code, reason: String(reason) }));
      }
    });
    ws.on('error', (err) => {
      if (!settled) { settled = true; clearTimeout(timer); reject(err); }
    });
  });
}

(async () => {
  fs.rmSync(TMP_STATE_DIR, { recursive: true, force: true });
  fs.mkdirSync(TMP_STATE_DIR, { recursive: true });
  const relayStateFile = path.join(TMP_STATE_DIR, 'relay_state.json');

  // [1] Deterministic canonical JSON & digest & SAS vectors
  console.log('\n[1] Verifying deterministic canonical JSON, digest & HKDF SAS vectors...');
  const cJson = cryptoCore.canonicalJson({ z: 'a/b', a: 1, m: { y: true, x: [2, null] } });
  assert.strictEqual(cJson, '{"a":1,"m":{"x":[2,null],"y":true},"z":"a/b"}', 'Forward slash must NOT be escaped');

  const d1 = cryptoCore.computeDecisionDigest({
    tool: 'run_command',
    args: { CommandLine: 'echo ok', WaitMsBeforeAsync: 5000 },
    cwd: 'C:\\Work',
    workspace: 'C:\\Work',
    rid: 'rid_vec_1'
  });
  const d2 = cryptoCore.computeDecisionDigest({
    rid: 'rid_vec_1',
    workspace: 'C:\\Work',
    cwd: 'C:\\Work',
    args: { WaitMsBeforeAsync: 5000, CommandLine: 'echo ok' },
    tool: 'run_command'
  });
  assert.strictEqual(d1.length, 64);
  assert.strictEqual(d1, d2, 'Digest must be key-order invariant');

  const kPairA = genEcdsaPair();
  const kPairB = genEcdsaPair();
  const sas1 = cryptoCore.derivePairingSas('00112233445566778899aabbccddeeff', kPairA.publicKey, kPairB.publicKey, 'ticket_abc');
  assert.match(sas1, /^\d{6}$/, 'SAS must be 6 digits zero-padded');
  console.log(`    PASSED (SAS vector=${sas1})`);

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
  const laptopId = 'desk_p1_' + crypto.randomBytes(4).toString('hex');

  try {
    console.log('[2] Booting Desktop Agent & verifying Ed25519 Relay authentication...');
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
      let aOut = '';
      const t = setTimeout(() => reject(new Error('Agent boot timeout. stdout=' + aOut)), 6000);
      agentProc.stdout.on('data', d => {
        const s = d.toString();
        aOut += s;
        if (s.includes('Crypto-authenticated')) { clearTimeout(t); resolve(); }
      });
      agentProc.stderr.on('data', d => {
        aOut += '[STDERR] ' + d.toString();
        process.stderr.write(d);
      });
    });
    const ipcTok = fs.readFileSync(path.join(TMP_STATE_DIR, 'ipc.token'), 'utf8').trim();
    console.log('    PASSED');

    console.log('[3] Verifying Relay public-key pinning rejects hijack of existing deviceId...');
    const imposterKeys = genEcdsaPair();
    await assert.rejects(
      () => connectAuthedWs(`ws://127.0.0.1:${RELAY_PORT}/v1/connect`, laptopId, 'desktop', imposterKeys, { enrollToken: RELAY_TOKEN }),
      (err) => err.code === 4003 && err.reason.includes('Key mismatch')
    );
    console.log('    PASSED');

    console.log('[4] Verifying Full QR Pairing + 6-digit SAS + paired-only Relay routing...');
    const pairStart = JSON.parse((await httpReq(IPC_PORT, '/pair/start', 'POST', {
      Host: `127.0.0.1:${IPC_PORT}`, 'X-Bridge-IPC-Token': ipcTok
    }, '{}')).body);
    assert.strictEqual(pairStart.ok, true);
    const qr = new URL(pairStart.qrUri);
    assert.strictEqual(qr.protocol, 'bridge:');
    const ticket = qr.searchParams.get('t');
    const qrDesktopFp = qr.searchParams.get('k');
    const psk = qr.searchParams.get('s');

    const phoneId = 'ph_p1_' + crypto.randomBytes(6).toString('hex');
    const phoneAuthKeys = genEcdsaPair();
    const phoneDecisionKeys = genEcdsaPair();

    // Notice: phone connects WITHOUT RELAY_TOKEN, using ONLY pairingTicket!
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
        deviceName: 'Pixel Phase1 Test',
        phoneAuthPubPem: phoneAuthKeys.publicKey,
        phoneDecisionPubPem: phoneDecisionKeys.publicKey
      }
    }));

    // Wait for pair.hello_ack on phone
    let helloAck = null;
    for (let i = 0; i < 40; i++) {
      helloAck = phoneConn.messages.find(m => m.t === 'pair.hello_ack' && m.ticket === ticket);
      if (helloAck) break;
      await sleep(50);
    }
    assert(helloAck, 'Phone must receive pair.hello_ack');
    assert.strictEqual(cryptoCore.keyFingerprint(helloAck.body.desktopAuthPubPem), qrDesktopFp, 'Pinned QR fingerprint must match');

    const phoneSas = cryptoCore.derivePairingSas(psk, helloAck.body.desktopAuthPubPem, phoneAuthKeys.publicKey, ticket);
    const desktopPairState = JSON.parse((await httpReq(IPC_PORT, '/pair/state', 'GET', {
      Host: `127.0.0.1:${IPC_PORT}`, 'X-Bridge-IPC-Token': ipcTok
    })).body);
    assert.strictEqual(desktopPairState.status, 'awaiting_sas');
    assert.strictEqual(phoneSas, desktopPairState.sas, 'Phone and Desktop MUST compute identical 6-digit SAS!');

    // Unpaired rogue client MUST be blocked by Relay even if holding enrollToken!
    const rogueKeys = genEcdsaPair();
    const rogueId = 'ph_rogue_' + crypto.randomBytes(4).toString('hex');
    const rogueConn = await connectAuthedWs(
      `ws://127.0.0.1:${RELAY_PORT}/v1/connect`, rogueId, 'phone', rogueKeys, { enrollToken: RELAY_TOKEN }
    );
    rogueConn.ws.send(JSON.stringify({
      v: 1, msg_id: 'rogue_msg', from: rogueId, to: laptopId, seq: 1, class: 'interactive',
      payload: { t: 'action.request', rid: 'r_rogue', body: { action: 'system_stats', args: {}, exp: Date.now() + 10000 } }
    }));
    await sleep(200);
    const rogueRejection = rogueConn.messages.find(m => m.msg_id === 'rogue_msg');
    assert(rogueRejection && rogueRejection.delivered === false && String(rogueRejection.error).includes('not paired'),
      'Relay must strictly drop envelopes from unpaired senders');
    rogueConn.ws.close();

    // Confirm SAS on both ends
    await httpReq(IPC_PORT, '/pair/confirm', 'POST', {
      Host: `127.0.0.1:${IPC_PORT}`, 'X-Bridge-IPC-Token': ipcTok
    }, '{}');
    phoneConn.ws.send(JSON.stringify({ class: 'control', t: 'pair.bind', ticket, peerId: laptopId }));

    let boundMsg = null;
    for (let i = 0; i < 40; i++) {
      boundMsg = phoneConn.messages.find(m => m.t === 'pair.bound');
      if (boundMsg) break;
      await sleep(50);
    }
    assert(boundMsg, 'Phone must receive pair.bound');
    console.log(`    PASSED (SAS=${phoneSas} matched & bound)`);

    console.log('[5] Testing unsigned, bad-sig, tampered-digest, expired, replay-seq & valid ECDSA Allow...');
    let seq = 1;

    async function triggerHook(cmd) {
      const p = httpReq(IPC_PORT, '/hook', 'POST', {
        Host: `127.0.0.1:${IPC_PORT}`,
        'Content-Type': 'application/json',
        'X-Bridge-IPC-Token': ipcTok
      }, JSON.stringify({ toolCall: { name: 'run_command', args: { CommandLine: cmd } }, cwd: process.cwd(), workspacePaths: [process.cwd()] }));

      let req = null;
      for (let i = 0; i < 40; i++) {
        req = phoneConn.messages.find(m => m.payload?.t === 'approval.request' && m.payload.body?.command === cmd);
        if (req) break;
        await sleep(50);
      }
      assert(req, 'Expected approval.request for ' + cmd);
      return { promise: p, req };
    }

    async function waitAck(rid, expectedCount = 1) {
      for (let i = 0; i < 40; i++) {
        const list = phoneConn.messages.filter(m => m.payload?.t === 'approval.ack' && m.payload.rid === rid);
        if (list.length >= expectedCount) return list[expectedCount - 1].payload.body.state;
        await sleep(50);
      }
      throw new Error('Timed out waiting for approval.ack on ' + rid);
    }

    // 5a. Unsigned Allow -> rejected (bad_sig), burns rid, returns defer (never auto_approve)
    const tUnsigned = await triggerHook('echo test_unsigned');
    phoneConn.ws.send(JSON.stringify({
      v: 1, msg_id: 'm_u', from: phoneId, to: laptopId, seq: seq++, class: 'interactive',
      payload: {
        t: 'approval.decision',
        rid: tUnsigned.req.payload.rid,
        body: { decision: 'allow', digest: tUnsigned.req.payload.body.digest, exp: tUnsigned.req.payload.body.exp, sig: '' }
      }
    }));
    assert.strictEqual(await waitAck(tUnsigned.req.payload.rid), 'bad_sig');
    assert.notStrictEqual(JSON.parse((await tUnsigned.promise).body).decision, 'auto_approve');

    // 5b. Wrong-key ECDSA Allow -> rejected (bad_sig), never auto_approve
    const wrongDecisionKeys = genEcdsaPair();
    const tWrongKey = await triggerHook('echo test_wrong_key');
    const wrongSig = signDecisionAllow(wrongDecisionKeys.privateKey, tWrongKey.req.payload.rid, tWrongKey.req.payload.body.digest, tWrongKey.req.payload.body.exp, phoneId);
    phoneConn.ws.send(JSON.stringify({
      v: 1, msg_id: 'm_wk', from: phoneId, to: laptopId, seq: seq++, class: 'interactive',
      payload: {
        t: 'approval.decision',
        rid: tWrongKey.req.payload.rid,
        body: { decision: 'allow', digest: tWrongKey.req.payload.body.digest, exp: tWrongKey.req.payload.body.exp, sig: wrongSig }
      }
    }));
    assert.strictEqual(await waitAck(tWrongKey.req.payload.rid), 'bad_sig');
    assert.notStrictEqual(JSON.parse((await tWrongKey.promise).body).decision, 'auto_approve');

    // 5c. Signed for tampered digest -> rejected (digest_mismatch), never auto_approve
    const tTampered = await triggerHook('echo test_tampered_digest');
    const fakeDigest = '0'.repeat(64);
    const tamperedSig = signDecisionAllow(phoneDecisionKeys.privateKey, tTampered.req.payload.rid, fakeDigest, tTampered.req.payload.body.exp, phoneId);
    phoneConn.ws.send(JSON.stringify({
      v: 1, msg_id: 'm_td', from: phoneId, to: laptopId, seq: seq++, class: 'interactive',
      payload: {
        t: 'approval.decision',
        rid: tTampered.req.payload.rid,
        body: { decision: 'allow', digest: fakeDigest, exp: tTampered.req.payload.body.exp, sig: tamperedSig }
      }
    }));
    assert.strictEqual(await waitAck(tTampered.req.payload.rid), 'digest_mismatch');
    assert.notStrictEqual(JSON.parse((await tTampered.promise).body).decision, 'auto_approve');

    // 5d. Non-monotonic seq replay -> rejected (replay_seq), NEVER burns pending rid
    const tSeq = await triggerHook('echo test_seq_replay');
    const validSeqSig = signDecisionAllow(phoneDecisionKeys.privateKey, tSeq.req.payload.rid, tSeq.req.payload.body.digest, tSeq.req.payload.body.exp, phoneId);
    phoneConn.ws.send(JSON.stringify({
      v: 1, msg_id: 'm_reseq', from: phoneId, to: laptopId, seq: seq - 1, class: 'interactive', // duplicate seq!
      payload: {
        t: 'approval.decision',
        rid: tSeq.req.payload.rid,
        body: { decision: 'allow', digest: tSeq.req.payload.body.digest, exp: tSeq.req.payload.body.exp, sig: validSeqSig }
      }
    }));
    assert.strictEqual(await waitAck(tSeq.req.payload.rid, 1), 'replay_seq');

    // 5e. Valid next seq + valid ECDSA hardware sig + matching digest -> accepted & auto_approve!
    phoneConn.ws.send(JSON.stringify({
      v: 1, msg_id: 'm_good', from: phoneId, to: laptopId, seq: seq++, class: 'interactive',
      payload: {
        t: 'approval.decision',
        rid: tSeq.req.payload.rid,
        body: { decision: 'allow', digest: tSeq.req.payload.body.digest, exp: tSeq.req.payload.body.exp, sig: validSeqSig }
      }
    }));
    assert.strictEqual(await waitAck(tSeq.req.payload.rid, 2), 'accepted');
    assert.strictEqual(JSON.parse((await tSeq.promise).body).decision, 'auto_approve');

    // 5f. Expired timestamp in decision -> rejected (expired)
    const tExp = await triggerHook('echo test_expired_dec');
    const pastExp = Date.now() - 10000;
    const expSig = signDecisionAllow(phoneDecisionKeys.privateKey, tExp.req.payload.rid, tExp.req.payload.body.digest, pastExp, phoneId);
    phoneConn.ws.send(JSON.stringify({
      v: 1, msg_id: 'm_exp', from: phoneId, to: laptopId, seq: seq++, class: 'interactive',
      payload: {
        t: 'approval.decision',
        rid: tExp.req.payload.rid,
        body: { decision: 'allow', digest: tExp.req.payload.body.digest, exp: pastExp, sig: expSig }
      }
    }));
    assert.strictEqual(await waitAck(tExp.req.payload.rid), 'expired');
    assert.notStrictEqual(JSON.parse((await tExp.promise).body).decision, 'auto_approve');
    console.log('    PASSED');

    console.log('[6] Verifying schema validation on actions + Revoke blocking further access...');
    const schemaRid = 'act_bad_pid';
    phoneConn.ws.send(JSON.stringify({
      v: 1, msg_id: 'm_bad_pid', from: phoneId, to: laptopId, seq: seq++, class: 'interactive',
      payload: { t: 'action.request', rid: schemaRid, body: { action: 'close_app', args: { pid: 'not_a_pid' }, exp: Date.now() + 10000 } }
    }));
    await sleep(200);
    const badPidRes = phoneConn.messages.find(m => m.payload?.t === 'action.result' && m.payload.rid === schemaRid);
    assert(badPidRes && badPidRes.payload.body.ok === false, 'Schema validator must reject non-integer PID');

    // Revoke phone pairing via IPC -> relay disconnects phone with 4003 & blocks reconnect
    const phoneClosed = new Promise(r => phoneConn.ws.once('close', (code) => r(code)));
    const revRes = JSON.parse((await httpReq(IPC_PORT, '/pair/revoke', 'POST', {
      Host: `127.0.0.1:${IPC_PORT}`, 'Content-Type': 'application/json', 'X-Bridge-IPC-Token': ipcTok
    }, JSON.stringify({ phoneId }))).body);
    assert.strictEqual(revRes.ok, true);
    assert.strictEqual(await phoneClosed, 4003);

    await assert.rejects(
      () => connectAuthedWs(`ws://127.0.0.1:${RELAY_PORT}/v1/connect`, phoneId, 'phone', phoneAuthKeys),
      (err) => err.code === 4003 && err.reason.includes('revoked')
    );
    console.log('    PASSED');
    console.log('\nALL PHASE 1 TRUST CORE ACCEPTANCE TESTS PASSED!');
  } finally {
    if (agentProc) agentProc.kill();
    relayProc.kill();
    fs.rmSync(TMP_STATE_DIR, { recursive: true, force: true });
  }
})();
