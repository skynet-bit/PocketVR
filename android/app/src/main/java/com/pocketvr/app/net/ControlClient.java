package com.pocketvr.app.net;

import android.os.Build;
import android.util.Log;

import com.pocketvr.app.model.VrConfig;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * TCP control channel (port 9945) handling hello/welcome handshake, ping RTT latency, and recenter.
 */
public final class ControlClient {
    private static final String TAG = "ControlClient";

    public interface Listener {
        void onConnected(String mode, int width, int height, int fps, String codec);
        void onDisconnected(String reason);
        void onLatencyUpdate(long rttMs);
    }

    private final VrConfig config;
    private final Listener listener;
    private final LinkedBlockingQueue<String> outQueue = new LinkedBlockingQueue<>();

    private volatile boolean running = false;
    private volatile boolean connected = false;
    private Thread ioThread;
    private Thread pingThread;
    private Socket socket;

    public ControlClient(VrConfig config, Listener listener) {
        this.config = config;
        this.listener = listener;
    }

    public void start() {
        if (running) return;
        running = true;
        ioThread = new Thread(this::runLoop, "PocketVR-Control");
        ioThread.setDaemon(true);
        ioThread.start();
    }

    public void stop() {
        running = false;
        if (connected) {
            outQueue.offer("{\"type\":\"stop\"}");
        }
        connected = false;
        try {
            if (socket != null) socket.close();
        } catch (Throwable ignored) {}
        if (ioThread != null) ioThread.interrupt();
        if (pingThread != null) pingThread.interrupt();
    }

    public void sendRecenter() {
        outQueue.offer("{\"type\":\"recenter\"}");
    }

    public boolean isConnected() {
        return connected;
    }

    private void runLoop() {
        try {
            Socket s = new Socket();
            socket = s;
            s.setTcpNoDelay(true);
            s.connect(new InetSocketAddress(config.serverHost, config.controlPort), 3500);

            BufferedWriter writer = new BufferedWriter(
                    new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));

            // Send handshake
            JSONObject hello = new JSONObject();
            hello.put("type", "hello");
            hello.put("version", Protocol.VERSION);
            hello.put("device", Build.MANUFACTURER + " " + Build.MODEL);
            hello.put("width", config.streamWidth);
            hello.put("height", config.streamHeight);
            hello.put("fps", config.targetFps);
            hello.put("bitrate", config.bitrateBps);
            hello.put("codec", config.codecName());
            hello.put("ipd", config.ipdMeters);
            hello.put("fov", config.fovDegrees);
            hello.put("videoPort", config.videoPort);
            writer.write(hello.toString());
            writer.write('\n');
            writer.flush();

            connected = true;

            // Start writer thread
            pingThread = new Thread(() -> writerLoop(writer), "PocketVR-CtrlTx");
            pingThread.setDaemon(true);
            pingThread.start();

            String line;
            while (running && (line = reader.readLine()) != null) {
                try {
                    JSONObject msg = new JSONObject(line);
                    String type = msg.optString("type");
                    if ("welcome".equals(type)) {
                        listener.onConnected(
                                msg.optString("mode", "synthetic_vr"),
                                msg.optInt("width", config.streamWidth),
                                msg.optInt("height", config.streamHeight),
                                msg.optInt("fps", config.targetFps),
                                msg.optString("codec", config.codecName()));
                    } else if ("pong".equals(type)) {
                        long sentNs = msg.optLong("t", 0L);
                        if (sentNs > 0L) {
                            long rttMs = Math.max(0L, (System.nanoTime() - sentNs) / 1_000_000L);
                            listener.onLatencyUpdate(rttMs);
                        }
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "Malformed control msg", t);
                }
            }
            if (running) {
                listener.onDisconnected("PC closed connection");
            }
        } catch (Throwable t) {
            if (running) {
                Log.w(TAG, "Control connection failed: " + t.getMessage());
                listener.onDisconnected(t.getMessage() != null ? t.getMessage() : "Connection failed");
            }
        } finally {
            connected = false;
            try {
                if (socket != null) socket.close();
            } catch (Throwable ignored) {}
        }
    }

    private void writerLoop(BufferedWriter writer) {
        long lastPingMs = 0L;
        try {
            while (running && connected) {
                long now = System.currentTimeMillis();
                if (now - lastPingMs >= 1000L) {
                    lastPingMs = now;
                    outQueue.offer("{\"type\":\"ping\",\"t\":" + System.nanoTime() + "}");
                }
                String msg = outQueue.poll(200, TimeUnit.MILLISECONDS);
                if (msg != null) {
                    writer.write(msg);
                    writer.write('\n');
                    writer.flush();
                }
            }
        } catch (Throwable ignored) {
        }
    }
}
