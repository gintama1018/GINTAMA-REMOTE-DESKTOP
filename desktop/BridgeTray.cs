using System;
using System.Collections.Generic;
using System.Diagnostics;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.IO;
using System.Net;
using System.Runtime.InteropServices;
using System.Text;
using System.Threading;
using System.Web.Script.Serialization;
using System.Windows.Forms;

namespace BridgeTray
{
    internal static class Program
    {
        private static Mutex _singleInstanceMutex;

        [STAThread]
        private static void Main()
        {
            bool createdNew;
            _singleInstanceMutex = new Mutex(true, @"Global\BridgeRemoteTraySupervisorV1", out createdNew);
            if (!createdNew)
            {
                MessageBox.Show("Bridge Tray Supervisor is already running in the system tray.",
                    "Bridge Trust Core", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }

            Application.EnableVisualStyles();
            Application.SetCompatibleTextRenderingDefault(false);
            Application.Run(new TrayAppContext());
        }
    }

    internal sealed class TrayAppContext : ApplicationContext
    {
        [DllImport("user32.dll", CharSet = CharSet.Auto)]
        private static extern bool DestroyIcon(IntPtr handle);

        private const string IpcBaseUrl = "http://127.0.0.1:48484";

        private readonly NotifyIcon _trayIcon;
        private readonly ToolStripMenuItem _headerItem;
        private readonly ToolStripMenuItem _pauseItem;
        private readonly System.Windows.Forms.Timer _pollTimer;
        private readonly JavaScriptSerializer _json = new JavaScriptSerializer();

        private readonly string _desktopDir;
        private readonly string _rootDir;
        private readonly string _stateDir;

        private Process _agentProcess;
        private bool _spawnedByUs = false;
        private bool _isShuttingDown = false;
        private int _restartBackoffMs = 1500;

        private bool _isPaused = false;
        private bool _agentReachable = false;
        private bool _relayConnected = false;
        private bool _phoneConnected = false;
        private Dictionary<string, object> _lastStatus = null;

        private Icon _iconGreen;
        private Icon _iconAmber;
        private Icon _iconRed;

        public TrayAppContext()
        {
            string exeDir = Path.GetDirectoryName(Application.ExecutablePath);
            if (File.Exists(Path.Combine(exeDir, "agent.js")))
            {
                _desktopDir = exeDir;
                _rootDir = Directory.GetParent(exeDir).FullName;
            }
            else if (File.Exists(Path.Combine(exeDir, "desktop", "agent.js")))
            {
                _rootDir = exeDir;
                _desktopDir = Path.Combine(exeDir, "desktop");
            }
            else
            {
                _desktopDir = exeDir;
                _rootDir = exeDir;
            }

            _stateDir = Path.Combine(
                Environment.GetFolderPath(Environment.SpecialFolder.LocalApplicationData),
                "Bridge");

            _iconGreen = CreateStatusIcon(Color.FromArgb(46, 160, 67));
            _iconAmber = CreateStatusIcon(Color.FromArgb(217, 119, 6));
            _iconRed = CreateStatusIcon(Color.FromArgb(207, 46, 46));

            ContextMenuStrip menu = new ContextMenuStrip();
            _headerItem = new ToolStripMenuItem("Bridge Trust Core · Starting...");
            _headerItem.Enabled = false;
            menu.Items.Add(_headerItem);
            menu.Items.Add(new ToolStripSeparator());

            ToolStripMenuItem pairItem = new ToolStripMenuItem("Pair New Phone (QR + SAS)...");
            pairItem.Click += delegate { OpenPairingDialog(); };
            menu.Items.Add(pairItem);

            ToolStripMenuItem statusItem = new ToolStripMenuItem("Status & Fingerprints...");
            statusItem.Click += delegate { ShowStatusDialog(); };
            menu.Items.Add(statusItem);

            _pauseItem = new ToolStripMenuItem("Pause Remote Actions");
            _pauseItem.Click += delegate { TogglePause(); };
            menu.Items.Add(_pauseItem);

            ToolStripMenuItem revokeItem = new ToolStripMenuItem("Revoke Active Pairing...");
            revokeItem.Click += delegate { RevokeActivePairing(); };
            menu.Items.Add(revokeItem);

            ToolStripMenuItem logsItem = new ToolStripMenuItem("Open Logs Folder");
            logsItem.Click += delegate { OpenLogsFolder(); };
            menu.Items.Add(logsItem);

            menu.Items.Add(new ToolStripSeparator());

            ToolStripMenuItem panicItem = new ToolStripMenuItem("PANIC: Revoke All & Lock PC");
            panicItem.ForeColor = Color.DarkRed;
            panicItem.Font = new Font(menu.Font, FontStyle.Bold);
            panicItem.Click += delegate { InvokePanic(); };
            menu.Items.Add(panicItem);

            ToolStripMenuItem restartItem = new ToolStripMenuItem("Restart Desktop Agent");
            restartItem.Click += delegate { RestartAgent(); };
            menu.Items.Add(restartItem);

            menu.Items.Add(new ToolStripSeparator());

            ToolStripMenuItem exitItem = new ToolStripMenuItem("Exit Tray & Agent");
            exitItem.Click += delegate { ShutdownAll(); };
            menu.Items.Add(exitItem);

            _trayIcon = new NotifyIcon();
            _trayIcon.Icon = _iconRed;
            _trayIcon.Text = "Bridge Trust Core (Starting)";
            _trayIcon.ContextMenuStrip = menu;
            _trayIcon.DoubleClick += delegate { ShowStatusDialog(); };
            _trayIcon.Visible = true;

            EnsureAgentRunning();

            _pollTimer = new System.Windows.Forms.Timer();
            _pollTimer.Interval = 3000;
            _pollTimer.Tick += delegate { PollStatus(); };
            _pollTimer.Start();
            PollStatus();
        }

        private Icon CreateStatusIcon(Color fill)
        {
            using (Bitmap bmp = new Bitmap(16, 16))
            using (Graphics g = Graphics.FromImage(bmp))
            {
                g.SmoothingMode = SmoothingMode.AntiAlias;
                g.Clear(Color.Transparent);
                using (Brush b = new SolidBrush(fill))
                {
                    g.FillEllipse(b, 2, 2, 12, 12);
                }
                using (Pen p = new Pen(Color.White, 1.5f))
                {
                    g.DrawEllipse(p, 2, 2, 12, 12);
                }
                IntPtr hIcon = bmp.GetHicon();
                try
                {
                    return (Icon)Icon.FromHandle(hIcon).Clone();
                }
                finally
                {
                    DestroyIcon(hIcon);
                }
            }
        }

        private string ReadIpcToken()
        {
            try
            {
                string tokPath = Path.Combine(_stateDir, "ipc.token");
                if (File.Exists(tokPath))
                {
                    return File.ReadAllText(tokPath, Encoding.UTF8).Trim();
                }
            }
            catch { }
            return "";
        }

        internal Dictionary<string, object> CallIpc(string method, string path, string jsonBody)
        {
            string token = ReadIpcToken();
            HttpWebRequest req = (HttpWebRequest)WebRequest.Create(IpcBaseUrl + path);
            req.Method = method;
            req.Timeout = 8000;
            req.ContentType = "application/json";
            req.Headers["X-Bridge-IPC-Token"] = token;

            if (method == "POST")
            {
                byte[] bytes = Encoding.UTF8.GetBytes(string.IsNullOrEmpty(jsonBody) ? "{}" : jsonBody);
                req.ContentLength = bytes.Length;
                using (Stream reqStream = req.GetRequestStream())
                {
                    reqStream.Write(bytes, 0, bytes.Length);
                }
            }

            try
            {
                using (HttpWebResponse resp = (HttpWebResponse)req.GetResponse())
                using (StreamReader sr = new StreamReader(resp.GetResponseStream(), Encoding.UTF8))
                {
                    string raw = sr.ReadToEnd();
                    return _json.Deserialize<Dictionary<string, object>>(raw);
                }
            }
            catch (WebException wex)
            {
                if (wex.Response != null)
                {
                    using (StreamReader sr = new StreamReader(wex.Response.GetResponseStream(), Encoding.UTF8))
                    {
                        string errRaw = sr.ReadToEnd();
                        try
                        {
                            return _json.Deserialize<Dictionary<string, object>>(errRaw);
                        }
                        catch { }
                    }
                }
                throw;
            }
        }

        private void EnsureAgentRunning()
        {
            if (_isShuttingDown) return;

            // Do not double-spawn if agent IPC already responds cleanly
            try
            {
                Dictionary<string, object> existing = CallIpc("GET", "/status", null);
                if (existing != null) return;
            }
            catch { }

            if (_agentProcess != null && !_agentProcess.HasExited) return;

            string agentPath = Path.Combine(_desktopDir, "agent.js");
            if (!File.Exists(agentPath))
            {
                _trayIcon.ShowBalloonTip(4000, "Bridge Tray Error",
                    "Could not locate agent.js in " + _desktopDir, ToolTipIcon.Error);
                return;
            }

            try
            {
                ProcessStartInfo psi = new ProcessStartInfo();
                psi.FileName = "node";
                psi.Arguments = "\"" + agentPath + "\"";
                psi.WorkingDirectory = _rootDir;
                psi.UseShellExecute = false;
                psi.CreateNoWindow = true;
                psi.RedirectStandardOutput = true;
                psi.RedirectStandardError = true;

                Process proc = new Process();
                proc.StartInfo = psi;
                proc.EnableRaisingEvents = true;
                proc.OutputDataReceived += delegate { };
                proc.ErrorDataReceived += delegate { };
                proc.Exited += delegate { HandleAgentExited(proc); };
                proc.Start();
                proc.BeginOutputReadLine();
                proc.BeginErrorReadLine();

                _agentProcess = proc;
                _spawnedByUs = true;
            }
            catch (Exception ex)
            {
                _trayIcon.ShowBalloonTip(4000, "Failed to launch Node Agent", ex.Message, ToolTipIcon.Error);
            }
        }

        private void HandleAgentExited(Process proc)
        {
            if (_isShuttingDown || proc != _agentProcess) return;
            int code = 0;
            try { code = proc.ExitCode; } catch { }
            int waitMs = _restartBackoffMs;
            _restartBackoffMs = Math.Min(15000, _restartBackoffMs * 2);

            ThreadPool.QueueUserWorkItem(delegate
            {
                Thread.Sleep(waitMs);
                if (!_isShuttingDown)
                {
                    try
                    {
                        EnsureAgentRunning();
                    }
                    catch { }
                }
            });

            if (code != 0)
            {
                _trayIcon.ShowBalloonTip(3000, "Bridge Agent Restarting",
                    "Desktop agent exited (" + code + "); restarting automatically.", ToolTipIcon.Warning);
            }
        }

        private void PollStatus()
        {
            if (_isShuttingDown) return;
            try
            {
                Dictionary<string, object> st = CallIpc("GET", "/status", null);
                _lastStatus = st;
                _agentReachable = true;
                _restartBackoffMs = 1500;
                _relayConnected = GetBool(st, "relayConnected");
                _phoneConnected = GetBool(st, "phoneConnected");
                _isPaused = GetBool(st, "paused");

                _pauseItem.Text = _isPaused ? "Resume Remote Actions" : "Pause Remote Actions";

                if (_relayConnected && _phoneConnected && !_isPaused)
                {
                    _trayIcon.Icon = _iconGreen;
                    string peer = GetStr(st, "peerPhoneId");
                    _headerItem.Text = "Connected · " + (string.IsNullOrEmpty(peer) ? "Paired" : peer);
                    _trayIcon.Text = "Bridge: Connected & Active";
                }
                else if (_relayConnected)
                {
                    _trayIcon.Icon = _iconAmber;
                    _headerItem.Text = _isPaused ? "Relay Online · PAUSED" : "Relay Online · Phone Offline";
                    _trayIcon.Text = _isPaused ? "Bridge: Remote Actions Paused" : "Bridge: Waiting for Phone";
                }
                else
                {
                    _trayIcon.Icon = _iconRed;
                    _headerItem.Text = "Agent Running · Relay Offline";
                    _trayIcon.Text = "Bridge: Relay Offline";
                }
            }
            catch
            {
                _agentReachable = false;
                _relayConnected = false;
                _phoneConnected = false;
                _trayIcon.Icon = _iconRed;
                _headerItem.Text = "Desktop Agent Offline";
                _trayIcon.Text = "Bridge: Agent Offline";
            }
        }

        private void TogglePause()
        {
            try
            {
                CallIpc("POST", _isPaused ? "/resume" : "/pause", "{}");
                PollStatus();
            }
            catch (Exception ex)
            {
                MessageBox.Show("Failed toggling pause state: " + ex.Message, "Bridge", MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
        }

        private void RevokeActivePairing()
        {
            string peer = _lastStatus != null ? GetStr(_lastStatus, "peerPhoneId") : "";
            if (string.IsNullOrEmpty(peer))
            {
                MessageBox.Show("No active paired phone to revoke.", "Bridge Trust Core", MessageBoxButtons.OK, MessageBoxIcon.Information);
                return;
            }
            DialogResult res = MessageBox.Show(
                "Revoke cryptographic pairing with phone \"" + peer + "\"?",
                "Confirm Revocation",
                MessageBoxButtons.YesNo,
                MessageBoxIcon.Warning);
            if (res != DialogResult.Yes) return;

            try
            {
                CallIpc("POST", "/pair/revoke", "{\"phoneId\":\"" + peer + "\"}");
                PollStatus();
                MessageBox.Show("Pairing revoked cleanly.", "Bridge Trust Core", MessageBoxButtons.OK, MessageBoxIcon.Information);
            }
            catch (Exception ex)
            {
                MessageBox.Show("Revoke failed: " + ex.Message, "Bridge", MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
        }

        private void InvokePanic()
        {
            DialogResult res = MessageBox.Show(
                "PANIC MODE will immediately:\n\n" +
                "1. Revoke ALL paired phone keys on Relay & Desktop\n" +
                "2. Stop all streams & pause remote control\n" +
                "3. Lock Windows workstation\n\nProceed?",
                "Bridge Security Panic",
                MessageBoxButtons.YesNo,
                MessageBoxIcon.Exclamation);
            if (res != DialogResult.Yes) return;

            try
            {
                CallIpc("POST", "/panic", "{}");
                PollStatus();
            }
            catch (Exception ex)
            {
                MessageBox.Show("Panic call failed: " + ex.Message, "Bridge", MessageBoxButtons.OK, MessageBoxIcon.Error);
            }
        }

        private void OpenLogsFolder()
        {
            string logsDir = Path.Combine(_stateDir, "logs");
            Directory.CreateDirectory(logsDir);
            Process.Start("explorer.exe", logsDir);
        }

        private void RestartAgent()
        {
            try
            {
                if (_agentProcess != null && !_agentProcess.HasExited)
                {
                    _agentProcess.Kill();
                }
            }
            catch { }
            _agentProcess = null;
            EnsureAgentRunning();
            PollStatus();
        }

        private void ShutdownAll()
        {
            _isShuttingDown = true;
            _pollTimer.Stop();
            _trayIcon.Visible = false;
            try
            {
                if (_spawnedByUs && _agentProcess != null && !_agentProcess.HasExited)
                {
                    _agentProcess.Kill();
                }
            }
            catch { }
            ExitThread();
        }

        private void ShowStatusDialog()
        {
            PollStatus();
            StringBuilder sb = new StringBuilder();
            if (!_agentReachable || _lastStatus == null)
            {
                sb.AppendLine("Desktop Agent is currently offline / starting.");
            }
            else
            {
                sb.AppendLine("Device ID:       " + GetStr(_lastStatus, "deviceId"));
                sb.AppendLine("Key Fingerprint: " + GetStr(_lastStatus, "keyFingerprint"));
                sb.AppendLine("Relay Connected: " + _relayConnected);
                sb.AppendLine("Phone Online:    " + _phoneConnected);
                sb.AppendLine("Remote Paused:   " + _isPaused);
                sb.AppendLine("Active Phone:    " + GetStr(_lastStatus, "peerPhoneId"));
                sb.AppendLine("Pending Hooks:   " + GetStr(_lastStatus, "pendingCount"));
            }
            MessageBox.Show(sb.ToString(), "Bridge Trust Core Status", MessageBoxButtons.OK, MessageBoxIcon.Information);
        }

        private void OpenPairingDialog()
        {
            PairingForm form = new PairingForm(this);
            form.ShowDialog();
            PollStatus();
        }

        internal static bool GetBool(Dictionary<string, object> d, string k)
        {
            object v;
            if (d != null && d.TryGetValue(k, out v) && v != null)
            {
                return Convert.ToBoolean(v);
            }
            return false;
        }

        internal static string GetStr(Dictionary<string, object> d, string k)
        {
            object v;
            if (d != null && d.TryGetValue(k, out v) && v != null)
            {
                return Convert.ToString(v);
            }
            return "";
        }
    }

    internal sealed class PairingForm : Form
    {
        private readonly TrayAppContext _ctx;
        private readonly PictureBox _qrBox;
        private readonly Label _statusLabel;
        private readonly Label _sasLabel;
        private readonly Button _copyUriBtn;
        private readonly Button _confirmBtn;
        private readonly Button _abortBtn;
        private readonly System.Windows.Forms.Timer _stateTimer;

        private string _qrUri = "";

        public PairingForm(TrayAppContext ctx)
        {
            _ctx = ctx;
            Text = "Bridge — Pair Phone via QR + SAS";
            Size = new Size(440, 560);
            FormBorderStyle = FormBorderStyle.FixedDialog;
            MaximizeBox = false;
            StartPosition = FormStartPosition.CenterScreen;
            BackColor = Color.FromArgb(250, 248, 245);

            _statusLabel = new Label();
            _statusLabel.Text = "Generating cryptographic pairing ticket...";
            _statusLabel.Location = new Point(20, 16);
            _statusLabel.Size = new Size(384, 40);
            _statusLabel.Font = new Font("Segoe UI", 9.5f, FontStyle.Regular);
            Controls.Add(_statusLabel);

            _qrBox = new PictureBox();
            _qrBox.Location = new Point(70, 64);
            _qrBox.Size = new Size(280, 280);
            _qrBox.SizeMode = PictureBoxSizeMode.Zoom;
            _qrBox.BorderStyle = BorderStyle.FixedSingle;
            _qrBox.BackColor = Color.White;
            Controls.Add(_qrBox);

            _sasLabel = new Label();
            _sasLabel.Text = "SAS: --- ---";
            _sasLabel.Location = new Point(20, 356);
            _sasLabel.Size = new Size(384, 52);
            _sasLabel.TextAlign = ContentAlignment.MiddleCenter;
            _sasLabel.Font = new Font("Consolas", 20f, FontStyle.Bold);
            _sasLabel.ForeColor = Color.FromArgb(194, 101, 42);
            Controls.Add(_sasLabel);

            _copyUriBtn = new Button();
            _copyUriBtn.Text = "Copy bridge://pair URI";
            _copyUriBtn.Location = new Point(24, 420);
            _copyUriBtn.Size = new Size(376, 34);
            _copyUriBtn.Enabled = false;
            _copyUriBtn.Click += delegate
            {
                if (!string.IsNullOrEmpty(_qrUri))
                {
                    Clipboard.SetText(_qrUri);
                    _statusLabel.Text = "Copied pairing URI to clipboard.";
                }
            };
            Controls.Add(_copyUriBtn);

            _confirmBtn = new Button();
            _confirmBtn.Text = "Confirm SAS Matches";
            _confirmBtn.Location = new Point(24, 464);
            _confirmBtn.Size = new Size(220, 40);
            _confirmBtn.BackColor = Color.FromArgb(194, 101, 42);
            _confirmBtn.ForeColor = Color.White;
            _confirmBtn.FlatStyle = FlatStyle.Flat;
            _confirmBtn.Enabled = false;
            _confirmBtn.Click += delegate { ConfirmSas(); };
            Controls.Add(_confirmBtn);

            _abortBtn = new Button();
            _abortBtn.Text = "Cancel / Abort";
            _abortBtn.Location = new Point(256, 464);
            _abortBtn.Size = new Size(144, 40);
            _abortBtn.Click += delegate
            {
                try { _ctx.CallIpc("POST", "/pair/abort", "{}"); } catch { }
                Close();
            };
            Controls.Add(_abortBtn);

            _stateTimer = new System.Windows.Forms.Timer();
            _stateTimer.Interval = 1000;
            _stateTimer.Tick += delegate { PollPairingState(); };

            Load += delegate { StartPairing(); };
            FormClosing += delegate { _stateTimer.Stop(); };
        }

        private void StartPairing()
        {
            try
            {
                Dictionary<string, object> res = _ctx.CallIpc("POST", "/pair/start", "{}");
                if (!TrayAppContext.GetBool(res, "ok"))
                {
                    _statusLabel.Text = "Error: " + TrayAppContext.GetStr(res, "error");
                    return;
                }
                _qrUri = TrayAppContext.GetStr(res, "qrUri");
                string dataUrl = TrayAppContext.GetStr(res, "qrDataUrl");
                const string prefix = "data:image/png;base64,";
                if (dataUrl.StartsWith(prefix, StringComparison.OrdinalIgnoreCase))
                {
                    byte[] pngBytes = Convert.FromBase64String(dataUrl.Substring(prefix.Length));
                    using (MemoryStream ms = new MemoryStream(pngBytes))
                    {
                        _qrBox.Image = Image.FromStream(ms);
                    }
                }
                _copyUriBtn.Enabled = true;
                _statusLabel.Text = "Scan this QR code in Bridge Remote (Settings -> Scan Laptop QR).";
                _stateTimer.Start();
            }
            catch (Exception ex)
            {
                _statusLabel.Text = "Cannot start pairing: " + ex.Message;
            }
        }

        private void PollPairingState()
        {
            try
            {
                Dictionary<string, object> st = _ctx.CallIpc("GET", "/pair/state", null);
                string status = TrayAppContext.GetStr(st, "status");
                if (status == "awaiting_sas")
                {
                    string sas = TrayAppContext.GetStr(st, "sas");
                    string phoneName = TrayAppContext.GetStr(st, "phoneName");
                    _sasLabel.Text = sas.Length == 6 ? (sas.Substring(0, 3) + " " + sas.Substring(3, 3)) : sas;
                    _statusLabel.Text = "Phone connected (" + phoneName + "). Verify this 6-digit SAS matches both screens:";
                    _confirmBtn.Enabled = true;
                }
                else if (status == "bound")
                {
                    _stateTimer.Stop();
                    _statusLabel.Text = "Pairing cryptographically bound!";
                    MessageBox.Show("Paired successfully with " + TrayAppContext.GetStr(st, "phoneName"),
                        "Bridge Pairing Complete", MessageBoxButtons.OK, MessageBoxIcon.Information);
                    Close();
                }
                else if (status == "error" || status == "aborted")
                {
                    _stateTimer.Stop();
                    _statusLabel.Text = "Pairing stopped: " + TrayAppContext.GetStr(st, "error");
                    _confirmBtn.Enabled = false;
                }
            }
            catch { }
        }

        private void ConfirmSas()
        {
            try
            {
                _confirmBtn.Enabled = false;
                Dictionary<string, object> res = _ctx.CallIpc("POST", "/pair/confirm", "{}");
                if (!TrayAppContext.GetBool(res, "ok"))
                {
                    _statusLabel.Text = "Confirm failed: " + TrayAppContext.GetStr(res, "error");
                    _confirmBtn.Enabled = true;
                }
                else
                {
                    _statusLabel.Text = "Confirmed! Waiting for phone & relay binding...";
                }
            }
            catch (Exception ex)
            {
                _statusLabel.Text = "Confirm error: " + ex.Message;
                _confirmBtn.Enabled = true;
            }
        }
    }
}
