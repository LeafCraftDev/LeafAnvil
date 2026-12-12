package net.leaf.anvil.fabric;

import com.mojang.serialization.Codec;
import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import io.github.dailystruggle.anvil.LcaModeABlockSection;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.github.dailystruggle.anvil.LcaRegionReader;
import io.github.dailystruggle.anvil.LcaSectionBacking;
import it.unimi.dsi.fastutil.shorts.ShortArrayList;
import it.unimi.dsi.fastutil.shorts.ShortList;
import net.leaf.anvil.common.LcaInMemoryChunkCoordinator;
import net.leaf.anvil.common.LcaInMemoryChunkCoordinator.DirectOffHeapLoadCarrier;
import net.leaf.anvil.common.LcaSectionBridge.PalettedContainerShellBridge;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.ByteTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.DoubleTag;
import net.minecraft.nbt.FloatTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.LongTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.nbt.ShortTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.StateDefinition;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.UpgradeData;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.BelowZeroRetrogen;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.levelgen.blending.BlendingData;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.IntPredicate;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Zero-copy off-heap Mode A chunk binder and {@link SerializableChunkData} direct activator on
 * Fabric (`MC 26.1.2`, {@code anvil-api-ADR-007}).
 *
 * <p>Binds off-heap {@link LcaRegionReader.DirectOffHeapChunkView} slices in parallel on the
 * {@code upgradeChunk} pool, skips {@link NbtIo#read} when residual NBT is empty ({@code <= 4}
 * bytes), builds zero-bit {@link PalettedContainer} shells backed directly by off-heap
 * {@link LcaSectionBacking} views without {@code PalettedContainer.CODEC} or {@code SimpleBitStorage}
 * heap allocation, and decodes v3 columnar ticks, dictionary structures, and columnar block
 * entities directly into Mojang structures with fail-closed fallback ({@code REQ-RTP-S-004}).</p>
 *
 * @governedBy anvil-api-ADR-007
 * @governedBy leafanvil-ADR-002
 * @governedBy leafanvil-ADR-005
 * @governedBy rtp-fabric-ADR-002
 * @governedBy ADR-115
 * @trace REQ-RTP-S-002
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
public final class DirectLcaChunkActivator {

    private static final Logger LOGGER = Logger.getLogger(DirectLcaChunkActivator.class.getName());
    private static final byte[] EMPTY_BYTES = new byte[0];

    private static final IntPredicate NON_EMPTY_PRED =
            id -> id != 0 && !Block.stateById(id).isAir();
    private static final IntPredicate TICKING_BLOCK_PRED =
            id -> id != 0 && Block.stateById(id).isRandomlyTicking();
    private static final IntPredicate TICKING_FLUID_PRED =
            id -> id != 0 && Block.stateById(id).getFluidState().isRandomlyTicking();

    private static final Codec<List<SavedTick<Block>>> BLOCK_TICKS_CODEC =
            SavedTick.codec(BuiltInRegistries.BLOCK.byNameCodec()).listOf();
    private static final Codec<List<SavedTick<Fluid>>> FLUID_TICKS_CODEC =
            SavedTick.codec(BuiltInRegistries.FLUID.byNameCodec()).listOf();

    private static final Heightmap.Types[] STANDARD_HEIGHTMAP_TYPES = new Heightmap.Types[]{
            Heightmap.Types.MOTION_BLOCKING,
            Heightmap.Types.OCEAN_FLOOR,
            Heightmap.Types.WORLD_SURFACE,
            Heightmap.Types.OCEAN_FLOOR_WG,
            Heightmap.Types.WORLD_SURFACE_WG,
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES
    };

    private static final Map<String, Heightmap.Types> HEIGHTMAP_BY_KEY = buildHeightmapKeyMap();

    private static final ConcurrentHashMap<String, Integer> CANONICAL_TO_RUNTIME_CACHE =
            new ConcurrentHashMap<>(4096);
    private static final ConcurrentHashMap<Integer, String> RUNTIME_TO_CANONICAL_CACHE =
            new ConcurrentHashMap<>(4096);

    /** Stable lookup function reference so {@code CachedFileHeader#resolveDictIdToRuntimeId} caches hits. */
    public static final Function<String, Integer> CANONICAL_TO_RUNTIME_LOOKUP =
            DirectLcaChunkActivator::resolveCanonicalToRuntimeId;

    /** Reverse formatter from Mojang runtime block-state ID to canonical {@code .lca} string. */
    public static final IntFunction<String> RUNTIME_TO_CANONICAL_LOOKUP =
            DirectLcaChunkActivator::formatRuntimeIdToCanonical;

    private static final Map<IdMap<Holder<Biome>>, Map<String, Holder<Biome>>> BIOME_KEY_CACHE =
            Collections.synchronizedMap(new WeakHashMap<>());

    /**
     * Direct-load result paired with a {@link SerializableChunkData} instance so
     * {@code SerializableChunkData#read} mounts the already-bound {@link LcaSectionBacking} array
     * without issuing a duplicate {@code readRawChunkFrame} disk read.
     */
    public record DirectParseResult(
            SerializableChunkData data,
            LcaSectionBacking[] backings,
            DirectOffHeapLoadCarrier carrier
    ) {
        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof DirectParseResult other)) {
                return false;
            }
            return Objects.equals(data, other.data)
                    && Arrays.equals(backings, other.backings)
                    && Objects.equals(carrier, other.carrier);
        }

        @Override
        public int hashCode() {
            int result = Objects.hash(data, carrier);
            return 31 * result + Arrays.hashCode(backings);
        }

        @Override
        public String toString() {
            return "DirectParseResult[data=" + data
                    + ", backings=" + Arrays.toString(backings)
                    + ", carrier=" + carrier + "]";
        }
    }

    private static final LcaDecodedChunkMeta.DirectNbtBuilder<CompoundTag, ListTag> MOJANG_NBT_BUILDER =
            new LcaDecodedChunkMeta.DirectNbtBuilder<>() {
                @Override
                public CompoundTag newCompound() {
                    return new CompoundTag();
                }

                @Override
                public ListTag newList(byte elementType, int expectedSize) {
                    return new ListTag();
                }

                @Override
                public void putByte(CompoundTag compound, String key, byte value) {
                    compound.putByte(key, value);
                }

                @Override
                public void putShort(CompoundTag compound, String key, short value) {
                    compound.putShort(key, value);
                }

                @Override
                public void putInt(CompoundTag compound, String key, int value) {
                    compound.putInt(key, value);
                }

                @Override
                public void putLong(CompoundTag compound, String key, long value) {
                    compound.putLong(key, value);
                }

                @Override
                public void putFloat(CompoundTag compound, String key, float value) {
                    compound.putFloat(key, value);
                }

                @Override
                public void putDouble(CompoundTag compound, String key, double value) {
                    compound.putDouble(key, value);
                }

                @Override
                public void putByteArray(CompoundTag compound, String key, byte[] value) {
                    compound.putByteArray(key, value);
                }

                @Override
                public void putString(CompoundTag compound, String key, String value) {
                    compound.putString(key, value);
                }

                @Override
                public void putIntArray(CompoundTag compound, String key, int[] value) {
                    compound.putIntArray(key, value);
                }

                @Override
                public void putLongArray(CompoundTag compound, String key, long[] value) {
                    compound.putLongArray(key, value);
                }

                @Override
                public void putCompound(CompoundTag compound, String key, CompoundTag value) {
                    compound.put(key, value);
                }

                @Override
                public void putList(CompoundTag compound, String key, ListTag value) {
                    compound.put(key, value);
                }

                @Override
                public void addByte(ListTag list, byte value) {
                    list.add(ByteTag.valueOf(value));
                }

                @Override
                public void addShort(ListTag list, short value) {
                    list.add(ShortTag.valueOf(value));
                }

                @Override
                public void addInt(ListTag list, int value) {
                    list.add(IntTag.valueOf(value));
                }

                @Override
                public void addLong(ListTag list, long value) {
                    list.add(LongTag.valueOf(value));
                }

                @Override
                public void addFloat(ListTag list, float value) {
                    list.add(FloatTag.valueOf(value));
                }

                @Override
                public void addDouble(ListTag list, double value) {
                    list.add(DoubleTag.valueOf(value));
                }

                @Override
                public void addByteArray(ListTag list, byte[] value) {
                    list.add(new ByteArrayTag(value));
                }

                @Override
                public void addString(ListTag list, String value) {
                    list.add(StringTag.valueOf(value));
                }

                @Override
                public void addIntArray(ListTag list, int[] value) {
                    list.add(new IntArrayTag(value));
                }

                @Override
                public void addLongArray(ListTag list, long[] value) {
                    list.add(new LongArrayTag(value));
                }

                @Override
                public void addCompound(ListTag list, CompoundTag value) {
                    list.add(value);
                }

                @Override
                public void addList(ListTag list, ListTag value) {
                    list.add(value);
                }
            };

    private DirectLcaChunkActivator() {
    }

    /**
     * Binds {@link DirectOffHeapLoadCarrier} on a parallel worker thread (such as
     * {@code upgradeChunk}): runs single-pass off-heap {@code view.bind()}, verifies
     * {@code DataVersion >= currentDataVersion}, parses residual NBT only when {@code > 4} bytes,
     * pre-builds {@link LcaSectionBacking} views, and populates minimal header tags onto
     * {@code carrierTag}.
     *
     * @return {@code true} if the carrier is ready for zero-copy {@link #parseDirect}, or
     *         {@code false} if the caller must fall back to full NBT decoding + DataFixer upgrade.
     */
    public static boolean bindCarrierOnWorker(
            CompoundTag carrierTag,
            DirectOffHeapLoadCarrier carrier,
            int currentDataVersion,
            LcaInMemoryChunkCoordinator coordinator
    ) {
        if (carrier == null || carrier.view() == null) {
            return false;
        }
        try {
            long bindStart = System.nanoTime();
            LcaRegionReader.DirectOffHeapChunkView view = carrier.view();
            view.bind();
            if (coordinator != null) {
                coordinator.recordDirectBindNanos(System.nanoTime() - bindStart);
            }
            if (currentDataVersion > 0 && view.dataVersion() < currentDataVersion) {
                return false;
            }
            LcaDecodedChunkMeta meta = view.directMeta();
            if (meta == null) {
                return false;
            }
            LcaSectionBacking[] backings = buildSectionBackings(view);
            if (backings == null) {
                return false;
            }
            byte[] residualBytes = meta.residualNbtBytes();
            CompoundTag residualTag = null;
            if (residualBytes == null || residualBytes.length <= 4) {
                if (coordinator != null) {
                    coordinator.recordFastNbtBypassed();
                }
            } else {
                residualTag = NbtIo.read(
                        new DataInputStream(new ByteArrayInputStream(residualBytes)),
                        NbtAccounter.unlimitedHeap()
                );
                if (coordinator != null) {
                    coordinator.recordFastNbtParsed();
                }
            }
            carrier.setBoundMeta(meta);
            carrier.setResidualCompoundTag(residualTag);
            carrier.setPrebuiltBackings(backings);
            if (carrierTag != null) {
                carrierTag.putInt("DataVersion", meta.dataVersion());
                carrierTag.putInt("xPos", carrier.chunkX());
                carrierTag.putInt("yPos", meta.minSectionY());
                carrierTag.putInt("zPos", carrier.chunkZ());
                if (meta.statusName() != null && !meta.statusName().isEmpty()) {
                    carrierTag.putString("Status", meta.statusName());
                }
            }
            return true;
        } catch (IOException | RuntimeException ex) {
            LOGGER.log(
                    Level.WARNING,
                    "[LeafAnvil] Parallel off-heap bind failed for ("
                            + carrier.chunkX() + "," + carrier.chunkZ()
                            + "); falling back to standard NBT decode: " + ex.getMessage(),
                    ex
            );
            if (coordinator != null) {
                coordinator.recordDirectLoadFallback();
            }
            return false;
        }
    }

    /**
     * Reads a full legacy Mojang {@link CompoundTag} directly from {@code carrier.storage()} when
     * direct off-heap activation declines (e.g., older {@code DataVersion} requiring DataFixer,
     * world-height mismatch, or exotic section encoding) ({@code REQ-RTP-S-004}).
     */
    public static CompoundTag readStandardFallbackTag(DirectOffHeapLoadCarrier carrier) throws IOException {
        if (carrier == null || carrier.storage() == null) {
            return null;
        }
        LcaRegionFileStorage storage = carrier.storage();
        try (DataInputStream in = storage.getChunkDataInputStream(carrier.chunkX(), carrier.chunkZ())) {
            if (in == null) {
                return null;
            }
            return NbtIo.read(in, NbtAccounter.unlimitedHeap());
        }
    }

    /**
     * Activates a {@link SerializableChunkData} directly from a bound
     * {@link DirectOffHeapLoadCarrier} with zero {@code PalettedContainer.CODEC}, zero
     * {@code SimpleBitStorage} heap allocation on cold sections, and zero {@code recalcBlockCounts()}
     * 4,096-voxel scans.
     *
     * @return populated {@link DirectParseResult}, or {@code null} to fail closed into standard
     *         {@code SerializableChunkData.parse}.
     */
    public static DirectParseResult parseDirect(
            LevelHeightAccessor heightAccessor,
            PalettedContainerFactory containerFactory,
            DirectOffHeapLoadCarrier carrier,
            LcaInMemoryChunkCoordinator coordinator
    ) {
        if (heightAccessor == null || containerFactory == null || carrier == null) {
            return null;
        }
        long startNanos = System.nanoTime();
        try {
            if (carrier.boundMeta() == null || carrier.prebuiltBackings() == null) {
                if (!bindCarrierOnWorker(null, carrier, 0, coordinator)) {
                    return null;
                }
            }
            LcaDecodedChunkMeta meta = carrier.boundMeta();
            LcaSectionBacking[] backings = carrier.prebuiltBackings();
            if (meta == null || backings == null) {
                return null;
            }
            int minSectionY = heightAccessor.getMinSectionY();
            int maxSectionY = heightAccessor.getMaxSectionY();
            int expectedSections = heightAccessor.getSectionsCount();
            if (meta.minSectionY() != minSectionY || backings.length != expectedSections) {
                return null;
            }
            String statusName = meta.statusName();
            if (statusName == null || statusName.isEmpty()) {
                return null;
            }
            ChunkStatus status = resolveChunkStatus(statusName);
            ChunkPos chunkPos = new ChunkPos(carrier.chunkX(), carrier.chunkZ());
            CompoundTag residualTag = (carrier.residualCompoundTag() instanceof CompoundTag ct) ? ct : null;

            UpgradeData upgradeData = (residualTag != null && residualTag.contains("UpgradeData"))
                    ? residualTag.getCompound("UpgradeData")
                    .map(t -> new UpgradeData(t, heightAccessor))
                    .orElse(UpgradeData.EMPTY)
                    : UpgradeData.EMPTY;
            BlendingData.Packed blendingData = (residualTag != null && residualTag.contains("blending_data"))
                    ? residualTag.read("blending_data", BlendingData.Packed.CODEC).orElse(null)
                    : null;
            BelowZeroRetrogen belowZeroRetrogen = (residualTag != null && residualTag.contains("below_zero_retrogen"))
                    ? residualTag.read("below_zero_retrogen", BelowZeroRetrogen.CODEC).orElse(null)
                    : null;
            long[] carvingMask = (residualTag != null && residualTag.contains("carving_mask"))
                    ? residualTag.getLongArray("carving_mask").orElse(null)
                    : null;

            Map<Heightmap.Types, long[]> heightmaps = decodeHeightmaps(meta, status);
            ChunkAccess.PackedTicks packedTicks = decodePackedTicks(meta, residualTag, chunkPos);
            ShortList[] postProcessing = decodePostProcessing(meta, residualTag);
            List<CompoundTag> entities = (residualTag != null && residualTag.contains("entities"))
                    ? extractCompoundList(residualTag.getList("entities").orElse(null))
                    : List.of();
            List<CompoundTag> blockEntities = decodeBlockEntities(meta, residualTag);
            CompoundTag structureData = decodeStructures(meta, residualTag);

            Map<String, Holder<Biome>> biomeMap = resolveBiomeMap(containerFactory.biomeStrategy());
            LcaDecodedChunkMeta.DecodedSectionMeta[] decodedSections = meta.sections();
            List<SerializableChunkData.SectionData> sectionDataList = new ArrayList<>(decodedSections.length);
            for (LcaDecodedChunkMeta.DecodedSectionMeta sm : decodedSections) {
                int secY = sm.sectionY();
                DataLayer blockLight = decodeDataLayer(sm.blockLightKind(), sm.blockLightBytes());
                DataLayer skyLight = decodeDataLayer(sm.skyLightKind(), sm.skyLightBytes());
                LevelChunkSection section = null;
                if (secY >= minSectionY && secY <= maxSectionY) {
                    int secIdx = secY - minSectionY;
                    LcaSectionBacking backing = backings[secIdx];
                    PalettedContainer<BlockState> states = createZeroBitShellContainer(containerFactory, backing);
                    PalettedContainerRO<Holder<Biome>> biomes =
                            buildBiomeContainer(containerFactory, biomeMap, meta.biomeKeys(), sm);
                    section = new LevelChunkSection(states, biomes);
                }
                sectionDataList.add(new SerializableChunkData.SectionData(secY, section, blockLight, skyLight));
            }

            SerializableChunkData data = new SerializableChunkData(
                    containerFactory,
                    chunkPos,
                    minSectionY,
                    meta.lastUpdateTick(),
                    meta.inhabitedTimeTicks(),
                    status,
                    blendingData,
                    belowZeroRetrogen,
                    upgradeData,
                    carvingMask,
                    heightmaps,
                    packedTicks,
                    postProcessing,
                    meta.hasIsLightOn(),
                    sectionDataList,
                    entities,
                    blockEntities,
                    structureData
            );
            if (coordinator != null) {
                coordinator.recordDirectOffHeapActivation(System.nanoTime() - startNanos);
            }
            return new DirectParseResult(data, backings, carrier);
        } catch (Throwable t) {
            LOGGER.log(
                    Level.WARNING,
                    "[LeafAnvil] Direct off-heap SerializableChunkData activation failed for ("
                            + carrier.chunkX() + "," + carrier.chunkZ()
                            + "); falling back to standard parse: " + t.getMessage(),
                    t
            );
            if (coordinator != null) {
                coordinator.recordDirectLoadFallback();
            }
            return null;
        }
    }

    /**
     * Computes the exact MC 26.1.2 {@code fluidCount} for a clean cold {@link LcaSectionBacking}
     * in {@code O(paletteSize)} without scanning 4,096 voxels.
     */
    public static short computeColdFluidCount(LcaSectionBacking backing) {
        if (backing == null) {
            return 0;
        }
        if (backing.dirtyCount() == 0 && backing.frozenOverlay() == null) {
            if (backing.isBaseUniform()) {
                int id = backing.uniformStateId();
                if (id <= 0) {
                    return 0;
                }
                BlockState state = Block.stateById(id);
                return (!state.isAir() && !state.getFluidState().isEmpty()) ? (short) 4096 : (short) 0;
            }
            if (backing.isOffHeapModeABacked()) {
                int[] pal = backing.offHeapPaletteRuntimeIds();
                int[] counts = backing.offHeapPaletteVoxelCounts();
                if (pal != null && counts != null) {
                    int fluid = 0;
                    int len = Math.min(pal.length, counts.length);
                    for (int i = 0; i < len; i++) {
                        int c = counts[i];
                        if (c <= 0) {
                            continue;
                        }
                        int stateId = pal[i];
                        if (stateId != 0) {
                            BlockState state = Block.stateById(stateId);
                            if (!state.isAir() && !state.getFluidState().isEmpty()) {
                                fluid += c;
                            }
                        }
                    }
                    return (short) fluid;
                }
            }
        }
        int[] fluidAcc = new int[1];
        backing.forEachStateCount((stateId, count) -> {
            if (count > 0 && stateId != 0) {
                BlockState state = Block.stateById(stateId);
                if (!state.isAir() && !state.getFluidState().isEmpty()) {
                    fluidAcc[0] += count;
                }
            }
        });
        return (short) fluidAcc[0];
    }

    private static LcaSectionBacking[] buildSectionBackings(LcaRegionReader.DirectOffHeapChunkView view) {
        int secCount = view.sectionCount();
        LcaSectionBacking[] backings = new LcaSectionBacking[secCount];
        for (int s = 0; s < secCount; s++) {
            int uniformId = view.resolveUniformRuntimeStateId(s);
            if (uniformId >= 0) {
                int ne = 0;
                int tb = 0;
                int tf = 0;
                if (uniformId != 0) {
                    BlockState state = Block.stateById(uniformId);
                    if (!state.isAir()) {
                        ne = LcaSectionBacking.BULK_4096_CAPACITY;
                        if (state.isRandomlyTicking()) {
                            tb = LcaSectionBacking.BULK_4096_CAPACITY;
                        }
                        if (state.getFluidState().isRandomlyTicking()) {
                            tf = LcaSectionBacking.BULK_4096_CAPACITY;
                        }
                    }
                }
                backings[s] = LcaSectionBacking.fromColdSectionFrame(
                        EMPTY_BYTES,
                        uniformId,
                        ne,
                        tb,
                        tf,
                        NON_EMPTY_PRED,
                        TICKING_BLOCK_PRED,
                        TICKING_FLUID_PRED
                );
            } else {
                LcaModeABlockSection.OffHeapModeASlice slice = view.trySliceOffHeapModeASection(s);
                if (slice == null) {
                    return null;
                }
                backings[s] = LcaSectionBacking.fromOffHeapModeASlice(
                        slice,
                        NON_EMPTY_PRED,
                        TICKING_BLOCK_PRED,
                        TICKING_FLUID_PRED
                );
            }
        }
        return backings;
    }

    private static PalettedContainer<BlockState> createZeroBitShellContainer(
            PalettedContainerFactory containerFactory,
            LcaSectionBacking backing
    ) {
        PalettedContainer<BlockState> states;
        if (backing.isBaseUniform()) {
            int uniformId = Math.max(0, backing.uniformStateId());
            BlockState uniformState = (uniformId == 0)
                    ? containerFactory.defaultBlockState()
                    : Block.stateById(uniformId);
            states = new PalettedContainer<>(uniformState, containerFactory.blockStatesStrategy());
        } else {
            states = containerFactory.createForBlockStates();
        }
        if (states instanceof PalettedContainerShellBridge shell) {
            shell.leafanvil$bindPreEvictedZeroBitShell(backing);
        }
        return states;
    }

    private static DataLayer decodeDataLayer(byte kind, byte[] bytes) {
        return switch (kind) {
            case LcaDecodedChunkMeta.LIGHT_ABSENT -> null;
            case LcaDecodedChunkMeta.LIGHT_UNINIT_ZERO -> new DataLayer(0);
            case LcaDecodedChunkMeta.LIGHT_FULL_15 -> new DataLayer(15);
            case LcaDecodedChunkMeta.LIGHT_ARRAY -> (bytes != null && bytes.length == DataLayer.SIZE)
                    ? new DataLayer(bytes)
                    : null;
            default -> null;
        };
    }

    private static PalettedContainerRO<Holder<Biome>> buildBiomeContainer(
            PalettedContainerFactory containerFactory,
            Map<String, Holder<Biome>> biomeMap,
            List<String> biomeKeys,
            LcaDecodedChunkMeta.DecodedSectionMeta sm
    ) {
        int[] dictIds = sm.biomeGlobalDictIds();
        Holder<Biome> defaultBiome = containerFactory.defaultBiome();
        if (dictIds == null || dictIds.length == 0) {
            return containerFactory.createForBiomes();
        }
        Strategy<Holder<Biome>> strategy = containerFactory.biomeStrategy();
        long[] packed = sm.biomePackedLongs();
        if (dictIds.length == 1 || packed == null || packed.length == 0) {
            Holder<Biome> single = resolveBiomeHolder(biomeMap, biomeKeys, dictIds[0], defaultBiome);
            return new PalettedContainer<>(single, strategy);
        }
        List<Holder<Biome>> paletteEntries = new ArrayList<>(dictIds.length);
        for (int dictId : dictIds) {
            paletteEntries.add(resolveBiomeHolder(biomeMap, biomeKeys, dictId, defaultBiome));
        }
        PalettedContainerRO.PackedData<Holder<Biome>> packedData =
                new PalettedContainerRO.PackedData<>(paletteEntries, Optional.of(Arrays.stream(packed)));
        return PalettedContainer.unpack(strategy, packedData)
                .result()
                .orElseGet(containerFactory::createForBiomes);
    }

    private static Holder<Biome> resolveBiomeHolder(
            Map<String, Holder<Biome>> biomeMap,
            List<String> biomeKeys,
            int dictId,
            Holder<Biome> defaultBiome
    ) {
        if (dictId >= 0 && dictId < biomeKeys.size()) {
            String key = biomeKeys.get(dictId);
            if (key != null) {
                Holder<Biome> holder = biomeMap.get(key);
                if (holder != null) {
                    return holder;
                }
                if (key.indexOf(':') < 0) {
                    holder = biomeMap.get("minecraft:" + key);
                    if (holder != null) {
                        return holder;
                    }
                }
            }
        }
        return defaultBiome;
    }

    private static Map<String, Holder<Biome>> resolveBiomeMap(Strategy<Holder<Biome>> biomeStrategy) {
        IdMap<Holder<Biome>> globalMap = biomeStrategy.globalMap();
        synchronized (BIOME_KEY_CACHE) {
            Map<String, Holder<Biome>> cached = BIOME_KEY_CACHE.get(globalMap);
            if (cached != null) {
                return cached;
            }
        }
        Map<String, Holder<Biome>> built = new HashMap<>(Math.max(64, globalMap.size() * 2));
        for (Holder<Biome> holder : globalMap) {
            holder.unwrapKey().ifPresent(rk -> built.put(rk.identifier().toString(), holder));
        }
        synchronized (BIOME_KEY_CACHE) {
            BIOME_KEY_CACHE.put(globalMap, built);
        }
        return built;
    }

    private static Map<Heightmap.Types, long[]> decodeHeightmaps(
            LcaDecodedChunkMeta meta,
            ChunkStatus status
    ) {
        EnumMap<Heightmap.Types, long[]> out = new EnumMap<>(Heightmap.Types.class);
        EnumSet<Heightmap.Types> allowed = status.heightmapsAfter();
        int[] codes = meta.heightmapCodes();
        String[] customNames = meta.customHeightmapNames();
        long[][] longs = meta.heightmapLongs();
        for (int i = 0; i < codes.length && i < longs.length; i++) {
            long[] arr = longs[i];
            if (arr == null) {
                continue;
            }
            int code = codes[i];
            Heightmap.Types type = null;
            if (code >= 0 && code < STANDARD_HEIGHTMAP_TYPES.length) {
                type = STANDARD_HEIGHTMAP_TYPES[code];
            } else if (i < customNames.length && customNames[i] != null) {
                type = HEIGHTMAP_BY_KEY.get(customNames[i]);
            }
            if (type != null && allowed.contains(type)) {
                out.put(type, arr);
            }
        }
        return out;
    }

    private static ChunkAccess.PackedTicks decodePackedTicks(
            LcaDecodedChunkMeta meta,
            CompoundTag residualTag,
            ChunkPos chunkPos
    ) {
        List<SavedTick<Block>> blockTicks;
        if (meta.blockTicks() != null) {
            blockTicks = decodeColumnarBlockTicks(meta.blockTicks(), chunkPos);
        } else if (residualTag != null && residualTag.contains("block_ticks")) {
            blockTicks = SavedTick.filterTickListForChunk(
                    residualTag.read("block_ticks", BLOCK_TICKS_CODEC).orElse(List.of()),
                    chunkPos
            );
        } else {
            blockTicks = List.of();
        }

        List<SavedTick<Fluid>> fluidTicks;
        if (meta.fluidTicks() != null) {
            fluidTicks = decodeColumnarFluidTicks(meta.fluidTicks(), chunkPos);
        } else if (residualTag != null && residualTag.contains("fluid_ticks")) {
            fluidTicks = SavedTick.filterTickListForChunk(
                    residualTag.read("fluid_ticks", FLUID_TICKS_CODEC).orElse(List.of()),
                    chunkPos
            );
        } else {
            fluidTicks = List.of();
        }
        return new ChunkAccess.PackedTicks(blockTicks, fluidTicks);
    }

    private static List<SavedTick<Block>> decodeColumnarBlockTicks(
            LcaDecodedChunkMeta.ColumnarTicks col,
            ChunkPos chunkPos
    ) {
        int n = col.size();
        if (n <= 0) {
            return List.of();
        }
        String[] unique = col.uniqueIds();
        Block[] resolved = new Block[unique.length];
        for (int i = 0; i < unique.length; i++) {
            Identifier id = Identifier.tryParse(unique[i]);
            resolved[i] = id != null ? BuiltInRegistries.BLOCK.getOptional(id).orElse(null) : null;
        }
        int[] ords = col.idOrds();
        int[] xs = col.xs();
        int[] ys = col.ys();
        int[] zs = col.zs();
        int[] ts = col.ts();
        int[] ps = col.ps();
        List<SavedTick<Block>> list = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int ord = ords[i];
            Block block = (ord >= 0 && ord < resolved.length) ? resolved[ord] : null;
            if (block != null) {
                list.add(new SavedTick<>(block, new BlockPos(xs[i], ys[i], zs[i]), ts[i], TickPriority.byValue(ps[i])));
            }
        }
        return SavedTick.filterTickListForChunk(list, chunkPos);
    }

    private static List<SavedTick<Fluid>> decodeColumnarFluidTicks(
            LcaDecodedChunkMeta.ColumnarTicks col,
            ChunkPos chunkPos
    ) {
        int n = col.size();
        if (n <= 0) {
            return List.of();
        }
        String[] unique = col.uniqueIds();
        Fluid[] resolved = new Fluid[unique.length];
        for (int i = 0; i < unique.length; i++) {
            Identifier id = Identifier.tryParse(unique[i]);
            resolved[i] = id != null ? BuiltInRegistries.FLUID.getOptional(id).orElse(null) : null;
        }
        int[] ords = col.idOrds();
        int[] xs = col.xs();
        int[] ys = col.ys();
        int[] zs = col.zs();
        int[] ts = col.ts();
        int[] ps = col.ps();
        List<SavedTick<Fluid>> list = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            int ord = ords[i];
            Fluid fluid = (ord >= 0 && ord < resolved.length) ? resolved[ord] : null;
            if (fluid != null) {
                list.add(new SavedTick<>(fluid, new BlockPos(xs[i], ys[i], zs[i]), ts[i], TickPriority.byValue(ps[i])));
            }
        }
        return SavedTick.filterTickListForChunk(list, chunkPos);
    }

    private static ShortList[] decodePostProcessing(LcaDecodedChunkMeta meta, CompoundTag residualTag) {
        short[][] sparse = meta.sparsePostProcessing();
        if (sparse != null) {
            ShortList[] out = new ShortList[sparse.length];
            for (int i = 0; i < sparse.length; i++) {
                short[] row = sparse[i];
                if (row != null && row.length > 0) {
                    ShortList sl = new ShortArrayList(row.length);
                    for (short v : row) {
                        sl.add(v);
                    }
                    out[i] = sl;
                } else {
                    out[i] = new ShortArrayList(0);
                }
            }
            return out;
        }
        if (residualTag != null && residualTag.contains("PostProcessing")) {
            ListTag pp = residualTag.getListOrEmpty("PostProcessing");
            ShortList[] out = new ShortList[pp.size()];
            for (int i = 0; i < pp.size(); i++) {
                ListTag inner = pp.getList(i).orElse(null);
                if (inner != null && !inner.isEmpty()) {
                    ShortList sl = new ShortArrayList(inner.size());
                    for (int j = 0; j < inner.size(); j++) {
                        sl.add(inner.getShortOr(j, (short) 0));
                    }
                    out[i] = sl;
                } else {
                    out[i] = new ShortArrayList(0);
                }
            }
            return out;
        }
        int ppCount = meta.postProcessingCount();
        if (ppCount > 0) {
            ShortList[] out = new ShortList[ppCount];
            for (int i = 0; i < ppCount; i++) {
                out[i] = new ShortArrayList(0);
            }
            return out;
        }
        return new ShortList[0];
    }

    private static List<CompoundTag> decodeBlockEntities(LcaDecodedChunkMeta meta, CompoundTag residualTag)
            throws io.github.dailystruggle.anvil.CorruptRegionEntryException {
        if (meta.hasColumnarBlockEntities()) {
            return extractCompoundList(meta.decodeColumnarBlockEntities(MOJANG_NBT_BUILDER));
        }
        if (residualTag != null && residualTag.contains("block_entities")) {
            return extractCompoundList(residualTag.getList("block_entities").orElse(null));
        }
        return List.of();
    }

    private static CompoundTag decodeStructures(LcaDecodedChunkMeta meta, CompoundTag residualTag)
            throws io.github.dailystruggle.anvil.CorruptRegionEntryException {
        if (meta.hasDictStructures()) {
            return meta.decodeDictStructures(MOJANG_NBT_BUILDER);
        }
        if (residualTag != null && residualTag.contains("structures")) {
            return residualTag.getCompoundOrEmpty("structures");
        }
        return new CompoundTag();
    }

    private static List<CompoundTag> extractCompoundList(ListTag listTag) {
        if (listTag == null || listTag.isEmpty()) {
            return List.of();
        }
        List<CompoundTag> out = new ArrayList<>(listTag.size());
        for (int i = 0; i < listTag.size(); i++) {
            Tag tag = listTag.get(i);
            if (tag instanceof CompoundTag ct) {
                out.add(ct);
            }
        }
        return out;
    }

    private static ChunkStatus resolveChunkStatus(String statusName) {
        if ("minecraft:full".equals(statusName) || "full".equals(statusName)) {
            return ChunkStatus.FULL;
        }
        ChunkStatus resolved = ChunkStatus.byName(statusName);
        return resolved != null ? resolved : ChunkStatus.EMPTY;
    }

    private static Map<String, Heightmap.Types> buildHeightmapKeyMap() {
        Map<String, Heightmap.Types> map = new HashMap<>();
        for (Heightmap.Types t : Heightmap.Types.values()) {
            map.put(t.getSerializationKey(), t);
            map.put(t.name(), t);
        }
        return map;
    }

    /**
     * Resolves a canonical {@code .lca} block-state string (e.g. {@code minecraft:stone} or
     * {@code minecraft:oak_stairs[facing=north,half=bottom]}) to its Mojang runtime block-state ID.
     */
    public static int resolveCanonicalToRuntimeId(String canonical) {
        if (canonical == null || canonical.isEmpty() || "minecraft:air".equals(canonical)) {
            return 0;
        }
        Integer cached = CANONICAL_TO_RUNTIME_CACHE.get(canonical);
        if (cached != null) {
            return cached;
        }
        int bracket = canonical.indexOf('[');
        String blockName = (bracket < 0) ? canonical : canonical.substring(0, bracket);
        Identifier id = Identifier.tryParse(blockName);
        if (id == null) {
            return 0;
        }
        Optional<Block> blockOpt = BuiltInRegistries.BLOCK.getOptional(id);
        if (blockOpt.isEmpty()) {
            return 0;
        }
        Block block = blockOpt.get();
        BlockState state = block.defaultBlockState();
        if (bracket >= 0 && canonical.endsWith("]")) {
            String propsStr = canonical.substring(bracket + 1, canonical.length() - 1);
            StateDefinition<Block, BlockState> def = block.getStateDefinition();
            int start = 0;
            while (start < propsStr.length()) {
                int comma = propsStr.indexOf(',', start);
                String pair = (comma < 0) ? propsStr.substring(start) : propsStr.substring(start, comma);
                int eq = pair.indexOf('=');
                if (eq > 0) {
                    Property<?> prop = def.getProperty(pair.substring(0, eq));
                    if (prop != null) {
                        state = applyProperty(state, prop, pair.substring(eq + 1));
                    }
                }
                if (comma < 0) {
                    break;
                }
                start = comma + 1;
            }
        }
        int runtimeId = Block.getId(state);
        CANONICAL_TO_RUNTIME_CACHE.put(canonical, runtimeId);
        return runtimeId;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T extends Comparable<T>> BlockState applyProperty(
            BlockState state,
            Property<T> property,
            String valueStr
    ) {
        Optional<T> parsed = property.getValue(valueStr);
        return parsed.map(v -> state.setValue(property, v)).orElse(state);
    }

    /**
     * Formats a Mojang runtime block-state ID into its canonical sorted {@code .lca} string.
     */
    public static String formatRuntimeIdToCanonical(int stateId) {
        if (stateId <= 0) {
            return "minecraft:air";
        }
        String cached = RUNTIME_TO_CANONICAL_CACHE.get(stateId);
        if (cached != null) {
            return cached;
        }
        BlockState state = Block.stateById(stateId);
        Identifier key = BuiltInRegistries.BLOCK.getKey(state.getBlock());
        String base = key != null ? key.toString() : "minecraft:air";
        java.util.Collection<Property<?>> props = state.getProperties();
        String result;
        if (props.isEmpty()) {
            result = base;
        } else {
            List<Property<?>> sorted = new ArrayList<>(props);
            sorted.sort((a, b) -> a.getName().compareTo(b.getName()));
            StringBuilder sb = new StringBuilder(base.length() + sorted.size() * 12);
            sb.append(base).append('[');
            for (int i = 0; i < sorted.size(); i++) {
                if (i > 0) {
                    sb.append(',');
                }
                Property<?> prop = sorted.get(i);
                sb.append(prop.getName())
                        .append('=')
                        .append(formatPropertyValue(prop, state.getValue(prop)));
            }
            sb.append(']');
            result = sb.toString();
        }
        RUNTIME_TO_CANONICAL_CACHE.put(stateId, result);
        return result;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static String formatPropertyValue(Property property, Comparable value) {
        return property.getName(value);
    }
}
