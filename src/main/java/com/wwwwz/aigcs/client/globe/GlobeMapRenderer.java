package com.wwwwz.aigcs.client.globe;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.logging.LogUtils;
import com.wwwwz.aigcs.client.ClientChunkStore;
import com.wwwwz.aigcs.client.ClientConfig;
import com.wwwwz.aigcs.client.claim.ClaimStore;
import com.wwwwz.aigcs.client.entity.ClientEntityMarkerCache;
import com.wwwwz.aigcs.client.entity.EntityIconCache;
import com.wwwwz.aigcs.client.geo.GeoFormatter;
import com.wwwwz.aigcs.client.map.EntityDisplayMode;
import com.wwwwz.aigcs.client.map.EntityMarkerStyle;
import com.wwwwz.aigcs.client.map.HighlightedPlayers;
import com.wwwwz.aigcs.client.map.MapLayer;
import com.wwwwz.aigcs.client.map.MapTextureRenderer;
import com.wwwwz.aigcs.client.map.MapViewport;
import com.wwwwz.aigcs.client.map.OreScanCache;
import com.wwwwz.aigcs.client.map.PlayerArrowTexture;
import com.wwwwz.aigcs.client.map.SlimeChunkCache;
import com.wwwwz.aigcs.client.map.WaypointStore;
import com.wwwwz.aigcs.compat.e2generator.E2GeneratorCompat;
import com.wwwwz.aigcs.core.ChunkTile;

import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.Font;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.MobCategory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import org.slf4j.Logger;

/**
 * Software sphere renderer of the world map.
 * <p>
 * The already existing world map texture (the one {@link MapTextureRenderer}
 * bakes for the flat map) is sampled through the inverse of the configured
 * projection ({@link PlanetProjection}) for every pixel of an orthographic
 * sphere. No separate planet texture is baked: the spherical map literally
 * renders the world map texture onto the sphere. Rotating or zooming the globe
 * therefore never rebuilds the map texture, it only re-samples it.
 * <p>
 * Because the sphere centre is always the canvas centre and the projection is
 * orthographic, rotating the globe can never move it out of the window and
 * zooming out is clamped to "planet edge slightly inside the canvas".
 * <p>
 * Geographic overlays (prime meridian, equator, poles), waypoints, players and
 * the globe HUD are drawn as 2D primitives on top of the blitted sphere.
 */
@SuppressWarnings("null")
public final class GlobeMapRenderer {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final AtomicInteger NEXT_ID = new AtomicInteger();
    private static final int MAX_SIDE = 1024;
    private static final int MIN_SIDE = 64;
    /** Unrecorded parts of the planet show as deep ocean (ABGR layout). */
    private static final int OCEAN = 0xFF3A2416;
    /** Longitude band near the antimeridian that is cross faded. */
    private static final double SEAM_BLEND_START = 174.0D;
    /**
     * Time after the last camera change during which the low resolution pass is
     * used.
     */
    private static final long MOVING_SETTLE_MS = 140L;
    /** Brightness of the overlays that mark geographic features. */
    private static final int PRIME_MERIDIAN_COLOR = 0xFFD27A;
    private static final int EQUATOR_COLOR = 0x66CCFF;
    private static final int NORTH_POLE_COLOR = 0xFF8080;
    private static final int SOUTH_POLE_COLOR = 0x80C0FF;
    /** Radar dot colours: player, hostile, passive, misc. */
    private static final int[] CATEGORY_COLORS = { 0xFFFFFF, 0xFF5555, 0x55FF55, 0xFFD755 };
    private static final int MAX_ENTITY_MARKERS = 400;
    /** Chunk labels need at least this many pixels per chunk. */
    private static final double MIN_LABEL_CHUNK_PIXELS = 16.0D;
    /**
     * The chunk tooltip is plain text, so the sphere only needs chunks to be
     * distinguishable; the planet zoom range is much smaller than the flat map
     * zoom range, so requiring 16 pixels per chunk would hide it forever.
     */
    private static final double MIN_TOOLTIP_CHUNK_PIXELS = 3.0D;
    private static final float LABEL_SCALE = 0.7F;
    private static final float LABEL_MIN_SCALE = 0.4F;
    private static final int MAX_LABELS = 400;

    private final Minecraft minecraft = Minecraft.getInstance();

    /**
     * Software sphere ray casting is expensive (up to a million pixels), so it
     * runs on its own daemon thread. The render thread only uploads the finished
     * pixels and blits the previous frame while a new one is being baked.
     */
    private static final ExecutorService SPHERE_EXECUTOR = Executors.newSingleThreadExecutor(task -> {
        Thread thread = new Thread(task, "m4cne-globe-raster");
        thread.setDaemon(true);
        thread.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 1));
        return thread;
    });

    /** Immutable description of one sphere bake. */
    private record SphereRequest(long id, int width, int height, int radius, int step, double yaw, double pitch,
            double zoom, PlanetProjection projection, int mapWidth, int mapHeight, int[] mapPixels) {
    }

    private record SphereResult(SphereRequest request, int[] pixels) {
    }

    private final AtomicLong sphereIds = new AtomicLong();
    private final AtomicReference<SphereRequest> spherePending = new AtomicReference<>();
    private final AtomicReference<SphereResult> sphereCompleted = new AtomicReference<>();
    private final Object sphereLock = new Object();
    private boolean sphereRunning;
    private volatile boolean sphereInFlight;

    private DynamicTexture screen;
    private ResourceLocation screenId;
    private int screenWidth;
    private int screenHeight;
    private int[] screenPixels = new int[0];
    private boolean dirty = true;
    private long lastBuildAt;
    private double builtYaw;
    /** Radar / click selection of an entity on the globe. */
    private ClientEntityMarkerCache.Marker selectedEntity;
    private long selectedEntityVersion = Long.MIN_VALUE;
    private double builtPitch;
    private double builtZoom = -1.0D;
    private int builtRadius = -1;
    private int builtStep = -1;
    private PlanetProjection lastProjection;
    /** Last camera state, used to detect movement and the settle delay. */
    private double lastViewYaw;
    private double lastViewPitch;
    private double lastViewZoom = -1.0D;
    private long lastViewChangeAt;

    public void markDirty() {
        this.dirty = true;
    }

    public void close() {
        this.spherePending.set(null);
        this.sphereCompleted.set(null);
        if (this.screenId != null) {
            this.minecraft.getTextureManager().release(this.screenId);
        }
        this.screen = null;
        this.screenId = null;
        this.screenPixels = new int[0];
        this.screenWidth = 0;
        this.screenHeight = 0;
        this.dirty = true;
    }

    /** Radius of the globe in GUI pixels; centred in the canvas. */
    public static double sphereRadius(MapViewport viewport, double zoom) {
        return Math.min(viewport.width(), viewport.height()) * 0.5D * GlobeCamera.FIT_FACTOR * zoom;
    }

    /**
     * Projects a map position to the canvas, or returns {@code null} when it is on
     * the far side.
     */
    public double[] project(ClientLevel level, MapViewport viewport, GlobeCamera camera,
            double blockX, double blockZ) {
        PlanetProjection projection = this.projection(level);
        if (projection == null) {
            return null;
        }
        double latitude = projection.latitudeAt(blockZ);
        double longitude = projection.longitudeAt(blockX, blockZ);
        double[] out = new double[3];
        return this.projectPoint(latitude, longitude, viewport, camera,
                sphereRadius(viewport, camera.zoom()), out) ? out : null;
    }

    /**
     * Picks the block position below the cursor; {@code null} when space was
     * clicked.
     */
    public double[] pickMap(ClientLevel level, MapViewport viewport, GlobeCamera camera,
            double mouseX, double mouseY) {
        PlanetProjection projection = this.projection(level);
        if (projection == null) {
            return null;
        }
        double radius = sphereRadius(viewport, camera.zoom());
        double dx = mouseX - viewport.centerX();
        double dy = mouseY - viewport.centerY();
        double distanceSquared = dx * dx + dy * dy;
        if (distanceSquared > radius * radius || radius <= 1.0D) {
            return null;
        }
        double nx = dx / radius;
        double ny = -dy / radius;
        double nz = Math.sqrt(Math.max(0.0D, 1.0D - nx * nx - ny * ny));
        double[] point = this.unrotate(nx, ny, nz, camera);
        double latitude = Math.toDegrees(Math.asin(Mth.clamp(point[1], -1.0D, 1.0D)));
        double longitude = Math.toDegrees(Math.atan2(point[0], point[2]));
        double z = projection.zAtLatitude(latitude);
        double x = projection.xAtLongitude(longitude, z);
        return new double[] { x, z };
    }

    // ------------------------------------------------------------------ draw

    public void render(GuiGraphics graphics, ClientLevel level, ResourceLocation dimension, MapViewport viewport,
            GlobeCamera camera, LocalPlayer player, MapTextureRenderer mapTexture) {
        PlanetProjection projection = this.projection(level);
        if (projection == null) {
            return;
        }
        if (player != null && !camera.oriented()) {
            camera.orientTo(projection.latitudeAt(player.getZ()),
                    projection.longitudeAt(player.getX(), player.getZ()));
        }
        long now = System.currentTimeMillis();
        boolean firstView = this.lastViewZoom < 0.0D;
        if (firstView) {
            this.lastViewYaw = camera.yaw();
            this.lastViewPitch = camera.pitch();
            this.lastViewZoom = camera.zoom();
            this.lastViewChangeAt = 0L;
        } else if (Math.abs(camera.yaw() - this.lastViewYaw) > 1.0E-6D
                || Math.abs(camera.pitch() - this.lastViewPitch) > 1.0E-6D
                || Math.abs(camera.zoom() - this.lastViewZoom) > 1.0E-6D) {
            this.lastViewYaw = camera.yaw();
            this.lastViewPitch = camera.pitch();
            this.lastViewZoom = camera.zoom();
            this.lastViewChangeAt = now;
        }
        boolean moving = now - this.lastViewChangeAt < MOVING_SETTLE_MS;
        if (!moving) {
            // Reuse the world map renderer for the planet texture. The snapshot
            // covers the whole map rectangle and is only refreshed every few
            // seconds, never while the player rotates the globe.
            boolean rebuilt = mapTexture.buildFixedSnapshot(level, dimension, MapLayer.SURFACE, 0,
                    projection.mapMinX(), projection.mapMinZ(), projection.mapMaxX(), projection.mapMaxZ(),
                    ClientConfig.GLOBE_TEXTURE_WIDTH.getAsInt(),
                    ClientConfig.GLOBE_TEXTURE_REFRESH_MS.getAsInt());
            if (rebuilt) {
                this.dirty = true;
            }
        }

        double scale = Mth.clamp(ClientConfig.GLOBE_RENDER_SCALE.get(), 0.2D, 1.0D);
        int wantedWidth = Mth.clamp((int) Math.round(viewport.width() * scale), MIN_SIDE, MAX_SIDE);
        int wantedHeight = Mth.clamp((int) Math.round(viewport.height() * scale), MIN_SIDE, MAX_SIDE);
        if (wantedWidth != this.screenWidth || wantedHeight != this.screenHeight) {
            this.createScreenTexture(wantedWidth, wantedHeight);
        }
        int radius = (int) Math.round(sphereRadius(viewport, camera.zoom()) * wantedWidth
                / Math.max(1.0D, viewport.width()));
        // While the player drags or zooms, every second pixel is ray cast and
        // replicated into a 2x2 block; once the camera rests one crisp pass is
        // rendered. That keeps rotation smooth without ever rebaking the map.
        int step = moving ? 2 : 1;
        this.applyCompletedSphere(mapTexture);
        boolean changed = this.dirty
                || Math.abs(camera.yaw() - this.builtYaw) > 1.0E-6D
                || Math.abs(camera.pitch() - this.builtPitch) > 1.0E-6D
                || Math.abs(camera.zoom() - this.builtZoom) > 1.0E-6D
                || radius != this.builtRadius
                || step != this.builtStep;
        if (changed) {
            long interval = moving ? ClientConfig.GLOBE_REBUILD_INTERVAL_MS.getAsInt() : 0L;
            if (!this.sphereInFlight && (this.dirty || now - this.lastBuildAt >= interval)) {
                this.submitSphere(projection, mapTexture, camera, radius, step);
                this.lastBuildAt = now;
            }
        }
        if (this.screenId != null) {
            graphics.blit(this.screenId, viewport.x(), viewport.y(), viewport.width(), viewport.height(),
                    0.0F, 0.0F, this.screenWidth, this.screenHeight, this.screenWidth, this.screenHeight);
        }
        this.drawChunkLabels(graphics, level, dimension, viewport, camera, projection);
        this.drawRim(graphics, viewport, camera);
        this.drawGeographicOverlays(graphics, viewport, camera, projection);
        this.drawMarkers(graphics, level, dimension, viewport, camera, projection, player);
        this.drawHud(graphics, viewport, camera, projection, player);
    }

    private PlanetProjection projection(ClientLevel level) {
        E2GeneratorCompat.Geography geography = E2GeneratorCompat.geography(level);
        if (geography == null) {
            return null;
        }
        GlobeProjection mode = ClientConfig.GLOBE_PROJECTION.get();
        if (this.lastProjection == null
                || this.lastProjection.geography() != geography
                || this.lastProjection.mode() != mode) {
            this.lastProjection = new PlanetProjection(geography, mode);
            this.dirty = true;
        }
        return this.lastProjection;
    }

    private void createScreenTexture(int width, int height) {
        this.close();
        this.screenWidth = width;
        this.screenHeight = height;
        this.screenPixels = new int[width * height];
        NativeImage image = new NativeImage(NativeImage.Format.RGBA, width, height, true);
        this.screen = new DynamicTexture(image);
        this.screenId = this.minecraft.getTextureManager().register(
                "m4cne/globe_" + NEXT_ID.incrementAndGet(), this.screen);
        this.screen.setFilter(true, false);
        this.dirty = true;
        this.builtZoom = -1.0D;
        this.builtStep = -1;
    }

    // --------------------------------------------------- sphere background bake

    private void submitSphere(PlanetProjection projection, MapTextureRenderer mapTexture, GlobeCamera camera,
            int radius, int step) {
        int mapWidth = mapTexture.snapshotWidth();
        int mapHeight = mapTexture.snapshotHeight();
        int[] mapPixels = mapTexture.snapshotPixels();
        if (this.screenWidth <= 0 || this.screenHeight <= 0
                || this.screenPixels.length != this.screenWidth * this.screenHeight
                || mapWidth <= 0 || mapHeight <= 0 || mapPixels.length < mapWidth * mapHeight) {
            return;
        }
        SphereRequest request = new SphereRequest(this.sphereIds.incrementAndGet(), this.screenWidth,
                this.screenHeight, Math.max(1, radius), Math.max(1, step), camera.yaw(), camera.pitch(),
                camera.zoom(), projection, mapWidth, mapHeight, mapPixels);
        this.sphereInFlight = true;
        this.spherePending.set(request);
        synchronized (this.sphereLock) {
            if (!this.sphereRunning) {
                this.sphereRunning = true;
                SPHERE_EXECUTOR.execute(this::drainSphere);
            }
        }
    }

    private void drainSphere() {
        while (true) {
            SphereRequest request = this.spherePending.getAndSet(null);
            if (request != null) {
                // Hop to the newest camera state instead of rendering stale ones.
                if (this.spherePending.get() != null) {
                    continue;
                }
                try {
                    int[] pixels = paintSphere(request.width(), request.height(), request.radius(),
                            request.step(), request.yaw(), request.pitch(), request.projection(),
                            request.mapPixels(), request.mapWidth(), request.mapHeight());
                    if (pixels != null) {
                        this.sphereCompleted.set(new SphereResult(request, pixels));
                    }
                } catch (RuntimeException exception) {
                    LOGGER.error("Failed to rasterise the spherical map", exception);
                }
                continue;
            }
            synchronized (this.sphereLock) {
                if (this.spherePending.get() == null) {
                    this.sphereRunning = false;
                    this.sphereInFlight = false;
                    return;
                }
            }
        }
    }

    /**
     * Uploads a finished sphere bake and records the camera state it belongs to.
     */
    private boolean applyCompletedSphere(MapTextureRenderer mapTexture) {
        SphereResult result = this.sphereCompleted.getAndSet(null);
        if (result == null) {
            return false;
        }
        SphereRequest request = result.request();
        if (request.width() != this.screenWidth || request.height() != this.screenHeight
                || this.screenPixels.length != this.screenWidth * this.screenHeight) {
            return false;
        }
        this.screenPixels = result.pixels();
        this.upload();
        this.builtYaw = request.yaw();
        this.builtPitch = request.pitch();
        this.builtZoom = request.zoom();
        this.builtRadius = request.radius();
        this.builtStep = request.step();
        // Keep the dirty flag when the world map or the projection changed while
        // this bake was running: the sphere has to be projected again.
        this.dirty = request.mapPixels() != mapTexture.snapshotPixels()
                || request.projection() != this.lastProjection;
        return true;
    }

    /**
     * Ray casts the planet into a fresh pixel buffer. This runs on the globe
     * worker thread; the projection and the map snapshot passed in are
     * immutable, so no game state is touched here.
     *
     * @param step pixels per ray cast, 2 while moving, 1 when the camera rests
     */
    private static int[] paintSphere(int width, int height, int radius, int step, double cameraYaw,
            double cameraPitch, PlanetProjection projection, int[] mapPixels, int mapWidth, int mapHeight) {
        if (width <= 0 || height <= 0 || mapWidth <= 0 || mapHeight <= 0
                || mapPixels.length < mapWidth * mapHeight) {
            return null;
        }
        int block = Math.max(1, step);
        int[] pixels = new int[width * height];
        double centreX = width / 2.0D;
        double centreY = height / 2.0D;
        double planetRadius = Math.max(1.0D, radius);
        double radiusSquared = planetRadius * planetRadius;
        double cosYaw = Math.cos(cameraYaw);
        double sinYaw = Math.sin(cameraYaw);
        double cosPitch = Math.cos(cameraPitch);
        double sinPitch = Math.sin(cameraPitch);
        for (int pixelY = 0; pixelY < height; pixelY += block) {
            double dy = pixelY + block * 0.5D - centreY;
            int yEnd = Math.min(pixelY + block, height);
            for (int pixelX = 0; pixelX < width; pixelX += block) {
                double dx = pixelX + block * 0.5D - centreX;
                double distanceSquared = dx * dx + dy * dy;
                if (distanceSquared > radiusSquared) {
                    continue;
                }
                double nx = dx / planetRadius;
                double ny = -dy / planetRadius;
                double nz = Math.sqrt(Math.max(0.0D, 1.0D - nx * nx - ny * ny));
                // Undo the camera rotation: screen normal -> planet normal. This
                // is the exact inverse of the forward transform used by
                // projectNormal(), so map, markers and picking always agree.
                double y1 = ny * cosPitch + nz * sinPitch;
                double z1 = -ny * sinPitch + nz * cosPitch;
                double x2 = nx * cosYaw - z1 * sinYaw;
                double z2 = nx * sinYaw + z1 * cosYaw;
                double latitude = Math.toDegrees(Math.asin(Mth.clamp(y1, -1.0D, 1.0D)));
                double longitude = Math.toDegrees(Math.atan2(x2, z2));
                double mapZ = projection.zAtLut(latitude);
                double mapX = projection.xAtLut(latitude, longitude);
                int color = sampleMap(projection, mapPixels, mapWidth, mapHeight,
                        latitude, longitude, mapX, mapZ);
                // Lighting and limb darkening stay fixed to the camera so the
                // visible side is always readable while the planet spins.
                double lambert = -0.40D * nx + 0.52D * ny + 0.75D * nz;
                double light = 0.60D + 0.40D * Math.max(0.0D, lambert);
                double limb = 0.78D + 0.22D * nz;
                double factor = light * limb;
                int red = (int) Math.min(255.0D, ((color & 0xFF) * factor) + 0.5D);
                int green = (int) Math.min(255.0D, (((color >>> 8) & 0xFF) * factor) + 0.5D);
                int blue = (int) Math.min(255.0D, (((color >>> 16) & 0xFF) * factor) + 0.5D);
                if (nz < 0.20D) {
                    // Thin atmosphere at the limb of the sphere.
                    double atmosphere = (0.20D - nz) / 0.20D * 0.65D;
                    red = (int) (red + (60 - red) * atmosphere);
                    green = (int) (green + (116 - green) * atmosphere);
                    blue = (int) (blue + (186 - blue) * atmosphere);
                }
                int argb = 0xFF000000 | (blue << 16) | (green << 8) | red;
                int xEnd = Math.min(pixelX + block, width);
                for (int y = pixelY; y < yEnd; y++) {
                    int rowOffset = y * width;
                    for (int x = pixelX; x < xEnd; x++) {
                        pixels[rowOffset + x] = argb;
                    }
                }
            }
        }
        return pixels;
    }

    /**
     * Samples the world map texture and cross fades the antimeridian seam with
     * the opposite map edge, so the left and right borders of the map meet
     * without a hard colour jump on the sphere.
     */
    private static int sampleMap(PlanetProjection projection, int[] pixels, int width, int height, double latitude,
            double longitude, double mapX, double mapZ) {
        double mapMinX = projection.mapMinX();
        double mapMinZ = projection.mapMinZ();
        int color = sample(pixels, width, height,
                (mapX - mapMinX) / projection.mapWidth(), (mapZ - mapMinZ) / projection.mapHeight());
        color = opaque(color);
        double absLongitude = Math.abs(longitude);
        if (absLongitude > SEAM_BLEND_START) {
            double oppositeX = projection.xAtLut(latitude, longitude > 0.0D ? -180.0D : 180.0D);
            int opposite = sample(pixels, width, height,
                    (oppositeX - mapMinX) / projection.mapWidth(),
                    (mapZ - mapMinZ) / projection.mapHeight());
            double t = (absLongitude - SEAM_BLEND_START) / (180.0D - SEAM_BLEND_START);
            color = blend(color, opaque(opposite), 0.5D * Mth.clamp(t, 0.0D, 1.0D));
        }
        return color;
    }

    /** Transparent map pixels become the planet ocean colour. */
    private static int opaque(int color) {
        return (color >>> 24) == 0 ? OCEAN : (color | 0xFF000000);
    }

    private static int sample(int[] pixels, int width, int height, double u, double v) {
        double fx = Mth.clamp(u, 0.0D, 1.0D) * (width - 1);
        double fy = Mth.clamp(v, 0.0D, 1.0D) * (height - 1);
        int x0 = (int) fx;
        int y0 = (int) fy;
        int x1 = Math.min(x0 + 1, width - 1);
        int y1 = Math.min(y0 + 1, height - 1);
        double tx = fx - x0;
        double ty = fy - y0;
        int top = blend(pixels[y0 * width + x0], pixels[y0 * width + x1], tx);
        int bottom = blend(pixels[y1 * width + x0], pixels[y1 * width + x1], tx);
        return blend(top, bottom, ty);
    }

    /** Channel wise blend of two colours; fully transparent inputs are ignored. */
    private static int blend(int a, int b, double t) {
        int alphaA = a >>> 24;
        int alphaB = b >>> 24;
        if (alphaA == 0) {
            return b;
        }
        if (alphaB == 0) {
            return a;
        }
        int red = (int) ((a & 0xFF) + ((b & 0xFF) - (a & 0xFF)) * t);
        int green = (int) (((a >>> 8) & 0xFF) + (((b >>> 8) & 0xFF) - ((a >>> 8) & 0xFF)) * t);
        int blue = (int) (((a >>> 16) & 0xFF) + (((b >>> 16) & 0xFF) - ((a >>> 16) & 0xFF)) * t);
        return 0xFF000000 | (blue << 16) | (green << 8) | red;
    }

    private void upload() {
        if (this.screen == null) {
            return;
        }
        NativeImage image = this.screen.getPixels();
        if (image == null) {
            return;
        }
        int[] source = this.screenPixels;
        if (source.length < this.screenWidth * this.screenHeight) {
            return;
        }
        int[] cursor = { 0 };
        image.applyToAllPixels(ignored -> source[cursor[0]++]);
        this.screen.upload();
    }

    // -------------------------------------------------------------- overlays

    private void drawRim(GuiGraphics graphics, MapViewport viewport, GlobeCamera camera) {
        double radius = sphereRadius(viewport, camera.zoom());
        int color = 0x7099C4E8;
        int segments = Math.max(64, (int) (radius * 1.5D));
        for (int index = 0; index < segments; index++) {
            double angle = Math.PI * 2.0D * index / segments;
            int x = (int) Math.round(viewport.centerX() + Math.cos(angle) * radius);
            int y = (int) Math.round(viewport.centerY() + Math.sin(angle) * radius);
            graphics.fill(x, y, x + 1, y + 1, color);
        }
    }

    private void drawGeographicOverlays(GuiGraphics graphics, MapViewport viewport, GlobeCamera camera,
            PlanetProjection projection) {
        int alpha = (int) Math.round(Mth.clamp(ClientConfig.GLOBE_OVERLAY_OPACITY.get(), 0.0D, 1.0D) * 255.0D);
        if (alpha <= 0) {
            return;
        }
        double radius = sphereRadius(viewport, camera.zoom());
        if (ClientConfig.GLOBE_OVERLAY_PRIME_MERIDIAN.getAsBoolean()) {
            // The prime meridian is the meridian at longitude 0, exactly where
            // the other mod places its map seam.
            List<double[]> points = new ArrayList<>();
            for (double latitude = -89.0D; latitude <= 89.0D; latitude += 1.5D) {
                double[] point = new double[3];
                if (this.projectPoint(latitude, 0.0D, viewport, camera, radius, point)) {
                    points.add(new double[] { point[0], point[1] });
                } else if (!points.isEmpty()) {
                    this.drawPolyline(graphics, points, (alpha << 24) | PRIME_MERIDIAN_COLOR);
                    points.clear();
                }
            }
            this.drawPolyline(graphics, points, (alpha << 24) | PRIME_MERIDIAN_COLOR);
        }
        if (ClientConfig.GLOBE_OVERLAY_EQUATOR.getAsBoolean()) {
            List<double[]> points = new ArrayList<>();
            for (double longitude = -180.0D; longitude <= 180.0D; longitude += 2.0D) {
                double[] point = new double[3];
                if (this.projectPoint(0.0D, longitude, viewport, camera, radius, point)) {
                    points.add(new double[] { point[0], point[1] });
                } else if (!points.isEmpty()) {
                    this.drawPolyline(graphics, points, (alpha << 24) | EQUATOR_COLOR);
                    points.clear();
                }
            }
            this.drawPolyline(graphics, points, (alpha << 24) | EQUATOR_COLOR);
        }
        if (ClientConfig.GLOBE_OVERLAY_POLES.getAsBoolean()) {
            this.drawPoleMarker(graphics, viewport, camera, radius, 90.0D, (alpha << 24) | NORTH_POLE_COLOR);
            this.drawPoleMarker(graphics, viewport, camera, radius, -90.0D, (alpha << 24) | SOUTH_POLE_COLOR);
        }
    }

    private void drawPoleMarker(GuiGraphics graphics, MapViewport viewport, GlobeCamera camera, double radius,
            double latitude, int color) {
        double[] point = new double[3];
        if (!this.projectPoint(latitude, 0.0D, viewport, camera, radius, point)) {
            return;
        }
        int x = (int) Math.round(point[0]);
        int y = (int) Math.round(point[1]);
        graphics.fill(x - 3, y - 3, x + 4, y + 4, color);
        graphics.fill(x - 1, y - 5, x + 2, y + 6, color);
        graphics.fill(x - 5, y - 1, x + 6, y + 2, color);
    }

    private void drawPolyline(GuiGraphics graphics, List<double[]> points, int color) {
        for (int index = 1; index < points.size(); index++) {
            double[] from = points.get(index - 1);
            double[] to = points.get(index);
            this.drawLine(graphics, from[0], from[1], to[0], to[1], color);
        }
    }

    private void drawLine(GuiGraphics graphics, double fromX, double fromY, double toX, double toY, int color) {
        int x0 = (int) Math.round(fromX);
        int y0 = (int) Math.round(fromY);
        int x1 = (int) Math.round(toX);
        int y1 = (int) Math.round(toY);
        int deltaX = Math.abs(x1 - x0);
        int deltaY = Math.abs(y1 - y0);
        int steps = Math.max(deltaX, deltaY);
        if (steps <= 0) {
            graphics.fill(x0, y0, x0 + 1, y0 + 1, color);
            return;
        }
        if (steps > 512) {
            // Skip absurdly long jumps (e.g. a line wrapping around the limb).
            return;
        }
        for (int step = 0; step <= steps; step++) {
            int x = x0 + (x1 - x0) * step / steps;
            int y = y0 + (y1 - y0) * step / steps;
            graphics.fill(x, y, x + 1, y + 1, color);
        }
    }

    // --------------------------------------------------------------- markers

    private void drawMarkers(GuiGraphics graphics, ClientLevel level, ResourceLocation dimension,
            MapViewport viewport, GlobeCamera camera, PlanetProjection projection, LocalPlayer player) {
        double radius = sphereRadius(viewport, camera.zoom());
        Font font = Minecraft.getInstance().font;
        this.drawEntities(graphics, level, dimension, viewport, camera, projection);
        if (ClientConfig.WAYPOINT_SHOW.getAsBoolean()) {
            for (WaypointStore.Waypoint waypoint : WaypointStore.get().forDimension(dimension)) {
                double[] point = new double[3];
                if (!this.projectPoint(projection.latitudeAt(waypoint.z() + 0.5D),
                        projection.longitudeAt(waypoint.x() + 0.5D, waypoint.z() + 0.5D),
                        viewport, camera, radius, point)) {
                    continue;
                }
                int x = (int) Math.round(point[0]);
                int y = (int) Math.round(point[1]);
                int size = Math.max(3, (int) Math.round(4.0D * ClientConfig.WAYPOINT_MARKER_SCALE.get()));
                int color = 0xFF000000 | waypoint.color();
                graphics.fill(x - size, y - 1, x + size + 1, y + 2, color);
                graphics.fill(x - 1, y - size, x + 2, y + size + 1, color);
                graphics.fill(x - 1, y - 1, x + 2, y + 2, 0xFFFFFFFF);
                if (ClientConfig.WAYPOINT_SHOW_NAMES.getAsBoolean() && camera.zoom() >= 2.0D) {
                    String name = waypoint.name();
                    int width = font.width(name);
                    graphics.fill(x - width / 2 - 2, y - size - 12, x + width / 2 + 2, y - size - 2,
                            0x80000000);
                    graphics.drawString(font, name, x - width / 2, y - size - 11, 0xFFFFFFFF, false);
                }
            }
        }
        if (ClientConfig.RADAR_PLAYERS.getAsBoolean()) {
            for (ClientEntityMarkerCache.Marker marker : ClientEntityMarkerCache.get().markers()) {
                if (marker.type() != EntityType.PLAYER) {
                    continue;
                }
                double[] point = new double[3];
                if (!this.projectPoint(projection.latitudeAt(marker.z()),
                        projection.longitudeAt(marker.x(), marker.z()),
                        viewport, camera, radius, point)) {
                    continue;
                }
                int x = (int) Math.round(point[0]);
                int y = (int) Math.round(point[1]);
                if (HighlightedPlayers.isHighlighted(marker.id())) {
                    graphics.fill(x - 7, y - 2, x + 8, y + 2, 0xFFFFD050);
                    graphics.fill(x - 2, y - 7, x + 2, y + 8, 0xFFFFD050);
                } else {
                    graphics.fill(x - 3, y - 3, x + 4, y + 4, 0x80000000);
                }
                graphics.fill(x - 2, y - 2, x + 3, y + 3, 0xFF80C060);
                if (camera.zoom() >= 2.5D) {
                    Component name = marker.name();
                    int width = font.width(name);
                    graphics.fill(x - width / 2 - 2, y + 5, x + width / 2 + 2, y + 15, 0x80000000);
                    graphics.drawString(font, name, x - width / 2, y + 6, 0xFFFFFFFF, false);
                }
            }
        }
        if (player != null) {
            this.drawPlayerMarker(graphics, viewport, camera, projection, radius, player);
        }
        this.drawSelectedEntity(graphics, viewport, camera);
    }

    private void drawPlayerMarker(GuiGraphics graphics, MapViewport viewport, GlobeCamera camera,
            PlanetProjection projection, double radius, LocalPlayer player) {
        double latitude = projection.latitudeAt(player.getZ());
        double longitude = projection.longitudeAt(player.getX(), player.getZ());
        double[] here = new double[3];
        if (!this.projectPoint(latitude, longitude, viewport, camera, radius, here)) {
            return;
        }
        float yaw = player.getYRot();
        double radians = Math.toRadians(yaw);
        double forwardX = -Math.sin(radians);
        double forwardZ = Math.cos(radians);
        double latitudeAhead = projection.latitudeAt(player.getZ() + forwardZ * 48.0D);
        double longitudeAhead = projection.longitudeAt(player.getX() + forwardX * 48.0D,
                player.getZ() + forwardZ * 48.0D);
        double[] ahead = new double[3];
        float screenYaw = yaw;
        if (this.projectPoint(latitudeAhead, longitudeAhead, viewport, camera, radius, ahead)) {
            double directionX = ahead[0] - here[0];
            double directionY = ahead[1] - here[1];
            if (directionX * directionX + directionY * directionY > 1.0E-4D) {
                screenYaw = (float) Math.toDegrees(Math.atan2(-directionX, directionY));
            }
        }
        PlayerArrowTexture.get().draw(graphics, (float) here[0], (float) here[1], 16.0F, screenYaw);
    }

    // ------------------------------------------------------------ entity radar

    /**
     * Draws the entity radar on the sphere.
     * <p>
     * Merged mode groups the sampled entity markers per chunk (the globe cannot
     * reuse the flat radar cache, which is built for the current flat view),
     * individual mode draws one dot or icon per entity. Both honour the same
     * radar settings as the flat map, so switching to the sphere keeps the
     * entity information visible.
     */
    private void drawEntities(GuiGraphics graphics, ClientLevel level, ResourceLocation dimension,
            MapViewport viewport, GlobeCamera camera, PlanetProjection projection) {
        if (!ClientConfig.RADAR_ENABLED.getAsBoolean()) {
            return;
        }
        if (ClientConfig.RADAR_DISPLAY_MODE.get() == EntityDisplayMode.INDIVIDUAL) {
            this.drawIndividualEntities(graphics, level, viewport, camera);
            return;
        }
        double chunkPixels = this.chunkPixelSize(level, viewport, camera, projection);
        Map<Long, int[]> groups = new HashMap<>();
        for (ClientEntityMarkerCache.Marker marker : ClientEntityMarkerCache.get().markers()) {
            if (!this.categoryVisible(marker)) {
                continue;
            }
            long key = ChunkPos.asLong(Mth.floor(marker.x()) >> 4, Mth.floor(marker.z()) >> 4);
            int[] counts = groups.computeIfAbsent(key, ignored -> new int[4]);
            if (marker.type() == EntityType.PLAYER) {
                counts[0]++;
            } else if (marker.category() == MobCategory.MONSTER) {
                counts[1]++;
            } else if (marker.category() == MobCategory.MISC) {
                counts[3]++;
            } else {
                counts[2]++;
            }
        }
        double scale = ClientConfig.RADAR_MARKER_SCALE.get();
        int size = Math.max(2, (int) Math.round(3.0D * scale));
        boolean showCounts = ClientConfig.RADAR_SHOW_COUNTS.getAsBoolean() && chunkPixels >= 20.0D;
        int drawn = 0;
        for (Map.Entry<Long, int[]> entry : groups.entrySet()) {
            int[] counts = entry.getValue();
            int total = counts[0] + counts[1] + counts[2] + counts[3];
            if (total <= 0) {
                continue;
            }
            int chunkX = ChunkPos.getX(entry.getKey());
            int chunkZ = ChunkPos.getZ(entry.getKey());
            double[] point = this.project(level, viewport, camera, chunkX * 16.0D + 8.0D,
                    chunkZ * 16.0D + 8.0D);
            if (point == null || !viewport.contains(point[0], point[1])) {
                continue;
            }
            int category = 0;
            int best = counts[0];
            if (counts[1] > best) {
                category = 1;
                best = counts[1];
            }
            if (counts[2] > best) {
                category = 2;
                best = counts[2];
            }
            if (counts[3] > best) {
                category = 3;
            }
            int screenX = (int) Math.round(point[0]);
            int screenY = (int) Math.round(point[1]);
            int color = 0xFF000000 | CATEGORY_COLORS[category];
            graphics.fill(screenX - size - 1, screenY - size - 1, screenX + size + 1, screenY + size + 1,
                    0xFF000000);
            graphics.fill(screenX - size, screenY - size, screenX + size, screenY + size, color);
            if (showCounts) {
                drawSmallString(graphics, Integer.toString(total), screenX + size + 2, screenY - size,
                        0xFFFFFFFF);
            }
            if (++drawn >= MAX_ENTITY_MARKERS) {
                break;
            }
        }
    }

    /** One marker per sampled entity, either a dot or the cached type icon. */
    private void drawIndividualEntities(GuiGraphics graphics, ClientLevel level, MapViewport viewport,
            GlobeCamera camera) {
        boolean iconStyle = ClientConfig.RADAR_MARKER_STYLE.get() == EntityMarkerStyle.ICON;
        double iconScale = ClientConfig.RADAR_ICON_SCALE.get();
        int dotSize = Math.max(1, (int) Math.round(1.6D * ClientConfig.RADAR_MARKER_SCALE.get()));
        int maximum = ClientConfig.RADAR_MAX_MARKERS.getAsInt();
        int drawn = 0;
        for (ClientEntityMarkerCache.Marker marker : ClientEntityMarkerCache.get().markers()) {
            if (!this.categoryVisible(marker)) {
                continue;
            }
            // Other players are drawn with their name tag by drawMarkers().
            if (marker.type() == EntityType.PLAYER) {
                continue;
            }
            double[] point = this.project(level, viewport, camera, marker.x(), marker.z());
            if (point == null || !viewport.contains(point[0], point[1])) {
                continue;
            }
            int x = (int) Math.round(point[0]);
            int y = (int) Math.round(point[1]);
            if (iconStyle) {
                EntityIconCache.Icon icon = EntityIconCache.get().icon(marker.type());
                ItemStack stack = icon.stack();
                graphics.pose().pushPose();
                graphics.pose().translate(x - 8.0F * (float) iconScale, y - 8.0F * (float) iconScale, 0.0F);
                graphics.pose().scale((float) iconScale, (float) iconScale, 1.0F);
                graphics.renderItem(stack, 0, 0);
                graphics.pose().popPose();
            } else {
                int color = 0xFF000000 | this.markerColor(marker);
                graphics.fill(x - dotSize - 1, y - dotSize - 1, x + dotSize + 1, y + dotSize + 1,
                        0xFF000000);
                graphics.fill(x - dotSize, y - dotSize, x + dotSize, y + dotSize, color);
            }
            if (++drawn >= maximum) {
                break;
            }
        }
    }

    private boolean categoryVisible(ClientEntityMarkerCache.Marker marker) {
        if (marker.type() == EntityType.PLAYER) {
            return ClientConfig.RADAR_PLAYERS.getAsBoolean();
        }
        MobCategory category = marker.category();
        if (category == MobCategory.MONSTER) {
            return ClientConfig.RADAR_HOSTILE.getAsBoolean();
        }
        if (category == MobCategory.MISC) {
            return ClientConfig.RADAR_ITEMS.getAsBoolean();
        }
        return ClientConfig.RADAR_PASSIVE.getAsBoolean();
    }

    private int markerColor(ClientEntityMarkerCache.Marker marker) {
        MobCategory category = marker.category();
        if (category == MobCategory.MONSTER) {
            return 0xFF5555;
        }
        if (category == MobCategory.MISC) {
            return 0xFFD755;
        }
        if (category == MobCategory.WATER_CREATURE || category == MobCategory.WATER_AMBIENT
                || category == MobCategory.UNDERGROUND_WATER_CREATURE || category == MobCategory.AXOLOTLS) {
            return 0x55AAFF;
        }
        if (category == MobCategory.AMBIENT) {
            return 0xAA55FF;
        }
        return 0x55FF55;
    }

    /**
     * Selects the entity marker closest to the cursor on the sphere.
     *
     * @return {@code true} when an entity was hit and the click must not rotate
     *         the globe
     */
    public boolean pickEntity(ClientLevel level, MapViewport viewport, GlobeCamera camera,
            double mouseX, double mouseY) {
        if (level == null || !ClientConfig.RADAR_ENABLED.getAsBoolean()
                || !ClientConfig.RADAR_CLICK_INFO.getAsBoolean()) {
            return false;
        }
        double reach = ClientConfig.RADAR_DISPLAY_MODE.get() == EntityDisplayMode.INDIVIDUAL
                ? Math.max(7.0D, 8.0D * ClientConfig.RADAR_ICON_SCALE.get())
                : Math.max(10.0D, 6.0D * ClientConfig.RADAR_MARKER_SCALE.get());
        double bestDistance = reach * reach;
        ClientEntityMarkerCache.Marker best = null;
        for (ClientEntityMarkerCache.Marker marker : ClientEntityMarkerCache.get().markers()) {
            if (!this.categoryVisible(marker)) {
                continue;
            }
            double[] point = this.project(level, viewport, camera, marker.x(), marker.z());
            if (point == null) {
                continue;
            }
            double deltaX = point[0] - mouseX;
            double deltaY = point[1] - mouseY;
            double distance = deltaX * deltaX + deltaY * deltaY;
            if (distance <= bestDistance) {
                bestDistance = distance;
                best = marker;
            }
        }
        if (best == null) {
            return false;
        }
        this.selectedEntity = best;
        this.selectedEntityVersion = ClientEntityMarkerCache.get().version();
        return true;
    }

    /** Drops the entity selection, for example when the globe is closed. */
    public void clearSelection() {
        this.selectedEntity = null;
        this.selectedEntityVersion = Long.MIN_VALUE;
    }

    /** Draws the selection brackets plus the name / coordinate box. */
    private void drawSelectedEntity(GuiGraphics graphics, MapViewport viewport, GlobeCamera camera) {
        if (this.selectedEntity == null) {
            return;
        }
        this.refreshSelection();
        ClientEntityMarkerCache.Marker marker = this.selectedEntity;
        if (marker == null) {
            return;
        }
        double[] point = this.project(Minecraft.getInstance().level, viewport, camera, marker.x(), marker.z());
        if (point == null || !viewport.contains(point[0], point[1])) {
            this.clearSelection();
            return;
        }
        int x = (int) Math.round(point[0]);
        int y = (int) Math.round(point[1]);
        int radius = 9;
        int color = 0xFFFFD070;
        graphics.fill(x - radius, y - radius, x - radius + 4, y - radius + 1, color);
        graphics.fill(x - radius, y - radius, x - radius + 1, y - radius + 4, color);
        graphics.fill(x + radius - 4, y - radius, x + radius, y - radius + 1, color);
        graphics.fill(x + radius - 1, y - radius, x + radius, y - radius + 4, color);
        graphics.fill(x - radius, y + radius - 1, x - radius + 4, y + radius, color);
        graphics.fill(x - radius, y + radius - 4, x - radius + 1, y + radius, color);
        graphics.fill(x + radius - 4, y + radius - 1, x + radius, y + radius, color);
        graphics.fill(x + radius - 1, y + radius - 4, x + radius, y + radius, color);

        Font font = Minecraft.getInstance().font;
        List<Component> lines = new ArrayList<>();
        lines.add(marker.name().copy().withStyle(ChatFormatting.WHITE));
        Component coordinates = GeoFormatter.coordinates(Minecraft.getInstance().level,
                marker.x(), marker.y(), marker.z());
        lines.add(coordinates != null ? coordinates
                : Component.translatable("screen.m4cne.entity_info.coords",
                        Math.round(marker.x()), Math.round(marker.y()), Math.round(marker.z())));
        int width = 0;
        for (Component line : lines) {
            width = Math.max(width, font.width(line));
        }
        int boxWidth = width + 8;
        int boxHeight = lines.size() * 10 + 6;
        int boxX = x + radius + 4;
        int boxY = y - boxHeight / 2;
        if (boxX + boxWidth > viewport.x() + viewport.width() - 2) {
            boxX = x - radius - boxWidth - 4;
        }
        boxX = Mth.clamp(boxX, viewport.x() + 2, viewport.x() + viewport.width() - boxWidth - 2);
        boxY = Mth.clamp(boxY, viewport.y() + 2, viewport.y() + viewport.height() - boxHeight - 2);
        graphics.fill(boxX, boxY, boxX + boxWidth, boxY + boxHeight, 0xE0000000);
        graphics.fill(boxX, boxY, boxX + boxWidth, boxY + 1, 0x50FFD070);
        int lineY = boxY + 3;
        for (Component line : lines) {
            graphics.drawString(font, line, boxX + 4, lineY, 0xFFFFFFFF, false);
            lineY += 10;
        }
    }

    /** Keeps the selection attached to the same entity while markers refresh. */
    private void refreshSelection() {
        long version = ClientEntityMarkerCache.get().version();
        if (version == this.selectedEntityVersion) {
            return;
        }
        this.selectedEntityVersion = version;
        ClientEntityMarkerCache.Marker previous = this.selectedEntity;
        ClientEntityMarkerCache.Marker best = null;
        double bestDistance = 64.0D;
        for (ClientEntityMarkerCache.Marker marker : ClientEntityMarkerCache.get().markers()) {
            if (marker.type() != previous.type()) {
                continue;
            }
            double deltaX = marker.x() - previous.x();
            double deltaZ = marker.z() - previous.z();
            double distance = deltaX * deltaX + deltaZ * deltaZ;
            if (distance <= bestDistance) {
                bestDistance = distance;
                best = marker;
            }
        }
        this.selectedEntity = best;
    }

    // ------------------------------------------------------------------ picking

    /**
     * Finds the waypoint marker under the cursor on the sphere, so the right
     * click menu offers the same waypoint actions as on the flat map.
     */
    public WaypointStore.Waypoint pickWaypoint(ClientLevel level, MapViewport viewport, GlobeCamera camera,
            double mouseX, double mouseY, ResourceLocation dimension) {
        if (level == null || dimension == null || !ClientConfig.WAYPOINT_SHOW.getAsBoolean()) {
            return null;
        }
        double radius = Math.max(6.0D, 5.0D * ClientConfig.WAYPOINT_MARKER_SCALE.get());
        double bestDistance = radius * radius;
        WaypointStore.Waypoint best = null;
        for (WaypointStore.Waypoint waypoint : WaypointStore.get().forDimension(dimension)) {
            double[] point = this.project(level, viewport, camera, waypoint.x() + 0.5D,
                    waypoint.z() + 0.5D);
            if (point == null) {
                continue;
            }
            double deltaX = point[0] - mouseX;
            double deltaY = point[1] - mouseY;
            double distance = deltaX * deltaX + deltaY * deltaY;
            if (distance <= bestDistance) {
                bestDistance = distance;
                best = waypoint;
            }
        }
        return best;
    }

    /** Finds the other player icon under the cursor on the sphere. */
    public ClientEntityMarkerCache.Marker pickPlayer(ClientLevel level, MapViewport viewport,
            GlobeCamera camera, double mouseX, double mouseY) {
        if (level == null || !ClientConfig.RADAR_PLAYERS.getAsBoolean()) {
            return null;
        }
        double bestDistance = 12.0D * 12.0D;
        ClientEntityMarkerCache.Marker best = null;
        for (ClientEntityMarkerCache.Marker marker : ClientEntityMarkerCache.get().markers()) {
            if (marker.type() != EntityType.PLAYER) {
                continue;
            }
            double[] point = this.project(level, viewport, camera, marker.x(), marker.z());
            if (point == null) {
                continue;
            }
            double deltaX = point[0] - mouseX;
            double deltaY = point[1] - mouseY;
            double distance = deltaX * deltaX + deltaY * deltaY;
            if (distance <= bestDistance) {
                bestDistance = distance;
                best = marker;
            }
        }
        return best;
    }

    // ------------------------------------------------------------ chunk info

    /**
     * Approximate size of one chunk in GUI pixels at the centre of the sphere.
     * Used to hide labels / tooltips while the planet is zoomed out.
     */
    private double chunkPixelSize(ClientLevel level, MapViewport viewport, GlobeCamera camera,
            PlanetProjection projection) {
        double[] centre = this.pickMap(level, viewport, camera, viewport.centerX(), viewport.centerY());
        if (centre == null) {
            return 0.0D;
        }
        double[] base = this.project(level, viewport, camera, centre[0], centre[1]);
        if (base == null) {
            return 0.0D;
        }
        double best = 0.0D;
        double[] east = this.project(level, viewport, camera, centre[0] + 16.0D, centre[1]);
        if (east != null) {
            best = Math.max(best, Math.hypot(east[0] - base[0], east[1] - base[1]));
        }
        double[] south = this.project(level, viewport, camera, centre[0], centre[1] + 16.0D);
        if (south != null) {
            best = Math.max(best, Math.hypot(south[0] - base[0], south[1] - base[1]));
        }
        return best;
    }

    /**
     * Draws the chunk information labels (coordinates / surface height) of the
     * chunks around the centre of the sphere. The same settings and rules as the
     * flat map apply, so the labels stay hidden until the chunks are big enough.
     */
    private void drawChunkLabels(GuiGraphics graphics, ClientLevel level, ResourceLocation dimension,
            MapViewport viewport, GlobeCamera camera, PlanetProjection projection) {
        boolean coordinates = ClientConfig.OVERLAY_CHUNK_COORDINATES.getAsBoolean();
        boolean heights = ClientConfig.OVERLAY_HEIGHTS.getAsBoolean();
        if (!coordinates && !heights) {
            return;
        }
        double chunkPixels = this.chunkPixelSize(level, viewport, camera, projection);
        if (chunkPixels < MIN_LABEL_CHUNK_PIXELS) {
            return;
        }
        double[] centre = this.pickMap(level, viewport, camera, viewport.centerX(), viewport.centerY());
        if (centre == null) {
            return;
        }
        int centreChunkX = Mth.floor(centre[0]) >> 4;
        int centreChunkZ = Mth.floor(centre[1]) >> 4;
        int range = Mth.clamp(
                (int) Math.ceil(Math.max(viewport.width(), viewport.height()) / chunkPixels) + 1, 1, 32);
        Font font = Minecraft.getInstance().font;
        int color = withAlpha(0xFFFFFF, ClientConfig.OVERLAY_OPACITY.get());
        String heightPrefix = heights
                ? Component.translatable("screen.m4cne.overlay.height_prefix").getString()
                : "";
        ClientChunkStore store = ClientChunkStore.get();
        int labels = 0;
        for (int chunkX = centreChunkX - range; chunkX <= centreChunkX + range
                && labels < MAX_LABELS; chunkX++) {
            for (int chunkZ = centreChunkZ - range; chunkZ <= centreChunkZ + range
                    && labels < MAX_LABELS; chunkZ++) {
                String label = chunkLabel(coordinates, heights, chunkX, chunkZ,
                        store.get(dimension, chunkX, chunkZ), heightPrefix);
                if (label.isEmpty()) {
                    continue;
                }
                double[] point = this.project(level, viewport, camera, chunkX * 16.0D, chunkZ * 16.0D);
                if (point == null || !viewport.contains(point[0], point[1])) {
                    continue;
                }
                double fit = (chunkPixels - 4.0D) / Math.max(1, font.width(label));
                if (fit < LABEL_MIN_SCALE) {
                    continue;
                }
                drawScaledString(graphics, label, (int) Math.round(point[0]) + 2,
                        (int) Math.round(point[1]) + 2, (float) Math.min(LABEL_SCALE, fit), color);
                labels++;
            }
        }
    }

    private static String chunkLabel(boolean coordinates, boolean heights, int chunkX, int chunkZ,
            ClientChunkStore.Entry entry, String heightPrefix) {
        StringBuilder builder = new StringBuilder();
        if (coordinates) {
            builder.append('(').append(chunkX).append(", ").append(chunkZ).append(')');
        }
        if (heights) {
            short height = entry != null ? entry.tile().heights[ChunkTile.index(8, 8)] : Short.MIN_VALUE;
            if (height != Short.MIN_VALUE) {
                if (builder.length() > 0) {
                    builder.append(' ');
                }
                builder.append(heightPrefix).append(' ').append(height);
            }
        }
        return builder.toString();
    }

    /**
     * Hover highlight plus the full chunk information tooltip of the sphere (the
     * flat map draws the identical box in {@code MapOverlayRenderer}).
     */
    public void drawHoverInfo(GuiGraphics graphics, ClientLevel level, ResourceLocation dimension,
            MapViewport viewport, GlobeCamera camera, int mouseX, int mouseY) {
        if (!ClientConfig.OVERLAY_HIGHLIGHT_HOVERED.getAsBoolean() || level == null
                || !viewport.contains(mouseX, mouseY)) {
            return;
        }
        PlanetProjection projection = this.projection(level);
        if (projection == null) {
            return;
        }
        double[] picked = this.pickMap(level, viewport, camera, mouseX, mouseY);
        if (picked == null) {
            return;
        }
        double chunkPixels = this.chunkPixelSize(level, viewport, camera, projection);
        if (chunkPixels < MIN_TOOLTIP_CHUNK_PIXELS) {
            return;
        }
        int chunkX = Mth.floor(picked[0]) >> 4;
        int chunkZ = Mth.floor(picked[1]) >> 4;
        double[] centre = this.project(level, viewport, camera, chunkX * 16.0D + 8.0D,
                chunkZ * 16.0D + 8.0D);
        if (centre != null && viewport.contains(centre[0], centre[1])) {
            int radius = Mth.clamp((int) Math.round(chunkPixels * 0.5D), 3, 48);
            int alpha = (int) (ClientConfig.OVERLAY_OPACITY.get() * 90.0D);
            int x = (int) Math.round(centre[0]);
            int y = (int) Math.round(centre[1]);
            graphics.fill(x - radius, y - radius, x + radius, y + radius, alpha << 24);
            int border = (alpha << 24) | 0xFFFFFF;
            graphics.fill(x - radius, y - radius, x + radius, y - radius + 1, border);
            graphics.fill(x - radius, y + radius - 1, x + radius, y + radius, border);
            graphics.fill(x - radius, y - radius, x - radius + 1, y + radius, border);
            graphics.fill(x + radius - 1, y - radius, x + radius, y + radius, border);
        }

        ClientChunkStore.Entry entry = ClientChunkStore.get().get(dimension, chunkX, chunkZ);
        Font font = Minecraft.getInstance().font;
        List<Component> lines = new ArrayList<>();
        lines.add(Component.translatable("screen.m4cne.tooltip.chunk", chunkX, chunkZ));
        Component geoLine = GeoFormatter.position(Minecraft.getInstance().level,
                chunkX * 16.0D + 8.0D, chunkZ * 16.0D + 8.0D);
        if (geoLine != null) {
            lines.add(geoLine);
        }
        if (entry == null) {
            lines.add(Component.translatable("screen.m4cne.tooltip.no_data"));
        } else {
            short height = entry.tile().heights[ChunkTile.index(8, 8)];
            if (height != Short.MIN_VALUE) {
                lines.add(Component.translatable("screen.m4cne.tooltip.height", height));
            }
            lines.add(Component.translatable("screen.m4cne.tooltip.entities", entry.entities().total()));
            if (!entry.entities().isEmpty()) {
                lines.add(Component.translatable("screen.m4cne.tooltip.entity_types",
                        entry.entities().counts().size()));
            }
        }
        if (entry != null && entry.biome() != null) {
            lines.add(Component.translatable("screen.m4cne.tooltip.biome",
                    Component.translatable(entry.biome().toLanguageKey("biome"))));
        }
        Boolean slime = SlimeChunkCache.get().isSlimeChunk(dimension, chunkX, chunkZ);
        if (slime != null) {
            lines.add(Component.translatable(slime ? "screen.m4cne.tooltip.slime"
                    : "screen.m4cne.tooltip.not_slime"));
        }
        ClaimStore.Ref claim = ClaimStore.get().refAt(dimension.toString(), chunkX, chunkZ);
        if (claim != null) {
            lines.add(Component.translatable("screen.m4cne.tooltip.claim", claim.owner().name(),
                    claim.displayId(chunkX, chunkZ),
                    Component.translatable(claim.forceLoad() ? "screen.m4cne.state.enabled"
                            : "screen.m4cne.state.disabled")));
        }
        OreScanCache.Result ores = OreScanCache.get().get(dimension, chunkX, chunkZ);
        if (ores != null && !ores.isEmpty()) {
            lines.add(Component.translatable("screen.m4cne.tooltip.ores", ores.total()));
        }

        int width = 0;
        for (Component line : lines) {
            width = Math.max(width, font.width(line));
        }
        int boxWidth = width + 8;
        int boxHeight = lines.size() * 10 + 6;
        int boxX = mouseX + 8;
        int boxY = mouseY + 8;
        if (boxX + boxWidth > viewport.x() + viewport.width() - 2) {
            boxX = mouseX - boxWidth - 8;
        }
        if (boxY + boxHeight > viewport.y() + viewport.height() - 2) {
            boxY = mouseY - boxHeight - 8;
        }
        graphics.fill(boxX, boxY, boxX + boxWidth, boxY + boxHeight, 0xE0000000);
        graphics.fill(boxX, boxY, boxX + boxWidth, boxY + 1, 0x50FFFFFF);
        int y = boxY + 3;
        for (Component line : lines) {
            graphics.drawString(font, line, boxX + 4, y, 0xFFFFFFFF, false);
            y += 10;
        }
    }

    private static void drawSmallString(GuiGraphics graphics, String text, int x, int y, int color) {
        drawScaledString(graphics, text, x, y, 0.7F, color);
    }

    private static void drawScaledString(GuiGraphics graphics, String text, int x, int y, float scale,
            int color) {
        Font font = Minecraft.getInstance().font;
        graphics.pose().pushPose();
        graphics.pose().translate(x, y, 0.0F);
        graphics.pose().scale(scale, scale, 1.0F);
        graphics.drawString(font, text, 0, 0, color, true);
        graphics.pose().popPose();
    }

    private static int withAlpha(int rgb, double opacity) {
        int alpha = Mth.clamp((int) Math.round(opacity * 255.0D), 0, 255);
        return (alpha << 24) | rgb;
    }

    // ------------------------------------------------------------------- HUD

    private void drawHud(GuiGraphics graphics, MapViewport viewport, GlobeCamera camera,
            PlanetProjection projection, LocalPlayer player) {
        if (!ClientConfig.HUD_ENABLED.getAsBoolean()) {
            return;
        }
        Font font = Minecraft.getInstance().font;
        List<Component> lines = new ArrayList<>();
        if (player != null && ClientConfig.HUD_SHOW_COORDINATES.getAsBoolean()) {
            Component coordinates = GeoFormatter.coordinates(Minecraft.getInstance().level,
                    player.getX(), player.getY(), player.getZ());
            if (coordinates != null) {
                lines.add(coordinates);
            }
        }
        E2GeneratorCompat.Geography geography = projection.geography();
        lines.add(Component.translatable("screen.m4cne.globe.hud.planet",
                String.format(java.util.Locale.ROOT, "%,.0f", geography.radiusBlocks()),
                String.format(java.util.Locale.ROOT, "%,.0f", geography.circumference())));
        lines.add(Component.translatable("screen.m4cne.globe.hud.projection",
                Component.translatable(ClientConfig.GLOBE_PROJECTION.get().translationKey())));
        lines.add(Component.translatable("screen.m4cne.globe.hud.zoom",
                String.format(java.util.Locale.ROOT, "%.1f", camera.zoom())));
        float scale = (float) (double) ClientConfig.HUD_INFO_SCALE.get();
        int maxWidth = 0;
        for (Component line : lines) {
            maxWidth = Math.max(maxWidth, font.width(line));
        }
        int boxX = viewport.x() + 5;
        int boxY = viewport.y() + 5;
        int boxWidth = (int) Math.ceil((maxWidth + 8) * scale);
        int boxHeight = (int) Math.ceil((lines.size() * 10 + 6) * scale);
        graphics.fill(boxX, boxY, boxX + boxWidth, boxY + boxHeight, 0x90000000);
        graphics.fill(boxX, boxY, boxX + boxWidth, boxY + 1, 0x40FFFFFF);
        graphics.pose().pushPose();
        graphics.pose().translate(boxX + 4, boxY + 3, 0.0F);
        graphics.pose().scale(scale, scale, 1.0F);
        int y = 0;
        for (Component line : lines) {
            graphics.drawString(font, line, 0, y, 0xFFFFFFFF, true);
            y += 10;
        }
        graphics.pose().popPose();
    }

    // ------------------------------------------------------------- projection

    /** Rotates a unit sphere normal from world space into camera space. */
    private boolean projectPoint(double latitude, double longitude, MapViewport viewport, GlobeCamera camera,
            double radius, double[] out) {
        double latitudeRadians = Math.toRadians(latitude);
        double longitudeRadians = Math.toRadians(longitude);
        double cosLatitude = Math.cos(latitudeRadians);
        double x = cosLatitude * Math.sin(longitudeRadians);
        double y = Math.sin(latitudeRadians);
        double z = cosLatitude * Math.cos(longitudeRadians);
        return this.projectNormal(x, y, z, viewport, camera, radius, out);
    }

    private boolean projectNormal(double x, double y, double z, MapViewport viewport, GlobeCamera camera,
            double radius, double[] out) {
        double cosYaw = Math.cos(camera.yaw());
        double sinYaw = Math.sin(camera.yaw());
        double cosPitch = Math.cos(camera.pitch());
        double sinPitch = Math.sin(camera.pitch());
        double x1 = x * cosYaw + z * sinYaw;
        double z1 = -x * sinYaw + z * cosYaw;
        double y2 = y * cosPitch - z1 * sinPitch;
        double z2 = y * sinPitch + z1 * cosPitch;
        if (z2 <= 0.02D) {
            return false;
        }
        out[0] = viewport.centerX() + x1 * radius;
        out[1] = viewport.centerY() - y2 * radius;
        out[2] = z2;
        return true;
    }

    /** Undoes the camera rotation of a camera space normal. */
    private double[] unrotate(double x, double y, double z, GlobeCamera camera) {
        double cosYaw = Math.cos(camera.yaw());
        double sinYaw = Math.sin(camera.yaw());
        double cosPitch = Math.cos(camera.pitch());
        double sinPitch = Math.sin(camera.pitch());
        double y1 = y * cosPitch + z * sinPitch;
        double z1 = -y * sinPitch + z * cosPitch;
        double x2 = x * cosYaw - z1 * sinYaw;
        double z2 = x * sinYaw + z1 * cosYaw;
        return new double[] { x2, y1, z2 };
    }
}
