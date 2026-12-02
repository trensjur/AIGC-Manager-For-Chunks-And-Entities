package com.wwwwz.aigcs.client.map;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.logging.LogUtils;
import com.wwwwz.aigcs.client.ClientChunkStore;
import com.wwwwz.aigcs.client.ClientConfig;
import com.wwwwz.aigcs.client.gpu.GlMapShader;
import com.wwwwz.aigcs.core.ChunkTile;
import com.wwwwz.aigcs.util.MapColors;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;

/**
 * Builds and draws the world map canvas.
 * <p>
 * The canvas is one dynamic texture that covers the visible area plus a
 * configurable margin. The texture is pinned to the world coordinates it was
 * built for, so panning and zooming only scales the existing texture on the GPU
 * instead of rasterising every visible chunk again.
 * <p>
 * Rasterising a large map used to run on the render thread and froze the game
 * while the map was opened or the canvas was rebuilt. The pixel work is now
 * done
 * by a single background thread: the render thread only captures a small
 * immutable request, uploads the finished pixel buffer and keeps drawing the
 * previous snapshot until the new one is ready. Only data that is cheap to read
 * (cached tiles) is touched off-thread; no live level access happens there.
 * <p>
 * Chunk colours are taken from {@link ChunkColorCache}, which means a rebuild
 * only copies integers instead of re-evaluating height tint and light per
 * pixel.
 * Relief shading is computed from the recorded tile heights while rasterising,
 * so the shading is continuous across chunk borders.
 */
@SuppressWarnings("null")
public final class MapTextureRenderer {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final AtomicInteger NEXT_ID = new AtomicInteger();
    private static final int MAX_TEXTURE_SIDE = 2048;
    private static final long MAX_TEXTURE_PIXELS = 4_000_000L;
    /** Camera drift in GUI pixels that forces a rebuild after the camera rests. */
    private static final double DRIFT_PIXELS = 10.0D;

    /**
     * One daemon thread rasterises every map texture (flat map, minimap and the
     * globe snapshot). Requests are latest-wins, so panning never queues up a
     * backlog of obsolete maps.
     */
    private static final ExecutorService RASTER_EXECUTOR = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "m4cne-map-raster");
        thread.setDaemon(true);
        thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
        return thread;
    });

    /** Immutable description of one texture bake. */
    private record Snapshot(int width, int height, ResourceLocation dimension, String worldKey, MapLayer layer,
            int sliceY, double minX, double minZ, double worldWidth, double worldHeight, boolean fixed,
            double centerX, double centerZ, double zoom, boolean shading, double shadingStrength, boolean gpu,
            int styleVersion, ChunkColorCache.BakeStyle bakeStyle) {
    }

    private record BakeRequest(long id, Snapshot snapshot, long storeVersion) {
    }

    private record BakeResult(BakeRequest request, int[] pixels) {
    }

    private final Minecraft minecraft = Minecraft.getInstance();

    private final AtomicLong requestIds = new AtomicLong();
    private final AtomicReference<BakeRequest> pendingRequest = new AtomicReference<>();
    private final AtomicReference<BakeResult> completedResult = new AtomicReference<>();
    private final Object workerLock = new Object();
    private boolean workerRunning;
    /** {@code true} while a request is queued or being rasterised. */
    private volatile boolean bakeInFlight;

    /** Minimaps rebuild while the player moves; the world map only when idle. */
    private boolean allowMotionRebuild;

    private DynamicTexture texture;
    private ResourceLocation textureId;
    private int textureWidth;
    private int textureHeight;
    private int[] buffer = new int[0];
    private boolean dirty = true;
    private boolean smooth;
    /** {@code true} when the current texture stores the shade byte in alpha. */
    private boolean gpuPacked;
    /** Mode used for the last submitted/drawn texture. */
    private boolean lastGpuMode;
    private long lastBuildAt;
    private long lastStoreVersion = Long.MIN_VALUE;
    private int lastStyle = -1;
    private MapLayer lastLayer;
    private int lastSliceY = Integer.MIN_VALUE;
    private ResourceLocation lastDimension;

    private boolean hasSnapshot;
    private double builtCenterX;
    private double builtCenterZ;
    private double builtZoom = 1.0D;
    private double builtMinX;
    private double builtMinZ;
    private double builtMaxX;
    private double builtMaxZ;

    /** Fixed rectangle mode (whole planet snapshot for the spherical map). */
    private boolean hasFixedSnapshot;
    private long lastFixedBuildAt;

    private boolean hasLastView;
    private double lastViewX;
    private double lastViewZ;
    private double lastViewZoom = 1.0D;
    private long lastViewChangeAt;

    public void markDirty() {
        this.dirty = true;
    }

    /** Allows rebuilds while the camera is still moving (used by the minimap). */
    public void setAllowMotionRebuild(boolean allow) {
        this.allowMotionRebuild = allow;
    }

    /**
     * Rebuilds the texture when needed and draws it, pinned to the world area it
     * was sampled for.
     */
    public void draw(GuiGraphics graphics, ClientLevel level, ResourceLocation dimension, MapCamera camera,
            int x, int y, int width, int height, MapLayer layer, int sliceY) {
        boolean gpu = ClientConfig.GPU_ACCELERATION.getAsBoolean() && GlMapShader.available();
        if (gpu != this.lastGpuMode) {
            // The texture packing depends on the mode; force one rebuild before
            // drawing again so a GPU packed alpha channel is never blitted.
            this.lastGpuMode = gpu;
            this.dirty = true;
            this.hasSnapshot = false;
            this.hasFixedSnapshot = false;
        }
        this.updateViewState(camera);
        this.applyCompleted(dimension);
        this.ensureBuilt(level, dimension, camera, width, height, layer, sliceY);
        if (!this.hasSnapshot || this.textureId == null) {
            return;
        }
        if (!gpu && this.gpuPacked) {
            // A GPU packed result arrived after the mode was switched off.
            this.hasSnapshot = false;
            this.dirty = true;
            return;
        }
        double zoom = camera.zoom();
        double centerScreenX = x + width / 2.0D;
        double centerScreenZ = y + height / 2.0D;
        int destX = (int) Math.floor(centerScreenX + (this.builtMinX - camera.centerX()) * zoom);
        int destY = (int) Math.floor(centerScreenZ + (this.builtMinZ - camera.centerZ()) * zoom);
        int destWidth = (int) Math.ceil((this.builtMaxX - this.builtMinX) * zoom);
        int destHeight = (int) Math.ceil((this.builtMaxZ - this.builtMinZ) * zoom);
        if (destWidth <= 0 || destHeight <= 0) {
            return;
        }
        if (gpu && this.gpuPacked) {
            double strength = ClientConfig.MAP_SHADING.getAsBoolean()
                    ? ClientConfig.MAP_SHADING_STRENGTH.get()
                    : 0.0D;
            if (GlMapShader.draw(graphics, this.textureId, destX, destY, destWidth, destHeight, strength)) {
                return;
            }
        }
        // Full texture into the destination rectangle: the explicit texture size
        // keeps the UV range at 0..1, so the map can never tile into quadrants.
        graphics.blit(this.textureId, destX, destY, destWidth, destHeight, 0.0F, 0.0F,
                this.textureWidth, this.textureHeight, this.textureWidth, this.textureHeight);
    }

    // --------------------------------------------------------------- building

    private void updateViewState(MapCamera camera) {
        double zoom = Math.max(camera.zoom(), 1.0E-4D);
        long now = System.currentTimeMillis();
        if (!this.hasLastView
                || Math.abs(camera.centerX() - this.lastViewX) * zoom > 1.0D
                || Math.abs(camera.centerZ() - this.lastViewZ) * zoom > 1.0D
                || Math.abs(zoom / this.lastViewZoom - 1.0D) > 1.0E-4D) {
            this.hasLastView = true;
            this.lastViewX = camera.centerX();
            this.lastViewZ = camera.centerZ();
            this.lastViewZoom = zoom;
            this.lastViewChangeAt = now;
        }
    }

    private void ensureBuilt(ClientLevel level, ResourceLocation dimension, MapCamera camera,
            int viewWidth, int viewHeight, MapLayer layer, int sliceY) {
        double zoom = Math.max(camera.zoom(), 1.0E-4D);
        double renderScale = ClientConfig.MAP_RENDER_SCALE.get();
        double overscan = ClientConfig.MAP_OVERSCAN.get();
        double worldWidth = viewWidth / zoom * (1.0D + overscan * 2.0D);
        double worldHeight = viewHeight / zoom * (1.0D + overscan * 2.0D);

        int wantedWidth = Mth.clamp((int) Math.ceil(worldWidth * zoom * renderScale), 1, MAX_TEXTURE_SIDE);
        int wantedHeight = Mth.clamp((int) Math.ceil(worldHeight * zoom * renderScale), 1, MAX_TEXTURE_SIDE);
        long pixelCount = (long) wantedWidth * wantedHeight;
        if (pixelCount > MAX_TEXTURE_PIXELS) {
            double factor = Math.sqrt(MAX_TEXTURE_PIXELS / (double) pixelCount);
            wantedWidth = Math.max(1, (int) Math.floor(wantedWidth * factor));
            wantedHeight = Math.max(1, (int) Math.floor(wantedHeight * factor));
        }
        if (wantedWidth != this.textureWidth || wantedHeight != this.textureHeight) {
            this.createTexture(wantedWidth, wantedHeight);
        }

        boolean smoothNow = ClientConfig.MAP_SMOOTH_TEXTURE.getAsBoolean();
        if (this.texture != null && smoothNow != this.smooth) {
            this.texture.setFilter(smoothNow, false);
            this.smooth = smoothNow;
        }

        long storeVersion = ClientChunkStore.get().version();
        if (storeVersion != this.lastStoreVersion) {
            this.lastStoreVersion = storeVersion;
            this.dirty = true;
        }
        int style = ChunkColorCache.get().styleVersion();
        if (style != this.lastStyle) {
            this.lastStyle = style;
            this.dirty = true;
        }
        if (layer != this.lastLayer || sliceY != this.lastSliceY) {
            this.lastLayer = layer;
            this.lastSliceY = sliceY;
            this.dirty = true;
        }
        if (!dimension.equals(this.lastDimension)) {
            this.lastDimension = dimension;
            this.dirty = true;
            this.hasSnapshot = false;
        }

        long now = System.currentTimeMillis();
        boolean settled = now - this.lastViewChangeAt >= ClientConfig.MAP_SETTLE_MS.getAsInt();
        boolean viewDrift = !this.hasSnapshot
                || Math.abs(this.builtCenterX - camera.centerX()) * zoom > DRIFT_PIXELS
                || Math.abs(this.builtCenterZ - camera.centerZ()) * zoom > DRIFT_PIXELS
                || Math.abs(this.builtZoom / zoom - 1.0D) > 0.04D;
        if (!this.dirty && !viewDrift) {
            return;
        }
        if (this.hasSnapshot && !settled && !this.allowMotionRebuild) {
            // Keep dragging and zooming perfectly smooth: the current snapshot is
            // just scaled until the camera comes to rest.
            return;
        }
        if (now - this.lastBuildAt < ClientConfig.MAP_REBUILD_INTERVAL_MS.getAsInt()) {
            return;
        }
        this.lastBuildAt = now;
        this.dirty = false;
        double minX = camera.centerX() - worldWidth / 2.0D;
        double minZ = camera.centerZ() - worldHeight / 2.0D;
        this.submitSnapshot(new Snapshot(this.textureWidth, this.textureHeight, dimension,
                ClientChunkStore.get().worldKey(), layer, sliceY,
                minX, minZ, worldWidth, worldHeight, false, camera.centerX(), camera.centerZ(), camera.zoom(),
                ClientConfig.MAP_SHADING.getAsBoolean(), ClientConfig.MAP_SHADING_STRENGTH.get(),
                ClientConfig.GPU_ACCELERATION.getAsBoolean() && GlMapShader.available(),
                ChunkColorCache.get().styleVersion(), ChunkColorCache.BakeStyle.capture()));
    }

    // ------------------------------------------------------- background bake

    /**
     * Queues a snapshot for the rasteriser thread. Only the newest request is
     * kept, so a camera that keeps moving never builds up a backlog of maps that
     * are already obsolete.
     */
    private void submitSnapshot(Snapshot snapshot) {
        BakeRequest request = new BakeRequest(this.requestIds.incrementAndGet(), snapshot,
                ClientChunkStore.get().version());
        this.bakeInFlight = true;
        this.pendingRequest.set(request);
        synchronized (this.workerLock) {
            if (!this.workerRunning) {
                this.workerRunning = true;
                RASTER_EXECUTOR.execute(this::drainRequests);
            }
        }
    }

    private void drainRequests() {
        while (true) {
            BakeRequest request = this.pendingRequest.getAndSet(null);
            if (request != null) {
                // A newer request arrived while this one was waiting: skip it.
                if (this.pendingRequest.get() != null) {
                    continue;
                }
                try {
                    int[] pixels = rasterise(request.snapshot());
                    if (pixels != null) {
                        this.completedResult.set(new BakeResult(request, pixels));
                    }
                } catch (RuntimeException exception) {
                    LOGGER.error("Failed to rasterise the world map texture", exception);
                }
                continue;
            }
            synchronized (this.workerLock) {
                if (this.pendingRequest.get() == null) {
                    this.workerRunning = false;
                    this.bakeInFlight = false;
                    return;
                }
            }
        }
    }

    /**
     * Copies a finished background bake into the dynamic texture. Uploading is
     * the only part that has to happen on the render thread.
     *
     * @return {@code true} when a result was applied
     */
    private boolean applyCompleted(ResourceLocation expectedDimension) {
        BakeResult result = this.completedResult.getAndSet(null);
        if (result == null) {
            return false;
        }
        Snapshot spec = result.request().snapshot();
        if (!spec.dimension().equals(expectedDimension)
                || !spec.worldKey().equals(ClientChunkStore.get().worldKey())) {
            return false;
        }
        if (spec.width() != this.textureWidth || spec.height() != this.textureHeight) {
            // The window changed size while the bake was running.
            return false;
        }
        this.buffer = result.pixels();
        this.upload();
        this.gpuPacked = spec.gpu();
        if (spec.fixed()) {
            this.hasFixedSnapshot = true;
            this.hasSnapshot = false;
            this.lastFixedBuildAt = System.currentTimeMillis();
        } else {
            this.builtCenterX = spec.centerX();
            this.builtCenterZ = spec.centerZ();
            this.builtZoom = spec.zoom();
            this.builtMinX = spec.minX();
            this.builtMinZ = spec.minZ();
            this.builtMaxX = spec.minX() + spec.worldWidth();
            this.builtMaxZ = spec.minZ() + spec.worldHeight();
            this.hasSnapshot = true;
            this.hasFixedSnapshot = false;
        }
        if (result.request().storeVersion() != ClientChunkStore.get().version()
                || spec.styleVersion() != ChunkColorCache.get().styleVersion()) {
            // The data changed while the bake was running: refresh once more.
            this.dirty = true;
        }
        return true;
    }

    private void createTexture(int width, int height) {
        this.releaseTexture();
        this.textureWidth = width;
        this.textureHeight = height;
        this.buffer = new int[width * height];
        NativeImage image = new NativeImage(NativeImage.Format.RGBA, width, height, false);
        this.texture = new DynamicTexture(image);
        this.textureId = this.minecraft.getTextureManager().register(
                "m4cne/world_map_" + NEXT_ID.incrementAndGet(), this.texture);
        this.smooth = ClientConfig.MAP_SMOOTH_TEXTURE.getAsBoolean();
        this.texture.setFilter(this.smooth, false);
        this.gpuPacked = false;
        this.dirty = true;
        this.hasSnapshot = false;
        this.hasFixedSnapshot = false;
    }

    // ------------------------------------------------- fixed (planet) mode

    /**
     * Bakes a snapshot of an explicit world rectangle instead of the current
     * camera view. The spherical map uses this to render the already existing
     * world map texture onto the planet: the same DynamicTexture and pixel buffer
     * as the flat map are reused, so no second planet texture is produced.
     *
     * @param refreshIntervalMs minimum delay between two data driven rebuilds
     * @return {@code true} when the snapshot was rebuilt
     */
    public boolean buildFixedSnapshot(ClientLevel level, ResourceLocation dimension, MapLayer layer, int sliceY,
            double minX, double minZ, double maxX, double maxZ, int maxSide, long refreshIntervalMs) {
        boolean applied = this.applyCompleted(dimension);
        double worldWidth = maxX - minX;
        double worldHeight = maxZ - minZ;
        if (!(worldWidth > 1.0D) || !(worldHeight > 1.0D)) {
            return applied;
        }
        int side = Mth.clamp(maxSide, 64, MAX_TEXTURE_SIDE);
        int wantedWidth;
        int wantedHeight;
        if (worldWidth >= worldHeight) {
            wantedWidth = side;
            wantedHeight = Math.max(1, (int) Math.round(side * worldHeight / worldWidth));
        } else {
            wantedHeight = side;
            wantedWidth = Math.max(1, (int) Math.round(side * worldWidth / worldHeight));
        }
        wantedWidth = Mth.clamp(wantedWidth, 1, MAX_TEXTURE_SIDE);
        wantedHeight = Mth.clamp(wantedHeight, 1, MAX_TEXTURE_SIDE);
        long pixelCount = (long) wantedWidth * wantedHeight;
        if (pixelCount > MAX_TEXTURE_PIXELS) {
            double factor = Math.sqrt(MAX_TEXTURE_PIXELS / (double) pixelCount);
            wantedWidth = Math.max(1, (int) Math.floor(wantedWidth * factor));
            wantedHeight = Math.max(1, (int) Math.floor(wantedHeight * factor));
        }
        if (wantedWidth != this.textureWidth || wantedHeight != this.textureHeight) {
            this.createTexture(wantedWidth, wantedHeight);
        }

        long storeVersion = ClientChunkStore.get().version();
        if (storeVersion != this.lastStoreVersion) {
            this.lastStoreVersion = storeVersion;
            this.dirty = true;
        }
        int style = ChunkColorCache.get().styleVersion();
        if (style != this.lastStyle) {
            this.lastStyle = style;
            this.dirty = true;
        }
        if (layer != this.lastLayer || sliceY != this.lastSliceY) {
            this.lastLayer = layer;
            this.lastSliceY = sliceY;
            this.dirty = true;
        }
        if (!dimension.equals(this.lastDimension)) {
            this.lastDimension = dimension;
            this.dirty = true;
            this.hasFixedSnapshot = false;
        }
        if (!this.dirty && this.hasFixedSnapshot) {
            return applied;
        }
        if (!this.hasFixedSnapshot) {
            if (this.bakeInFlight) {
                // A bake is already queued or running; wait for it instead of
                // replacing the request on every frame.
                return applied;
            }
            // The texture still contains the flat map view (or another size): a
            // planet snapshot has to be baked before it can be sampled.
            this.dirty = true;
        }
        long now = System.currentTimeMillis();
        if (this.hasFixedSnapshot && now - this.lastFixedBuildAt < Math.max(0L, refreshIntervalMs)) {
            // The chunk recorder updates the store every tick; only refresh the
            // planet texture every few seconds so it is not baked continuously.
            return applied;
        }
        this.lastFixedBuildAt = now;
        this.lastBuildAt = now;
        this.dirty = false;
        this.submitSnapshot(new Snapshot(this.textureWidth, this.textureHeight, dimension,
                ClientChunkStore.get().worldKey(), layer, sliceY,
                minX, minZ, worldWidth, worldHeight, true, 0.0D, 0.0D, 1.0D,
                ClientConfig.MAP_SHADING.getAsBoolean(), ClientConfig.MAP_SHADING_STRENGTH.get(), false,
                ChunkColorCache.get().styleVersion(), ChunkColorCache.BakeStyle.capture()));
        // Never let the normal flat map draw pin this whole planet snapshot; the
        // next flat frame rebuilds the view sized texture as usual.
        this.hasSnapshot = false;
        return applied;
    }

    /** @return the pixel buffer of the last snapshot (world map texture data) */
    public int[] snapshotPixels() {
        return this.buffer;
    }

    public int snapshotWidth() {
        return this.textureWidth;
    }

    public int snapshotHeight() {
        return this.textureHeight;
    }

    public ResourceLocation textureId() {
        return this.textureId;
    }

    // ------------------------------------------------------------ rasteriser

    /**
     * Rasterises one snapshot into a fresh pixel buffer. This runs on the
     * background worker thread, so it only touches the synchronised client
     * chunk store and the thread safe colour / cave caches. The live level is
     * never accessed here.
     *
     * @return the pixel buffer, or {@code null} for an invalid snapshot
     */
    private static int[] rasterise(Snapshot spec) {
        int width = spec.width();
        int height = spec.height();
        double worldWidth = spec.worldWidth();
        double worldHeight = spec.worldHeight();
        if (width <= 0 || height <= 0 || !(worldWidth > 0.0D) || !(worldHeight > 0.0D)) {
            return null;
        }
        int[] buffer = new int[width * height];
        double minX = spec.minX();
        double minZ = spec.minZ();
        double maxX = minX + worldWidth;
        double maxZ = minZ + worldHeight;
        double pixelsPerBlockX = width / worldWidth;
        double pixelsPerBlockZ = height / worldHeight;

        // Block coordinate of every output pixel. Computing them once per rebuild
        // removes two divisions and a floor from the per-chunk inner loops.
        int[] blockXByColumn = new int[width];
        double inversePixelsPerBlockX = 1.0D / pixelsPerBlockX;
        for (int pixelX = 0; pixelX < width; pixelX++) {
            blockXByColumn[pixelX] = (int) Math.floor(minX + (pixelX + 0.5D) * inversePixelsPerBlockX);
        }
        int[] blockZByRow = new int[height];
        double inversePixelsPerBlockZ = 1.0D / pixelsPerBlockZ;
        for (int pixelZ = 0; pixelZ < height; pixelZ++) {
            blockZByRow[pixelZ] = (int) Math.floor(minZ + (pixelZ + 0.5D) * inversePixelsPerBlockZ);
        }

        boolean caveLayer = spec.layer() == MapLayer.CAVE;
        double chunkPixelsX = pixelsPerBlockX * 16.0D;
        double chunkPixelsZ = pixelsPerBlockZ * 16.0D;
        if (chunkPixelsX < 1.0D || chunkPixelsZ < 1.0D) {
            // Far zoom: many cached chunks share a single output pixel. Sampling
            // the texture pixels keeps the cost independent of the cache size.
            drawByPixel(buffer, spec, blockXByColumn, blockZByRow, caveLayer);
            return buffer;
        }

        int minChunkX = Mth.floor(minX / 16.0D);
        int maxChunkX = Mth.floor(maxX / 16.0D);
        int minChunkZ = Mth.floor(minZ / 16.0D);
        int maxChunkZ = Mth.floor(maxZ / 16.0D);
        ClientChunkStore store = ClientChunkStore.get();
        CaveTileCache caveCache = CaveTileCache.get();
        ChunkColorCache colorCache = ChunkColorCache.get();
        ResourceLocation dimension = spec.dimension();
        boolean shading = spec.shading() && spec.shadingStrength() != 0.0D;
        double shadingStrength = spec.shadingStrength();
        // GPU mode stores the shade byte in the texture alpha and lets the
        // shader scale the colour per screen pixel.
        boolean gpuPacked = spec.gpu();
        // One scratch buffer for every chunk of this bake; TileShading overwrites
        // all 256 entries, so it can be reused without clearing.
        byte[] shade = shading ? new byte[ChunkTile.AREA] : null;

        // Only walk the 32x32 chunk regions that overlap the texture instead of
        // every chunk ever sampled.
        store.forEachRegion(dimension, minChunkX, minChunkZ, maxChunkX, maxChunkZ, (key, entry) -> {
            int chunkX = ChunkPos.getX(key);
            int chunkZ = ChunkPos.getZ(key);
            ChunkTile tile;
            long fingerprint;
            if (caveLayer) {
                tile = caveCache.get(dimension, chunkX, chunkZ, spec.sliceY());
                if (tile == null) {
                    return;
                }
                fingerprint = tile.fingerprint();
            } else {
                tile = entry.tile();
                fingerprint = entry.tileFingerprint();
            }
            double chunkMinX = chunkX * 16.0D;
            double chunkMinZ = chunkZ * 16.0D;

            int x0 = (int) Math.floor((chunkMinX - minX) * pixelsPerBlockX);
            int x1 = (int) Math.ceil((chunkMinX + 16.0D - minX) * pixelsPerBlockX) - 1;
            int z0 = (int) Math.floor((chunkMinZ - minZ) * pixelsPerBlockZ);
            int z1 = (int) Math.ceil((chunkMinZ + 16.0D - minZ) * pixelsPerBlockZ) - 1;
            if (x1 < x0) {
                x1 = x0;
            }
            if (z1 < z0) {
                z1 = z0;
            }
            if (x1 < 0 || z1 < 0 || x0 >= width || z0 >= height) {
                return;
            }
            x0 = Mth.clamp(x0, 0, width - 1);
            x1 = Mth.clamp(x1, 0, width - 1);
            z0 = Mth.clamp(z0, 0, height - 1);
            z1 = Mth.clamp(z1, 0, height - 1);

            int[] colors = colorCache.colors(tile, fingerprint, spec.styleVersion(), spec.bakeStyle());
            if (shade != null) {
                TileShading.compute(tile,
                        tileAt(store, caveCache, dimension, chunkX - 1, chunkZ, caveLayer, spec.sliceY()),
                        tileAt(store, caveCache, dimension, chunkX + 1, chunkZ, caveLayer, spec.sliceY()),
                        tileAt(store, caveCache, dimension, chunkX, chunkZ - 1, caveLayer, spec.sliceY()),
                        tileAt(store, caveCache, dimension, chunkX, chunkZ + 1, caveLayer, spec.sliceY()),
                        shade);
            }
            int baseX = chunkX << 4;
            int baseZ = chunkZ << 4;
            for (int pixelZ = z0; pixelZ <= z1; pixelZ++) {
                int localZ = blockZByRow[pixelZ] - baseZ;
                if (localZ < 0) {
                    localZ = 0;
                } else if (localZ > 15) {
                    localZ = 15;
                }
                int rowOffset = pixelZ * width;
                for (int pixelX = x0; pixelX <= x1; pixelX++) {
                    int localX = blockXByColumn[pixelX] - baseX;
                    if (localX < 0) {
                        localX = 0;
                    } else if (localX > 15) {
                        localX = 15;
                    }
                    int tileIndex = (localX << 4) + localZ;
                    int color = colors[tileIndex];
                    if (color == 0) {
                        continue;
                    }
                    if (shade != null) {
                        int value = shade[tileIndex];
                        if (gpuPacked) {
                            // The shader reconstructs the shade factor from the
                            // alpha channel; 128 is a flat column.
                            color = (color & 0x00FFFFFF) | (((value + 128) & 0xFF) << 24);
                        } else if (value != 0) {
                            color = MapColors.scaleAbgr(color, 1.0D + value / 160.0D * shadingStrength);
                        }
                    } else if (gpuPacked) {
                        color = (color & 0x00FFFFFF) | 0x80000000;
                    }
                    buffer[rowOffset + pixelX] = color;
                }
            }
        });
        return buffer;
    }

    /** Recorded tile of a chunk (surface or cave slice), or {@code null}. */
    private static ChunkTile tileAt(ClientChunkStore store, CaveTileCache caveCache, ResourceLocation dimension,
            int chunkX, int chunkZ, boolean caveLayer, int sliceY) {
        if (caveLayer) {
            return caveCache.get(dimension, chunkX, chunkZ, sliceY);
        }
        ClientChunkStore.Entry entry = store.get(dimension, chunkX, chunkZ);
        return entry != null ? entry.tile() : null;
    }

    /**
     * Fallback for very low zoom levels where one output pixel covers many
     * chunks. Instead of iterating every cached chunk, each texture pixel looks
     * up the chunk at its block coordinate and uses the chunk's averaged colour.
     * The work is therefore bounded by the texture size, not by the (unlimited)
     * chunk cache.
     */
    private static void drawByPixel(int[] buffer, Snapshot spec, int[] blockXByColumn, int[] blockZByRow,
            boolean caveLayer) {
        ClientChunkStore store = ClientChunkStore.get();
        CaveTileCache caveCache = CaveTileCache.get();
        ChunkColorCache colorCache = ChunkColorCache.get();
        ResourceLocation dimension = spec.dimension();
        int width = spec.width();
        int height = spec.height();
        boolean gpuPacked = spec.gpu();
        for (int pixelZ = 0; pixelZ < height; pixelZ++) {
            int chunkZ = blockZByRow[pixelZ] >> 4;
            int rowOffset = pixelZ * width;
            int lastChunkX = Integer.MIN_VALUE;
            int color = 0;
            for (int pixelX = 0; pixelX < width; pixelX++) {
                int chunkX = blockXByColumn[pixelX] >> 4;
                if (chunkX != lastChunkX) {
                    lastChunkX = chunkX;
                    color = colorAt(store, caveCache, colorCache, spec, chunkX, chunkZ, caveLayer);
                    if (gpuPacked && color != 0) {
                        // No per-chunk shade is available at this zoom; flat shade.
                        color = (color & 0x00FFFFFF) | 0x80000000;
                    }
                }
                if (color != 0) {
                    buffer[rowOffset + pixelX] = color;
                }
            }
        }
    }

    private static int colorAt(ClientChunkStore store, CaveTileCache caveCache, ChunkColorCache colorCache,
            Snapshot spec, int chunkX, int chunkZ, boolean caveLayer) {
        if (caveLayer) {
            ChunkTile caveTile = caveCache.get(spec.dimension(), chunkX, chunkZ, spec.sliceY());
            return caveTile != null
                    ? colorCache.averageColor(caveTile, caveTile.fingerprint(), spec.styleVersion(),
                            spec.bakeStyle())
                    : 0;
        }
        ClientChunkStore.Entry entry = store.get(spec.dimension(), chunkX, chunkZ);
        return entry != null
                ? colorCache.averageColor(entry.tile(), entry.tileFingerprint(), spec.styleVersion(),
                        spec.bakeStyle())
                : 0;
    }

    /**
     * Copies the finished pixel buffer into the dynamic texture. Using the bulk
     * pixel buffer of the native image is much faster than thousands of
     * bounds-checked {@code setPixelRGBA} calls.
     */
    private void upload() {
        if (this.texture == null) {
            return;
        }
        NativeImage image = this.texture.getPixels();
        if (image == null) {
            return;
        }
        int[] source = this.buffer;
        if (source.length < this.textureWidth * this.textureHeight) {
            return;
        }
        int[] cursor = { 0 };
        image.applyToAllPixels(ignored -> source[cursor[0]++]);
        this.texture.upload();
    }

    /**
     * Samples a few missing cave slices inside the current view.
     *
     * @return {@code true} when the map data changed
     */
    public boolean prefetchCave(ClientLevel level, ResourceLocation dimension, MapCamera camera,
            int viewWidth, int viewHeight, int sliceY, int budget) {
        if (budget <= 0) {
            return false;
        }
        double zoom = camera.zoom();
        double viewMinX = camera.centerX() - viewWidth / 2.0D / zoom - 16.0D;
        double viewMaxX = camera.centerX() + viewWidth / 2.0D / zoom + 16.0D;
        double viewMinZ = camera.centerZ() - viewHeight / 2.0D / zoom - 16.0D;
        double viewMaxZ = camera.centerZ() + viewHeight / 2.0D / zoom + 16.0D;
        int[] remaining = { budget };
        boolean[] changed = { false };
        int minChunkX = Mth.floor(viewMinX / 16.0D);
        int maxChunkX = Mth.floor(viewMaxX / 16.0D);
        int minChunkZ = Mth.floor(viewMinZ / 16.0D);
        int maxChunkZ = Mth.floor(viewMaxZ / 16.0D);

        ClientChunkStore.get().forEachRegion(dimension, minChunkX, minChunkZ, maxChunkX, maxChunkZ, (key, entry) -> {
            if (remaining[0] <= 0) {
                return;
            }
            int chunkX = ChunkPos.getX(key);
            int chunkZ = ChunkPos.getZ(key);
            if (!level.getChunkSource().hasChunk(chunkX, chunkZ)) {
                return;
            }
            if (CaveTileCache.get().get(dimension, chunkX, chunkZ, sliceY) != null) {
                return;
            }
            remaining[0]--;
            if (CaveTileCache.get().sample(level, dimension, chunkX, chunkZ, sliceY)) {
                changed[0] = true;
            }
        });
        if (changed[0]) {
            this.dirty = true;
        }
        return changed[0];
    }

    public int textureWidth() {
        return this.textureWidth;
    }

    public int textureHeight() {
        return this.textureHeight;
    }

    public void close() {
        this.pendingRequest.set(null);
        this.completedResult.set(null);
        this.releaseTexture();
        this.buffer = new int[0];
        this.textureWidth = 0;
        this.textureHeight = 0;
        this.hasSnapshot = false;
        this.hasLastView = false;
        this.dirty = true;
        this.lastStoreVersion = Long.MIN_VALUE;
        this.lastStyle = -1;
        this.lastDimension = null;
        this.lastFixedBuildAt = 0L;
        this.hasFixedSnapshot = false;
    }

    private void releaseTexture() {
        if (this.textureId != null) {
            this.minecraft.getTextureManager().release(this.textureId);
            this.textureId = null;
            this.texture = null;
        }
    }
}
