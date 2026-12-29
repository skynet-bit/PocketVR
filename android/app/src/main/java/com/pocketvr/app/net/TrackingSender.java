package com.pocketvr.app.net;

import android.util.Log;

import com.pocketvr.app.model.TrackingSnapshot;
import com.pocketvr.app.model.VrConfig;
import com.pocketvr.app.tracking.TrackingBackend;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.ByteBuffer;

/**
 * Sends 220-byte binary 6DoF head + L/R hand controller tracking packets at 90Hz via UDP.
 */
public final class TrackingSender {
    private static final String TAG = "TrackingSender";

    private final VrConfig config;
    private final TrackingBackend tracking;
    private volatile boolean running = false;
    private Thread thread;
    private volatile int sentPacketsPerSec = 0;

    public TrackingSender(VrConfig config, TrackingBackend tracking) {
        this.config = config;
        this.tracking = tracking;
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::runLoop, "PocketVR-TrackingTx");
        thread.setPriority(Thread.MAX_PRIORITY - 1);
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    public int getPacketsPerSec() {
        return sentPacketsPerSec;
    }

    private void runLoop() {
        DatagramSocket socket = null;
        try {
            InetAddress target = InetAddress.getByName(config.serverHost);
            socket = new DatagramSocket();
            byte[] raw = new byte[Protocol.TRACKING_PACKET_SIZE];
            ByteBuffer buf = ByteBuffer.wrap(raw);
            DatagramPacket pkt = new DatagramPacket(raw, raw.length, target, config.trackingPort);
            TrackingSnapshot snap = new TrackingSnapshot();

            long intervalNs = 1_000_000_000L / Math.max(30, Math.min(120, config.trackingRateHz));
            long nextSendNs = System.nanoTime();
            int seq = 0;
            int ppsCount = 0;
            long ppsStartMs = System.currentTimeMillis();

            while (running) {
                tracking.getSnapshot(snap);
                Protocol.encodeTrackingPacket(snap, seq++, buf);
                pkt.setLength(Protocol.TRACKING_PACKET_SIZE);
                try {
                    socket.send(pkt);
                    ppsCount++;
                } catch (Throwable sendErr) {
                    if (running) Log.w(TAG, "UDP send error: " + sendErr.getMessage());
                }

                long nowMs = System.currentTimeMillis();
                if (nowMs - ppsStartMs >= 1000L) {
                    sentPacketsPerSec = ppsCount;
                    ppsCount = 0;
                    ppsStartMs = nowMs;
                }

                nextSendNs += intervalNs;
                long sleepNs = nextSendNs - System.nanoTime();
                if (sleepNs > 1_000_000L) {
                    Thread.sleep(sleepNs / 1_000_000L, (int) (sleepNs % 1_000_000L));
                } else if (sleepNs < -intervalNs * 4L) {
                    nextSendNs = System.nanoTime();
                }
            }
        } catch (Throwable t) {
            if (running) Log.w(TAG, "TrackingSender exited: " + t.getMessage());
        } finally {
            if (socket != null) socket.close();
        }
    }
}
