/**
 * Interactive Terminal QR Pairing CLI (talks cleanly over authenticated Local IPC)
 * Usage: node desktop/pair_cli.js
 */

const http = require('http');
const readline = require('readline');
const { readIpcToken } = require('./ipc_auth');

const PORT = Number(process.env.BRIDGE_IPC_PORT || 48484);

function ipcReq(reqPath, method, bodyObj) {
  const token = readIpcToken();
  const bodyStr = bodyObj ? JSON.stringify(bodyObj) : null;
  return new Promise((resolve, reject) => {
    const req = http.request({
      hostname: '127.0.0.1',
      port: PORT,
      path: reqPath,
      method,
      headers: {
        'X-Bridge-IPC-Token': token,
        ...(bodyStr ? { 'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(bodyStr) } : {})
      },
      timeout: 8000
    }, (res) => {
      let data = '';
      res.on('data', d => { data += d; });
      res.on('end', () => {
        try { resolve(JSON.parse(data)); } catch { resolve({ ok: false, error: data }); }
      });
    });
    req.on('error', reject);
    if (bodyStr) req.write(bodyStr);
    req.end();
  });
}

function sleep(ms) { return new Promise(r => setTimeout(r, ms)); }

(async () => {
  console.log('\n=== Bridge Remote QR Pairing (Phase 1 Trust Core) ===');
  const started = await ipcReq('/pair/start', 'POST', {});
  if (!started.ok) {
    console.error('Failed to start pairing:', started.error);
    process.exit(1);
  }

  console.log('\nScan this QR code in Bridge Remote (Phone -> Pair New Host -> Scan QR):\n');
  console.log(started.qrTerminal);
  console.log('\nOr paste Pairing URI manually:\n' + started.qrUri + '\n');
  console.log('Waiting for phone to connect & exchange public keys...');

  while (true) {
    await sleep(1000);
    const st = await ipcReq('/pair/state', 'GET');
    if (st.status === 'awaiting_sas') {
      console.log(`\nPhone "${st.phoneName}" (${st.phoneId}) wants to pair!`);
      console.log(`==> 6-DIGIT SAS CODE:  [ ${st.sas.slice(0, 3)} ${st.sas.slice(3)} ]  <==`);
      const rl = readline.createInterface({ input: process.stdin, output: process.stdout });
      const ans = await new Promise(r => rl.question('Does your phone display this exact SAS code? (yes/no): ', r));
      rl.close();
      if (ans.trim().toLowerCase().startsWith('y')) {
        const res = await ipcReq('/pair/confirm', 'POST', {});
        console.log(res.ok ? '\n✅ Pairing confirmed! Waiting for relay bind...' : 'Confirm error: ' + res.error);
      } else {
        await ipcReq('/pair/abort', 'POST', {});
        console.log('\n❌ Pairing aborted.');
        process.exit(1);
      }
    } else if (st.status === 'bound') {
      console.log(`\n🟢 Paired cleanly with ${st.phoneName} (${st.phoneId})!`);
      process.exit(0);
    } else if (st.status === 'error' || st.status === 'aborted') {
      console.error('\n❌ Pairing ended:', st.error || st.status);
      process.exit(1);
    }
  }
})().catch(e => {
  console.error('Error:', e.message);
  process.exit(1);
});
