using System;
using System.Collections.Generic;
using System.IO;
using System.Text;
using System.Threading;
using System.Windows.Forms;
using Microsoft.Win32;
using Windows.Foundation;
using Windows.UI.Notifications;
using Windows.UI.Notifications.Management;

namespace BridgeDesktop
{
    class BridgeMonitor
    {
        private static readonly object stdoutLock = new object();
        private static PowerLineStatus lastPowerLine;
        private static bool lowBatteryNotified = false;
        private static HashSet<uint> seenToastIds = new HashSet<uint>();
        private static UserNotificationListener listener = null;
        private static bool toastMirrorAllowed = false;

        private static string EscapeJson(string s)
        {
            if (s == null) return "";
            StringBuilder sb = new StringBuilder(s.Length + 8);
            for (int i = 0; i < s.Length; i++)
            {
                char c = s[i];
                if (c == '\\') sb.Append("\\\\");
                else if (c == '\"') sb.Append("\\\"");
                else if (c == '\b') sb.Append("\\b");
                else if (c == '\f') sb.Append("\\f");
                else if (c == '\n') sb.Append("\\n");
                else if (c == '\r') sb.Append("\\r");
                else if (c == '\t') sb.Append("\\t");
                else if (c < ' ') sb.Append(string.Format("\\u{0:x4}", (int)c));
                else sb.Append(c);
            }
            return sb.ToString();
        }

        private static long NowMs()
        {
            return (long)(DateTime.UtcNow - new DateTime(1970, 1, 1, 0, 0, 0, DateTimeKind.Utc)).TotalMilliseconds;
        }

        private static void EmitLaptopEvent(string kind, string title, string body, string priority)
        {
            string host = Environment.MachineName;
            string json = string.Format(
                "{{\"event\":\"laptop.state\",\"kind\":\"{0}\",\"title\":\"{1}\",\"body\":\"{2}\",\"priority\":\"{3}\",\"host\":\"{4}\",\"ts\":{5}}}",
                EscapeJson(kind),
                EscapeJson(title),
                EscapeJson(body),
                EscapeJson(priority),
                EscapeJson(host),
                NowMs()
            );
            lock (stdoutLock)
            {
                Console.WriteLine(json);
                Console.Out.Flush();
            }
        }

        private static void EmitWindowsToast(uint id, string appName, string title, string body)
        {
            string json = string.Format(
                "{{\"event\":\"windows.toast\",\"id\":{0},\"app\":\"{1}\",\"title\":\"{2}\",\"body\":\"{3}\",\"ts\":{4}}}",
                id,
                EscapeJson(appName),
                EscapeJson(title),
                EscapeJson(body),
                NowMs()
            );
            lock (stdoutLock)
            {
                Console.WriteLine(json);
                Console.Out.Flush();
            }
        }

        private static void OnSessionSwitch(object sender, SessionSwitchEventArgs e)
        {
            string host = Environment.MachineName;
            if (e.Reason == SessionSwitchReason.SessionUnlock)
            {
                EmitLaptopEvent(
                    "unlocked",
                    "🔓 Laptop Unlocked",
                    "Session unlocked on " + host + " at " + DateTime.Now.ToString("hh:mm tt"),
                    "high"
                );
            }
            else if (e.Reason == SessionSwitchReason.SessionLock)
            {
                EmitLaptopEvent(
                    "locked",
                    "🔒 Laptop Locked",
                    "Screen locked on " + host + " at " + DateTime.Now.ToString("hh:mm tt"),
                    "normal"
                );
            }
            else if (e.Reason == SessionSwitchReason.RemoteConnect)
            {
                EmitLaptopEvent(
                    "remote_connect",
                    "🖥️ Remote Desktop Connected",
                    "RDP session connected to " + host,
                    "high"
                );
            }
        }

        private static void OnPowerModeChanged(object sender, PowerModeChangedEventArgs e)
        {
            if (e.Mode == PowerModes.Suspend)
            {
                EmitLaptopEvent("sleeping", "💤 Laptop Sleeping", Environment.MachineName + " entered sleep mode", "normal");
            }
            else if (e.Mode == PowerModes.Resume)
            {
                EmitLaptopEvent("awake", "⚡ Laptop Woke Up", Environment.MachineName + " resumed from sleep", "normal");
            }
            else if (e.Mode == PowerModes.StatusChange)
            {
                CheckPowerStatus(true);
            }
        }

        private static void CheckPowerStatus(bool emitChange)
        {
            try
            {
                PowerStatus ps = SystemInformation.PowerStatus;
                int pct = (int)Math.Round(ps.BatteryLifePercent * 100f);
                if (pct > 100) pct = 100;

                if (emitChange && ps.PowerLineStatus != lastPowerLine)
                {
                    lastPowerLine = ps.PowerLineStatus;
                    if (ps.PowerLineStatus == PowerLineStatus.Online)
                    {
                        lowBatteryNotified = false;
                        EmitLaptopEvent("power_ac", "🔌 Charger Connected", "Laptop plugged in (" + pct + "% battery)", "normal");
                    }
                    else if (ps.PowerLineStatus == PowerLineStatus.Offline)
                    {
                        EmitLaptopEvent("power_battery", "🔋 On Battery Power", "Charger unplugged (" + pct + "% remaining)", "normal");
                    }
                }
                else
                {
                    lastPowerLine = ps.PowerLineStatus;
                }

                if (ps.PowerLineStatus == PowerLineStatus.Offline && pct > 0 && pct <= 20 && !lowBatteryNotified)
                {
                    lowBatteryNotified = true;
                    EmitLaptopEvent("battery_low", "🪫 Low Laptop Battery (" + pct + "%)", "Plug in charger on " + Environment.MachineName, "high");
                }
                else if (pct >= 25 || ps.PowerLineStatus == PowerLineStatus.Online)
                {
                    lowBatteryNotified = false;
                }
            }
            catch { }
        }

        private static T WaitWinRt<T>(IAsyncOperation<T> op, int timeoutMs)
        {
            if (op == null) return default(T);
            using (ManualResetEventSlim done = new ManualResetEventSlim(false))
            {
                op.Completed = delegate(IAsyncOperation<T> sender, AsyncStatus status)
                {
                    try { done.Set(); } catch { }
                };
                if (op.Status == AsyncStatus.Started)
                {
                    done.Wait(timeoutMs);
                }
                if (op.Status == AsyncStatus.Completed)
                {
                    return op.GetResults();
                }
                return default(T);
            }
        }

        private static void InitToastListener()
        {
            try
            {
                listener = UserNotificationListener.Current;
                if (listener == null) return;
                UserNotificationListenerAccessStatus status = WaitWinRt(listener.RequestAccessAsync(), 5000);
                toastMirrorAllowed = (status == UserNotificationListenerAccessStatus.Allowed);
                if (!toastMirrorAllowed) return;

                // Snapshot initial notifications so we don't spam historical notifications on boot
                IReadOnlyList<UserNotification> initial = WaitWinRt(listener.GetNotificationsAsync(NotificationKinds.Toast), 5000);
                if (initial != null)
                {
                    foreach (UserNotification n in initial)
                    {
                        seenToastIds.Add(n.Id);
                    }
                }
            }
            catch
            {
                toastMirrorAllowed = false;
            }
        }

        private static void PollNewToasts()
        {
            if (!toastMirrorAllowed || listener == null) return;
            try
            {
                IReadOnlyList<UserNotification> list = WaitWinRt(listener.GetNotificationsAsync(NotificationKinds.Toast), 3000);
                if (list == null) return;

                HashSet<uint> activeIds = new HashSet<uint>();
                foreach (UserNotification n in list)
                {
                    activeIds.Add(n.Id);
                    if (!seenToastIds.Contains(n.Id))
                    {
                        seenToastIds.Add(n.Id);

                        string appName = "Windows";
                        try
                        {
                            if (n.AppInfo != null && n.AppInfo.DisplayInfo != null && !string.IsNullOrEmpty(n.AppInfo.DisplayInfo.DisplayName))
                            {
                                appName = n.AppInfo.DisplayInfo.DisplayName;
                            }
                        }
                        catch { }

                        // Avoid infinite loop if Bridge's own notification appears
                        if (appName.IndexOf("Bridge", StringComparison.OrdinalIgnoreCase) >= 0) continue;

                        List<string> lines = new List<string>();
                        try
                        {
                            NotificationBinding binding = null;
                            if (n.Notification != null && n.Notification.Visual != null)
                            {
                                binding = n.Notification.Visual.GetBinding(KnownNotificationBindings.ToastGeneric);
                                if (binding == null && n.Notification.Visual.Bindings.Count > 0)
                                {
                                    binding = n.Notification.Visual.Bindings[0];
                                }
                            }
                            if (binding != null)
                            {
                                IReadOnlyList<AdaptiveNotificationText> textElements = binding.GetTextElements();
                                if (textElements != null)
                                {
                                    foreach (AdaptiveNotificationText te in textElements)
                                    {
                                        if (!string.IsNullOrWhiteSpace(te.Text))
                                        {
                                            lines.Add(te.Text.Trim());
                                        }
                                    }
                                }
                            }
                        }
                        catch { }

                        string title = lines.Count > 0 ? lines[0] : appName;
                        string body = "";
                        if (lines.Count > 1)
                        {
                            body = string.Join(" — ", lines.GetRange(1, lines.Count - 1).ToArray());
                        }

                        // Filter out our own Antigravity hook toast prompts if already forwarded directly via approval UI
                        if (title.IndexOf("Antigravity — Requesting your permission", StringComparison.OrdinalIgnoreCase) >= 0)
                        {
                            continue;
                        }

                        EmitWindowsToast(n.Id, appName, title, body);
                    }
                }

                // Prune dismissed IDs cleanly
                seenToastIds.IntersectWith(activeIds);
            }
            catch { }
        }

        [System.Runtime.InteropServices.DllImport("user32.dll", SetLastError = true)]
        private static extern bool AddClipboardFormatListener(IntPtr hwnd);
        [System.Runtime.InteropServices.DllImport("user32.dll", SetLastError = true)]
        private static extern bool RemoveClipboardFormatListener(IntPtr hwnd);
        [System.Runtime.InteropServices.DllImport("user32.dll")]
        private static extern bool IsClipboardFormatAvailable(uint format);
        [System.Runtime.InteropServices.DllImport("user32.dll", CharSet = System.Runtime.InteropServices.CharSet.Unicode)]
        private static extern uint RegisterClipboardFormat(string lpszFormat);

        private sealed class ClipboardWatcherForm : Form
        {
            private const int WM_CLIPBOARDUPDATE = 0x031D;
            private readonly uint _cfExclude;
            private readonly uint _cfHistory;
            private string _lastClip = "";

            public ClipboardWatcherForm()
            {
                _cfExclude = RegisterClipboardFormat("ExcludeClipboardContentFromMonitorProcessing");
                _cfHistory = RegisterClipboardFormat("CanIncludeInClipboardHistory");
                ShowInTaskbar = false;
                WindowState = FormWindowState.Minimized;
                FormBorderStyle = FormBorderStyle.None;
                Size = new System.Drawing.Size(0, 0);
            }

            protected override void SetVisibleCore(bool value)
            {
                // Keep form completely invisible while retaining HWND for WM_CLIPBOARDUPDATE
                if (!IsHandleCreated) CreateHandle();
                base.SetVisibleCore(false);
            }

            protected override void OnHandleCreated(EventArgs e)
            {
                base.OnHandleCreated(e);
                try { AddClipboardFormatListener(Handle); } catch { }
            }

            protected override void WndProc(ref Message m)
            {
                if (m.Msg == WM_CLIPBOARDUPDATE)
                {
                    HandleClipboardChanged();
                }
                base.WndProc(ref m);
            }

            protected override void OnHandleDestroyed(EventArgs e)
            {
                try { RemoveClipboardFormatListener(Handle); } catch { }
                base.OnHandleDestroyed(e);
            }

            private void HandleClipboardChanged()
            {
                try
                {
                    if (_cfExclude != 0 && IsClipboardFormatAvailable(_cfExclude)) return;
                    if (_cfHistory != 0 && IsClipboardFormatAvailable(_cfHistory))
                    {
                        IDataObject dataObj = Clipboard.GetDataObject();
                        if (dataObj != null && dataObj.GetDataPresent("CanIncludeInClipboardHistory"))
                        {
                            MemoryStream ms = dataObj.GetData("CanIncludeInClipboardHistory") as MemoryStream;
                            if (ms != null && ms.Length >= 4)
                            {
                                byte[] buf = ms.ToArray();
                                if (BitConverter.ToInt32(buf, 0) == 0) return;
                            }
                        }
                    }
                    if (!Clipboard.ContainsText()) return;
                    string text = Clipboard.GetText();
                    if (string.IsNullOrEmpty(text) || text.Length > 100000 || text == _lastClip) return;
                    _lastClip = text;
                    string json = string.Format(
                        "{{\"event\":\"clipboard.changed\",\"text\":\"{0}\",\"ts\":{1}}}",
                        EscapeJson(text),
                        NowMs()
                    );
                    lock (stdoutLock)
                    {
                        Console.WriteLine(json);
                        Console.Out.Flush();
                    }
                }
                catch { }
            }
        }

        [STAThread]
        static void Main()
        {
            Console.OutputEncoding = Encoding.UTF8;
            CheckPowerStatus(false);
            InitToastListener();

            ClipboardWatcherForm clipForm = new ClipboardWatcherForm();
            SystemEvents.SessionSwitch += OnSessionSwitch;
            SystemEvents.PowerModeChanged += OnPowerModeChanged;

            // Background stdin EOF watcher so monitor closes cleanly when parent Agent exits
            Thread stdinWatcher = new Thread(() =>
            {
                try
                {
                    while (Console.In.ReadLine() != null) { }
                }
                catch { }
                Application.Exit();
            });
            stdinWatcher.IsBackground = true;
            stdinWatcher.Start();

            // Periodic Toast + Battery monitor timer (low-overhead 1.5s poll inside native message loop)
            System.Windows.Forms.Timer pollTimer = new System.Windows.Forms.Timer();
            pollTimer.Interval = 1500;
            int tickCount = 0;
            pollTimer.Tick += (s, e) =>
            {
                PollNewToasts();
                tickCount++;
                if (tickCount % 10 == 0)
                {
                    CheckPowerStatus(false);
                }
            };
            pollTimer.Start();

            EmitLaptopEvent("monitor_ready", "Monitor Active", "OS session & notification listener online (Toasts=" + toastMirrorAllowed + ")", "debug");

            Application.Run(clipForm);

            SystemEvents.SessionSwitch -= OnSessionSwitch;
            SystemEvents.PowerModeChanged -= OnPowerModeChanged;
        }
    }
}
