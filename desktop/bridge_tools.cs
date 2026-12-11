using System;
using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.IO;
using System.Net.Sockets;
using System.Runtime.InteropServices;
using System.Threading;
using System.Windows.Forms;

namespace BridgeDesktop
{
    class Program
    {
        [DllImport("user32.dll")]
        public static extern bool SetProcessDPIAware();
        [DllImport("user32.dll")]
        private static extern bool EnumWindows(EnumWindowsProc lpEnumFunc, IntPtr lParam);
        [DllImport("user32.dll")]
        private static extern bool IsWindowVisible(IntPtr hWnd);
        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        private static extern int GetWindowTextLength(IntPtr hWnd);
        [DllImport("user32.dll", CharSet = CharSet.Unicode)]
        private static extern int GetWindowText(IntPtr hWnd, System.Text.StringBuilder lpString, int nMaxCount);
        [DllImport("user32.dll")]
        private static extern uint GetWindowThreadProcessId(IntPtr hWnd, out uint lpdwProcessId);
        [DllImport("user32.dll")]
        private static extern bool IsHungAppWindow(IntPtr hWnd);
        [DllImport("user32.dll", CharSet = CharSet.Auto)]
        private static extern IntPtr SendMessageTimeout(IntPtr hWnd, uint Msg, IntPtr wParam, IntPtr lParam, uint fuFlags, uint uTimeout, out IntPtr lpdwResult);
        [DllImport("user32.dll")]
        private static extern void mouse_event(uint dwFlags, int dx, int dy, uint dwData, UIntPtr dwExtraInfo);

        private delegate bool EnumWindowsProc(IntPtr hWnd, IntPtr lParam);

        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool OpenClipboard(IntPtr hWnd);
        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool CloseClipboard();
        [DllImport("user32.dll", SetLastError = true)]
        public static extern bool EmptyClipboard();
        [DllImport("user32.dll", SetLastError = true)]
        public static extern IntPtr SetClipboardData(uint uFormat, IntPtr hMem);
        [DllImport("user32.dll", SetLastError = true)]
        public static extern IntPtr GetClipboardData(uint uFormat);
        [DllImport("kernel32.dll", SetLastError = true)]
        public static extern IntPtr GlobalAlloc(uint uFlags, UIntPtr dwBytes);
        [DllImport("kernel32.dll", SetLastError = true)]
        public static extern IntPtr GlobalLock(IntPtr hMem);
        [DllImport("kernel32.dll", SetLastError = true)]
        public static extern bool GlobalUnlock(IntPtr hMem);

        public const uint CF_UNICODETEXT = 13;
        public const uint GMEM_MOVEABLE = 0x0002;

        public static bool SetClipboardText(string text)
        {
            if (text == null) text = "";
            byte[] bytes = System.Text.Encoding.Unicode.GetBytes(text + "\0");
            for (int i = 0; i < 30; i++)
            {
                if (OpenClipboard(IntPtr.Zero))
                {
                    try
                    {
                        EmptyClipboard();
                        IntPtr hGlobal = GlobalAlloc(GMEM_MOVEABLE, (UIntPtr)bytes.Length);
                        if (hGlobal == IntPtr.Zero) return false;
                        IntPtr pGlobal = GlobalLock(hGlobal);
                        Marshal.Copy(bytes, 0, pGlobal, bytes.Length);
                        GlobalUnlock(hGlobal);
                        SetClipboardData(CF_UNICODETEXT, hGlobal);
                        return true;
                    }
                    finally
                    {
                        CloseClipboard();
                    }
                }
                Thread.Sleep(30);
            }
            return false;
        }

        public static string GetClipboardText()
        {
            for (int i = 0; i < 30; i++)
            {
                if (OpenClipboard(IntPtr.Zero))
                {
                    try
                    {
                        IntPtr handle = GetClipboardData(CF_UNICODETEXT);
                        if (handle == IntPtr.Zero) return "";
                        IntPtr pGlobal = GlobalLock(handle);
                        if (pGlobal == IntPtr.Zero) return "";
                        try
                        {
                            return Marshal.PtrToStringUni(pGlobal);
                        }
                        finally
                        {
                            GlobalUnlock(handle);
                        }
                    }
                    finally
                    {
                        CloseClipboard();
                    }
                }
                Thread.Sleep(30);
            }
            return "";
        }

        private static void WriteUInt32BE(Stream stream, uint val)
        {
            byte[] b = new byte[4];
            b[0] = (byte)((val >> 24) & 0xFF);
            b[1] = (byte)((val >> 16) & 0xFF);
            b[2] = (byte)((val >> 8) & 0xFF);
            b[3] = (byte)(val & 0xFF);
            stream.Write(b, 0, 4);
        }

        private static volatile bool streamRunning = true;

        private static int RunScreenStream(int tcpPort, int fps, int maxWidth, int quality)
        {
            streamRunning = true;
            Thread stopWatcher = new Thread(() =>
            {
                try
                {
                    string line;
                    while ((line = Console.In.ReadLine()) != null)
                    {
                        if (line.Trim().Equals("STOP", StringComparison.OrdinalIgnoreCase))
                        {
                            streamRunning = false;
                            break;
                        }
                    }
                }
                catch { }
                streamRunning = false;
            });
            stopWatcher.IsBackground = true;
            stopWatcher.Start();

            int frameIntervalMs = Math.Max(30, 1000 / Math.Max(1, Math.Min(30, fps)));
            ImageCodecInfo jpegEncoder = GetEncoder(ImageFormat.Jpeg);
            EncoderParameters encoderParams = new EncoderParameters(1);
            encoderParams.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, (long)quality);

            using (TcpClient client = new TcpClient("127.0.0.1", tcpPort))
            using (NetworkStream netStream = client.GetStream())
            {
                client.NoDelay = true;
                Rectangle bounds = Screen.PrimaryScreen.Bounds;
                double scale = Math.Min(1.0, (double)maxWidth / bounds.Width);
                int newW = Math.Max(1, (int)(bounds.Width * scale));
                int newH = Math.Max(1, (int)(bounds.Height * scale));

                using (Bitmap rawBmp = new Bitmap(bounds.Width, bounds.Height, PixelFormat.Format24bppRgb))
                using (Graphics rawG = Graphics.FromImage(rawBmp))
                using (Bitmap resized = new Bitmap(newW, newH, PixelFormat.Format24bppRgb))
                using (Graphics resG = Graphics.FromImage(resized))
                using (MemoryStream ms = new MemoryStream(65536))
                {
                    resG.InterpolationMode = InterpolationMode.Bilinear;
                    while (streamRunning)
                    {
                        long tStart = Environment.TickCount;
                        try
                        {
                            rawG.CopyFromScreen(bounds.Location, Point.Empty, bounds.Size);
                            resG.DrawImage(rawBmp, 0, 0, newW, newH);
                            ms.SetLength(0);
                            if (jpegEncoder != null)
                            {
                                resized.Save(ms, jpegEncoder, encoderParams);
                            }
                            else
                            {
                                resized.Save(ms, ImageFormat.Jpeg);
                            }

                            byte[] jpegBytes = ms.ToArray();
                            WriteUInt32BE(netStream, (uint)jpegBytes.Length);
                            netStream.Write(jpegBytes, 0, jpegBytes.Length);
                            netStream.Flush();
                        }
                        catch (IOException)
                        {
                            // Local receiver closed
                            break;
                        }
                        catch (SocketException)
                        {
                            break;
                        }
                        catch (System.ComponentModel.Win32Exception)
                        {
                            // Lock screen / Secure Desktop active; wait calmly and retry
                            Thread.Sleep(500);
                            continue;
                        }
                        catch
                        {
                            Thread.Sleep(250);
                        }

                        int elapsed = unchecked(Environment.TickCount - (int)tStart);
                        int sleepMs = frameIntervalMs - elapsed;
                        if (sleepMs > 0 && streamRunning)
                        {
                            Thread.Sleep(sleepMs);
                        }
                    }
                }
            }
            return 0;
        }

        [STAThread]
        static int Main(string[] args)
        {
            SetProcessDPIAware();
            Console.InputEncoding = System.Text.Encoding.UTF8;
            Console.OutputEncoding = System.Text.Encoding.UTF8;

            if (args.Length == 0)
            {
                Console.WriteLine("Usage: bridge_native.exe <screenshot|stream-screen|get-clipboard|set-clipboard> [args...]");
                return 1;
            }

            string cmd = args[0].ToLowerInvariant();
            try
            {
                if (cmd == "stream-screen")
                {
                    int port = args.Length > 1 ? int.Parse(args[1]) : 0;
                    int fps = args.Length > 2 ? int.Parse(args[2]) : 15;
                    int maxWidth = args.Length > 3 ? int.Parse(args[3]) : 854;
                    int quality = args.Length > 4 ? int.Parse(args[4]) : 55;
                    if (port <= 0) return 1;
                    return RunScreenStream(port, fps, maxWidth, quality);
                }
                else if (cmd == "screenshot" || cmd == "peek")
                {
                    int maxWidth = 1024;
                    int quality = 65;
                    if (args.Length > 1) int.TryParse(args[1], out maxWidth);
                    if (args.Length > 2) int.TryParse(args[2], out quality);
                    if (maxWidth <= 0) maxWidth = 1024;
                    if (quality <= 0 || quality > 100) quality = 65;

                    Rectangle bounds = Screen.PrimaryScreen.Bounds;
                    using (Bitmap bmp = new Bitmap(bounds.Width, bounds.Height))
                    {
                        using (Graphics g = Graphics.FromImage(bmp))
                        {
                            g.CopyFromScreen(bounds.Location, Point.Empty, bounds.Size);
                        }

                        double scale = Math.Min(1.0, (double)maxWidth / bounds.Width);
                        int newW = (int)(bounds.Width * scale);
                        int newH = (int)(bounds.Height * scale);

                        using (Bitmap resized = new Bitmap(newW, newH))
                        {
                            using (Graphics rg = Graphics.FromImage(resized))
                            {
                                rg.InterpolationMode = InterpolationMode.Bilinear;
                                rg.DrawImage(bmp, 0, 0, newW, newH);
                            }

                            ImageCodecInfo jpegEncoder = GetEncoder(ImageFormat.Jpeg);
                            EncoderParameters encoderParams = new EncoderParameters(1);
                            encoderParams.Param[0] = new EncoderParameter(System.Drawing.Imaging.Encoder.Quality, (long)quality);

                            using (MemoryStream ms = new MemoryStream())
                            {
                                if (jpegEncoder != null)
                                {
                                    resized.Save(ms, jpegEncoder, encoderParams);
                                }
                                else
                                {
                                    resized.Save(ms, ImageFormat.Jpeg);
                                }
                                string b64 = Convert.ToBase64String(ms.ToArray());
                                Console.Write(b64);
                            }
                        }
                    }
                    return 0;
                }
                else if (cmd == "get-clipboard")
                {
                    string txt = GetClipboardText();
                    Console.Write(txt);
                    return 0;
                }
                else if (cmd == "list-apps")
                {
                    Console.Write(ListRunningAppsJson());
                    return 0;
                }
                else if (cmd == "battery")
                {
                    Console.Write(GetBatteryJson());
                    return 0;
                }
                else if (cmd == "sleep-display")
                {
                    IntPtr r;
                    SendMessageTimeout((IntPtr)0xffff, 0x0112, (IntPtr)0xf170, (IntPtr)2, 0x0002, 2000, out r);
                    Console.Write("OK");
                    return 0;
                }
                else if (cmd == "wake-display")
                {
                    mouse_event(0x0001, 0, 1, 0, UIntPtr.Zero);
                    mouse_event(0x0001, 0, -1, 0, UIntPtr.Zero);
                    Console.Write("OK");
                    return 0;
                }
                else if (cmd == "set-clipboard")
                {
                    string text = "";
                    if (args.Length > 1)
                    {
                        text = string.Join(" ", args, 1, args.Length - 1);
                    }
                    else
                    {
                        using (StreamReader reader = new StreamReader(Console.OpenStandardInput(), System.Text.Encoding.UTF8))
                        {
                            text = reader.ReadToEnd();
                        }
                    }
                    bool ok = SetClipboardText(text);
                    Console.Write(ok ? "OK" : "ERR");
                    return ok ? 0 : 1;
                }
                else
                {
                    Console.WriteLine("Unknown command: " + cmd);
                    return 1;
                }
            }
            catch (Exception ex)
            {
                Console.Error.WriteLine("Error: " + ex.ToString());
                return 1;
            }
        }

        private static string EscapeJson(string s)
        {
            if (s == null) return "";
            System.Text.StringBuilder sb = new System.Text.StringBuilder(s.Length + 8);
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

        private static string ListRunningAppsJson()
        {
            var seenPids = new System.Collections.Generic.HashSet<int>();
            var items = new System.Collections.Generic.List<string>();
            EnumWindows(delegate(IntPtr hWnd, IntPtr lParam)
            {
                if (!IsWindowVisible(hWnd)) return true;
                int len = GetWindowTextLength(hWnd);
                if (len <= 0) return true;
                System.Text.StringBuilder titleSb = new System.Text.StringBuilder(len + 1);
                GetWindowText(hWnd, titleSb, titleSb.Capacity);
                string title = titleSb.ToString().Trim();
                if (string.IsNullOrEmpty(title)) return true;

                uint pid;
                GetWindowThreadProcessId(hWnd, out pid);
                int pidInt = (int)pid;
                if (pidInt <= 4 || seenPids.Contains(pidInt)) return true;
                seenPids.Add(pidInt);

                try
                {
                    using (var proc = System.Diagnostics.Process.GetProcessById(pidInt))
                    {
                        long memMb = proc.WorkingSet64 / (1024L * 1024L);
                        bool responding = !IsHungAppWindow(hWnd);
                        items.Add(string.Format(
                            "{{\"pid\":{0},\"name\":\"{1}\",\"title\":\"{2}\",\"memoryMb\":{3},\"responding\":{4}}}",
                            pidInt,
                            EscapeJson(proc.ProcessName),
                            EscapeJson(title),
                            memMb,
                            responding ? "true" : "false"
                        ));
                    }
                }
                catch { }
                return true;
            }, IntPtr.Zero);
            return "[" + string.Join(",", items.ToArray()) + "]";
        }

        private static string GetBatteryJson()
        {
            PowerStatus ps = SystemInformation.PowerStatus;
            if ((ps.BatteryChargeStatus & BatteryChargeStatus.NoSystemBattery) != 0 || ps.BatteryLifePercent > 1.0f)
            {
                return "{\"present\":false}";
            }
            int pct = Math.Min(100, Math.Max(0, (int)Math.Round(ps.BatteryLifePercent * 100f)));
            bool charging = (ps.PowerLineStatus == PowerLineStatus.Online);
            return string.Format("{{\"present\":true,\"percentage\":{0},\"isCharging\":{1}}}", pct, charging ? "true" : "false");
        }

        private static ImageCodecInfo GetEncoder(ImageFormat format)
        {
            ImageCodecInfo[] codecs = ImageCodecInfo.GetImageDecoders();
            foreach (ImageCodecInfo codec in codecs)
            {
                if (codec.FormatID == format.Guid)
                {
                    return codec;
                }
            }
            return null;
        }
    }
}
