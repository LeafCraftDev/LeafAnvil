package net.leaf.anvil.fabric;

import com.mojang.serialization.Codec;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.github.dailystruggle.anvil.LcaRegionReader;
import io.github.dailystruggle.anvil.LcaSectionBacking;
import io.github.dailystruggle.anvil.Nbt;
import net.leaf.anvil.common.LcaInMemoryChunkCoordinator;
import net.leaf.anvil.common.LcaInMemoryChunkCoordinator.DirectLoadTelemetrySnapshot;
import net.leaf.anvil.common.LcaInMemoryChunkCoordinator.DirectOffHeapLoadCarrier;
import net.leaf.anvil.common.LcaSectionBridge;
import net.leaf.anvil.common.net.LcaWireStreamProtocol.ClientChunkSlabCache;
import net.minecraft.SharedConstants;
import net.minecraft.core.Holder;
import net.minecraft.core.IdMap;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.level.LevelHeightAccessor;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.PalettedContainerFactory;
import net.minecraft.world.level.chunk.PalettedContainerRO;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.chunk.storage.SerializableChunkData;
import net.minecraft.world.level.levelgen.Heightmap;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.DataInputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end real Minecraft 26.1.2 parity and zero-copy proof for the Fabric off-heap Mode A
 * direct-load pipeline (`anvil-api-ADR-007`).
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
@DisplayName("Fabric Direct Off-Heap Mode A Load Parity & Zero-Copy Proof")
public class FabricDirectOffHeapLoadTest {

    private static final int OVERWORLD_MIN_SECTION = -4;
    private static final int OVERWORLD_SECTIONS = 24;
    private static int currentDataVersion;
    private static PalettedContainerFactory testContainerFactory;
    private static LevelHeightAccessor overworldHeight;

    @BeforeAll
    static void bootstrapMinecraft() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        currentDataVersion = SharedConstants.getCurrentVersion().dataVersion().version();
        overworldHeight = LevelHeightAccessor.create(-64, 384);
        testContainerFactory = buildTestContainerFactory();
    }

    @Test
    @DisplayName("Direct off-heap bind & parseDirect matches vanilla SerializableChunkData.parse bit-for-bit with zero heap staging copy")
    void directOffHeapParseMatchesVanillaBitForBit(@TempDir Path tempDir) throws Exception {
        Path regionDir = tempDir.resolve("region");
        LcaInMemoryChunkCoordinator coord = new LcaInMemoryChunkCoordinator(new ClientChunkSlabCache(64), false);
        try (LcaRegionFileStorage writer = openModeAStorage(regionDir, currentDataVersion)) {
            LinkedHashMap<String, Object> richChunk = buildRichOverworldChunk(3, 5, currentDataVersion, false);
            writer.writeChunkCompound(3, 5, richChunk);
            writer.flush();
        }

        long stagingBefore = LcaRegionReader.DirectOffHeapChunkView.totalHeapChunkStagingCopies();
        try (LcaRegionFileStorage reader = openModeAStorage(regionDir, currentDataVersion)) {
            // 1. Direct off-heap view -> worker bind -> direct parse
            LcaRegionReader.DirectOffHeapChunkView view = reader.readDirectOffHeapChunkView(
                    3, 5, DirectLcaChunkActivator.CANONICAL_TO_RUNTIME_LOOKUP);
            assertNotNull(view, "Mode A chunk must yield a DirectOffHeapChunkView");

            DirectOffHeapLoadCarrier carrier = new DirectOffHeapLoadCarrier(
                    view, reader, "minecraft:overworld", 3, 5);
            CompoundTag carrierTag = new CompoundTag();
            assertTrue(
                    DirectLcaChunkActivator.bindCarrierOnWorker(carrierTag, carrier, currentDataVersion, coord),
                    "bindCarrierOnWorker must succeed for current-version Mode A chunk"
            );
            assertEquals(currentDataVersion, carrierTag.getIntOr("DataVersion", 0));
            assertEquals("minecraft:full", carrierTag.getStringOr("Status", ""));

            DirectLcaChunkActivator.DirectParseResult directResult = DirectLcaChunkActivator.parseDirect(
                    overworldHeight, testContainerFactory, carrier, coord);
            assertNotNull(directResult, "parseDirect must succeed");
            SerializableChunkData directData = directResult.data();
            LcaSectionBacking[] backings = directResult.backings();
            assertEquals(OVERWORLD_SECTIONS, backings.length);

            // Verify zero heap chunk staging copies occurred during bind + activate
            assertEquals(
                    stagingBefore,
                    LcaRegionReader.DirectOffHeapChunkView.totalHeapChunkStagingCopies(),
                    "Direct off-heap bind & activate must perform zero full-chunk heap staging copies"
            );

            // 2. Vanilla reference parse from standard NBT stream
            CompoundTag vanillaTag;
            try (DataInputStream in = reader.getChunkDataInputStream(3, 5)) {
                assertNotNull(in);
                vanillaTag = NbtIo.read(in, NbtAccounter.unlimitedHeap());
            }
            SerializableChunkData vanillaData = SerializableChunkData.parse(
                    overworldHeight, testContainerFactory, vanillaTag);
            assertNotNull(vanillaData);

            // 3. Verify metadata, heightmaps, ticks, structures, block entities, sections, counts, light, biomes
            assertEquals(vanillaData.chunkPos(), directData.chunkPos());
            assertEquals(vanillaData.minSectionY(), directData.minSectionY());
            assertEquals(vanillaData.lastUpdateTime(), directData.lastUpdateTime());
            assertEquals(vanillaData.inhabitedTime(), directData.inhabitedTime());
            assertEquals(vanillaData.chunkStatus(), directData.chunkStatus());
            assertEquals(vanillaData.lightCorrect(), directData.lightCorrect());
            assertEquals(vanillaData.heightmaps().keySet(), directData.heightmaps().keySet());
            for (Heightmap.Types type : vanillaData.heightmaps().keySet()) {
                assertArrayEquals(
                        vanillaData.heightmaps().get(type),
                        directData.heightmaps().get(type),
                        "Heightmap mismatch for " + type
                );
            }
            assertEquals(vanillaData.packedTicks().blocks(), directData.packedTicks().blocks());
            assertEquals(vanillaData.packedTicks().fluids(), directData.packedTicks().fluids());
            assertEquals(vanillaData.structureData(), directData.structureData());
            assertEquals(vanillaData.blockEntities(), directData.blockEntities());
            assertEquals(vanillaData.sectionData().size(), directData.sectionData().size());

            int offHeapSectionCount = 0;
            for (int i = 0; i < vanillaData.sectionData().size(); i++) {
                SerializableChunkData.SectionData vsd = vanillaData.sectionData().get(i);
                SerializableChunkData.SectionData dsd = directData.sectionData().get(i);
                assertEquals(vsd.y(), dsd.y());
                assertLightLayerEqual(vsd.skyLight(), dsd.skyLight(), "skyLight section " + vsd.y());
                assertLightLayerEqual(vsd.blockLight(), dsd.blockLight(), "blockLight section " + vsd.y());

                LevelChunkSection vSec = vsd.chunkSection();
                LevelChunkSection dSec = dsd.chunkSection();
                if (vSec == null) {
                    assertNull(dSec);
                    continue;
                }
                assertNotNull(dSec);
                int secIdx = vsd.y() - OVERWORLD_MIN_SECTION;
                LcaSectionBacking backing = backings[secIdx];
                if (backing.isOffHeapModeABacked()) {
                    offHeapSectionCount++;
                }
                // Verify zero-bit shell holds 0 raw long[] bytes (no SimpleBitStorage allocation)
                assertEquals(
                        0,
                        LcaSectionBridge.inspectPalettedContainerRawLongArrayBytes(dSec.getStates()),
                        "Direct-loaded section " + vsd.y() + " must use 0-bit shell with zero SimpleBitStorage bytes"
                );
                // Verify O(paletteSize) fluid/block/ticking counts match vanilla recalcBlockCounts()
                assertEquals(vSec.hasOnlyAir(), backing.hasOnlyAir(), "hasOnlyAir mismatch at y=" + vsd.y());
                assertEquals(
                        countFluids(vSec),
                        DirectLcaChunkActivator.computeColdFluidCount(backing),
                        "O(paletteSize) fluidCount mismatch at y=" + vsd.y()
                );
                // Verify every single one of 4,096 voxels in LcaSectionBacking matches vanilla LevelChunkSection
                for (int y = 0; y < 16; y++) {
                    for (int z = 0; z < 16; z++) {
                        for (int x = 0; x < 16; x++) {
                            BlockState expected = vSec.getBlockState(x, y, z);
                            BlockState actual = Block.stateById(backing.getStateId(x, y, z));
                            assertEquals(expected, actual,
                                    "Voxel mismatch at secY=" + vsd.y() + " (" + x + "," + y + "," + z + ")");
                        }
                    }
                }
                // Verify all 64 biome cells match vanilla
                for (int by = 0; by < 4; by++) {
                    for (int bz = 0; bz < 4; bz++) {
                        for (int bx = 0; bx < 4; bx++) {
                            assertEquals(
                                    vSec.getNoiseBiome(bx, by, bz).unwrapKey(),
                                    dSec.getNoiseBiome(bx, by, bz).unwrapKey(),
                                    "Biome mismatch at secY=" + vsd.y() + " (" + bx + "," + by + "," + bz + ")"
                            );
                        }
                    }
                }
            }
            assertTrue(offHeapSectionCount > 0, "At least one non-uniform section must stay off-heap Mode A backed");

            DirectLoadTelemetrySnapshot snap = coord.directLoadTelemetrySnapshot();
            assertEquals(1L, snap.directOffHeapActivations());
            assertTrue(snap.fastNbtBypassed() >= 1L, "Clean chunk with no residual NBT must bypass NbtIo.read");
            assertEquals(0L, snap.directLoadFallbacks());
        } finally {
            coord.shutdownCompactionPool();
        }
    }

    @Test
    @DisplayName("Legacy DataVersion and Mode B chunks fail closed to standard NBT fallback cleanly")
    void legacyDataVersionDeclinesDirectBindAndReadsStandardFallback(@TempDir Path tempDir) throws Exception {
        Path regionDir = tempDir.resolve("region");
        int oldDataVersion = Math.max(1, currentDataVersion - 100);
        LcaInMemoryChunkCoordinator coord = new LcaInMemoryChunkCoordinator(new ClientChunkSlabCache(32), false);
        try (LcaRegionFileStorage writer = openModeAStorage(regionDir, oldDataVersion)) {
            writer.writeChunkCompound(0, 0, buildRichOverworldChunk(0, 0, oldDataVersion, true));
            writer.flush();
        }

        try (LcaRegionFileStorage reader = openModeAStorage(regionDir, currentDataVersion)) {
            LcaRegionReader.DirectOffHeapChunkView view = reader.readDirectOffHeapChunkView(
                    0, 0, DirectLcaChunkActivator.CANONICAL_TO_RUNTIME_LOOKUP);
            assertNotNull(view);
            DirectOffHeapLoadCarrier carrier = new DirectOffHeapLoadCarrier(
                    view, reader, "minecraft:overworld", 0, 0);
            CompoundTag carrierTag = new CompoundTag();
            assertFalse(
                    DirectLcaChunkActivator.bindCarrierOnWorker(carrierTag, carrier, currentDataVersion, coord),
                    "Older DataVersion chunk must decline direct bind so DataFixer upgradeChunkTag runs"
            );
            CompoundTag fallbackTag = DirectLcaChunkActivator.readStandardFallbackTag(carrier);
            assertNotNull(fallbackTag, "Standard fallback NBT tag must decode cleanly");
            assertEquals(oldDataVersion, fallbackTag.getIntOr("DataVersion", 0));
            assertEquals("minecraft:full", fallbackTag.getStringOr("Status", ""));
        } finally {
            coord.shutdownCompactionPool();
        }
    }

    @Test
    @DisplayName("Canonical block-state round-trip preserves block properties and telemetry JSON exports direct-load counters")
    void canonicalStateRoundTripAndTelemetrySnapshot() {
        BlockState[] samples = new BlockState[]{
                Blocks.AIR.defaultBlockState(),
                Blocks.STONE.defaultBlockState(),
                Blocks.WATER.defaultBlockState(),
                Blocks.GRASS_BLOCK.defaultBlockState(),
                Blocks.OAK_STAIRS.defaultBlockState(),
                Blocks.REDSTONE_ORE.defaultBlockState()
        };
        for (BlockState state : samples) {
            int id = Block.getId(state);
            String canonical = DirectLcaChunkActivator.formatRuntimeIdToCanonical(id);
            int roundTripped = DirectLcaChunkActivator.resolveCanonicalToRuntimeId(canonical);
            assertEquals(id, roundTripped, "Canonical round-trip failed for " + canonical);
        }

        FabricLeafAnvilMod.DevTelemetrySnapshot snap = new FabricLeafAnvilMod.DevTelemetrySnapshot(
                10, 240, 120, 120, 10000, 2000, 80.0, 2, 5000, 1500, 70.0, 20,
                10, 9, 8, 1, 216, 1, 1_500_000L, 2_500_000L
        );
        String json = snap.toJson();
        assertTrue(json.contains("\"directOffHeapReads\": 10"));
        assertTrue(json.contains("\"directOffHeapActivations\": 9"));
        assertTrue(json.contains("\"fastNbtBypassed\": 8"));
        assertTrue(json.contains("\"recalcBlockCountsSkipped\": 216"));
        assertTrue(snap.toLogSummary().contains("DirectLoad: reads=10 activations=9"));
    }

    private static int countFluids(LevelChunkSection sec) {
        int fluids = 0;
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    BlockState s = sec.getBlockState(x, y, z);
                    if (!s.isAir() && !s.getFluidState().isEmpty()) {
                        fluids++;
                    }
                }
            }
        }
        return fluids;
    }

    private static void assertLightLayerEqual(DataLayer expected, DataLayer actual, String label) {
        if (expected == null) {
            assertNull(actual, label + " expected null");
            return;
        }
        assertNotNull(actual, label + " expected non-null");
        for (int y = 0; y < 16; y++) {
            for (int z = 0; z < 16; z++) {
                for (int x = 0; x < 16; x++) {
                    assertEquals(expected.get(x, y, z), actual.get(x, y, z),
                            label + " nibble mismatch at (" + x + "," + y + "," + z + ")");
                }
            }
        }
    }

    private static LinkedHashMap<String, Object> buildRichOverworldChunk(
            int chunkX,
            int chunkZ,
            int dataVersion,
            boolean withExtraResidual
    ) {
        LinkedHashMap<String, Object> root = new LinkedHashMap<>();
        root.put("DataVersion", dataVersion);
        root.put("xPos", chunkX);
        root.put("yPos", OVERWORLD_MIN_SECTION);
        root.put("zPos", chunkZ);
        root.put("Status", "minecraft:full");
        root.put("LastUpdate", 123456L);
        root.put("InhabitedTime", 7890L);
        root.put("isLightOn", (byte) 1);

        // Heightmaps
        LinkedHashMap<String, Object> hms = new LinkedHashMap<>();
        long[] hmData = new long[37];
        for (int i = 0; i < hmData.length; i++) {
            hmData[i] = 0x1020304050607080L ^ (i * 0x9E3779B97F4A7C15L);
        }
        hms.put("MOTION_BLOCKING", hmData.clone());
        hms.put("WORLD_SURFACE", hmData.clone());
        root.put("Heightmaps", hms);

        // Block & fluid ticks
        LinkedHashMap<String, Object> bTick = new LinkedHashMap<>();
        bTick.put("i", "minecraft:water");
        bTick.put("x", (chunkX << 4) + 3);
        bTick.put("y", 64);
        bTick.put("z", (chunkZ << 4) + 7);
        bTick.put("t", 12);
        bTick.put("p", 0);
        root.put("block_ticks", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(bTick)));

        LinkedHashMap<String, Object> fTick = new LinkedHashMap<>();
        fTick.put("i", "minecraft:water");
        fTick.put("x", (chunkX << 4) + 4);
        fTick.put("y", 63);
        fTick.put("z", (chunkZ << 4) + 8);
        fTick.put("t", 5);
        fTick.put("p", -1);
        root.put("fluid_ticks", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(fTick)));

        // Block entities & structures
        LinkedHashMap<String, Object> be = new LinkedHashMap<>();
        be.put("id", "minecraft:chest");
        be.put("x", (chunkX << 4) + 2);
        be.put("y", 65);
        be.put("z", (chunkZ << 4) + 2);
        be.put("keepPacked", (byte) 0);
        root.put("block_entities", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(be)));

        LinkedHashMap<String, Object> structures = new LinkedHashMap<>();
        structures.put("starts", new LinkedHashMap<String, Object>());
        LinkedHashMap<String, Object> refs = new LinkedHashMap<>();
        refs.put("minecraft:mineshaft", new long[]{((long) chunkZ << 32) | (chunkX & 0xFFFFFFFFL)});
        structures.put("References", refs);
        root.put("structures", structures);

        if (withExtraResidual) {
            root.put("custom_residual_flag", (byte) 42);
        }

        // Sections: uniform stone, mixed stone+water+grass+oak_stairs+air, uniform air
        List<Object> secs = new ArrayList<>(OVERWORLD_SECTIONS);
        for (int s = 0; s < OVERWORLD_SECTIONS; s++) {
            int secY = OVERWORLD_MIN_SECTION + s;
            LinkedHashMap<String, Object> sec = new LinkedHashMap<>();
            sec.put("Y", (byte) secY);

            LinkedHashMap<String, Object> bs = new LinkedHashMap<>();
            if (s == 0) {
                bs.put("palette", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(paletteEntry("minecraft:bedrock"))));
            } else if (s == 5) {
                List<Object> pal = List.of(
                        paletteEntry("minecraft:stone"),
                        paletteEntry("minecraft:water"),
                        paletteEntry("minecraft:grass_block"),
                        paletteEntry("minecraft:air")
                );
                bs.put("palette", new Nbt.NbtList(Nbt.TAG_COMPOUND, pal));
                long[] packed = new long[256];
                for (int idx = 0; idx < 4096; idx++) {
                    int y = (idx >>> 8) & 15;
                    int pIdx = (y < 6) ? 0 : (y < 9 ? 1 : (y == 9 ? 2 : 3));
                    int word = idx >>> 4;
                    int bit = (idx & 15) << 2;
                    packed[word] |= ((long) pIdx) << bit;
                }
                bs.put("data", packed);
            } else {
                bs.put("palette", new Nbt.NbtList(Nbt.TAG_COMPOUND, List.of(paletteEntry("minecraft:air"))));
            }
            sec.put("block_states", bs);

            LinkedHashMap<String, Object> biomes = new LinkedHashMap<>();
            if (s == 5) {
                biomes.put("palette", new Nbt.NbtList(Nbt.TAG_STRING, List.of("minecraft:plains", "minecraft:desert")));
                long[] bData = new long[1];
                bData[0] = 0xAAAAAAAAAAAAAAAAL;
                biomes.put("data", bData);
            } else {
                biomes.put("palette", new Nbt.NbtList(Nbt.TAG_STRING, List.of("minecraft:plains")));
            }
            sec.put("biomes", biomes);

            if (s >= 10) {
                byte[] fullSky = new byte[2048];
                Arrays.fill(fullSky, (byte) 0xFF);
                sec.put("SkyLight", fullSky);
            } else if (s == 5) {
                byte[] gradSky = new byte[2048];
                for (int i = 0; i < gradSky.length; i++) {
                    gradSky[i] = (byte) ((i & 0xF) | (((i + 3) & 0xF) << 4));
                }
                sec.put("SkyLight", gradSky);
                byte[] blk = new byte[2048];
                blk[0] = (byte) 0x7E;
                sec.put("BlockLight", blk);
            }
            secs.add(sec);
        }
        root.put("sections", new Nbt.NbtList(Nbt.TAG_COMPOUND, secs));
        return root;
    }

    private static LinkedHashMap<String, Object> paletteEntry(String name) {
        LinkedHashMap<String, Object> p = new LinkedHashMap<>();
        p.put("Name", name);
        return p;
    }

    private static PalettedContainerFactory buildTestContainerFactory() {
        Holder<Biome> plains = Holder.Reference.createStandAlone(
                null, ResourceKey.create(Registries.BIOME, Identifier.parse("minecraft:plains")));
        Holder<Biome> desert = Holder.Reference.createStandAlone(
                null, ResourceKey.create(Registries.BIOME, Identifier.parse("minecraft:desert")));
        List<Holder<Biome>> biomeList = List.of(plains, desert);
        IdMap<Holder<Biome>> biomeIdMap = new IdMap<>() {
            @Override
            public int getId(Holder<Biome> value) {
                return biomeList.indexOf(value);
            }

            @Override
            public Holder<Biome> byId(int id) {
                return (id >= 0 && id < biomeList.size()) ? biomeList.get(id) : null;
            }

            @Override
            public int size() {
                return biomeList.size();
            }

            @Override
            public Iterator<Holder<Biome>> iterator() {
                return biomeList.iterator();
            }
        };
        Map<String, Holder<Biome>> byName = Map.of(
                "minecraft:plains", plains,
                "minecraft:desert", desert
        );
        Codec<Holder<Biome>> biomeHolderCodec = Codec.STRING.xmap(
                s -> byName.getOrDefault(s, plains),
                h -> h.unwrapKey().map(k -> k.identifier().toString()).orElse("minecraft:plains")
        );
        Strategy<BlockState> blockStrategy = Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY);
        Strategy<Holder<Biome>> biomeStrategy = Strategy.createForBiomes(biomeIdMap);
        Codec<PalettedContainer<BlockState>> blockCodec = PalettedContainer.codecRW(
                BlockState.CODEC, blockStrategy, Blocks.AIR.defaultBlockState());
        Codec<PalettedContainerRO<Holder<Biome>>> biomeCodec = PalettedContainer.codecRO(
                biomeHolderCodec, biomeStrategy, plains);
        return new PalettedContainerFactory(
                blockStrategy,
                Blocks.AIR.defaultBlockState(),
                blockCodec,
                biomeStrategy,
                plains,
                biomeCodec
        );
    }

    private static LcaRegionFileStorage openModeAStorage(Path regionDir, int dataVersion) {
        return new LcaRegionFileStorage(
                regionDir,
                LcaRegionReader.STORAGE_KIND_REGION_VOXEL,
                OVERWORLD_MIN_SECTION,
                OVERWORLD_SECTIONS,
                dataVersion,
                0,
                false,
                false,
                LcaRegionFileStorage.DEFAULT_MAX_OPEN_REGIONS,
                LcaRegionFileStorage.DEFAULT_COMPACT_FRAGMENTATION_THRESHOLD
        );
    }
}
