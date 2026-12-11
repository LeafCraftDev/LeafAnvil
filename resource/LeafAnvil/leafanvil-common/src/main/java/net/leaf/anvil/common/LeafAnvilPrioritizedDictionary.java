package net.leaf.anvil.common;

import io.github.dailystruggle.anvil.LcaRegionFileStorage;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Dynamic, declarative prioritized integer dictionary mapping observed runtime block states and
 * biomes to dense {@code 0}-based dictionary IDs for zero-allocation {@code .lca} Mode A gather
 * writes ({@code anvil-api-ADR-007}, {@code goldleaf-ADR-030}).
 *
 * <p>Zero vanilla block or biome catalogs are hardcoded. Slot {@code 0} is seeded solely with
 * {@code .lca} ICD v3's wire-spec sentinels ({@code "minecraft:air"} / {@code "minecraft:plains"});
 * all remaining slots grow dynamically from observed runtime states and biomes up to bounded caps.
 * Novel entries beyond the cap fall back cleanly to canonical strings and dynamically extend
 * on-disk {@code dictSegments}.</p>
 *
 * @governedBy anvil-api-ADR-007
 * @governedBy goldleaf-ADR-030
 * @governedBy leafanvil-ADR-005
 * @governedBy ADR-115
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
public final class LeafAnvilPrioritizedDictionary {

    public static final int DEFAULT_MAX_PRIORITIZED_BLOCKS =
            Integer.getInteger("leafanvil.lca.prioritizedBlockCap", 512);
    public static final int DEFAULT_MAX_PRIORITIZED_BIOMES =
            Integer.getInteger("leafanvil.lca.prioritizedBiomeCap", 128);

    private final int maxBlocks;
    private final int maxBiomes;
    private final Object growthLock = new Object();

    private final List<String> blockList = new ArrayList<>(64);
    private final List<String> biomeList = new ArrayList<>(32);
    private final ConcurrentHashMap<String, Integer> blockCanonToDictId = new ConcurrentHashMap<>(128);
    private final ConcurrentHashMap<String, Integer> biomeKeyToDictId = new ConcurrentHashMap<>(64);
    private final AtomicInteger version = new AtomicInteger(1);

    private volatile int[] runtimeIdToDictId;
    private volatile Snapshot snapshot;

    /**
     * Immutable versioned snapshot of prioritized canonical block states and biome keys.
     */
    public record Snapshot(
            int version,
            String[] canonicalBlockStates,
            String[] canonicalBiomes
    ) {
        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Snapshot other)) {
                return false;
            }
            return version == other.version
                    && Arrays.equals(canonicalBlockStates, other.canonicalBlockStates)
                    && Arrays.equals(canonicalBiomes, other.canonicalBiomes);
        }

        @Override
        public int hashCode() {
            int result = Integer.hashCode(version);
            result = 31 * result + Arrays.hashCode(canonicalBlockStates);
            return 31 * result + Arrays.hashCode(canonicalBiomes);
        }

        @Override
        public String toString() {
            return "Snapshot[version=" + version
                    + ", canonicalBlockStates=" + Arrays.toString(canonicalBlockStates)
                    + ", canonicalBiomes=" + Arrays.toString(canonicalBiomes) + "]";
        }
    }

    public LeafAnvilPrioritizedDictionary() {
        this(DEFAULT_MAX_PRIORITIZED_BLOCKS, DEFAULT_MAX_PRIORITIZED_BIOMES);
    }

    public LeafAnvilPrioritizedDictionary(int maxBlocks, int maxBiomes) {
        this.maxBlocks = Math.max(16, maxBlocks);
        this.maxBiomes = Math.max(8, maxBiomes);

        // Slot 0 matches .lca ICD v3 pre-seeded sentinels in LcaRegionWriter.
        this.blockList.add("minecraft:air");
        this.blockCanonToDictId.put("minecraft:air", 0);
        this.biomeList.add("minecraft:plains");
        this.biomeKeyToDictId.put("minecraft:plains", 0);

        int[] rtMap = new int[256];
        Arrays.fill(rtMap, -1);
        rtMap[0] = 0;
        this.runtimeIdToDictId = rtMap;
        this.snapshot = new Snapshot(
                this.version.get(),
                this.blockList.toArray(new String[0]),
                this.biomeList.toArray(new String[0])
        );
    }

    public Snapshot snapshot() {
        return this.snapshot;
    }

    public int version() {
        return this.snapshot.version();
    }

    public int blockCount() {
        return this.snapshot.canonicalBlockStates().length;
    }

    public int biomeCount() {
        return this.snapshot.canonicalBiomes().length;
    }

    /**
     * Lock-free O(1) runtime-ID lookup returning the prioritized dictionary ID or {@code -1} if
     * not yet registered or beyond cap.
     */
    public int lookupBlockDictId(int runtimeId) {
        int[] map = this.runtimeIdToDictId;
        if (runtimeId >= 0 && runtimeId < map.length) {
            return map[runtimeId];
        }
        return -1;
    }

    /**
     * Resolves or dynamically registers a block state by runtime ID and canonical string,
     * returning its dense prioritized dictionary ID or {@code -1} when the cap is reached.
     */
    public int observeBlockState(int runtimeId, String canonicalState) {
        if (runtimeId >= 0) {
            int existing = lookupBlockDictId(runtimeId);
            if (existing >= 0) {
                return existing;
            }
        }
        if (canonicalState == null || canonicalState.isEmpty()) {
            return -1;
        }
        Integer byCanon = this.blockCanonToDictId.get(canonicalState);
        if (byCanon != null) {
            if (runtimeId >= 0) {
                bindRuntimeId(runtimeId, byCanon);
            }
            return byCanon;
        }
        synchronized (this.growthLock) {
            Integer recheck = this.blockCanonToDictId.get(canonicalState);
            if (recheck != null) {
                if (runtimeId >= 0) {
                    bindRuntimeIdLocked(runtimeId, recheck);
                }
                return recheck;
            }
            if (this.blockList.size() >= this.maxBlocks) {
                return -1;
            }
            int dictId = this.blockList.size();
            this.blockList.add(canonicalState);
            this.blockCanonToDictId.put(canonicalState, dictId);
            if (runtimeId >= 0) {
                bindRuntimeIdLocked(runtimeId, dictId);
            }
            publishSnapshotLocked();
            return dictId;
        }
    }

    /**
     * Lock-free lookup returning the prioritized biome dictionary ID or {@code -1} if absent.
     */
    public int lookupBiomeDictId(String biomeKey) {
        if (biomeKey == null || biomeKey.isEmpty()) {
            return -1;
        }
        Integer id = this.biomeKeyToDictId.get(biomeKey);
        return id != null ? id : -1;
    }

    /**
     * Resolves or dynamically registers a biome key, returning its dense prioritized dictionary
     * ID or {@code -1} when the cap is reached.
     */
    public int observeBiome(String biomeKey) {
        if (biomeKey == null || biomeKey.isEmpty()) {
            return -1;
        }
        Integer existing = this.biomeKeyToDictId.get(biomeKey);
        if (existing != null) {
            return existing;
        }
        synchronized (this.growthLock) {
            Integer recheck = this.biomeKeyToDictId.get(biomeKey);
            if (recheck != null) {
                return recheck;
            }
            if (this.biomeList.size() >= this.maxBiomes) {
                return -1;
            }
            int dictId = this.biomeList.size();
            this.biomeList.add(biomeKey);
            this.biomeKeyToDictId.put(biomeKey, dictId);
            publishSnapshotLocked();
            return dictId;
        }
    }

    /**
     * Syncs the current prioritized dictionary snapshot to {@code storage} when its version has
     * advanced past {@code lastSyncedVersion}, returning the synced version.
     */
    public int syncToStorage(LcaRegionFileStorage storage, int lastSyncedVersion) {
        Snapshot snap = this.snapshot;
        if (storage == null || snap.version() == lastSyncedVersion) {
            return lastSyncedVersion;
        }
        storage.bindPrioritizedDictionary(snap.canonicalBlockStates(), snap.canonicalBiomes());
        return snap.version();
    }

    private void bindRuntimeId(int runtimeId, int dictId) {
        int[] map = this.runtimeIdToDictId;
        if (runtimeId < map.length) {
            map[runtimeId] = dictId;
            return;
        }
        synchronized (this.growthLock) {
            bindRuntimeIdLocked(runtimeId, dictId);
        }
    }

    private void bindRuntimeIdLocked(int runtimeId, int dictId) {
        int[] map = this.runtimeIdToDictId;
        if (runtimeId >= map.length) {
            int newLen = Math.max(runtimeId + 1, map.length << 1);
            int[] grown = Arrays.copyOf(map, newLen);
            Arrays.fill(grown, map.length, newLen, -1);
            grown[runtimeId] = dictId;
            this.runtimeIdToDictId = grown;
        } else {
            map[runtimeId] = dictId;
        }
    }

    private void publishSnapshotLocked() {
        int nextVer = this.version.incrementAndGet();
        this.snapshot = new Snapshot(
                nextVer,
                this.blockList.toArray(new String[0]),
                this.biomeList.toArray(new String[0])
        );
    }
}
