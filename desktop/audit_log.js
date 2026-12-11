/**
 * Bridge Tamper-Evident Hash-Chained Audit Log (Phase 3)
 * Appends SHA-256 hash-linked JSONL records to %LOCALAPPDATA%\Bridge\audit.jsonl.
 */

const fs = require('fs');
const path = require('path');
const crypto = require('crypto');
const { getStateDir, ensureStateDir } = require('./ipc_auth');
const { redactSecrets } = require('./logger');

const GENESIS_HASH = '0'.repeat(64);
const MAX_AUDIT_FILE_BYTES = 5 * 1024 * 1024;

function getAuditFilePath() {
  return path.join(getStateDir(), 'audit.jsonl');
}

function canonicalEntryHash(fields) {
  const payload = JSON.stringify({
    seq: fields.seq,
    ts: fields.ts,
    tsMs: fields.tsMs,
    type: fields.type,
    rid: fields.rid || '',
    actor: fields.actor || '',
    summary: fields.summary || '',
    risk: fields.risk || null,
    outcome: fields.outcome || '',
    digest: fields.digest || '',
    prevHash: fields.prevHash
  });
  return crypto.createHash('sha256').update(payload, 'utf8').digest('hex');
}

function readTailState() {
  const file = getAuditFilePath();
  if (!fs.existsSync(file)) {
    return { seq: 0, hash: GENESIS_HASH };
  }
  const raw = fs.readFileSync(file, 'utf8').trim();
  if (!raw) {
    return { seq: 0, hash: GENESIS_HASH };
  }
  const lines = raw.split(/\r?\n/).filter(Boolean);
  for (let i = lines.length - 1; i >= 0; i--) {
    try {
      const parsed = JSON.parse(lines[i]);
      if (typeof parsed.seq === 'number' && typeof parsed.hash === 'string') {
        return { seq: parsed.seq, hash: parsed.hash };
      }
    } catch {}
  }
  return { seq: 0, hash: GENESIS_HASH };
}

/**
 * Append a tamper-evident hash-chained record and return it.
 */
function appendAuditEvent({ type = 'approval', rid = '', actor = 'desktop', summary = '', risk = null, outcome = '', digest = '' }) {
  ensureStateDir();
  const file = getAuditFilePath();

  try {
    if (fs.existsSync(file) && fs.statSync(file).size > MAX_AUDIT_FILE_BYTES) {
      const archivePath = `${file}.${Date.now()}.bak`;
      fs.renameSync(file, archivePath);
    }
  } catch {}

  const prev = readTailState();
  const tsMs = Date.now();
  const fields = {
    seq: prev.seq + 1,
    ts: new Date(tsMs).toISOString(),
    tsMs,
    type: String(type || 'approval'),
    rid: String(rid || ''),
    actor: String(actor || ''),
    summary: redactSecrets(String(summary || '')).slice(0, 320),
    risk: risk || null,
    outcome: String(outcome || ''),
    digest: String(digest || '').slice(0, 32),
    prevHash: prev.hash
  };
  const entry = {
    ...fields,
    hash: canonicalEntryHash(fields)
  };
  fs.appendFileSync(file, JSON.stringify(entry) + '\n', { encoding: 'utf8', mode: 0o600 });
  return entry;
}

/**
 * Verify cryptographic integrity of the hash chain from the first record in audit.jsonl.
 */
function verifyAuditChain() {
  const file = getAuditFilePath();
  if (!fs.existsSync(file)) {
    return { ok: true, count: 0, brokenAtSeq: null, reason: null };
  }
  const raw = fs.readFileSync(file, 'utf8').trim();
  if (!raw) {
    return { ok: true, count: 0, brokenAtSeq: null, reason: null };
  }
  const lines = raw.split(/\r?\n/).filter(Boolean);
  let expectedPrevHash = GENESIS_HASH;
  let lastSeq = 0;

  for (let i = 0; i < lines.length; i++) {
    let entry;
    try {
      entry = JSON.parse(lines[i]);
    } catch {
      return { ok: false, count: i, brokenAtSeq: lastSeq + 1, reason: 'Corrupt JSON line' };
    }
    if (entry.prevHash !== expectedPrevHash) {
      return { ok: false, count: i, brokenAtSeq: entry.seq || (lastSeq + 1), reason: 'prevHash mismatch' };
    }
    const recomputed = canonicalEntryHash(entry);
    if (entry.hash !== recomputed) {
      return { ok: false, count: i, brokenAtSeq: entry.seq || (lastSeq + 1), reason: 'hash digest mismatch' };
    }
    if (i > 0 && entry.seq !== lastSeq + 1) {
      return { ok: false, count: i, brokenAtSeq: entry.seq, reason: 'non-contiguous sequence' };
    }
    expectedPrevHash = entry.hash;
    lastSeq = entry.seq;
  }

  return { ok: true, count: lines.length, brokenAtSeq: null, headHash: expectedPrevHash };
}

/**
 * Return latest audit records (newest first) along with chain verification summary.
 */
function queryAuditEntries({ limit = 60, filter = '' } = {}) {
  const verification = verifyAuditChain();
  const file = getAuditFilePath();
  if (!fs.existsSync(file)) {
    return { verification, entries: [] };
  }
  const raw = fs.readFileSync(file, 'utf8').trim();
  if (!raw) {
    return { verification, entries: [] };
  }
  const lines = raw.split(/\r?\n/).filter(Boolean);
  const maxItems = Math.max(1, Math.min(200, Number(limit) || 60));
  const needle = String(filter || '').trim().toLowerCase();

  const entries = [];
  for (let i = lines.length - 1; i >= 0 && entries.length < maxItems; i--) {
    try {
      const parsed = JSON.parse(lines[i]);
      if (needle) {
        const hay = `${parsed.summary} ${parsed.outcome} ${parsed.actor} ${parsed.risk || ''}`.toLowerCase();
        if (!hay.includes(needle)) continue;
      }
      entries.push(parsed);
    } catch {}
  }

  return { verification, entries };
}

module.exports = {
  GENESIS_HASH,
  getAuditFilePath,
  appendAuditEvent,
  verifyAuditChain,
  queryAuditEntries
};
