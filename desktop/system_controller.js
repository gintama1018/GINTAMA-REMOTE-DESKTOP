const { execFile, spawn } = require('child_process');
const net = require('net');
const os = require('os');
const path = require('path');
const fs = require('fs');

const VOL_BIN_PATH = path.join(__dirname, 'volume_control.exe');
const NATIVE_BIN = path.join(__dirname, 'bridge_native.exe');
const MONITOR_BIN = path.join(__dirname, 'BridgeMonitor.exe');
const PYTHON_EXE = fs.existsSync('C:\\Python313\\python.exe') ? 'C:\\Python313\\python.exe' : 'python';

const MAX_FILE_TRANSFER_BYTES = 8 * 1024 * 1024;
const PROTECTED_PROCESSES = new Set([
  'system', 'idle', 'csrss', 'wininit', 'winlogon', 'services', 'lsass',
  'smss', 'svchost', 'dwm', 'explorer', 'audiodg', 'fontdrvhost',
  'node', 'python', 'pythonw', 'code', 'antigravity', 'bridgemonitor'
]);

function clampInt(val, min, max, fallback) {
  const n = Number(val);
  if (!Number.isFinite(n)) return fallback;
  return Math.max(min, Math.min(max, Math.round(n)));
}

function sanitizeFileName(name, fallbackPrefix = 'transferred_file') {
  let clean = path.basename(String(name || '')).replace(/[\\/:*?"<>|\x00-\x1f]/g, '_').trim();
  while (clean.startsWith('.')) clean = clean.slice(1);
  if (!clean || clean === '.' || clean === '..') {
    clean = `${fallbackPrefix}_${Date.now()}`;
  }
  return clean.slice(0, 120);
}

/**
 * Windows Native System Controller (Phase 0 Security Hardened)
 */

// 1. Lock Screen
function lockScreen() {
  return new Promise((resolve, reject) => {
    execFile('rundll32.exe', ['user32.dll,LockWorkStation'], { timeout: 5000 }, (error) => {
      if (error) {
        return reject({ ok: false, error: error.message });
      }
      resolve({ ok: true, message: 'Laptop screen locked successfully' });
    });
  });
}

// 2. List Running User Applications (Fast native EnumWindows helper, PS fallback only if missing)
function listRunningApps() {
  return new Promise((resolve, reject) => {
    if (fs.existsSync(NATIVE_BIN)) {
      execFile(NATIVE_BIN, ['list-apps'], { maxBuffer: 5 * 1024 * 1024, timeout: 3000 }, (err, stdout) => {
        if (!err && stdout) {
          try {
            const apps = JSON.parse(stdout.trim() || '[]');
            return resolve({ ok: true, apps });
          } catch {}
        }
        fallbackListApps(resolve, reject);
      });
    } else {
      fallbackListApps(resolve, reject);
    }
  });
}

function fallbackListApps(resolve, reject) {
  const psCmd = `Get-Process | Where-Object { $_.MainWindowTitle -ne '' } | Select-Object Id, ProcessName, MainWindowTitle, WorkingSet64, Responding | ConvertTo-Json -Compress`;
  execFile('powershell', ['-NoProfile', '-Command', psCmd], { maxBuffer: 10 * 1024 * 1024, timeout: 6000 }, (error, stdout) => {
    if (error) {
      return reject({ ok: false, error: error.message });
    }
    try {
      const raw = stdout.trim();
      if (!raw) return resolve({ ok: true, apps: [] });
      let list = JSON.parse(raw);
      if (!Array.isArray(list)) list = [list];
      const apps = list.map(p => ({
        pid: p.Id,
        name: p.ProcessName,
        title: p.MainWindowTitle,
        memoryMb: Math.round((p.WorkingSet64 || 0) / (1024 * 1024)),
        responding: p.Responding !== false
      }));
      resolve({ ok: true, apps });
    } catch (err) {
      reject({ ok: false, error: 'Failed to parse process list: ' + err.message });
    }
  });
}

// 3. Close or Force Kill an Application (with critical system/IDE process protection)
function closeApp(pid, force = false) {
  return new Promise((resolve, reject) => {
    const pidNum = Number(pid);
    if (!Number.isInteger(pidNum) || pidNum <= 4) {
      return reject({ ok: false, error: 'Invalid or protected system PID' });
    }

    const inspectCmd = `$p = Get-Process -Id ${pidNum} -ErrorAction SilentlyContinue; if ($p) { Write-Output $p.ProcessName }`;
    execFile('powershell', ['-NoProfile', '-Command', inspectCmd], { timeout: 4000 }, (inspErr, inspOut) => {
      const procName = (inspOut || '').trim().toLowerCase();
      if (!procName) {
        return reject({ ok: false, error: `Process ${pidNum} not found` });
      }
      if (PROTECTED_PROCESSES.has(procName)) {
        return reject({ ok: false, error: `Refused to terminate protected process "${procName}" (PID ${pidNum})` });
      }

      if (force) {
        execFile('taskkill', ['/F', '/PID', String(pidNum)], { timeout: 5000 }, (error) => {
          if (error) return reject({ ok: false, error: error.message });
          resolve({ ok: true, message: `Process ${procName} (${pidNum}) force terminated` });
        });
      } else {
        const psCmd = `$p = Get-Process -Id ${pidNum} -ErrorAction SilentlyContinue; if ($p) { [void]$p.CloseMainWindow() }`;
        execFile('powershell', ['-NoProfile', '-Command', psCmd], { timeout: 5000 }, (error) => {
          if (error) return reject({ ok: false, error: error.message });
          resolve({ ok: true, message: `Sent graceful close to ${procName} (${pidNum})` });
        });
      }
    });
  });
}

// 4. Get System Status, Battery & Volume Info
function getVolumeState() {
  return new Promise((resolve) => {
    if (!fs.existsSync(VOL_BIN_PATH)) {
      return resolve({ ok: false, volumePct: null, isMuted: false });
    }
    execFile(VOL_BIN_PATH, ['get'], { timeout: 3000 }, (error, stdout) => {
      if (error || !stdout) {
        return resolve({ ok: false, volumePct: null, isMuted: false });
      }
      const matchVol = stdout.match(/VOLUME:(\d+)/);
      const matchMute = stdout.match(/MUTE:(ON|OFF)/);
      resolve({
        ok: true,
        volumePct: matchVol ? parseInt(matchVol[1], 10) : null,
        isMuted: matchMute ? matchMute[1] === 'ON' : false
      });
    });
  });
}

function getBatteryNative(cb) {
  if (fs.existsSync(NATIVE_BIN)) {
    execFile(NATIVE_BIN, ['battery'], { timeout: 2500 }, (err, stdout) => {
      if (!err && stdout) {
        try {
          const b = JSON.parse(stdout.trim());
          if (b && b.present === false) return cb(null);
          if (b && typeof b.percentage === 'number') {
            return cb({ percentage: b.percentage, isCharging: Boolean(b.isCharging) });
          }
        } catch {}
      }
      cb(undefined);
    });
    return;
  }
  cb(undefined);
}

function getSystemStats() {
  return new Promise(async (resolve) => {
    const totalMem = Math.round(os.totalmem() / (1024 * 1024));
    const freeMem = Math.round(os.freemem() / (1024 * 1024));
    const usedMem = totalMem - freeMem;
    const memPct = Math.round((usedMem / totalMem) * 100);

    const volInfo = await getVolumeState();

    const finishStats = (battery) => resolve({
      ok: true,
      stats: {
        hostname: os.hostname(),
        platform: os.platform(),
        uptimeSeconds: Math.round(os.uptime()),
        memory: { totalMb: totalMem, usedMb: usedMem, usedPct: memPct },
        cpuCount: os.cpus().length,
        battery,
        audio: volInfo.ok ? { volumePct: volInfo.volumePct, isMuted: volInfo.isMuted } : null
      }
    });

    getBatteryNative((nativeBat) => {
      if (nativeBat !== undefined) return finishStats(nativeBat);
      const psCmd = `Get-CimInstance -ClassName Win32_Battery | Select-Object EstimatedChargeRemaining, BatteryStatus | ConvertTo-Json -Compress`;
      execFile('powershell', ['-NoProfile', '-Command', psCmd], { timeout: 4000 }, (error, stdout) => {
        let battery = null;
        if (!error && stdout && stdout.trim()) {
          try {
            let b = JSON.parse(stdout.trim());
            if (Array.isArray(b)) b = b[0];
            if (b && typeof b.EstimatedChargeRemaining !== 'undefined') {
              battery = {
                percentage: b.EstimatedChargeRemaining,
                isCharging: b.BatteryStatus === 2 || b.BatteryStatus === 6
              };
            }
          } catch {}
        }
        finishStats(battery);
      });
    });
  });
}

// 5. Remote Screen Snapshot (Ultra-fast native C# binary with clamped args)
function takeScreenshot(maxWidth = 1024, quality = 65) {
  const safeWidth = clampInt(maxWidth, 320, 1280, 1024);
  const safeQuality = clampInt(quality, 25, 85, 65);
  return new Promise((resolve) => {
    if (fs.existsSync(NATIVE_BIN)) {
      execFile(NATIVE_BIN, ['screenshot', String(safeWidth), String(safeQuality)], { maxBuffer: 15 * 1024 * 1024, timeout: 8000 }, (error, stdout) => {
        const b64 = (stdout || '').trim();
        if (!error && b64.length > 50) {
          return resolve({ ok: true, imageBase64: b64, timestamp: Date.now() });
        }
        fallbackPowershellScreenshot(resolve, safeWidth);
      });
    } else {
      fallbackPowershellScreenshot(resolve, safeWidth);
    }
  });
}

function fallbackPowershellScreenshot(resolve, safeWidth = 1024) {
  const psScript = [
    'Add-Type -AssemblyName System.Windows.Forms;',
    'Add-Type -AssemblyName System.Drawing;',
    '$bounds = [System.Windows.Forms.Screen]::PrimaryScreen.Bounds;',
    '$bmp = New-Object System.Drawing.Bitmap $bounds.Width, $bounds.Height;',
    '$graphics = [System.Drawing.Graphics]::FromImage($bmp);',
    '$graphics.CopyFromScreen($bounds.Location, [System.Drawing.Point]::Empty, $bounds.Size);',
    `$scale = [Math]::Min(1.0, ${Number(safeWidth)} / $bounds.Width);`,
    '$newW = [int]($bounds.Width * $scale);',
    '$newH = [int]($bounds.Height * $scale);',
    '$resized = New-Object System.Drawing.Bitmap $newW, $newH;',
    '$rg = [System.Drawing.Graphics]::FromImage($resized);',
    '$rg.InterpolationMode = [System.Drawing.Drawing2D.InterpolationMode]::Bilinear;',
    '$rg.DrawImage($bmp, 0, 0, $newW, $newH);',
    '$ms = New-Object System.IO.MemoryStream;',
    '$resized.Save($ms, [System.Drawing.Imaging.ImageFormat]::Jpeg);',
    '$b64 = [Convert]::ToBase64String($ms.ToArray());',
    '$rg.Dispose(); $resized.Dispose(); $graphics.Dispose(); $bmp.Dispose(); $ms.Dispose();',
    'Write-Output $b64;'
  ].join(' ');
  execFile('powershell', ['-NoProfile', '-Command', psScript], { maxBuffer: 15 * 1024 * 1024, timeout: 10000 }, (error, stdout) => {
    if (error || !stdout.trim()) {
      return resolve({ ok: false, error: error ? error.message : 'Screenshot failed' });
    }
    resolve({ ok: true, imageBase64: stdout.trim(), timestamp: Date.now() });
  });
}

// 5b. Get PC Clipboard
function getClipboard() {
  return new Promise((resolve) => {
    if (fs.existsSync(NATIVE_BIN)) {
      execFile(NATIVE_BIN, ['get-clipboard'], { maxBuffer: 5 * 1024 * 1024, encoding: 'utf8', timeout: 3000 }, (error, stdout) => {
        if (!error) {
          return resolve({ ok: true, text: stdout });
        }
        fallbackGetClipboard(resolve);
      });
    } else {
      fallbackGetClipboard(resolve);
    }
  });
}

function fallbackGetClipboard(resolve) {
  execFile('powershell', ['-NoProfile', '-Command', 'Get-Clipboard'], { timeout: 4000, maxBuffer: 2 * 1024 * 1024 }, (error, stdout) => {
    resolve({ ok: !error, text: stdout || '' });
  });
}

// 5c. Set PC Clipboard (stdin-only, zero shell/PS interpolation)
function setClipboard(text) {
  const safeStr = String(text || '').slice(0, 100000);
  return new Promise((resolve) => {
    if (fs.existsSync(NATIVE_BIN)) {
      const child = spawn(NATIVE_BIN, ['set-clipboard'], { windowsHide: true });
      child.stdin.write(safeStr);
      child.stdin.end();
      child.on('close', (code) => {
        resolve({ ok: code === 0, message: code === 0 ? 'Clipboard updated on PC' : 'Clipboard set failed' });
      });
      child.on('error', (err) => {
        resolve({ ok: false, error: err.message });
      });
    } else {
      const child = spawn('powershell', ['-NoProfile', '-Command', '$input | Set-Clipboard'], { windowsHide: true });
      child.stdin.write(safeStr);
      child.stdin.end();
      child.on('close', (code) => {
        resolve({ ok: code === 0, message: code === 0 ? 'Clipboard updated on PC' : 'Clipboard set failed' });
      });
      child.on('error', (err) => {
        resolve({ ok: false, error: err.message });
      });
    }
  });
}

// 6. Sleep Display / Monitor Power Off (Native Win32 fast helper, PS fallback)
function sleepDisplay() {
  return new Promise((resolve, reject) => {
    if (fs.existsSync(NATIVE_BIN)) {
      return execFile(NATIVE_BIN, ['sleep-display'], { timeout: 3000 }, (error) => {
        if (error) return reject({ ok: false, error: error.message });
        resolve({ ok: true, message: 'Display set to sleep mode' });
      });
    }
    const psCmd = `(Add-Type -MemberDefinition '[DllImport("user32.dll")] public static extern int SendMessage(int hWnd, int hMsg, int wParam, int lParam);' -Name "WinPower" -Namespace "Win32" -PassThru)::SendMessage(0xffff, 0x0112, 0xf170, 2)`;
    execFile('powershell', ['-NoProfile', '-Command', psCmd], { timeout: 5000 }, (error) => {
      if (error) return reject({ ok: false, error: error.message });
      resolve({ ok: true, message: 'Display set to sleep mode' });
    });
  });
}

// 7. Wake Display (Native Win32 fast helper, PS fallback)
function wakeDisplay() {
  return new Promise((resolve) => {
    if (fs.existsSync(NATIVE_BIN)) {
      return execFile(NATIVE_BIN, ['wake-display'], { timeout: 3000 }, (error) => {
        resolve({ ok: !error, message: error ? error.message : 'Display woken' });
      });
    }
    const psCmd = `Add-Type -AssemblyName System.Windows.Forms; [System.Windows.Forms.SendKeys]::SendWait("{ESC}")`;
    execFile('powershell', ['-NoProfile', '-Command', psCmd], { timeout: 5000 }, (error) => {
      resolve({ ok: !error, message: error ? error.message : 'Display woken' });
    });
  });
}

// 8. Toggle Audio Mute (CoreAudio native)
function toggleMute() {
  return new Promise((resolve) => {
    if (!fs.existsSync(VOL_BIN_PATH)) return resolve({ ok: false, error: 'volume_control.exe missing' });
    execFile(VOL_BIN_PATH, ['mute'], { timeout: 4000 }, (error, stdout) => {
      const isMuted = Boolean(stdout && stdout.includes('MUTE:ON'));
      resolve({ ok: !error, isMuted, message: isMuted ? 'Muted' : 'Unmuted' });
    });
  });
}

// 9. Adjust Audio Volume Up/Down (CoreAudio native)
function adjustVolume(isUp) {
  return new Promise((resolve) => {
    if (!fs.existsSync(VOL_BIN_PATH)) return resolve({ ok: false, error: 'volume_control.exe missing' });
    execFile(VOL_BIN_PATH, [isUp ? 'up' : 'down'], { timeout: 4000 }, (error, stdout) => {
      resolve({ ok: !error, message: `Volume ${isUp ? 'increased' : 'decreased'}: ${(stdout || '').trim()}` });
    });
  });
}

// 10. Set Volume 0-100% (CoreAudio native)
function setVolume(percent) {
  return new Promise((resolve) => {
    if (!fs.existsSync(VOL_BIN_PATH)) return resolve({ ok: false, error: 'volume_control.exe missing' });
    const pct = clampInt(percent, 0, 100, 0);
    execFile(VOL_BIN_PATH, [String(pct)], { timeout: 4000 }, (error) => {
      resolve({ ok: !error, message: `Volume set to ${pct}%` });
    });
  });
}

// 12. Save File from Phone (Direct to Downloads folder, path-contained & size-capped)
function saveFile(name, base64Data) {
  return new Promise((resolve, reject) => {
    try {
      const cleanName = sanitizeFileName(name, 'transferred_file');
      const downloadsDir = path.resolve(path.join(os.homedir(), 'Downloads'));
      if (!fs.existsSync(downloadsDir)) {
        fs.mkdirSync(downloadsDir, { recursive: true });
      }

      const buffer = Buffer.from(String(base64Data || ''), 'base64');
      if (buffer.length > MAX_FILE_TRANSFER_BYTES) {
        return reject({ ok: false, error: 'File exceeds 8 MB Phase 0 safety limit' });
      }

      let targetPath = path.resolve(path.join(downloadsDir, cleanName));
      if (!targetPath.startsWith(downloadsDir + path.sep)) {
        return reject({ ok: false, error: 'Invalid target filename' });
      }
      if (fs.existsSync(targetPath)) {
        const ext = path.extname(cleanName);
        const base = path.basename(cleanName, ext);
        targetPath = path.resolve(path.join(downloadsDir, `${base}_${Date.now()}${ext}`));
      }

      fs.writeFileSync(targetPath, buffer);
      console.log(`[FileTransfer] 📥 Saved file: ${path.basename(targetPath)} (${(buffer.length / 1024).toFixed(1)} KB)`);

      resolve({
        ok: true,
        fileSaved: true,
        fileName: path.basename(targetPath),
        path: targetPath,
        size: buffer.length,
        message: `Saved ${path.basename(targetPath)} to PC Downloads (${(buffer.length / 1024).toFixed(1)} KB)`
      });
    } catch (err) {
      reject({ ok: false, error: err.message });
    }
  });
}

// 13. List Recent PC Files from Downloads
function listPcFiles() {
  return new Promise((resolve) => {
    try {
      const downloadsDir = path.join(os.homedir(), 'Downloads');
      if (!fs.existsSync(downloadsDir)) {
        return resolve({ ok: true, files: [] });
      }

      const entries = fs.readdirSync(downloadsDir, { withFileTypes: true });
      const files = [];

      for (const entry of entries) {
        if (entry.isFile()) {
          try {
            const fullPath = path.join(downloadsDir, entry.name);
            const stat = fs.statSync(fullPath);
            files.push({
              name: entry.name,
              sizeBytes: stat.size,
              sizeMb: (stat.size / (1024 * 1024)).toFixed(2),
              mtime: stat.mtimeMs,
              ext: path.extname(entry.name).toLowerCase()
            });
          } catch {}
        }
      }

      files.sort((a, b) => b.mtime - a.mtime);
      resolve({ ok: true, files: files.slice(0, 20) });
    } catch (err) {
      resolve({ ok: false, files: [], error: err.message });
    }
  });
}

// 14. Get PC File (Download from PC to Phone, path-contained & capped)
function getPcFile(name) {
  return new Promise((resolve) => {
    try {
      const cleanName = sanitizeFileName(name, 'file');
      const downloadsDir = path.resolve(path.join(os.homedir(), 'Downloads'));
      const targetPath = path.resolve(path.join(downloadsDir, cleanName));

      if (!targetPath.startsWith(downloadsDir + path.sep) || !fs.existsSync(targetPath)) {
        return resolve({ ok: false, error: 'File not found on PC' });
      }

      const stat = fs.statSync(targetPath);
      if (!stat.isFile() || stat.size > MAX_FILE_TRANSFER_BYTES) {
        return resolve({ ok: false, error: 'File invalid or too large (> 8MB) for direct relay transfer' });
      }

      const buffer = fs.readFileSync(targetPath);
      resolve({
        ok: true,
        fileName: cleanName,
        size: buffer.length,
        fileBase64: buffer.toString('base64')
      });
    } catch (err) {
      resolve({ ok: false, error: err.message });
    }
  });
}

// 15. Sentry Guard & Stealth Cam Functions
let sentryProcess = null;
let sentryAlertCallback = null;
let pendingPeekResolvers = [];

function setSentryAlertCallback(cb) {
  sentryAlertCallback = cb;
}

function getStealthCamPeek() {
  // If Sentry Guard is armed and holding camera 0, request frame via its stdin!
  if (sentryProcess && !sentryProcess.killed && sentryProcess.stdin && sentryProcess.stdin.writable) {
    return new Promise((resolve) => {
      const timer = setTimeout(() => {
        const idx = pendingPeekResolvers.indexOf(wrappedResolve);
        if (idx !== -1) pendingPeekResolvers.splice(idx, 1);
        resolve({ ok: false, error: 'Stealth Cam frame request timed out' });
      }, 8000);

      function wrappedResolve(res) {
        clearTimeout(timer);
        resolve(res);
      }

      pendingPeekResolvers.push(wrappedResolve);
      try {
        sentryProcess.stdin.write('PEEK\n');
      } catch (err) {
        const idx = pendingPeekResolvers.indexOf(wrappedResolve);
        if (idx !== -1) pendingPeekResolvers.splice(idx, 1);
        clearTimeout(timer);
        resolve({ ok: false, error: err.message });
      }
    });
  }

  // Otherwise spawn standalone one-shot stealth peek with timeout protection
  return new Promise((resolve) => {
    const scriptPath = path.join(__dirname, 'sentry_guard.py');
    const cp = spawn(PYTHON_EXE, [scriptPath, 'peek'], { windowsHide: true });
    let stdout = '';
    let settled = false;

    const timer = setTimeout(() => {
      if (!settled) {
        settled = true;
        try { cp.kill(); } catch {}
        resolve({ ok: false, error: 'Webcam capture timed out' });
      }
    }, 10000);

    cp.stdout.on('data', d => { stdout += d; });
    cp.on('close', () => {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      try {
        const lines = stdout.trim().split('\n');
        const lastLine = lines[lines.length - 1];
        const res = JSON.parse(lastLine);
        resolve(res);
      } catch (err) {
        resolve({ ok: false, error: 'Webcam capture failed' });
      }
    });
    cp.on('error', err => {
      if (!settled) {
        settled = true;
        clearTimeout(timer);
        resolve({ ok: false, error: err.message });
      }
    });
  });
}

// ---- Continuous Media Stream Manager (Screen & Camera Loopback TCP) ----
const activeStreams = {};
const STREAM_LEASE_MS = 15000;

function stopChildGracefully(proc, timeoutMs = 1800) {
  if (!proc) return Promise.resolve();
  return new Promise((resolve) => {
    let settled = false;
    const done = () => {
      if (settled) return;
      settled = true;
      clearTimeout(killTimer);
      resolve();
    };
    proc.once('close', done);
    try {
      if (proc.stdin && proc.stdin.writable) proc.stdin.write('STOP\n');
    } catch {}
    const killTimer = setTimeout(() => {
      try { if (!proc.killed) proc.kill(); } catch {}
      setTimeout(done, 250);
    }, timeoutMs);
  });
}

function attachCameraProducer(entry) {
  if (entry.proc) {
    stopChildGracefully(entry.proc, 1200);
    entry.proc = null;
  }
  entry.usesSentry = false;

  if (sentryProcess && !sentryProcess.killed && sentryProcess.stdin && sentryProcess.stdin.writable) {
    entry.usesSentry = true;
    try {
      sentryProcess.stdin.write(`STREAM_START ${entry.port} ${entry.fps} ${entry.maxWidth} ${entry.quality}\n`);
    } catch {}
    return;
  }

  const scriptPath = path.join(__dirname, 'sentry_guard.py');
  const child = spawn(PYTHON_EXE, [
    scriptPath,
    'stream',
    String(entry.port),
    String(entry.fps),
    String(entry.maxWidth),
    String(entry.quality)
  ], { windowsHide: true });
  entry.proc = child;
  child.stdout.on('data', (d) => {
    const s = d.toString().trim();
    if (s) console.log(`[Stream:camera] ${s}`);
  });
  child.stderr.on('data', (d) => {
    const s = d.toString().trim();
    if (s) console.error(`[Stream:camera err] ${s}`);
  });
  child.on('close', (code) => {
    if (entry.proc === child) entry.proc = null;
    if (code !== 0 && code !== null) {
      console.warn(`[Stream:camera] worker exited (${code})`);
    }
  });
}

function attachScreenProducer(entry) {
  if (entry.proc) {
    stopChildGracefully(entry.proc, 1000);
    entry.proc = null;
  }
  if (!fs.existsSync(NATIVE_BIN)) {
    throw new Error('bridge_native.exe missing');
  }
  const child = spawn(NATIVE_BIN, [
    'stream-screen',
    String(entry.port),
    String(entry.fps),
    String(entry.maxWidth),
    String(entry.quality)
  ], { windowsHide: true });
  entry.proc = child;
  child.stderr.on('data', (d) => {
    const s = d.toString().trim();
    if (s) console.error(`[Stream:screen err] ${s}`);
  });
  child.on('close', () => {
    if (entry.proc === child) entry.proc = null;
  });
}

function startMediaStream(streamType, opts, onFrame) {
  const type = streamType === 'camera' ? 'camera' : 'screen';
  const fps = Math.max(1, Math.min(25, Number(opts && opts.fps) || 15));
  const maxWidth = Math.max(240, Math.min(1280, Number(opts && opts.maxWidth) || (type === 'camera' ? 640 : 960)));
  const quality = Math.max(20, Math.min(85, Number(opts && opts.quality) || (type === 'camera' ? 55 : 50)));

  // If already running for this type, refresh config/lease cleanly
  if (activeStreams[type]) {
    stopMediaStream(type);
  }

  return new Promise((resolve, reject) => {
    const sockets = new Set();

    const server = net.createServer((socket) => {
      let sockBuf = Buffer.alloc(0);
      sockets.add(socket);
      socket.setNoDelay(true);
      socket.on('data', (chunk) => {
        sockBuf = sockBuf.length === 0 ? chunk : Buffer.concat([sockBuf, chunk]);
        while (sockBuf.length >= 4) {
          const frameLen = sockBuf.readUInt32BE(0);
          if (frameLen <= 0 || frameLen > 10 * 1024 * 1024) {
            sockBuf = Buffer.alloc(0);
            try { socket.destroy(); } catch {}
            return;
          }
          if (sockBuf.length < 4 + frameLen) break;
          const jpegBuf = Buffer.from(sockBuf.subarray(4, 4 + frameLen));
          sockBuf = sockBuf.subarray(4 + frameLen);
          if (activeStreams[type] === entry && onFrame) {
            try { onFrame(jpegBuf); } catch {}
          }
        }
      });
      socket.on('close', () => {
        sockets.delete(socket);
        sockBuf = Buffer.alloc(0);
      });
      socket.on('error', () => {
        sockets.delete(socket);
      });
    });

    const entry = {
      type,
      fps,
      maxWidth,
      quality,
      server,
      sockets,
      proc: null,
      usesSentry: false,
      onFrame,
      leaseTimer: null
    };

    const resetLease = () => {
      if (entry.leaseTimer) clearTimeout(entry.leaseTimer);
      entry.leaseTimer = setTimeout(() => {
        console.log(`[Stream:${type}] Lease expired (no heartbeat for ${STREAM_LEASE_MS / 1000}s) — stopping stream`);
        stopMediaStream(type);
      }, STREAM_LEASE_MS);
    };
    entry.resetLease = resetLease;

    server.on('error', (err) => {
      stopMediaStream(type);
      reject({ ok: false, error: err.message });
    });

    server.listen(0, '127.0.0.1', () => {
      entry.port = server.address().port;
      activeStreams[type] = entry;
      resetLease();
      try {
        if (type === 'camera') {
          attachCameraProducer(entry);
        } else {
          attachScreenProducer(entry);
        }
        resolve({ ok: true, stream: type, port: entry.port, fps, maxWidth, quality });
      } catch (err) {
        stopMediaStream(type);
        reject({ ok: false, error: err.message });
      }
    });
  });
}

function heartbeatMediaStream(streamType) {
  const entry = activeStreams[streamType];
  if (entry && entry.resetLease) {
    entry.resetLease();
    return true;
  }
  return false;
}

function stopMediaStream(streamType) {
  const entry = activeStreams[streamType];
  if (!entry) return false;
  delete activeStreams[streamType];

  if (entry.leaseTimer) clearTimeout(entry.leaseTimer);
  if (entry.usesSentry && sentryProcess && !sentryProcess.killed && sentryProcess.stdin && sentryProcess.stdin.writable) {
    try { sentryProcess.stdin.write('STREAM_STOP\n'); } catch {}
  }
  if (entry.proc) {
    const proc = entry.proc;
    entry.proc = null;
    try { if (proc.stdin && proc.stdin.writable) proc.stdin.write('STOP\n'); } catch {}
    setTimeout(() => {
      try { if (!proc.killed) proc.kill(); } catch {}
    }, 350);
  }
  for (const sock of entry.sockets) {
    try { sock.destroy(); } catch {}
  }
  entry.sockets.clear();
  try { entry.server.close(); } catch {}
  return true;
}

function stopAllStreams() {
  for (const key of Object.keys(activeStreams)) {
    stopMediaStream(key);
  }
}

// ---- OS Session, Power & Windows Toast Monitor Daemon ----
let monitorProcess = null;

function startMonitorDaemon(onEvent) {
  if (monitorProcess && !monitorProcess.killed) {
    return true;
  }
  if (!fs.existsSync(MONITOR_BIN)) {
    console.warn('[BridgeMonitor] BridgeMonitor.exe not found at', MONITOR_BIN);
    return false;
  }

  const child = spawn(MONITOR_BIN, [], { windowsHide: true });
  monitorProcess = child;

  let lineBuf = '';
  child.stdout.on('data', (chunk) => {
    lineBuf += chunk.toString('utf8');
    const lines = lineBuf.split('\n');
    lineBuf = lines.pop();
    for (const line of lines) {
      const trimmed = line.trim();
      if (!trimmed) continue;
      try {
        const parsed = JSON.parse(trimmed);
        if (onEvent) onEvent(parsed);
      } catch {}
    }
  });

  child.on('close', (code) => {
    if (monitorProcess === child) monitorProcess = null;
    if (code !== 0 && code !== null) {
      console.warn(`[BridgeMonitor] Exited with code ${code}`);
    }
  });

  child.on('error', (err) => {
    if (monitorProcess === child) monitorProcess = null;
    console.warn('[BridgeMonitor] Error:', err.message);
  });

  return true;
}

function stopMonitorDaemon() {
  if (monitorProcess) {
    const proc = monitorProcess;
    monitorProcess = null;
    try { if (proc.stdin) proc.stdin.end(); } catch {}
    setTimeout(() => {
      try { if (!proc.killed) proc.kill(); } catch {}
    }, 300);
  }
}

async function startSentryGuard(threshold = 100) {
  const safeThreshold = clampInt(threshold, 60, 350, 110);
  if (sentryProcess && !sentryProcess.killed) {
    return { ok: true, armed: true, message: 'Sentry Guard already active' };
  }

  // If a standalone camera stream is active, wait for it to release webcam cleanly before Sentry opens CAP_DSHOW
  const camStream = activeStreams.camera;
  if (camStream && camStream.proc) {
    const oldProc = camStream.proc;
    camStream.proc = null;
    await stopChildGracefully(oldProc, 1800);
    await new Promise(r => setTimeout(r, 200));
  }

  return new Promise((resolve) => {
    const scriptPath = path.join(__dirname, 'sentry_guard.py');
    const child = spawn(PYTHON_EXE, [scriptPath, 'guard', String(safeThreshold)], { windowsHide: true });
    sentryProcess = child;
    let startupResolved = false;

    const startupTimer = setTimeout(() => {
      if (!startupResolved) {
        startupResolved = true;
        resolve({ ok: true, armed: true, message: 'Sentry Guard starting...' });
      }
    }, 12000);

    let lineBuffer = '';
    child.stdout.on('data', chunk => {
      lineBuffer += chunk.toString();
      const lines = lineBuffer.split('\n');
      lineBuffer = lines.pop();
      for (const line of lines) {
        if (!line.trim()) continue;
        try {
          const msg = JSON.parse(line.trim());
          if (msg.event === 'sentry_started') {
            // Re-attach live camera stream cleanly inside Sentry Guard if active
            if (activeStreams.camera) {
              activeStreams.camera.usesSentry = true;
              try {
                child.stdin.write(`STREAM_START ${activeStreams.camera.port} ${activeStreams.camera.fps} ${activeStreams.camera.maxWidth} ${activeStreams.camera.quality}\n`);
              } catch {}
            }
            if (!startupResolved) {
              startupResolved = true;
              clearTimeout(startupTimer);
              resolve({ ok: true, armed: true, message: msg.message || 'Sentry Guard armed & monitoring' });
            }
          } else if (msg.event === 'error') {
            if (!startupResolved) {
              startupResolved = true;
              clearTimeout(startupTimer);
              resolve({ ok: false, armed: false, error: msg.message || 'Sentry failed to start webcam' });
            }
          } else if (msg.event === 'peek_result') {
            const nextResolve = pendingPeekResolvers.shift();
            if (nextResolve) {
              nextResolve(msg);
            }
          } else if (msg.event === 'trespassing_detected') {
            console.log('[SentryGuard] 🚨 Trespassing detected! Auto-locking PC...');
            lockScreen().catch(() => {});
            if (sentryAlertCallback) {
              sentryAlertCallback(msg);
            }
          }
        } catch {}
      }
    });

    child.on('close', () => {
      if (sentryProcess === child) sentryProcess = null;
      while (pendingPeekResolvers.length > 0) {
        const fn = pendingPeekResolvers.shift();
        fn({ ok: false, error: 'Sentry worker closed' });
      }
      if (!startupResolved) {
        startupResolved = true;
        clearTimeout(startupTimer);
        resolve({ ok: false, armed: false, error: 'Sentry worker exited unexpectedly' });
      }
    });

    child.on('error', (err) => {
      if (sentryProcess === child) sentryProcess = null;
      if (!startupResolved) {
        startupResolved = true;
        clearTimeout(startupTimer);
        resolve({ ok: false, armed: false, error: err.message });
      }
    });
  });
}

function stopSentryGuard() {
  const resumeCamStream = activeStreams.camera && activeStreams.camera.usesSentry ? activeStreams.camera : null;
  if (resumeCamStream) {
    resumeCamStream.usesSentry = false;
  }

  const proc = sentryProcess;
  sentryProcess = null;
  if (proc) {
    stopChildGracefully(proc, 1800).then(() => {
      if (resumeCamStream && activeStreams.camera === resumeCamStream) {
        setTimeout(() => {
          if (activeStreams.camera === resumeCamStream) {
            attachCameraProducer(resumeCamStream);
          }
        }, 250);
      }
    });
  } else if (resumeCamStream && activeStreams.camera === resumeCamStream) {
    attachCameraProducer(resumeCamStream);
  }
  return { ok: true, armed: false, message: 'Sentry Guard disarmed' };
}

function isSentryArmed() {
  return Boolean(sentryProcess && !sentryProcess.killed);
}

module.exports = {
  lockScreen,
  listRunningApps,
  closeApp,
  getSystemStats,
  getVolumeState,
  takeScreenshot,
  getClipboard,
  setClipboard,
  sleepDisplay,
  wakeDisplay,
  toggleMute,
  adjustVolume,
  setVolume,
  saveFile,
  listPcFiles,
  getPcFile,
  setSentryAlertCallback,
  getStealthCamPeek,
  startSentryGuard,
  stopSentryGuard,
  isSentryArmed,
  startMediaStream,
  heartbeatMediaStream,
  stopMediaStream,
  stopAllStreams,
  startMonitorDaemon,
  stopMonitorDaemon
};

// Self-test when run directly
if (require.main === module) {
  (async () => {
    console.log('--- Testing System Stats ---');
    const stats = await getSystemStats();
    console.log(JSON.stringify(stats, null, 2));

    console.log('\n--- Testing Active Running Applications ---');
    const apps = await listRunningApps();
    console.log(`Found ${apps.apps.length} active apps with visible windows:`);
    apps.apps.forEach(a => console.log(`  [PID ${a.pid}] ${a.name} (RAM: ${a.memoryMb}MB) -> "${a.title}"`));
  })();
}

