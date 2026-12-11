/**
 * Phase 1 Cryptographic Core for Desktop Agent
 *
 * Implements:
 * - RFC 8785 / sorted-key canonical JSON (exact byte parity with Android Phase1Crypto.java)
 * - Persistent Ed25519 desktop auth keypair (%LOCALAPPDATA%\Bridge\keys.json)
 * - Relay WebSocket challenge signature (BR1_AUTH|nonce|deviceId|role|1)
 * - HKDF-SHA-256 6-digit SAS pairing derivation
 * - ECDSA P-256 verification of per-use Android Keystore decision signatures
 * - Persistent pairing registry & per-peer monotonic seq replay protection
 */

const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const sodium = require('libsodium-wrappers');
const { getStateDir, ensureStateDir } = require('./ipc_auth');

let sodiumReady = false;
async function initCrypto() {
  if (!sodiumReady) {
    await sodium.ready;
    sodiumReady = true;
  }
  return sodium;
}

function requireSodium() {
  if (!sodiumReady) {
    throw new Error('Crypto engine not initialized; call await initCrypto() first');
  }
  return sodium;
}

function escapeJsonString(str) {
  let out = '"';
  for (let i = 0; i < str.length; i++) {
    const ch = str.charCodeAt(i);
    if (ch === 0x22) out += '\\"';
    else if (ch === 0x5c) out += '\\\\';
    else if (ch === 0x08) out += '\\b';
    else if (ch === 0x0c) out += '\\f';
    else if (ch === 0x0a) out += '\\n';
    else if (ch === 0x0d) out += '\\r';
    else if (ch === 0x09) out += '\\t';
    else if (ch < 0x20) out += '\\u' + ch.toString(16).padStart(4, '0');
    else out += str[i];
  }
  return out + '"';
}

function canonicalJson(val) {
  if (val === null || val === undefined) return 'null';
  if (typeof val === 'boolean') return val ? 'true' : 'false';
  if (typeof val === 'number') return Number.isFinite(val) ? String(val) : 'null';
  if (typeof val === 'string') return escapeJsonString(val);
  if (Array.isArray(val)) {
    return '[' + val.map(v => canonicalJson(v)).join(',') + ']';
  }
  if (typeof val === 'object') {
    const keys = Object.keys(val).filter(k => val[k] !== undefined).sort();
    return '{' + keys.map(k => escapeJsonString(k) + ':' + canonicalJson(val[k])).join(',') + '}';
  }
  return 'null';
}

function computeDecisionDigest({ tool, args, cwd, workspace, rid }) {
  const canon = canonicalJson({
    args: args || {},
    cwd: String(cwd || ''),
    rid: String(rid || ''),
    tool: String(tool || ''),
    workspace: String(workspace || '')
  });
  return crypto.createHash('sha256').update(canon, 'utf8').digest('hex');
}

function pemToDer(pem) {
  const clean = String(pem || '')
    .replace(/-----BEGIN PUBLIC KEY-----/g, '')
    .replace(/-----END PUBLIC KEY-----/g, '')
    .replace(/\s+/g, '');
  return Buffer.from(clean, 'base64');
}

function keyFingerprint(pubPem) {
  return crypto.createHash('sha256').update(pemToDer(pubPem)).digest('hex').slice(0, 32);
}

function derivePairingSas(pskHex, desktopPubPem, phoneAuthPubPem, ticket) {
  const salt = `${keyFingerprint(desktopPubPem)}:${keyFingerprint(phoneAuthPubPem)}:${ticket}`;
  const derived = Buffer.from(crypto.hkdfSync(
    'sha256',
    Buffer.from(pskHex, 'hex'),
    Buffer.from(salt, 'utf8'),
    Buffer.from('BR1 SAS v1', 'utf8'),
    4
  ));
  const num = derived.readUInt32BE(0) % 1000000;
  return String(num).padStart(6, '0');
}

function ensureDesktopKeys() {
  ensureStateDir();
  const keysPath = path.join(getStateDir(), 'keys.json');
  let parsed = null;
  try {
    if (fs.existsSync(keysPath)) {
      parsed = JSON.parse(fs.readFileSync(keysPath, 'utf8'));
    }
  } catch {}

  let changed = false;
  if (!parsed || !parsed.authPubPem || !parsed.authPrivPem) {
    const { publicKey, privateKey } = crypto.generateKeyPairSync('ed25519', {
      publicKeyEncoding: { type: 'spki', format: 'pem' },
      privateKeyEncoding: { type: 'pkcs8', format: 'pem' }
    });
    parsed = {
      alg: 'ed25519',
      authPubPem: publicKey,
      authPrivPem: privateKey,
      createdAt: Date.now()
    };
    changed = true;
  }

  if (sodiumReady && (!parsed.e2ePubB64 || !parsed.e2ePrivB64)) {
    const kp = sodium.crypto_box_keypair();
    parsed.e2ePubB64 = Buffer.from(kp.publicKey).toString('base64');
    parsed.e2ePrivB64 = Buffer.from(kp.privateKey).toString('base64');
    changed = true;
  }

  if (changed) {
    atomicWriteJsonSync(keysPath, parsed, true);
  }
  return {
    ...parsed,
    fp: keyFingerprint(parsed.authPubPem),
    e2eFp: parsed.e2ePubB64 ? crypto.createHash('sha256').update(Buffer.from(parsed.e2ePubB64, 'base64')).digest('hex').slice(0, 32) : ''
  };
}

function deriveE2eeSessionKeys({ myE2ePrivB64, peerE2ePubB64, pskHex, ticket, desktopId, phoneId }) {
  const s = requireSodium();
  const dhShared = s.crypto_scalarmult(
    Buffer.from(myE2ePrivB64, 'base64'),
    Buffer.from(peerE2ePubB64, 'base64')
  );
  const pskBuf = Buffer.from(String(pskHex || ''), 'hex');
  const ikm = Buffer.concat([Buffer.from(dhShared), pskBuf]);
  const salt = Buffer.from(`${ticket}|${desktopId}|${phoneId}`, 'utf8');
  const kD2p = Buffer.from(crypto.hkdfSync('sha256', ikm, salt, Buffer.from('BR2 AEAD d2p v1', 'utf8'), 32));
  const kP2d = Buffer.from(crypto.hkdfSync('sha256', ikm, salt, Buffer.from('BR2 AEAD p2d v1', 'utf8'), 32));
  return {
    kD2pB64: kD2p.toString('base64'),
    kP2dB64: kP2d.toString('base64')
  };
}

function buildEnvelopeAad({ v = 2, from, to, seq, cls = 'interactive' }) {
  return Buffer.from(`BR2|${v}|${from}|${to}|${seq}|${cls}`, 'utf8');
}

function encryptEnvelopePayload({ v = 2, from, to, seq, cls = 'interactive', payloadObj, keyB64 }) {
  const s = requireSodium();
  const key = Buffer.from(keyB64, 'base64');
  const nonce = s.randombytes_buf(24);
  const aad = buildEnvelopeAad({ v, from, to, seq, cls });
  const pt = Buffer.from(JSON.stringify(payloadObj), 'utf8');
  const ct = s.crypto_aead_xchacha20poly1305_ietf_encrypt(pt, aad, null, nonce, key);
  return {
    alg: 'xchacha20-poly1305',
    n: Buffer.from(nonce).toString('base64'),
    ct: Buffer.from(ct).toString('base64')
  };
}

function decryptEnvelopePayload({ v = 2, from, to, seq, cls = 'interactive', enc, keyB64 }) {
  const s = requireSodium();
  if (!enc || enc.alg !== 'xchacha20-poly1305' || typeof enc.n !== 'string' || typeof enc.ct !== 'string') {
    throw new Error('Malformed encrypted envelope container');
  }
  const key = Buffer.from(keyB64, 'base64');
  const nonce = Buffer.from(enc.n, 'base64');
  const ct = Buffer.from(enc.ct, 'base64');
  if (nonce.length !== 24 || ct.length < 16) {
    throw new Error('Invalid AEAD nonce or ciphertext length');
  }
  const aad = buildEnvelopeAad({ v, from, to, seq, cls });
  const pt = s.crypto_aead_xchacha20poly1305_ietf_decrypt(null, ct, aad, nonce, key);
  return JSON.parse(Buffer.from(pt).toString('utf8'));
}

function encryptStreamBytes({ plainBytes, from, to, seq, streamTypeByte, keyB64 }) {
  const s = requireSodium();
  const key = Buffer.from(keyB64, 'base64');
  const nonce = s.randombytes_buf(24);
  const aad = Buffer.from(`BRMS|${from}|${to}|${seq}|${streamTypeByte}`, 'utf8');
  const ct = s.crypto_aead_xchacha20poly1305_ietf_encrypt(plainBytes, aad, null, nonce, key);
  return Buffer.concat([Buffer.from(nonce), Buffer.from(ct)]);
}

function decryptStreamBytes({ encBytes, from, to, seq, streamTypeByte, keyB64 }) {
  const s = requireSodium();
  if (!encBytes || encBytes.length < 24 + 16) {
    throw new Error('Encrypted BRMS frame too short');
  }
  const key = Buffer.from(keyB64, 'base64');
  const nonce = encBytes.subarray(0, 24);
  const ct = encBytes.subarray(24);
  const aad = Buffer.from(`BRMS|${from}|${to}|${seq}|${streamTypeByte}`, 'utf8');
  const pt = s.crypto_aead_xchacha20poly1305_ietf_decrypt(null, ct, aad, nonce, key);
  return Buffer.from(pt);
}

function signRelayChallenge(privPem, nonce, deviceId, role = 'desktop') {
  const msg = `BR1_AUTH|${nonce}|${deviceId}|${role}|1`;
  const privKey = crypto.createPrivateKey(privPem);
  return crypto.sign(null, Buffer.from(msg, 'utf8'), privKey).toString('base64');
}

function verifyDecisionSignature({ rid, digest, decision, expMs, phoneId, sigB64, phoneDecisionPubPem }) {
  try {
    if (!sigB64 || !phoneDecisionPubPem || !rid || !digest || !phoneId) return false;
    const msg = `BR1_DEC|${rid}|${digest}|${decision}|${expMs}|${phoneId}`;
    const pubKey = crypto.createPublicKey(phoneDecisionPubPem);
    return crypto.verify(
      'sha256',
      Buffer.from(msg, 'utf8'),
      pubKey,
      Buffer.from(sigB64, 'base64')
    );
  } catch {
    return false;
  }
}

function atomicWriteJsonSync(filePath, dataObj, pretty = false) {
  ensureStateDir();
  const content = pretty ? JSON.stringify(dataObj, null, 2) : JSON.stringify(dataObj);
  const tmp = `${filePath}.${process.hrtime.bigint()}.tmp`;
  fs.writeFileSync(tmp, content, { encoding: 'utf8', mode: 0o600 });
  try {
    fs.renameSync(tmp, filePath);
  } catch (err) {
    // Windows NTFS/AV scanners can briefly lock target paths during back-to-back writes
    if (err && (err.code === 'EPERM' || err.code === 'EBUSY' || err.code === 'EACCES')) {
      try {
        fs.writeFileSync(filePath, content, { encoding: 'utf8', mode: 0o600 });
      } finally {
        try { fs.unlinkSync(tmp); } catch {}
      }
      return;
    }
    try { fs.unlinkSync(tmp); } catch {}
    throw err;
  }
}

// Persistent Pairings + Monotonic Inbound Seq Store
function getPairingsPath() {
  return path.join(getStateDir(), 'pairings.json');
}

function loadPairings() {
  try {
    const p = getPairingsPath();
    if (!fs.existsSync(p)) return {};
    const parsed = JSON.parse(fs.readFileSync(p, 'utf8'));
    return parsed && typeof parsed === 'object' ? parsed : {};
  } catch {
    return {};
  }
}

function savePairings(mapObj) {
  atomicWriteJsonSync(getPairingsPath(), mapObj, true);
}

function getSeqPath() {
  return path.join(getStateDir(), 'seq_state.json');
}

function loadSeqState() {
  try {
    const p = getSeqPath();
    if (!fs.existsSync(p)) return { outbound: 0, inboundHighest: {} };
    const parsed = JSON.parse(fs.readFileSync(p, 'utf8'));
    return {
      outbound: Number(parsed?.outbound || 0),
      inboundHighest: parsed?.inboundHighest && typeof parsed.inboundHighest === 'object' ? parsed.inboundHighest : {}
    };
  } catch {
    return { outbound: 0, inboundHighest: {} };
  }
}

function saveSeqState(state) {
  atomicWriteJsonSync(getSeqPath(), state, false);
}

module.exports = {
  initCrypto,
  canonicalJson,
  computeDecisionDigest,
  keyFingerprint,
  derivePairingSas,
  ensureDesktopKeys,
  deriveE2eeSessionKeys,
  buildEnvelopeAad,
  encryptEnvelopePayload,
  decryptEnvelopePayload,
  encryptStreamBytes,
  decryptStreamBytes,
  signRelayChallenge,
  verifyDecisionSignature,
  loadPairings,
  savePairings,
  loadSeqState,
  saveSeqState
};
