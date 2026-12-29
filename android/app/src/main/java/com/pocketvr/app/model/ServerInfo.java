package com.pocketvr.app.model;

/**
 * Discovered PC companion host from UDP discovery beacon.
 */
public final class ServerInfo {
    public final String host;
    public final String name;
    public final int controlPort;
    public final int trackingPort;
    public final int videoPort;
    public final String codec;
    public final boolean steamVrReady;
    public long lastSeenMs;

    public ServerInfo(String host, String name, int controlPort, int trackingPort,
                      int videoPort, String codec, boolean steamVrReady) {
        this.host = host;
        this.name = name;
        this.controlPort = controlPort;
        this.trackingPort = trackingPort;
        this.videoPort = videoPort;
        this.codec = codec;
        this.steamVrReady = steamVrReady;
        this.lastSeenMs = System.currentTimeMillis();
    }
}
