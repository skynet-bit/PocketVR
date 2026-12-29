package com.pocketvr.app.home;

/**
 * Interactive rectangular hit region inside a SpatialPanel's normalized UV space (0..1, top-left origin).
 */
public final class PanelButton {
    public final String id;
    public String label;
    public String sublabel;
    public float x, y, w, h; // Pixels in panel bitmap space
    public boolean active;
    public boolean primary;
    public boolean accentMr;
    public int tag;
    public String payload;

    public PanelButton(String id, String label, float x, float y, float w, float h) {
        this.id = id;
        this.label = label;
        this.x = x;
        this.y = y;
        this.w = w;
        this.h = h;
    }

    public boolean contains(float px, float py) {
        return px >= x && px <= (x + w) && py >= y && py <= (y + h);
    }
}
