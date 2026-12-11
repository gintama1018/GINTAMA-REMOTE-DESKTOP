package com.sonujangir.bridge;

import android.util.Log;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Loopback-only HTTP server (127.0.0.1:ephemeral) delivering native MJPEG
 * (multipart/x-mixed-replace) streams directly to Android WebView <img> elements
 * with zero JavaScript base64 overhead and latest-frame-wins frame dropping.
 */
public class LocalMjpegServer {
    private static final String TAG = "LocalMjpegServer";
    public static final int STREAM_SCREEN = 1;
    public static final int STREAM_CAMERA = 2;
    private static final String BOUNDARY = "bridgeframe";

    private static final class FrameSnapshot {
        final byte[] data;
        final long seq;

        FrameSnapshot(byte[] data, long seq) {
            this.data = data;
            this.seq = seq;
        }
    }

    private final class ChannelState {
        private final Object lock = new Object();
        private byte[] latestFrame = null;
        private long seq = 0;

        void push(byte[] frame) {
            if (frame == null || frame.length == 0) return;
            synchronized (lock) {
                latestFrame = frame;
                seq++;
                lock.notifyAll();
            }
        }

        void clear() {
            synchronized (lock) {
                latestFrame = null;
                lock.notifyAll();
            }
        }

        byte[] getLatest() {
            synchronized (lock) {
                return latestFrame;
            }
        }

        FrameSnapshot waitForNext(long lastSeq, long timeoutMs) {
            synchronized (lock) {
                if (!running) return null;
                if (latestFrame != null && seq != lastSeq) {
                    return new FrameSnapshot(latestFrame, seq);
                }
                try {
                    lock.wait(timeoutMs);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                    return null;
                }
                if (!running || latestFrame == null || seq == lastSeq) {
                    return null;
                }
                return new FrameSnapshot(latestFrame, seq);
            }
        }

        void wakeAll() {
            synchronized (lock) {
                lock.notifyAll();
            }
        }
    }

    private final ChannelState screenChannel = new ChannelState();
    private final ChannelState cameraChannel = new ChannelState();
    private final ExecutorService pool = Executors.newCachedThreadPool();

    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private int port = -1;
    private Thread acceptThread;

    public synchronized boolean start() {
        if (running && port > 0) return true;
        try {
            serverSocket = new ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"));
            port = serverSocket.getLocalPort();
            running = true;

            acceptThread = new Thread(this::acceptLoop, "Bridge-Mjpeg-Accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            Log.i(TAG, "Local MJPEG stream server listening on 127.0.0.1:" + port);
            return true;
        } catch (IOException e) {
            Log.e(TAG, "Failed to start MJPEG server: " + e.getMessage());
            running = false;
            port = -1;
            return false;
        }
    }

    public synchronized void stop() {
        running = false;
        screenChannel.wakeAll();
        cameraChannel.wakeAll();
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {}
            serverSocket = null;
        }
        port = -1;
        pool.shutdownNow();
    }

    public int getPort() {
        return port;
    }

    public String getStreamUrl(int streamType) {
        if (port <= 0) return "";
        String typeName = (streamType == STREAM_CAMERA) ? "camera" : "screen";
        return "http://127.0.0.1:" + port + "/stream?type=" + typeName;
    }

    public void pushFrame(int streamType, byte[] jpegBytes) {
        getChannel(streamType).push(jpegBytes);
    }

    public void clearChannel(int streamType) {
        getChannel(streamType).clear();
    }

    public byte[] getLatestFrame(int streamType) {
        return getChannel(streamType).getLatest();
    }

    private ChannelState getChannel(int streamType) {
        return (streamType == STREAM_CAMERA) ? cameraChannel : screenChannel;
    }

    private void acceptLoop() {
        while (running && serverSocket != null && !serverSocket.isClosed()) {
            try {
                Socket client = serverSocket.accept();
                client.setTcpNoDelay(true);
                pool.execute(() -> handleClient(client));
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "MJPEG accept error: " + e.getMessage());
                }
            }
        }
    }

    private void handleClient(Socket socket) {
        try {
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.US_ASCII));
            String requestLine = reader.readLine();
            if (requestLine == null) {
                socket.close();
                return;
            }
            // Drain HTTP headers
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                // ignore
            }

            String pathAndQuery = "/";
            String[] parts = requestLine.split(" ");
            if (parts.length >= 2) {
                pathAndQuery = parts[1];
            }

            int streamType = pathAndQuery.contains("type=camera") ? STREAM_CAMERA : STREAM_SCREEN;
            ChannelState channel = getChannel(streamType);
            OutputStream out = socket.getOutputStream();

            if (pathAndQuery.startsWith("/latest")) {
                byte[] frame = channel.getLatest();
                if (frame == null) {
                    String empty = "HTTP/1.1 204 No Content\r\nConnection: close\r\n\r\n";
                    out.write(empty.getBytes(StandardCharsets.US_ASCII));
                    out.flush();
                } else {
                    String headers = "HTTP/1.1 200 OK\r\n" +
                            "Content-Type: image/jpeg\r\n" +
                            "Content-Length: " + frame.length + "\r\n" +
                            "Cache-Control: no-store\r\n" +
                            "Connection: close\r\n\r\n";
                    out.write(headers.getBytes(StandardCharsets.US_ASCII));
                    out.write(frame);
                    out.flush();
                }
                socket.close();
                return;
            }

            if (!pathAndQuery.startsWith("/stream")) {
                String notFound = "HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n";
                out.write(notFound.getBytes(StandardCharsets.US_ASCII));
                out.flush();
                socket.close();
                return;
            }

            String streamHeader = "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: multipart/x-mixed-replace; boundary=" + BOUNDARY + "\r\n" +
                    "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n" +
                    "Pragma: no-cache\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Connection: close\r\n\r\n";
            out.write(streamHeader.getBytes(StandardCharsets.US_ASCII));
            out.flush();

            long lastSeq = -1;
            while (running && !socket.isClosed()) {
                FrameSnapshot snap = channel.waitForNext(lastSeq, 2500);
                if (snap == null) {
                    continue;
                }
                lastSeq = snap.seq;
                String partHeader = "--" + BOUNDARY + "\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: " + snap.data.length + "\r\n\r\n";
                out.write(partHeader.getBytes(StandardCharsets.US_ASCII));
                out.write(snap.data);
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                out.flush();
            }
        } catch (IOException ignored) {
            // Normal client disconnect when UI stops <img> stream
        } finally {
            try {
                socket.close();
            } catch (IOException ignored) {}
        }
    }
}
