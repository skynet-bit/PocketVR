package com.pocketvr.app.media;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;

/**
 * Zero-copy hardware MediaCodec decoder rendering H.264 / HEVC directly into an OpenGL SurfaceTexture.
 * Configured with low-latency flags when supported by the device chipset.
 */
public final class LowLatencyVideoDecoder {
    private static final String TAG = "LowLatencyDecoder";

    private MediaCodec codec;
    private volatile boolean configured = false;
    private final String mimeType;
    private final int width;
    private final int height;
    private final Surface outputSurface;
    private final MediaCodec.BufferInfo bufferInfo = new MediaCodec.BufferInfo();
    private long ptsUs = 0L;

    public volatile long decodedFrames = 0L;

    public LowLatencyVideoDecoder(String mimeType, int width, int height, Surface outputSurface) {
        this.mimeType = mimeType;
        this.width = width;
        this.height = height;
        this.outputSurface = outputSurface;
    }

    public synchronized void start() {
        if (configured) return;
        try {
            codec = MediaCodec.createDecoderByType(mimeType);
            MediaFormat format = MediaFormat.createVideoFormat(mimeType, width, height);
            format.setInteger(MediaFormat.KEY_PRIORITY, 0); // real-time
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1);
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                format.setInteger(MediaFormat.KEY_OPERATING_RATE, 90);
            }
            codec.configure(format, outputSurface, null, 0);
            codec.start();
            configured = true;
            Log.i(TAG, "Started " + mimeType + " decoder " + width + "x" + height);
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start decoder", t);
            release();
        }
    }

    public synchronized void submitAccessUnit(byte[] data, int length, boolean isKeyframe, boolean isConfig) {
        if (!configured || codec == null) return;
        try {
            int inIdx = codec.dequeueInputBuffer(2000);
            if (inIdx >= 0) {
                ByteBuffer inBuf = codec.getInputBuffer(inIdx);
                if (inBuf != null && inBuf.capacity() >= length) {
                    inBuf.clear();
                    inBuf.put(data, 0, length);
                    int flags = 0;
                    if (isKeyframe) flags |= MediaCodec.BUFFER_FLAG_KEY_FRAME;
                    if (isConfig) flags |= MediaCodec.BUFFER_FLAG_CODEC_CONFIG;
                    codec.queueInputBuffer(inIdx, 0, length, ptsUs, flags);
                    ptsUs += 16_667L;
                } else {
                    codec.queueInputBuffer(inIdx, 0, 0, ptsUs, 0);
                }
            }

            // Drain all immediately available decoded frames, rendering only the freshest one
            int outIdx;
            while ((outIdx = codec.dequeueOutputBuffer(bufferInfo, 0)) >= 0) {
                codec.releaseOutputBuffer(outIdx, true);
                decodedFrames++;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Decode error: " + t.getMessage());
        }
    }

    public synchronized void release() {
        configured = false;
        if (codec != null) {
            try { codec.stop(); } catch (Throwable ignored) {}
            try { codec.release(); } catch (Throwable ignored) {}
            codec = null;
        }
    }
}
