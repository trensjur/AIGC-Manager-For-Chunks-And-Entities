package com.wwwwz.aigcs.util;

/** Small colour helpers for the map tile pipeline. */
public final class MapColors {
    private MapColors() {
    }

    /** {@code 0xRRGGBB} -> {@code 0xAABBGGRR}, the layout used by native images. */
    public static int rgbToAbgr(int rgb) {
        return 0xFF000000
                | ((rgb & 0xFF) << 16)
                | (rgb & 0xFF00)
                | ((rgb >> 16) & 0xFF);
    }

    /** {@code 0xAABBGGRR} -> {@code 0xRRGGBB}. */
    public static int abgrToRgb(int abgr) {
        return ((abgr & 0xFF) << 16)
                | (abgr & 0xFF00)
                | ((abgr >> 16) & 0xFF);
    }

    public static int scaleRgb(int rgb, double factor) {
        int red = clamp((int) Math.round(((rgb >> 16) & 0xFF) * factor));
        int green = clamp((int) Math.round(((rgb >> 8) & 0xFF) * factor));
        int blue = clamp((int) Math.round((rgb & 0xFF) * factor));
        return (red << 16) | (green << 8) | blue;
    }

    /**
     * Applies a brightness factor to a colour of the
     * {@link com.wwwwz.aigcs.core.ChunkTile}
     * layout ({@code 0xAABBGGRR}, red in the lowest byte) and keeps that layout
     * so the native image upload receives exactly what the tile contains.
     */
    public static int scaleAbgr(int abgr, double factor) {
        int alpha = (abgr >>> 24) & 0xFF;
        int red = clamp((int) Math.round((abgr & 0xFF) * factor));
        int green = clamp((int) Math.round(((abgr >>> 8) & 0xFF) * factor));
        int blue = clamp((int) Math.round(((abgr >>> 16) & 0xFF) * factor));
        return (alpha << 24) | (blue << 16) | (green << 8) | red;
    }

    private static int clamp(int value) {
        return value < 0 ? 0 : Math.min(value, 255);
    }
}
