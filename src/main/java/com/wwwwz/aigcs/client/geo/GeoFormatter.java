package com.wwwwz.aigcs.client.geo;

import java.util.Locale;

import com.wwwwz.aigcs.compat.e2generator.E2GeneratorCompat;

import net.minecraft.network.chat.Component;
import net.minecraft.world.level.LevelAccessor;

/**
 * Formats block coordinates as geographic coordinates.
 * <p>
 * When <em>AIGC`s Equal Earth Generator</em> is present every vanilla
 * {@code (x, z, y)} readout of the mod is replaced by
 * {@code (longitude, latitude, altitude)}, using the planet information the
 * other mod exposes. Without it every method returns {@code null} so the
 * callers fall back to their normal coordinate line.
 */
public final class GeoFormatter {
    private GeoFormatter() {
    }

    /** @return {@code true} when the level has spherical geography available */
    public static boolean available(LevelAccessor level) {
        return E2GeneratorCompat.geography(level) != null;
    }

    /**
     * Longitude / latitude / altitude line of one position.
     *
     * @return the formatted line or {@code null} when no geography is available
     */
    public static Component coordinates(LevelAccessor level, double x, double y, double z) {
        E2GeneratorCompat.Geography geography = E2GeneratorCompat.geography(level);
        if (geography == null) {
            return null;
        }
        return Component.translatable("screen.m4cne.geo.coordinates",
                longitude(geography.longitudeAt(x, z)),
                latitude(geography.latitudeAt(z)),
                altitude(y));
    }

    /**
     * Longitude / latitude line of one horizontal position (no altitude).
     *
     * @return the formatted line or {@code null} when no geography is available
     */
    public static Component position(LevelAccessor level, double x, double z) {
        E2GeneratorCompat.Geography geography = E2GeneratorCompat.geography(level);
        if (geography == null) {
            return null;
        }
        return Component.translatable("screen.m4cne.geo.position",
                longitude(geography.longitudeAt(x, z)),
                latitude(geography.latitudeAt(z)));
    }

    /** Hemisphere aware longitude text, for example {@code 12.4°E}. */
    public static String longitude(double degrees) {
        double clamped = Math.max(-180.0D, Math.min(180.0D, degrees));
        String hemisphere = clamped >= 0.0D ? "E" : "W";
        return String.format(Locale.ROOT, "%.2f\u00B0%s", Math.abs(clamped), hemisphere);
    }

    /** Hemisphere aware latitude text, for example {@code 47.6°N}. */
    public static String latitude(double degrees) {
        double clamped = Math.max(-90.0D, Math.min(90.0D, degrees));
        String hemisphere = clamped >= 0.0D ? "N" : "S";
        return String.format(Locale.ROOT, "%.2f\u00B0%s", Math.abs(clamped), hemisphere);
    }

    /** Altitude text, the block Y level. */
    public static String altitude(double y) {
        return String.format(Locale.ROOT, "%.0f m", y);
    }
}
