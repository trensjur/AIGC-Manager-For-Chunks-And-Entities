package com.wwwwz.aigcs.client.map;

import com.wwwwz.aigcs.core.ChunkTile;

/**
 * Computes the relief shading of one recorded chunk from the heights of the
 * recorded tiles only.
 * <p>
 * The old sampler evaluated the surrounding <em>live</em> heightmap while a
 * chunk was recorded. A chunk sampled while its neighbour was still unloaded
 * got a different slope than the same border column recorded later, which left
 * permanent dark lines along chunk boundaries on the map (they vanished when
 * terrain shading was disabled). Deriving the shade here makes the result a
 * pure function of the recorded heights: both sides of a chunk border use the
 * same values and the seam disappears.
 * <p>
 * Missing neighbour tiles (the border of the recorded area) are extrapolated
 * from the opposite side, so the border keeps the slope of its own chunk
 * instead of flattening out.
 */
@SuppressWarnings("null")
public final class TileShading {
    /** Value stored in {@link ChunkTile#heights} for a column without a sample. */
    private static final int MISSING = Short.MIN_VALUE;
    private static final double SLOPE_SCALE = 0.075D;
    private static final double SHADE_SCALE = 160.0D;
    private static final double MIN_FACTOR = 0.60D;
    private static final double MAX_FACTOR = 1.40D;

    private TileShading() {
    }

    /**
     * Fills {@code out} with a shade byte per column ({@code 0} = flat, the
     * same layout as {@link ChunkTile#shade}).
     *
     * @param west  recorded tile west of {@code tile}, or {@code null}
     * @param east  recorded tile east of {@code tile}, or {@code null}
     * @param north recorded tile north of {@code tile}, or {@code null}
     * @param south recorded tile south of {@code tile}, or {@code null}
     */
    public static void compute(ChunkTile tile, ChunkTile west, ChunkTile east, ChunkTile north, ChunkTile south,
            byte[] out) {
        for (int x = 0; x < ChunkTile.SIZE; x++) {
            for (int z = 0; z < ChunkTile.SIZE; z++) {
                int index = ChunkTile.index(x, z);
                int own = tile.heights[index];
                if (own == MISSING) {
                    out[index] = 0;
                    continue;
                }
                int toWest = height(tile, west, x - 1, z);
                int toEast = height(tile, east, x + 1, z);
                int toNorth = height(tile, north, x, z - 1);
                int toSouth = height(tile, south, x, z + 1);
                // Extrapolate a missing side from the opposite one. For a linear
                // slope 2*own - opposite equals the real neighbour height, so the
                // border column keeps exactly the slope of the columns around it.
                int west0 = toWest;
                int east0 = toEast;
                int north0 = toNorth;
                int south0 = toSouth;
                if (toWest == MISSING) {
                    toWest = east0 != MISSING ? 2 * own - east0 : own;
                }
                if (toEast == MISSING) {
                    toEast = west0 != MISSING ? 2 * own - west0 : own;
                }
                if (toNorth == MISSING) {
                    toNorth = south0 != MISSING ? 2 * own - south0 : own;
                }
                if (toSouth == MISSING) {
                    toSouth = north0 != MISSING ? 2 * own - north0 : own;
                }
                double slopeX = (toWest - toEast) * 0.5D;
                double slopeZ = (toNorth - toSouth) * 0.5D;
                double factor = Math.max(MIN_FACTOR,
                        Math.min(MAX_FACTOR, 1.0D + (slopeX + slopeZ) * SLOPE_SCALE));
                out[index] = (byte) Math.round((factor - 1.0D) * SHADE_SCALE);
            }
        }
    }

    /**
     * Height of the column at {@code x/z}, reading the tile itself for columns
     * inside it and the border column of the neighbouring tile outside.
     */
    private static int height(ChunkTile tile, ChunkTile neighbour, int x, int z) {
        if (x >= 0 && x < ChunkTile.SIZE && z >= 0 && z < ChunkTile.SIZE) {
            return tile.heights[ChunkTile.index(x, z)];
        }
        if (neighbour == null) {
            return MISSING;
        }
        if (x < 0) {
            x = ChunkTile.SIZE - 1;
        } else if (x >= ChunkTile.SIZE) {
            x = 0;
        }
        if (z < 0) {
            z = ChunkTile.SIZE - 1;
        } else if (z >= ChunkTile.SIZE) {
            z = 0;
        }
        return neighbour.heights[ChunkTile.index(x, z)];
    }
}
