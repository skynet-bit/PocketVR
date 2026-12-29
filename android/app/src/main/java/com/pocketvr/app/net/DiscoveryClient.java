package com.pocketvr.app.net;

import android.util.Log;

import com.pocketvr.app.model.ServerInfo;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;

/**
 * Listens on UDP port 9944 for PC companion discovery beacons.
 */
public final class DiscoveryClient {
    private static final String TAG = "DiscoveryClient";

    public interface Listener {
        void onServerFound(ServerInfo info);
    }

    private final Listener listener;
    private volatile boolean running = false;
    private Thread thread;
    private DatagramSocket socket;

    public DiscoveryClient(Listener listener) {
        this.listener = listener;
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::runLoop, "PocketVR-Discovery");
        thread.setDaemon(true);
        thread.start();
    }

    public void stop() {
        running = false;
        if (socket != null) {
            socket.close();
            socket = null;
        }
        if (thread != null) {
            thread.interrupt();
            thread = null;
        }
    }

    private void runLoop() {
        byte[] buf = new byte[1024];
        try {
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(Protocol.DISCOVERY_PORT));
            socket.setSoTimeout(1000);

            while (running) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    socket.receive(pkt);
                    String jsonStr = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                    JSONObject obj = new JSONObject(jsonStr);
                    if (!"POCKETVR".equals(obj.optString("magic"))) continue;

                    String host = pkt.getAddress().getHostAddress();
                    String name = obj.optString("name", host);
                    int ctrlPort = obj.optInt("controlPort", Protocol.CONTROL_PORT);
                    int trkPort = obj.optInt("trackingPort", Protocol.TRACKING_PORT);
                    int vidPort = obj.optInt("videoPort", Protocol.VIDEO_PORT);
                    String codec = obj.optString("codec", "h264");
                    boolean steamvr = obj.optBoolean("steamvr", false);

                    listener.onServerFound(new ServerInfo(host, name, ctrlPort, trkPort, vidPort, codec, steamvr));
                } catch (java.net.SocketTimeoutException ignored) {
                } catch (Throwable t) {
                    if (running) Log.w(TAG, "Beacon parse error", t);
                }
            }
        } catch (Throwable t) {
            if (running) Log.w(TAG, "Discovery bind failed", t);
        } finally {
            if (socket != null) {
                socket.close();
                socket = null;
            }
        }
    }
}
