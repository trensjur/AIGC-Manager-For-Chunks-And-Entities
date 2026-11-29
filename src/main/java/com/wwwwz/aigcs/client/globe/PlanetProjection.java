package com.wwwwz.aigcs.client.globe;

import com.wwwwz.aigcs.compat.e2generator.E2GeneratorCompat;

/**
 * Projection between the block space of a finite planet and longitude /
 * latitude.
 * <p>
 * Both projections share the planet metrics (radius, half meridian, poles, map
 * bounds) reported by AIGC`s Equal Earth Generator; only the way a block
 * coordinate is mapped to an angle differs:
 * <ul>
 * <li>{@link GlobeProjection#EQUAL_EARTH} delegates to the other mod, so the
 * globe uses exactly the same Equal Earth projection as the world mask.</li>
 * <li>{@link GlobeProjection#CRASTER_PARABOLIC} reimplements the Craster
 * Parabolic formulas of {@code tfc_eratosthenes}:
 * {@code latitude = 90 * (z - equator) / halfMeridian} and
 * {@code x = longitude / 180 * 2 * halfMeridian * cos(latitude)}.</li>
 * </ul>
 * A latitude lookup table is built once per projection, so the software sphere
 * renderer never has to call the reflective Equal Earth inverse per pixel.
 */
@SuppressWarnings("null")
public final class PlanetProjection {
    private static final int LUT_SIZE = 512;

    private final E2GeneratorCompat.Geography geography;
    private final GlobeProjection mode;

    private final double equatorZ;
    private final double halfMeridian;
    private final double primeMeridianX;
    private final double mapMinX;
    private final double mapMaxX;
    private final double mapMinZ;
    private final double mapMaxZ;
    /**
     * Cached {@code |x at 180 degrees|} of the equator, used for Craster bounds.
     */
    private final double equatorHalfWidth;

    /** Block Z for every latitude step of the lookup table. */
    private final float[] zLut = new float[LUT_SIZE + 1];
    /** Block X per degree of longitude for every latitude step. */
    private final float[] lonScaleLut = new float[LUT_SIZE + 1];

    public PlanetProjection(E2GeneratorCompat.Geography geography, GlobeProjection mode) {
        this.geography = geography;
        this.mode = mode;
        this.equatorZ = geography.equatorZ();
        this.halfMeridian = geography.halfMeridian();
        this.primeMeridianX = geography.primeMeridianX();
        this.equatorHalfWidth = Math.abs(geography.xAtLongitude(180.0D, this.equatorZ) - this.primeMeridianX);
        if (mode == GlobeProjection.CRASTER_PARABOLIC) {
            // The Craster Parabolic map is exactly two half meridians wide.
            this.mapMinX = this.primeMeridianX - this.halfMeridian * 2.0D;
            this.mapMaxX = this.primeMeridianX + this.halfMeridian * 2.0D;
        } else {
            this.mapMinX = geography.mapMinX();
            this.mapMaxX = geography.mapMaxX();
        }
        this.mapMinZ = geography.mapMinZ();
        this.mapMaxZ = geography.mapMaxZ();
        this.buildLookupTables();
    }

    private void buildLookupTables() {
        for (int index = 0; index <= LUT_SIZE; index++) {
            double latitude = -90.0D + 180.0D * index / LUT_SIZE;
            double z = this.zAtLatitude(latitude);
            this.zLut[index] = (float) z;
            double scale = this.xAtLongitude(1.0D, z) - this.xAtLongitude(0.0D, z);
            this.lonScaleLut[index] = (float) scale;
        }
    }

    public E2GeneratorCompat.Geography geography() {
        return this.geography;
    }

    public GlobeProjection mode() {
        return this.mode;
    }

    public double latitudeAt(double z) {
        if (this.mode == GlobeProjection.CRASTER_PARABOLIC) {
            if (this.halfMeridian <= 1.0E-6D) {
                return 0.0D;
            }
            // The Craster Parabolic latitude is linear in the distance from the
            // equator. AIGC`s Equal Earth Generator places the north pole at the
            // negative Z side of its map, so the sign is flipped compared to
            // tfc_eratosthenes' own +Z-is-north convention; the projection
            // shape stays exactly the same (width proportional to cos(lat)).
            double latitude = -90.0D * (z - this.equatorZ) / this.halfMeridian;
            return Math.max(-90.0D, Math.min(90.0D, latitude));
        }
        return this.geography.latitudeAt(z);
    }

    public double longitudeAt(double x, double z) {
        if (this.mode == GlobeProjection.CRASTER_PARABOLIC) {
            double halfWidth = Math.abs(
                    this.xAtLongitude(180.0D, z) - this.primeMeridianX);
            if (halfWidth <= 1.0E-6D) {
                return 0.0D;
            }
            double longitude = 180.0D * (x - this.primeMeridianX) / halfWidth;
            return Math.max(-180.0D, Math.min(180.0D, longitude));
        }
        return this.geography.longitudeAt(x, z);
    }

    public double zAtLatitude(double latitude) {
        if (this.mode == GlobeProjection.CRASTER_PARABOLIC) {
            return this.equatorZ - this.halfMeridian * latitude / 90.0D;
        }
        return this.geography.zAtLatitude(latitude);
    }

    public double xAtLongitude(double longitude, double z) {
        if (this.mode == GlobeProjection.CRASTER_PARABOLIC) {
            double latitude = this.latitudeAt(z);
            double halfWidth = this.halfMeridian * 2.0D
                    * Math.cos(Math.toRadians(Math.max(-90.0D, Math.min(90.0D, latitude))));
            return this.primeMeridianX + longitude / 180.0D * halfWidth;
        }
        return this.geography.xAtLongitude(longitude, z);
    }

    public boolean isInsideMap(double x, double z) {
        if (this.mode == GlobeProjection.CRASTER_PARABOLIC) {
            return Math.abs(z - this.equatorZ) <= this.halfMeridian;
        }
        return this.geography.isInsideMap(x, z);
    }

    /** Block Z of a latitude, interpolated from the lookup table. */
    public double zAtLut(double latitude) {
        double position = (Math.max(-90.0D, Math.min(90.0D, latitude)) + 90.0D) / 180.0D * LUT_SIZE;
        int index = (int) position;
        if (index >= LUT_SIZE) {
            return this.zLut[LUT_SIZE];
        }
        double fraction = position - index;
        return this.zLut[index] + (this.zLut[index + 1] - this.zLut[index]) * fraction;
    }

    /** Block X of a longitude at a latitude, interpolated from the lookup table. */
    public double xAtLut(double latitude, double longitude) {
        double position = (Math.max(-90.0D, Math.min(90.0D, latitude)) + 90.0D) / 180.0D * LUT_SIZE;
        int index = (int) position;
        double scale;
        if (index >= LUT_SIZE) {
            scale = this.lonScaleLut[LUT_SIZE];
        } else {
            double fraction = position - index;
            scale = this.lonScaleLut[index]
                    + (this.lonScaleLut[index + 1] - this.lonScaleLut[index]) * fraction;
        }
        return this.primeMeridianX + longitude * scale;
    }

    public double equatorZ() {
        return this.equatorZ;
    }

    public double halfMeridian() {
        return this.halfMeridian;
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

    public double mapWidth() {
        return this.mapMaxX - this.mapMinX;
    }

    public double mapHeight() {
        return this.mapMaxZ - this.mapMinZ;
    }

    /** Width / height ratio of the flat map rectangle. */
    public double widthToHeightRatio() {
        double height = this.mapHeight();
        return height > 1.0E-6D ? this.mapWidth() / height : 2.0D;
    }

    /** Half width of the playable map at a block Z coordinate. */
    public double halfWidthAt(double z) {
        return Math.abs(this.xAtLongitude(180.0D, z) - this.primeMeridianX);
    }

    /** Equator half width, used to size the baked map texture. */
    public double equatorHalfWidth() {
        return this.equatorHalfWidth;
    }
}
