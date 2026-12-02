package com.wwwwz.aigcs.client;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiConsumer;

import com.wwwwz.aigcs.core.ChunkTile;
import com.wwwwz.aigcs.core.EntityCensus;

import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.ChunkPos;

/**
 * Client side cache of every chunk the recorder has sampled.
 * <p>
 * This is the data source for the world map / chunk overview. It only lives in
 * memory and is cleared whenever the client switches worlds, so data of two
 * different saves can never be mixed.
 */
public final class ClientChunkStore {
    /**
     * @param biome             the biome sampled at the chunk centre, {@code null}
     *                          when
     *                          it could not be resolved
     * @param tileFingerprint   fingerprint of {@code tile}, cached so lookups and
     *                          comparison never re-hash the 16x16 tile
     * @param censusFingerprint fingerprint of {@code entities}
     */
    public record Entry(ChunkTile tile, EntityCensus entities, ResourceLocation biome,
            long tileFingerprint, long censusFingerprint) {
    }

    /**
     * Chunks are grouped into 32x32 chunk regions. The map only walks the regions
     * that intersect the visible area, so an unlimited cache stays fast.
     */
    private static final int REGION_SHIFT = 5;
    private static final int REGION_SIZE = 1 << REGION_SHIFT;
    private static final int REGION_MASK = REGION_SIZE - 1;

    private static final class DimensionStore {
        private final Long2ObjectOpenHashMap<Int2ObjectOpenHashMap<Entry>> regions = new Long2ObjectOpenHashMap<>();
        private int size;
    }

    private static final ClientChunkStore INSTANCE = new ClientChunkStore();

    /** Guards the dimension map itself; each region map is its own monitor. */
    private final Object lock = new Object();
    private final Map<ResourceLocation, DimensionStore> dimensions = new HashMap<>();
    private String worldKey = "";
    private ResourceLocation currentDimension;
    /**
     * Incremented on every mutation so the map texture only rebuilds when needed.
     */
    private volatile long version;

    private ClientChunkStore() {
    }

    public static ClientChunkStore get() {
        return INSTANCE;
    }

    public void ensureContext(String world, ResourceLocation dimension) {
        synchronized (this.lock) {
            if (!world.equals(this.worldKey)) {
                this.worldKey = world;
                this.dimensions.clear();
                this.version++;
            }
            this.currentDimension = dimension;
        }
    }

    public void put(ResourceLocation dimension, int chunkX, int chunkZ, ChunkTile tile, EntityCensus entities,
            ResourceLocation biome) {
        this.put(dimension, chunkX, chunkZ, tile, entities, biome, tile.fingerprint(), entities.fingerprint());
    }

    /**
     * Stores a sample whose fingerprints are already known. The recorder computes
     * both hashes anyway, so this avoids hashing every tile twice.
     */
    public void put(ResourceLocation dimension, int chunkX, int chunkZ, ChunkTile tile, EntityCensus entities,
            ResourceLocation biome, long tileFingerprint, long censusFingerprint) {
        int regionX = chunkX >> REGION_SHIFT;
        int regionZ = chunkZ >> REGION_SHIFT;
        int localKey = ((chunkX & REGION_MASK) << REGION_SHIFT) | (chunkZ & REGION_MASK);
        DimensionStore store;
        Int2ObjectOpenHashMap<Entry> region;
        synchronized (this.lock) {
            store = this.dimensions.computeIfAbsent(dimension, ignored -> new DimensionStore());
            region = store.regions.get(ChunkPos.asLong(regionX, regionZ));
            if (region == null) {
                region = new Int2ObjectOpenHashMap<>();
                store.regions.put(ChunkPos.asLong(regionX, regionZ), region);
            }
        }
        boolean added = false;
        boolean changed = false;
        synchronized (region) {
            Entry previous = region.get(localKey);
            if (previous != null
                    && previous.tileFingerprint() == tileFingerprint
                    && previous.censusFingerprint() == censusFingerprint
                    && Objects.equals(previous.biome(), biome)) {
                // Identical sample: keep the existing entry. No allocation and no
                // map texture rebuild are needed.
                return;
            }
            added = previous == null;
            region.put(localKey, new Entry(tile, entities, biome, tileFingerprint, censusFingerprint));
            changed = true;
        }
        synchronized (this.lock) {
            if (added) {
                store.size++;
            }
            if (changed) {
                this.version++;
            }
        }
    }

    public Entry get(ResourceLocation dimension, int chunkX, int chunkZ) {
        DimensionStore store;
        synchronized (this.lock) {
            store = this.dimensions.get(dimension);
            if (store == null) {
                return null;
            }
        }
        Int2ObjectOpenHashMap<Entry> region;
        synchronized (this.lock) {
            region = store.regions.get(ChunkPos.asLong(chunkX >> REGION_SHIFT, chunkZ >> REGION_SHIFT));
        }
        if (region == null) {
            return null;
        }
        synchronized (region) {
            return region.get(((chunkX & REGION_MASK) << REGION_SHIFT) | (chunkZ & REGION_MASK));
        }
    }

    public Entry getCurrent(int chunkX, int chunkZ) {
        ResourceLocation dimension = this.currentDimension;
        return dimension != null ? this.get(dimension, chunkX, chunkZ) : null;
    }

    public int size(ResourceLocation dimension) {
        synchronized (this.lock) {
            DimensionStore store = this.dimensions.get(dimension);
            return store != null ? store.size : 0;
        }
    }

    public void forEach(ResourceLocation dimension, BiConsumer<Long, Entry> consumer) {
        for (RegionView view : this.allRegionViews(dimension)) {
            Int2ObjectOpenHashMap<Entry> map = view.map();
            int[] localKeys;
            Entry[] entries;
            synchronized (map) {
                int size = map.size();
                localKeys = new int[size];
                entries = new Entry[size];
                int index = 0;
                for (Int2ObjectMap.Entry<Entry> chunkEntry : map.int2ObjectEntrySet()) {
                    localKeys[index] = chunkEntry.getIntKey();
                    entries[index] = chunkEntry.getValue();
                    index++;
                }
            }
            for (int index = 0; index < localKeys.length; index++) {
                int localKey = localKeys[index];
                int chunkX = view.baseChunkX() + (localKey >> REGION_SHIFT);
                int chunkZ = view.baseChunkZ() + (localKey & REGION_MASK);
                consumer.accept(ChunkPos.asLong(chunkX, chunkZ), entries[index]);
            }
        }
    }

    private List<RegionView> allRegionViews(ResourceLocation dimension) {
        List<RegionView> views = new java.util.ArrayList<>();
        synchronized (this.lock) {
            DimensionStore store = this.dimensions.get(dimension);
            if (store == null) {
                return views;
            }
            for (Long2ObjectMap.Entry<Int2ObjectOpenHashMap<Entry>> regionEntry : store.regions.long2ObjectEntrySet()) {
                long regionKey = regionEntry.getLongKey();
                views.add(new RegionView(ChunkPos.getX(regionKey) << REGION_SHIFT,
                        ChunkPos.getZ(regionKey) << REGION_SHIFT, regionEntry.getValue()));
            }
        }
        return views;
    }

    /**
     * One region map plus its base chunk coordinates, used for lock free selection.
     */
    private record RegionView(int baseChunkX, int baseChunkZ, Int2ObjectOpenHashMap<Entry> map) {
    }

    /**
     * Collects the region maps that intersect the given inclusive chunk
     * rectangle. The outer map is only locked for this short lookup, so the
     * renderer can then iterate a region without blocking the recorder on
     * unrelated regions.
     */
    private List<RegionView> regionViews(ResourceLocation dimension, int minChunkX, int minChunkZ, int maxChunkX,
            int maxChunkZ) {
        int minRegionX = minChunkX >> REGION_SHIFT;
        int minRegionZ = minChunkZ >> REGION_SHIFT;
        int maxRegionX = maxChunkX >> REGION_SHIFT;
        int maxRegionZ = maxChunkZ >> REGION_SHIFT;
        List<RegionView> views = new java.util.ArrayList<>();
        synchronized (this.lock) {
            DimensionStore store = this.dimensions.get(dimension);
            if (store == null) {
                return views;
            }
            for (int regionX = minRegionX; regionX <= maxRegionX; regionX++) {
                for (int regionZ = minRegionZ; regionZ <= maxRegionZ; regionZ++) {
                    Int2ObjectOpenHashMap<Entry> region = store.regions.get(ChunkPos.asLong(regionX, regionZ));
                    if (region != null) {
                        views.add(new RegionView(regionX << REGION_SHIFT, regionZ << REGION_SHIFT, region));
                    }
                }
            }
        }
        return views;
    }

    /**
     * Visits every cached chunk whose coordinates intersect the inclusive chunk
     * rectangle. Only the overlapping 32x32 regions are visited, so rendering a
     * small view stays cheap even when the cache holds millions of chunks.
     * <p>
     * The entries of a region are copied under a short lock and the consumer is
     * invoked afterwards, so the render worker never blocks the recorder and
     * no monitor is held while other caches are queried.
     */
    public void forEachRegion(ResourceLocation dimension, int minChunkX, int minChunkZ, int maxChunkX, int maxChunkZ,
            BiConsumer<Long, Entry> consumer) {
        for (RegionView view : this.regionViews(dimension, minChunkX, minChunkZ, maxChunkX, maxChunkZ)) {
            Int2ObjectOpenHashMap<Entry> map = view.map();
            int[] localKeys;
            Entry[] entries;
            synchronized (map) {
                int capacity = map.size();
                localKeys = new int[capacity];
                entries = new Entry[capacity];
                int index = 0;
                for (Int2ObjectMap.Entry<Entry> chunkEntry : map.int2ObjectEntrySet()) {
                    localKeys[index] = chunkEntry.getIntKey();
                    entries[index] = chunkEntry.getValue();
                    index++;
                }
            }
            for (int index = 0; index < localKeys.length; index++) {
                int localKey = localKeys[index];
                int chunkX = view.baseChunkX() + (localKey >> REGION_SHIFT);
                int chunkZ = view.baseChunkZ() + (localKey & REGION_MASK);
                if (chunkX < minChunkX || chunkX > maxChunkX || chunkZ < minChunkZ || chunkZ > maxChunkZ) {
                    continue;
                }
                consumer.accept(ChunkPos.asLong(chunkX, chunkZ), entries[index]);
            }
        }
    }

    public ResourceLocation currentDimension() {
        return this.currentDimension;
    }

    public String worldKey() {
        synchronized (this.lock) {
            return this.worldKey;
        }
    }

    public long version() {
        return this.version;
    }

    public void clear() {
        synchronized (this.lock) {
            this.dimensions.clear();
            this.worldKey = "";
            this.currentDimension = null;
            this.version++;
        }
    }
}
