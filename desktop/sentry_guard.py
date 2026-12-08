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

def encode_frame_b64(frame, max_width=640, quality=60):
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
    return base64.b64encode(buffer).decode('utf-8')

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
    - Serves live PEEK requests from stdin directly using the open camera (zero conflict)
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

    def stdin_listener():
        try:
            for line in sys.stdin:
                cmd = line.strip().upper()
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
    cooldown_unlocked = 15
    cooldown_locked = 60
    consecutive_failures = 0

    try:
        while running[0]:
            ret, frame = cap.read()
            if not ret or frame is None:
                consecutive_failures += 1
                if consecutive_failures >= 20:
                    # Attempt camera re-open cleanly
                    cap.release()
                    time.sleep(1.0)
                    cap = cv2.VideoCapture(cam_idx, cv2.CAP_DSHOW)
                    consecutive_failures = 0
                time.sleep(check_interval)
                continue

            consecutive_failures = 0
            with frame_lock:
                latest_frame[0] = frame

            gray = cv2.cvtColor(frame, cv2.COLOR_BGR2GRAY)
            faces = face_cascade.detectMultiScale(
                gray,
                scaleFactor=1.2,
                minNeighbors=4,
                minSize=(50, 50)
            )

            now = time.time()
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

            time.sleep(check_interval)

    except KeyboardInterrupt:
        pass
    finally:
        running[0] = False
        cap.release()
        emit({"event": "sentry_stopped", "armed": False})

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
