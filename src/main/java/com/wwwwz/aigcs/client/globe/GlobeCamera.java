package com.wwwwz.aigcs.client.globe;

import net.minecraft.util.Mth;

/**
 * Orientation and zoom of the spherical world map view.
 * <p>
 * The planet centre always sits in the middle of the map canvas, so the camera
 * only stores the orientation of the globe (yaw / pitch) and a zoom factor.
 * {@code zoom == MIN_ZOOM} is the fully zoomed out state where the planet edge
 * is slightly inside the canvas.
 */
public final class GlobeCamera {
    /**
     * Fully zoomed out: the planet fills the canvas but never touches its edges.
     */
    public static final double MIN_ZOOM = 1.0D;
    /**
     * Zoomed in far enough to inspect a region of the planet: entity icons,
     * chunk information labels and the chunk tooltip need roughly 16 GUI pixels
     * per chunk, which the small default range (8x) never reached.
     */
    public static final double MAX_ZOOM = 24.0D;
    /** Fraction of the canvas half size the planet uses at {@link #MIN_ZOOM}. */
    public static final double FIT_FACTOR = 0.94D;
    private static final double MAX_PITCH = Math.toRadians(89.0D);
    private static final double ROTATE_SENSITIVITY = 0.006D;

    private double yaw;
    private double pitch;
    private double zoom = MIN_ZOOM;
    private boolean oriented;

    public double yaw() {
        return this.yaw;
    }

    public double pitch() {
        return this.pitch;
    }

    public double zoom() {
        return this.zoom;
    }

    /** @return {@code true} once the view was centred on a position */
    public boolean oriented() {
        return this.oriented;
    }

    /**
     * Rotates the globe around its centre. Dragging right spins the visible
     * surface to the right, dragging down spins it down.
     */
    public void rotate(double deltaX, double deltaY) {
        double scale = ROTATE_SENSITIVITY / Math.sqrt(this.zoom);
        this.yaw += deltaX * scale;
        this.pitch = Mth.clamp(this.pitch + deltaY * scale, -MAX_PITCH, MAX_PITCH);
        if (this.yaw > Math.PI * 2.0D || this.yaw < -Math.PI * 2.0D) {
            this.yaw = this.yaw % (Math.PI * 2.0D);
        }
        this.oriented = true;
    }

    /** Wheel zoom, positive to zoom in. Never zooms out past the planet fit. */
    public void zoomBy(double scroll) {
        double factor = Math.pow(1.22D, scroll);
        this.zoom = Mth.clamp(this.zoom * factor, MIN_ZOOM, MAX_ZOOM);
    }

    /** Points the given latitude / longitude at the viewer. */
    public void orientTo(double latitudeDegrees, double longitudeDegrees) {
        this.yaw = -Math.toRadians(longitudeDegrees);
        this.pitch = Mth.clamp(Math.toRadians(latitudeDegrees), -MAX_PITCH, MAX_PITCH);
        this.oriented = true;
    }

    /** Restores the zoom and lets the next frame re-centre on the player. */
    public void reset() {
        this.zoom = MIN_ZOOM;
        this.oriented = false;
    }

    public void resetZoom() {
        this.zoom = MIN_ZOOM;
    }

    public void setZoom(double value) {
        this.zoom = Mth.clamp(value, MIN_ZOOM, MAX_ZOOM);
    }
}
