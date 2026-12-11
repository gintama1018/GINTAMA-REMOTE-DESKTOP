/**
 * Send File(s) to Paired Phone CLI / Shell Helper (Phase 0 Security Hardened)
 *
 * Sends X-Bridge-IPC-Token read from %LOCALAPPDATA%\Bridge\ipc.token.
 */

const http = require('http');
const path = require('path');
const fs = require('fs');
const { execFile } = require('child_process');
const { readIpcToken } = require('./ipc_auth');

const fileArgs = process.argv.slice(2);

if (fileArgs.length === 0) {
  console.error('Usage: node send_to_phone.js <file-path> [...]');
  process.exit(1);
}

function sendSingleFile(filePath, ipcToken) {
  return new Promise((resolve) => {
    const resolvedPath = path.resolve(filePath);
    if (!fs.existsSync(resolvedPath)) {
      const msg = 'File not found: ' + path.basename(resolvedPath);
      console.error('[SendToPhone] ❌ ' + msg);
      return resolve({ ok: false, error: msg, fileName: path.basename(resolvedPath) });
    }

    const fileName = path.basename(resolvedPath);
    const stat = fs.statSync(resolvedPath);
    const sizeMb = (stat.size / (1024 * 1024)).toFixed(2);
    console.log(`[SendToPhone] 🚀 Sending "${fileName}" (${sizeMb} MB) to paired phone...`);

    const reqBody = JSON.stringify({ filePath: resolvedPath });
    const req = http.request({
      hostname: '127.0.0.1',
      port: 48484,
      path: '/send-file',
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Content-Length': Buffer.byteLength(reqBody),
        'X-Bridge-IPC-Token': ipcToken
      },
      timeout: 120000
    }, (res) => {
      let responseBody = '';
      res.on('data', chunk => { responseBody += chunk; });
      res.on('end', () => {
        try {
          const data = JSON.parse(responseBody);
          if (res.statusCode === 200 && data.ok) {
            console.log(`[SendToPhone] ✅ Successfully sent "${fileName}" to paired phone.`);
            resolve({ ok: true, fileName, sizeMb });
          } else {
            const err = data.error || 'Transfer failed';
            console.error(`[SendToPhone] ❌ Failed: ${err}`);
            resolve({ ok: false, error: err, fileName });
          }
        } catch {
          resolve({ ok: false, error: 'Failed to communicate with Desktop Agent', fileName });
        }
      });
    });

    req.on('timeout', () => {
      req.destroy();
      resolve({ ok: false, error: 'Transfer request timed out', fileName });
    });

    req.on('error', () => {
      resolve({ ok: false, error: 'Desktop Agent is not running. Start start_bridge.bat first.', fileName });
    });

    req.write(reqBody);
    req.end();
  });
}

(async () => {
  const ipcToken = readIpcToken();
  let okCount = 0;
  let lastResult = null;
  for (const arg of fileArgs) {
    lastResult = await sendSingleFile(arg, ipcToken);
    if (lastResult.ok) okCount++;
  }

  if (fileArgs.length === 1 && lastResult) {
    if (lastResult.ok) {
      showToast('Bridge Remote ⚡', `Sent ${lastResult.fileName} (${lastResult.sizeMb} MB) to paired phone!`);
    } else {
      showToast('Bridge Transfer Failed', lastResult.error);
    }
  } else if (okCount > 0) {
    showToast('Bridge Remote ⚡', `Sent ${okCount}/${fileArgs.length} files to paired phone!`);
  } else if (lastResult) {
    showToast('Bridge Transfer Failed', lastResult.error);
  }
})();

function showToast(title, message) {
  const psScript = 'Add-Type -AssemblyName System.Windows.Forms; Add-Type -AssemblyName System.Drawing; $n = New-Object System.Windows.Forms.NotifyIcon; $n.Icon = [System.Drawing.SystemIcons]::Information; $n.Visible = $true; $n.ShowBalloonTip(4000, $env:BRIDGE_TOAST_TITLE, $env:BRIDGE_TOAST_MSG, [System.Windows.Forms.ToolTipIcon]::Info); Start-Sleep -Milliseconds 4500; $n.Dispose()';
  execFile('powershell', ['-NoProfile', '-Command', psScript], {
    env: { ...process.env, BRIDGE_TOAST_TITLE: String(title || ''), BRIDGE_TOAST_MSG: String(message || '') },
    windowsHide: true
  }, () => {});
}
