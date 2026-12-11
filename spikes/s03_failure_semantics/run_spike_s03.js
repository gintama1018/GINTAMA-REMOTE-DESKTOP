/**
 * Spike S-03 / S-04: Verify Bridge Hook Client Failure Modes & Latency
 * Tests desktop/hook.js under agent-down, corrupt IPC response,
 * oversized stdin, and failMode=ask vs failMode=deny configurations.
 */

const assert = require('assert');
const { spawn } = require('child_process');
const http = require('http');
const fs = require('fs');
const path = require('path');

const HOOK_PATH = path.resolve(__dirname, '..', '..', 'desktop', 'hook.js');
const TMP_STATE = path.join(__dirname, '_tmp_state');
const TEST_PORT = 48584;

const SAMPLE_EVENT = JSON.stringify({
  toolCall: { name: 'run_command', args: { CommandLine: 'echo s03_test' } },
  cwd: process.cwd()
});

function runHook(stdinText, extraEnv = {}) {
  return new Promise((resolve, reject) => {
    const t0 = performance.now();
    const child = spawn('node', [HOOK_PATH], {
      env: {
        ...process.env,
        BRIDGE_STATE_DIR: TMP_STATE,
        BRIDGE_IPC_PORT: String(TEST_PORT),
        ...extraEnv
      }
    });
    let stdout = '';
    let stderr = '';
    const timer = setTimeout(() => {
      child.kill();
      reject(new Error('Hook execution timed out'));
    }, 8000);

    child.stdout.on('data', d => { stdout += d; });
    child.stderr.on('data', d => { stderr += d; });
    child.on('close', (status) => {
      clearTimeout(timer);
      const ms = Math.round(performance.now() - t0);
      resolve({ status, stdout: stdout.trim(), stderr: stderr.trim(), ms });
    });
    child.stdin.write(stdinText);
    child.stdin.end();
  });
}

(async () => {
  console.log('=== Spike S-03 / S-04 Hook Failure Semantics ===');

  try {
    // 1. Agent down + default failMode -> must emit "ask" (never silent "allow")
    const r1 = await runHook(SAMPLE_EVENT);
    console.log('[Case 1] Agent down (default failMode):', r1);
    assert.strictEqual(r1.status, 0);
    assert.strictEqual(JSON.parse(r1.stdout).decision, 'ask');

    // 2. Agent down + failMode=deny (unattended fail-closed mode) -> must emit "deny"
    const r2 = await runHook(SAMPLE_EVENT, { BRIDGE_FAIL_MODE: 'deny' });
    console.log('[Case 2] Agent down (failMode=deny):', r2);
    assert.strictEqual(r2.status, 0);
    assert.strictEqual(JSON.parse(r2.stdout).decision, 'deny');

    // 3. Oversized payload > 1MB -> capped and deferred safely
    const big = JSON.stringify({ toolCall: { name: 'run_command', args: { CommandLine: 'a'.repeat(1100 * 1024) } } });
    const r3 = await runHook(big, { BRIDGE_FAIL_MODE: 'deny' });
    console.log('[Case 3] Oversized stdin (>1MB):', r3);
    assert.strictEqual(r3.status, 0);
    assert.strictEqual(JSON.parse(r3.stdout).decision, 'deny');

    // 4. Mock IPC returning non-JSON garbage -> hook falls back safely
    const mockSrv = http.createServer((req, res) => {
      req.resume();
      res.writeHead(200);
      res.end('NOT_JSON<<<');
    });
    await new Promise(r => mockSrv.listen(TEST_PORT, '127.0.0.1', r));
    try {
      const r4 = await runHook(SAMPLE_EVENT, { BRIDGE_FAIL_MODE: 'ask' });
      console.log('[Case 4] Corrupt IPC response:', r4);
      assert.strictEqual(r4.status, 0);
      assert.strictEqual(JSON.parse(r4.stdout).decision, 'ask');
    } finally {
      mockSrv.close();
    }

    console.log('ALL HOOK FAILURE SEMANTICS CHECKS PASSED!');
  } finally {
    fs.rmSync(TMP_STATE, { recursive: true, force: true });
  }
})();
