"""
Bridge Remote - Sentry Guard & Stealth Webcam Controller
Headless background webcam monitor with OpenCV Face Proximity Detection
and non-blocking PEEK frame serving over stdin/stdout.
"""

import sys
import os
import time
import json
import base64
import ctypes
import threading
import socket
import struct

try:
    import cv2
except ImportError:
    print(json.dumps({"event": "error", "ok": False, "error": "OpenCV not installed"}))
    sys.stdout.flush()
    sys.exit(1)

FACE_CASCADE_PATH = cv2.data.haarcascades + 'haarcascade_frontalface_default.xml'
face_cascade = cv2.CascadeClassifier(FACE_CASCADE_PATH)

stdout_lock = threading.Lock()
def emit(obj):
    with stdout_lock:
        print(json.dumps(obj))
        sys.stdout.flush()

def is_workstation_locked():
    """Returns True if the active input desktop cannot be opened (locked / Winlogon screen)."""
    try:
        user32 = ctypes.windll.User32
        hDesk = user32.OpenInputDesktop(0, False, 0x0100) # DESKTOP_SWITCHDESKTOP
        if hDesk == 0:
            return True
        user32.CloseDesktop(hDesk)
        return False
    except Exception:
        return False

def lock_workstation():
    try:
        user32 = ctypes.windll.User32
        user32.LockWorkStation()
        return True
    except Exception:
        return False

def encode_frame_bytes(frame, max_width=640, quality=60):
    if frame is None:
        return None
    h, w = frame.shape[:2]
    if w > max_width:
        ratio = max_width / float(w)
        frame = cv2.resize(frame, (max_width, int(h * ratio)), interpolation=cv2.INTER_AREA)
    encode_params = [int(cv2.IMWRITE_JPEG_QUALITY), quality]
    ret, buffer = cv2.imencode('.jpg', frame, encode_params)
    if not ret:
        return None
    return buffer.tobytes()

def encode_frame_b64(frame, max_width=640, quality=60):
    raw = encode_frame_bytes(frame, max_width=max_width, quality=quality)
    if raw is None:
        return None
    return base64.b64encode(raw).decode('utf-8')

class CameraTcpStreamer:
    """Streams JPEG frames over loopback TCP using 4-byte BE length framing."""
    def __init__(self, port, fps=15, max_width=640, quality=55):
        self.port = int(port)
        self.fps = max(1, min(30, int(fps)))
        self.max_width = max(160, min(1280, int(max_width)))
        self.quality = max(20, min(90, int(quality)))
        self.sock = None
        self.lock = threading.Lock()
        self.active = False

    def connect(self):
        with self.lock:
            self._close_locked()
            deadline = time.time() + 2.5
            last_err = None
            while time.time() < deadline:
                s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
                try:
                    s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                    s.settimeout(3.0)
                    s.connect(('127.0.0.1', self.port))
                    s.settimeout(None)
                    self.sock = s
                    self.active = True
                    return True
                except OSError as e:
                    last_err = e
                    try:
                        s.close()
                    except Exception:
                        pass
                    time.sleep(0.05)
            emit({"event": "stream_error", "error": f"TCP connect failed: {last_err}"})
            return False

    def send_frame(self, frame):
        with self.lock:
            if not self.active or self.sock is None:
                return False
            raw = encode_frame_bytes(frame, max_width=self.max_width, quality=self.quality)
            if not raw:
                return True
            try:
                header = struct.pack('>I', len(raw))
                self.sock.sendall(header + raw)
                return True
            except OSError:
                self._close_locked()
                return False

    def _close_locked(self):
        self.active = False
        if self.sock is not None:
            try:
                self.sock.close()
            except Exception:
                pass
            self.sock = None

    def close(self):
        with self.lock:
            self._close_locked()

def capture_single_frame(cam_idx=0, quality=60, max_width=640):
    cap = cv2.VideoCapture(cam_idx, cv2.CAP_DSHOW)
    if not cap.isOpened():
        return None
    frame = None
    try:
        # Warm up camera briefly so exposure adjusts
        for _ in range(4):
            ret, f = cap.read()
            if ret and f is not None:
                frame = f
        ret, f = cap.read()
        if ret and f is not None:
            frame = f
    finally:
        cap.release()

    return encode_frame_b64(frame, max_width=max_width, quality=quality)

def run_sentry_guard(cam_idx=0, proximity_threshold=110, check_interval=0.25):
    """
    Continuous stealth monitor:
    - Runs headless without any window
    - Serves live PEEK requests and continuous STREAM_START/STREAM_STOP from stdin directly using open camera (zero conflict)
    - Triggers immediate LockWorkStation + intruder snapshot if a face exceeds proximity_threshold
    """
    cap = cv2.VideoCapture(cam_idx, cv2.CAP_DSHOW)
    if not cap.isOpened():
        emit({"event": "error", "ok": False, "message": "Failed to open webcam (may be in use by another app)"})
        return

    emit({"event": "sentry_started", "ok": True, "armed": True, "message": "Sentry Guard is active and monitoring proximity"})

    frame_lock = threading.Lock()
    latest_frame = [None]
    running = [True]
    stream_lock = threading.Lock()
    active_streamer = [None]

    def stop_active_streamer():
        with stream_lock:
            if active_streamer[0] is not None:
                active_streamer[0].close()
                active_streamer[0] = None

    def stdin_listener():
        try:
            for line in sys.stdin:
                raw_line = line.strip()
                if not raw_line:
                    continue
                parts = raw_line.split()
                cmd = parts[0].upper()
                if cmd == 'PEEK':
                    with frame_lock:
                        f = latest_frame[0].copy() if latest_frame[0] is not None else None
                    if f is not None:
                        b64 = encode_frame_b64(f, max_width=640, quality=60)
                        if b64:
                            emit({"event": "peek_result", "ok": True, "camBase64": b64})
                        else:
                            emit({"event": "peek_result", "ok": False, "error": "Frame encode failed"})
                    else:
                        emit({"event": "peek_result", "ok": False, "error": "Camera frame not ready yet"})
                elif cmd == 'STREAM_START' and len(parts) >= 2:
                    port = int(parts[1])
                    fps = int(parts[2]) if len(parts) > 2 else 15
                    mw = int(parts[3]) if len(parts) > 3 else 640
                    q = int(parts[4]) if len(parts) > 4 else 55
                    stop_active_streamer()
                    st = CameraTcpStreamer(port, fps=fps, max_width=mw, quality=q)
                    if st.connect():
                        with stream_lock:
                            active_streamer[0] = st
                elif cmd == 'STREAM_STOP':
                    stop_active_streamer()
                elif cmd == 'STOP':
                    running[0] = False
                    break
        except Exception:
            pass
        finally:
            running[0] = False

    listener_thread = threading.Thread(target=stdin_listener, daemon=True)
    listener_thread.start()

    last_alert_time = 0
    last_face_check = 0
    cooldown_unlocked = 15
    cooldown_locked = 60
    consecutive_failures = 0

    try:
        while running[0]:
            loop_start = time.time()
            ret, frame = cap.read()
            if not ret or frame is None:
                consecutive_failures += 1
                if consecutive_failures >= 20:
                    cap.release()
                    time.sleep(1.0)
                    cap = cv2.VideoCapture(cam_idx, cv2.CAP_DSHOW)
                    consecutive_failures = 0
                time.sleep(check_interval)
                continue

            consecutive_failures = 0
            with frame_lock:
                latest_frame[0] = frame

            # Push live video frame if continuous stream requested while Sentry is armed
            stream_fps = None
            with stream_lock:
                st = active_streamer[0]
            if st is not None:
                if not st.send_frame(frame):
                    stop_active_streamer()
                else:
                    stream_fps = st.fps

            now = time.time()
            if (now - last_face_check) >= check_interval:
                last_face_check = now
                gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
                faces = face_cascade.detectMultiScale(
                    gray,
                    scaleFactor=1.2,
                    minNeighbors=4,
                    minSize=(50, 50)
                )

                already_locked = is_workstation_locked()
                required_cooldown = cooldown_locked if already_locked else cooldown_unlocked

                if len(faces) > 0 and (now - last_alert_time) > required_cooldown:
                    max_w = max(w for (x, y, w, h) in faces)

                    if max_w >= proximity_threshold:
                        if not already_locked:
                            lock_workstation()

                        snapshot = frame.copy()
                        for (x, y, w, h) in faces:
                            cv2.rectangle(snapshot, (x, y), (x + w, y + h), (0, 0, 255), 2)
                            cv2.putText(snapshot, f"INTRUDER: {w}px", (x, max(20, y - 10)),
                                        cv2.FONT_HERSHEY_SIMPLEX, 0.6, (0, 0, 255), 2)

                        b64_img = encode_frame_b64(snapshot, max_width=640, quality=65)
                        emit({
                            "event": "trespassing_detected",
                            "timestamp": int(now * 1000),
                            "face_width": int(max_w),
                            "alreadyLocked": already_locked,
                            "message": "🚨 TRESPASSING DETECTED! Laptop auto-locked.",
                            "imageBase64": b64_img or ""
                        })

                        last_alert_time = now

            target_interval = (1.0 / stream_fps) if stream_fps else check_interval
            elapsed = time.time() - loop_start
            if elapsed < target_interval:
                time.sleep(target_interval - elapsed)

    except KeyboardInterrupt:
        pass
    finally:
        running[0] = False
        stop_active_streamer()
        cap.release()
        emit({"event": "sentry_stopped", "armed": False})

def run_camera_stream(port, fps=15, max_width=640, quality=55, cam_idx=0):
    """Standalone headless continuous webcam TCP streamer (used when Sentry Guard is disarmed)."""
    cap = cv2.VideoCapture(cam_idx, cv2.CAP_DSHOW)
    if not cap.isOpened():
        emit({"event": "stream_error", "ok": False, "error": "Failed to open webcam (may be in use by another app)"})
        return

    streamer = CameraTcpStreamer(port, fps=fps, max_width=max_width, quality=quality)
    if not streamer.connect():
        cap.release()
        return

    running = [True]
    def stdin_watcher():
        try:
            for line in sys.stdin:
                if line.strip().upper() == 'STOP':
                    running[0] = False
                    break
        except Exception:
            pass
        finally:
            running[0] = False

    threading.Thread(target=stdin_watcher, daemon=True).start()
    emit({"event": "stream_started", "ok": True})

    interval = 1.0 / max(1, min(30, int(fps)))
    consecutive_failures = 0
    try:
        while running[0]:
            t0 = time.time()
            ret, frame = cap.read()
            if not ret or frame is None:
                consecutive_failures += 1
                if consecutive_failures >= 20:
                    cap.release()
                    time.sleep(0.5)
                    cap = cv2.VideoCapture(cam_idx, cv2.CAP_DSHOW)
                    consecutive_failures = 0
                time.sleep(0.05)
                continue

            consecutive_failures = 0
            if not streamer.send_frame(frame):
                break

            elapsed = time.time() - t0
            if elapsed < interval:
                time.sleep(interval - elapsed)
    except KeyboardInterrupt:
        pass
    finally:
        running[0] = False
        streamer.close()
        cap.release()
        emit({"event": "stream_stopped", "ok": True})

if __name__ == '__main__':
    mode = sys.argv[1] if len(sys.argv) > 1 else 'peek'

    if mode == 'peek':
        b64 = capture_single_frame()
        if b64:
            emit({"ok": True, "camBase64": b64})
        else:
            emit({"ok": False, "error": "Camera capture failed (ensure webcam is free)"})

    elif mode == 'guard':
        threshold = int(sys.argv[2]) if len(sys.argv) > 2 else 110
        run_sentry_guard(proximity_threshold=threshold)

    elif mode == 'stream':
        if len(sys.argv) < 3:
            emit({"event": "stream_error", "ok": False, "error": "Usage: stream <port> [fps] [maxWidth] [quality]"})
            sys.exit(1)
        port = int(sys.argv[2])
        fps = int(sys.argv[3]) if len(sys.argv) > 3 else 15
        mw = int(sys.argv[4]) if len(sys.argv) > 4 else 640
        q = int(sys.argv[5]) if len(sys.argv) > 5 else 55
        run_camera_stream(port, fps=fps, max_width=mw, quality=q)
