package com.wwwwz.aigcs.client.map;

import com.wwwwz.aigcs.client.ClientConfig;
import com.wwwwz.aigcs.core.ChunkTile;
import com.wwwwz.aigcs.util.MapColors;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.util.Mth;

/**
 * Bakes a {@link ChunkTile} into ready to blit ARGB colours.
 * <p>
 * Rasterising the world map used to evaluate shading, height tint and light for
 * every screen pixel on every rebuild. That made panning and zooming stutter.
 * The bake result only depends on the sampled tile and the visual settings, so
 * it is cached per tile fingerprint and the renderer can simply copy ints.
 * Day/night brightness is applied as a translucent overlay by the screen, which
 * keeps the cache valid while the sun moves.
 * <p>
 * Relief shading is <b>not</b> part of the bake any more: it is derived from
 * the
 * recorded tile heights while the texture is rasterised, so neighbouring chunks
 * always share the same height values and no seams can appear along chunk
 * borders. The cache is read by the background rasteriser thread while the
 * settings callbacks may clear it, so all access is synchronised.
 */
@SuppressWarnings("null")
public final class ChunkColorCache {
    private static final ChunkColorCache INSTANCE = new ChunkColorCache();
    private static final int MAX_ENTRIES = 32768;

    /**
     * The light/height settings a bake depends on, captured on the client
     * thread when a map rebuild is requested. The worker thread must not read
     * the config directly while the user may be editing it.
     */
    public record BakeStyle(boolean heightColor, double heightBlend, boolean dayNight, double lightIntensity) {
        public static BakeStyle capture() {
            return new BakeStyle(ClientConfig.MAP_HEIGHT_COLOR.getAsBoolean(),
                    ClientConfig.MAP_HEIGHT_BLEND.get(), ClientConfig.MAP_DAY_NIGHT.getAsBoolean(),
                    ClientConfig.MAP_LIGHT_INTENSITY.get());
        }
    }

    private record Baked(int style, int[] colors, int average) {
    }

    private final Long2ObjectOpenHashMap<Baked> baked = new Long2ObjectOpenHashMap<>();
    private volatile int styleVersion = 1;

    private ChunkColorCache() {
    }

    public static ChunkColorCache get() {
        return INSTANCE;
    }

    /** All settings that change the baked colours bump this value. */
    public synchronized void bumpStyle() {
        this.styleVersion++;
    }

    public int styleVersion() {
        return this.styleVersion;
    }

    /**
     * Same as {@link #colors(ChunkTile, long, int, BakeStyle)} using the tile's
     * current fingerprint.
     */
    public int[] colors(ChunkTile tile, int style, BakeStyle bakeStyle) {
        return this.colors(tile, tile.fingerprint(), style, bakeStyle);
    }

    /**
     * Returns the 16x16 colours of {@code tile}, baking them on the first call
     * for the current tile content and style version.
     */
    public int[] colors(ChunkTile tile, long fingerprint, int style, BakeStyle bakeStyle) {
        return this.baked(tile, fingerprint, style, bakeStyle).colors();
    }

    /**
     * One averaged colour of the tile, used when many chunks share a single
     * texture pixel. It avoids keeping a 16x16 colour array per visible chunk.
     */
    public int averageColor(ChunkTile tile, long fingerprint, int style, BakeStyle bakeStyle) {
        return this.baked(tile, fingerprint, style, bakeStyle).average();
    }

    private synchronized Baked baked(ChunkTile tile, long fingerprint, int style, BakeStyle bakeStyle) {
        Baked cached = this.baked.get(fingerprint);
        if (cached != null && cached.style() == style) {
            return cached;
        }

        int[] colors = bake(tile, bakeStyle);
        Baked value = new Baked(style, colors, average(colors));
        if (this.baked.size() >= MAX_ENTRIES) {
            this.baked.clear();
        }
        this.baked.put(fingerprint, value);
        return value;
    }

    private static int average(int[] colors) {
        long red = 0L;
        long green = 0L;
        long blue = 0L;
        int count = 0;
        for (int color : colors) {
            if (color == 0) {
                continue;
            }
            red += color & 0xFF;
            green += (color >>> 8) & 0xFF;
            blue += (color >>> 16) & 0xFF;
            count++;
        }
        if (count == 0) {
            return 0;
        }
        return 0xFF000000 | ((int) (blue / count) << 16) | ((int) (green / count) << 8)
                | (int) (red / count);
    }

    public synchronized void clear() {
        this.baked.clear();
    }

    private static int[] bake(ChunkTile tile, BakeStyle style) {
        boolean heightColor = style.heightColor();
        boolean dayNight = style.dayNight();
        double heightBlend = style.heightBlend();
        double lightIntensity = style.lightIntensity();

        int[] colors = new int[ChunkTile.AREA];
        for (int index = 0; index < ChunkTile.AREA; index++) {
            int color = tile.colors[index];
            if (color == 0) {
                continue;
            }
            double factor = 1.0D;
            if (heightColor) {
                short height = tile.heights[index];
                if (height != Short.MIN_VALUE) {
                    double normalised = Mth.clamp((height - 64.0D) / 160.0D, -0.5D, 0.5D);
                    factor *= 1.0D + normalised * heightBlend * 0.5D;
                }
            }
            if (dayNight) {
                double sky = tile.skyLight[index] / 15.0D;
                double block = tile.blockLight[index] / 15.0D;
                double light = Math.max(sky, block);
                factor *= 1.0D - (1.0D - (0.40D + 0.60D * light)) * lightIntensity;
            }
            colors[index] = factor == 1.0D ? color : MapColors.scaleAbgr(color, factor);
        }
        return colors;
    }
}
