package com.wwwwz.aigcs.client;

import com.wwwwz.aigcs.core.ChunkTile;
import com.wwwwz.aigcs.util.MapColors;

import net.minecraft.client.Minecraft;
import net.minecraft.client.color.block.BlockColors;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.lighting.LayerLightEventListener;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.MapColor;

/**
 * Turns one loaded client chunk into a {@link ChunkTile}.
 * <p>
 * Height, colour and light are sampled separately so the renderer can adjust
 * shading and the day/night cycle later without touching a single block again.
 * Only the chunk's own 16x16 columns are read, through the already resolved
 * {@link LevelChunk}, so no per-column chunk lookup is needed. Relief shading
 * is
 * derived from the heights of neighbouring <em>recorded tiles</em> when the map
 * texture is rasterised. That keeps the sample cheap and, more importantly,
 * makes the shading independent of which chunks happened to be loaded at sample
 * time (the old neighbour heightmap reads painted dark seams along borders).
 */
@SuppressWarnings("null")
public final class ClientChunkSampler {

    /**
     * Samples {@code chunkX/chunkZ} into {@code tile}.
     *
     * @return {@code false} when the chunk is not loaded or completely empty;
     *         the tile is cleared in that case
     */
    public boolean sample(ClientLevel level, int chunkX, int chunkZ, ChunkTile tile) {
        tile.clear();
        if (!level.getChunkSource().hasChunk(chunkX, chunkZ)) {
            return false;
        }
        LevelChunk chunk = level.getChunk(chunkX, chunkZ);
        if (chunk.isEmpty()) {
            return false;
        }

        Minecraft minecraft = Minecraft.getInstance();
        BlockColors blockColors = minecraft.getBlockColors();
        LevelLightEngine lightEngine = level.getLightEngine();
        LayerLightEventListener skyLight = lightEngine.getLayerListener(LightLayer.SKY);
        LayerLightEventListener blockLight = lightEngine.getLayerListener(LightLayer.BLOCK);
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        int minY = level.getMinBuildHeight();

        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                // ChunkAccess#getHeight is the top non-air block; Level#getHeight
                // adds one. The block at the top is what the map samples.
                int top = chunk.getHeight(Heightmap.Types.WORLD_SURFACE, x, z);
                if (top <= minY) {
                    continue;
                }
                int index = ChunkTile.index(x, z);
                BlockPos pos = new BlockPos(baseX + x, top, baseZ + z);
                BlockState state = chunk.getBlockState(pos);
                if (state.isAir()) {
                    tile.heights[index] = (short) top;
                    continue;
                }

                int rgb = baseColor(level, blockColors, pos, state);
                FluidState fluid = state.getFluidState();
                if (!fluid.isEmpty()) {
                    rgb = MapColors.scaleRgb(rgb, waterDepthFactor(chunk, pos, minY));
                }
                tile.colors[index] = MapColors.rgbToAbgr(rgb);
                tile.heights[index] = (short) top;

                BlockPos above = pos.above();
                tile.skyLight[index] = (byte) skyLight.getLightValue(above);
                tile.blockLight[index] = (byte) blockLight.getLightValue(above);
            }
        }
        return true;
    }

    /**
     * Samples the first solid block below {@code sliceY} for every column of a
     * chunk. The downward search is unlimited: it continues all the way to the
     * bottom of the world, so a column always ends at its real cave floor.
     *
     * @return {@code false} when the chunk is not loaded or completely empty
     */
    public boolean sampleCave(ClientLevel level, int chunkX, int chunkZ, int sliceY, ChunkTile tile) {
        tile.clear();
        if (!level.getChunkSource().hasChunk(chunkX, chunkZ)) {
            return false;
        }
        LevelChunk chunk = level.getChunk(chunkX, chunkZ);
        if (chunk.isEmpty()) {
            return false;
        }

        Minecraft minecraft = Minecraft.getInstance();
        BlockColors blockColors = minecraft.getBlockColors();
        LevelLightEngine lightEngine = level.getLightEngine();
        LayerLightEventListener skyLight = lightEngine.getLayerListener(LightLayer.SKY);
        LayerLightEventListener blockLight = lightEngine.getLayerListener(LightLayer.BLOCK);
        int baseX = chunkX << 4;
        int baseZ = chunkZ << 4;
        int minY = level.getMinBuildHeight();
        int maxY = level.getMaxBuildHeight() - 1;
        int top = Mth.clamp(sliceY, minY + 1, maxY);

        for (int x = 0; x < 16; x++) {
            for (int z = 0; z < 16; z++) {
                int foundY = this.findCaveFloor(chunk, baseX + x, baseZ + z, top, minY);
                if (foundY < minY) {
                    continue;
                }
                int index = ChunkTile.index(x, z);
                BlockPos pos = new BlockPos(baseX + x, foundY, baseZ + z);
                BlockState state = chunk.getBlockState(pos);
                if (state.isAir()) {
                    continue;
                }

                int rgb = baseColor(level, blockColors, pos, state);
                FluidState fluid = state.getFluidState();
                if (!fluid.isEmpty()) {
                    rgb = MapColors.scaleRgb(rgb, waterDepthFactor(chunk, pos, minY));
                }
                tile.colors[index] = MapColors.rgbToAbgr(rgb);
                tile.heights[index] = (short) foundY;

                BlockPos above = pos.above();
                tile.skyLight[index] = (byte) skyLight.getLightValue(above);
                tile.blockLight[index] = (byte) blockLight.getLightValue(above);
            }
        }
        return true;
    }

    /** Returns the first non-air block at or below {@code top}, or -1. */
    private int findCaveFloor(LevelChunk chunk, int worldX, int worldZ, int top, int minY) {
        BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos(worldX, top, worldZ);
        for (int y = top; y >= minY; y--) {
            cursor.setY(y);
            BlockState state = chunk.getBlockState(cursor);
            if (!state.isAir()) {
                return y;
            }
        }
        return -1;
    }

    /** -1 is the "no cave floor" result of {@link #findCaveFloor}. */
    private static int baseColor(ClientLevel level, BlockColors blockColors, BlockPos pos, BlockState state) {
        int tint = blockColors.getColor(state, level, pos, 0);
        if (tint != -1) {
            return tint & 0xFFFFFF;
        }
        MapColor mapColor = state.getMapColor(level, pos);
        if (mapColor == null) {
            return 0x808080;
        }
        return MapColors.abgrToRgb(mapColor.calculateRGBColor(MapColor.Brightness.NORMAL));
    }

    private static double waterDepthFactor(LevelChunk chunk, BlockPos surface, int minY) {
        int depth = 0;
        BlockPos.MutableBlockPos cursor = surface.mutable();
        for (int i = 0; i < 12; i++) {
            cursor.move(0, -1, 0);
            if (cursor.getY() <= minY) {
                break;
            }
            if (chunk.getBlockState(cursor).getFluidState().isEmpty()) {
                break;
            }
            depth++;
        }
        return 1.0D - Math.min(0.45D, depth * 0.035D);
    }
}
