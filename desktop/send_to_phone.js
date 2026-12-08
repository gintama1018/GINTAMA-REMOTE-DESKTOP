/**
 * Send File(s) to POCO M6 Pro 5G CLI / Shell Helper
 * 
 * Invoked by:
 * - Windows Explorer Context Menu: "Send to POCO M6 Pro 5G"
 * - Windows SendTo Shortcut (supports single or multiple selected files)
 * - Command line: node desktop/send_to_phone.js "path/to/file1" ["file2" ...]
 */

const http = require('http');
const path = require('path');
const fs = require('fs');
const { execFile } = require('child_process');

const fileArgs = process.argv.slice(2);

if (fileArgs.length === 0) {
  console.error('Usage: node send_to_phone.js <file-path> [...]');
  process.exit(1);
}

function sendSingleFile(filePath) {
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
    console.log(`[SendToPhone] 🚀 Sending "${fileName}" (${sizeMb} MB) to POCO M6 Pro 5G...`);

    const reqBody = JSON.stringify({ filePath: resolvedPath });
    const req = http.request({
      hostname: '127.0.0.1',
      port: 48484,
      path: '/send-file',
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        'Content-Length': Buffer.byteLength(reqBody)
      },
      timeout: 120000
    }, (res) => {
      let responseBody = '';
      res.on('data', chunk => { responseBody += chunk; });
      res.on('end', () => {
        try {
          const data = JSON.parse(responseBody);
          if (res.statusCode === 200 && data.ok) {
            console.log(`[SendToPhone] ✅ Successfully sent "${fileName}" to POCO M6 Pro 5G!`);
            resolve({ ok: true, fileName, sizeMb });
          } else {
            const err = data.error || 'Transfer failed';
            console.error(`[SendToPhone] ❌ Failed: ${err}`);
            resolve({ ok: false, error: err, fileName });
          }
        } catch (e) {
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
  let okCount = 0;
  let lastResult = null;
  for (const arg of fileArgs) {
    lastResult = await sendSingleFile(arg);
    if (lastResult.ok) okCount++;
  }

  if (fileArgs.length === 1 && lastResult) {
    if (lastResult.ok) {
      showToast('Bridge Remote ⚡', `Sent ${lastResult.fileName} (${lastResult.sizeMb} MB) to POCO M6 Pro 5G!`);
    } else {
      showToast('Bridge Transfer Failed', lastResult.error);
    }
  } else if (okCount > 0) {
    showToast('Bridge Remote ⚡', `Sent ${okCount}/${fileArgs.length} files to POCO M6 Pro 5G!`);
  } else if (lastResult) {
    showToast('Bridge Transfer Failed', lastResult.error);
  }
})();

function showToast(title, message) {
  const safeTitle = String(title).replace(/'/g, "''");
  const safeMsg = String(message).replace(/'/g, "''");
  const psScript = `Add-Type -AssemblyName System.Windows.Forms; Add-Type -AssemblyName System.Drawing; $n = New-Object System.Windows.Forms.NotifyIcon; $n.Icon = [System.Drawing.SystemIcons]::Information; $n.Visible = $true; $n.ShowBalloonTip(4000, '${safeTitle}', '${safeMsg}', [System.Windows.Forms.ToolTipIcon]::Info); Start-Sleep -Milliseconds 4500; $n.Dispose()`;
  execFile('powershell', ['-NoProfile', '-Command', psScript], () => {});
}
