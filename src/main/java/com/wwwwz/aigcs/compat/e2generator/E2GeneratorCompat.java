package com.wwwwz.aigcs.compat.e2generator;

import java.lang.reflect.Method;
import java.util.Optional;

import com.wwwwz.aigcs.AIGCsM4CnE;

import net.minecraft.world.level.LevelAccessor;
import net.neoforged.fml.ModList;

/**
 * Reflective bridge to <em>AIGC`s Equal Earth Generator</em>
 * ({@code e2generator}).
 * <p>
 * The mod exposes a small API package ({@code com.aigcs.e2generator.api}) that
 * describes the planet: map bounds, planet radius, the Equal Earth projection
 * and the conversion between block coordinates and longitude / latitude. The
 * integration is purely reflective so neither mod becomes a hard dependency:
 * without e2generator every lookup simply reports "not available" and the mod
 * keeps using its own flat world map.
 * <p>
 * All access happens on the client thread, and the resolved geography is cached
 * for a second so the renderer can query it every frame.
 */
@SuppressWarnings("null")
public final class E2GeneratorCompat {
    public static final String MOD_ID = "e2generator";

    private static final String API_CLASS = "com.aigcs.e2generator.api.SphericalWorldApi";
    private static final String GEOGRAPHY_CLASS = "com.aigcs.e2generator.api.PlanetGeography";

    private static boolean resolved;
    private static boolean present;
    /** Set when a reflective call failed; further calls are skipped. */
    private static boolean broken;

    private static Method getPlanetGeography;
    private static Method radiusChunks;
    private static Method radiusBlocks;
    private static Method circumference;
    private static Method halfMeridian;
    private static Method equatorZ;
    private static Method northPoleZ;
    private static Method southPoleZ;
    private static Method widthToHeightRatio;
    private static Method primeMeridianX;
    private static Method mapMinX;
    private static Method mapMaxX;
    private static Method mapMinZ;
    private static Method mapMaxZ;
    private static Method latitudeAt;
    private static Method longitudeAt;
    private static Method zAtLatitude;
    private static Method xAtLongitude;
    private static Method isInsideMap;
    private static Method landMaskAt;

    private static LevelAccessor cachedLevel;
    private static long cachedAt;
    private static Geography cached;

    private E2GeneratorCompat() {
    }

    /** @return {@code true} when e2generator is installed and its API resolved */
    public static boolean present() {
        resolve();
        return present;
    }

    /**
     * @return the planet geography of the given level, or {@code null} when the
     *         mod is absent or the level is not a spherical world
     */
    public static Geography geography(LevelAccessor level) {
        resolve();
        if (!present || broken || level == null) {
            return null;
        }
        long now = System.currentTimeMillis();
        if (level == cachedLevel && now - cachedAt < 1000L) {
            return cached;
        }
        cachedLevel = level;
        cachedAt = now;
        Object optional = invoke(getPlanetGeography, null, level);
        Object value = optional instanceof Optional<?> result ? result.orElse(null) : null;
        Geography fresh = value != null ? new Geography(value) : null;
        if (fresh != null && cached != null && fresh.sameMetrics(cached)) {
            // The mod builds a new geography record on every query; keep the
            // existing snapshot so renderers can compare it by identity and do
            // not rebuild their planet texture once per second.
            return cached;
        }
        cached = fresh;
        return cached;
    }

    /** Forgets the cached geography, for example after switching worlds. */
    public static void invalidate() {
        cachedLevel = null;
        cached = null;
        cachedAt = 0L;
    }

    private static void resolve() {
        if (resolved) {
            return;
        }
        resolved = true;
        if (!isLoaded(MOD_ID)) {
            return;
        }
        try {
            Class<?> api = Class.forName(API_CLASS);
            Class<?> geography = Class.forName(GEOGRAPHY_CLASS);
            getPlanetGeography = api.getMethod("getPlanetGeography", LevelAccessor.class);
            radiusChunks = geography.getMethod("radiusChunks");
            radiusBlocks = geography.getMethod("radiusBlocks");
            circumference = geography.getMethod("circumference");
            halfMeridian = geography.getMethod("halfMeridian");
            equatorZ = geography.getMethod("equatorZ");
            northPoleZ = geography.getMethod("northPoleZ");
            southPoleZ = geography.getMethod("southPoleZ");
            widthToHeightRatio = geography.getMethod("widthToHeightRatio");
            primeMeridianX = geography.getMethod("primeMeridianX");
            mapMinX = geography.getMethod("mapMinX");
            mapMaxX = geography.getMethod("mapMaxX");
            mapMinZ = geography.getMethod("mapMinZ");
            mapMaxZ = geography.getMethod("mapMaxZ");
            latitudeAt = geography.getMethod("latitudeAt", double.class);
            longitudeAt = geography.getMethod("longitudeAt", double.class, double.class);
            zAtLatitude = geography.getMethod("zAtLatitude", double.class);
            xAtLongitude = geography.getMethod("xAtLongitude", double.class, double.class);
            isInsideMap = geography.getMethod("isInsideMap", double.class, double.class);
            landMaskAt = geography.getMethod("landMaskAt", double.class, double.class);
            present = true;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            present = false;
            AIGCsM4CnE.LOGGER.debug("Equal Earth Generator API not available: {}", exception.toString());
        }
    }

    private static boolean isLoaded(String modId) {
        try {
            return ModList.get() != null && ModList.get().isLoaded(modId);
        } catch (RuntimeException | LinkageError exception) {
            return false;
        }
    }

    private static Object invoke(Method method, Object target, Object... args) {
        if (method == null || broken) {
            return null;
        }
        try {
            return method.invoke(target, args);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError exception) {
            broken = true;
            AIGCsM4CnE.LOGGER.debug("Equal Earth Generator API call failed: {}", exception.toString());
            return null;
        }
    }

    private static double callDouble(Method method, Object target, Object... args) {
        Object value = invoke(method, target, args);
        return value instanceof Number number ? number.doubleValue() : Double.NaN;
    }

    private static boolean callBoolean(Method method, Object target, Object... args) {
        Object value = invoke(method, target, args);
        return value instanceof Boolean flag && flag;
    }

    /**
     * Snapshot of the planet description of the current world.
     * <p>
     * The scalar values are read once when the snapshot is created; the
     * projection helpers forward to the mod so the map shape always matches the
     * world generation settings (radius, half meridian, poles, ...).
     */
    public static final class Geography {
        private final Object handle;
        private final double radiusChunks;
        private final double radiusBlocks;
        private final double circumference;
        private final double halfMeridian;
        private final double equatorZ;
        private final double northPoleZ;
        private final double southPoleZ;
        private final double widthToHeightRatio;
        private final double primeMeridianX;
        private final double mapMinX;
        private final double mapMaxX;
        private final double mapMinZ;
        private final double mapMaxZ;

        private Geography(Object handle) {
            this.handle = handle;
            this.radiusChunks = callDouble(E2GeneratorCompat.radiusChunks, handle);
            this.radiusBlocks = callDouble(E2GeneratorCompat.radiusBlocks, handle);
            this.circumference = callDouble(E2GeneratorCompat.circumference, handle);
            this.halfMeridian = callDouble(E2GeneratorCompat.halfMeridian, handle);
            this.equatorZ = callDouble(E2GeneratorCompat.equatorZ, handle);
            this.northPoleZ = callDouble(E2GeneratorCompat.northPoleZ, handle);
            this.southPoleZ = callDouble(E2GeneratorCompat.southPoleZ, handle);
            this.widthToHeightRatio = callDouble(E2GeneratorCompat.widthToHeightRatio, handle);
            this.primeMeridianX = callDouble(E2GeneratorCompat.primeMeridianX, handle);
            this.mapMinX = callDouble(E2GeneratorCompat.mapMinX, handle);
            this.mapMaxX = callDouble(E2GeneratorCompat.mapMaxX, handle);
            this.mapMinZ = callDouble(E2GeneratorCompat.mapMinZ, handle);
            this.mapMaxZ = callDouble(E2GeneratorCompat.mapMaxZ, handle);
        }

        /** Latitude in degrees (-90 .. 90) of a block Z coordinate. */
        public double latitudeAt(double z) {
            return callDouble(latitudeAt, this.handle, z);
        }

        /** Longitude in degrees (-180 .. 180) of a block coordinate. */
        public double longitudeAt(double x, double z) {
            return callDouble(longitudeAt, this.handle, x, z);
        }

        /** Block Z coordinate of a latitude in degrees. */
        public double zAtLatitude(double latitude) {
            return callDouble(zAtLatitude, this.handle, latitude);
        }

        /** Block X coordinate of a longitude at the given block Z. */
        public double xAtLongitude(double longitude, double z) {
            return callDouble(xAtLongitude, this.handle, longitude, z);
        }

        public boolean isInsideMap(double x, double z) {
            return callBoolean(isInsideMap, this.handle, x, z);
        }

        public double landMaskAt(double x, double z) {
            return callDouble(landMaskAt, this.handle, x, z);
        }

        public double radiusChunks() {
            return this.radiusChunks;
        }

        public double radiusBlocks() {
            return this.radiusBlocks;
        }

        public double circumference() {
            return this.circumference;
        }

        public double halfMeridian() {
            return this.halfMeridian;
        }

        public double equatorZ() {
            return this.equatorZ;
        }

        public double northPoleZ() {
            return this.northPoleZ;
        }

        public double southPoleZ() {
            return this.southPoleZ;
        }

        public double widthToHeightRatio() {
            return this.widthToHeightRatio;
        }

        public double primeMeridianX() {
            return this.primeMeridianX;
        }

        public double mapMinX() {
            return this.mapMinX;
        }

        public double mapMaxX() {
            return this.mapMaxX;
        }

        public double mapMinZ() {
            return this.mapMinZ;
        }

        public double mapMaxZ() {
            return this.mapMaxZ;
        }

        /** @return {@code true} when both snapshots describe the same planet */
        private boolean sameMetrics(Geography other) {
            return Double.compare(this.radiusChunks, other.radiusChunks) == 0
                    && Double.compare(this.radiusBlocks, other.radiusBlocks) == 0
                    && Double.compare(this.circumference, other.circumference) == 0
                    && Double.compare(this.halfMeridian, other.halfMeridian) == 0
                    && Double.compare(this.equatorZ, other.equatorZ) == 0
                    && Double.compare(this.northPoleZ, other.northPoleZ) == 0
                    && Double.compare(this.southPoleZ, other.southPoleZ) == 0
                    && Double.compare(this.widthToHeightRatio, other.widthToHeightRatio) == 0
                    && Double.compare(this.primeMeridianX, other.primeMeridianX) == 0
                    && Double.compare(this.mapMinX, other.mapMinX) == 0
                    && Double.compare(this.mapMaxX, other.mapMaxX) == 0
                    && Double.compare(this.mapMinZ, other.mapMinZ) == 0
                    && Double.compare(this.mapMaxZ, other.mapMaxZ) == 0;
        }
    }
}
