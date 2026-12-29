package com.pocketvr.app.net;

import android.util.Log;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * Receives fragmented H.264/HEVC video frames over UDP port 9947, reassembles frames with
 * renderQuat metadata for Asynchronous Timewarp (ATW), and delivers complete Annex-B access units.
 */
public final class VideoReceiver {
    private static final String TAG = "VideoReceiver";

    public interface FrameCallback {
        void onEncodedFrame(byte[] data, int length, boolean isKeyframe, boolean isConfig,
                            float rqx, float rqy, float rqz, float rqw);
    }

    private final int port;
    private final FrameCallback callback;
    private volatile boolean running = false;
    private Thread thread;
    private DatagramSocket socket;

    public volatile float currentFps = 0f;
    public volatile float currentMbps = 0f;
    public volatile int droppedFrames = 0;

    public VideoReceiver(int port, FrameCallback callback) {
        this.port = port;
        this.callback = callback;
    }

    public void start() {
        if (running) return;
        running = true;
        thread = new Thread(this::runLoop, "PocketVR-VideoRx");
        thread.setPriority(Thread.MAX_PRIORITY);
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
        byte[] recvBuf = new byte[2048];
        ByteBuffer hdr = ByteBuffer.wrap(recvBuf).order(ByteOrder.LITTLE_ENDIAN);

        // Ring slot for current frame assembly (supports up to 1 MB frame)
        byte[] frameBuf = new byte[1024 * 1024];
        boolean[] fragSeen = new boolean[1024];
        int curFrameId = -1;
        int expectedFrags = 0;
        int gotFrags = 0;
        int fragStride = 1360;
        int maxWritten = 0;
        int curFlags = 0;
        float rqx = 0f, rqy = 0f, rqz = 0f, rqw = 1f;

        long statStartMs = System.currentTimeMillis();
        int statFrames = 0;
        long statBytes = 0;

        try {
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.setReceiveBufferSize(4 * 1024 * 1024);
            socket.bind(new InetSocketAddress(port));
            socket.setSoTimeout(500);

            DatagramPacket pkt = new DatagramPacket(recvBuf, recvBuf.length);

            while (running) {
                try {
                    socket.receive(pkt);
                } catch (java.net.SocketTimeoutException e) {
                    continue;
                }

                int len = pkt.getLength();
                if (len < Protocol.VIDEO_HEADER_SIZE) continue;

                hdr.position(0);
                int magic = hdr.getInt();
                if (magic != Protocol.MAGIC_VIDEO) continue;

                int frameId = hdr.getInt();
                int fragIdx = hdr.getShort() & 0xFFFF;
                int fragCount = hdr.getShort() & 0xFFFF;
                int flags = hdr.getInt();
                int payloadLen = hdr.getInt();
                float qx = hdr.getFloat();
                float qy = hdr.getFloat();
                float qz = hdr.getFloat();
                float qw = hdr.getFloat();

                if (fragCount <= 0 || fragCount > fragSeen.length || fragIdx >= fragCount) continue;
                if (payloadLen <= 0 || Protocol.VIDEO_HEADER_SIZE + payloadLen > len) continue;

                statBytes += len;

                if (frameId != curFrameId) {
                    if (curFrameId != -1 && gotFrags < expectedFrags) {
                        droppedFrames++;
                    }
                    curFrameId = frameId;
                    expectedFrags = fragCount;
                    gotFrags = 0;
                    maxWritten = 0;
                    curFlags = flags;
                    rqx = qx; rqy = qy; rqz = qz; rqw = qw;
                    for (int i = 0; i < expectedFrags; i++) fragSeen[i] = false;
                    // Infer chunk stride from first non-last fragment when possible
                    if (fragIdx < fragCount - 1) fragStride = payloadLen;
                } else if (fragIdx < fragCount - 1 && payloadLen > fragStride) {
                    fragStride = payloadLen;
                }

                if (!fragSeen[fragIdx]) {
                    int offset = fragIdx * fragStride;
                    if (offset + payloadLen <= frameBuf.length) {
                        System.arraycopy(recvBuf, Protocol.VIDEO_HEADER_SIZE, frameBuf, offset, payloadLen);
                        fragSeen[fragIdx] = true;
                        gotFrags++;
                        int end = offset + payloadLen;
                        if (end > maxWritten) maxWritten = end;
                    }
                }

                if (gotFrags == expectedFrags && maxWritten > 0) {
                    boolean isKey = (curFlags & Protocol.VIDEO_FLAG_KEYFRAME) != 0;
                    boolean isCfg = (curFlags & Protocol.VIDEO_FLAG_CONFIG) != 0;
                    callback.onEncodedFrame(frameBuf, maxWritten, isKey, isCfg, rqx, rqy, rqz, rqw);
                    statFrames++;
                    curFrameId = -1;
                }

                long nowMs = System.currentTimeMillis();
                if (nowMs - statStartMs >= 1000L) {
                    float dt = (nowMs - statStartMs) / 1000f;
                    currentFps = statFrames / dt;
                    currentMbps = (statBytes * 8f) / (dt * 1_000_000f);
                    statFrames = 0;
                    statBytes = 0;
                    statStartMs = nowMs;
                }
            }
        } catch (Throwable t) {
            if (running) Log.w(TAG, "VideoReceiver error: " + t.getMessage());
        } finally {
            if (socket != null) {
                socket.close();
                socket = null;
            }
        }
    }
}
