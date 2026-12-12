package net.leaf.anvil.paper;

import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.github.dailystruggle.anvil.LcaRegionReader;
import io.github.dailystruggle.anvil.LcaSectionBacking;
import io.github.dailystruggle.anvil.Nbt;
import net.leaf.anvil.agent.LeafAnvilAgentBootstrap;
import net.leaf.anvil.common.LcaInMemoryChunkCoordinator;
import net.leaf.anvil.common.net.LcaWireStreamProtocol;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.invoke.MethodHandle;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Verifies Paper/Folia `-javaagent` direct off-heap Mode A hydration via
 * {@link LeafAnvilAgentBootstrap#tryDirectHydrate3(Object, Object, Object)},
 * {@link PaperDirectLcaHydrator}, and {@link PaperLeafAnvilPlugin.DevTelemetrySnapshot}
 * (`anvil-api-ADR-007`, `leafanvil-ADR-005`).
 *
 * @governedBy anvil-api-ADR-007
 * @governedBy leafanvil-ADR-005
 * @governedBy leafanvil-ADR-006
 * @governedBy ADR-115
 * @trace REQ-RTP-S-002
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
class PaperDirectLcaHydratorTest {

    private static final String[] BLOCKS = new String[] {
            "minecraft:air",
            "minecraft:stone",
            "minecraft:dirt"
    };
    private static final String[] BIOMES = new String[] {
            "minecraft:plains"
    };

    private static final class FakeWorldRef {
        private final String name;

        FakeWorldRef(String name) {
            this.name = name;
        }

        public String getName() {
            return name;
        }
    }

    private static final class FakeServerLevelHeightAccessor {
        private final FakeWorldRef world;

        FakeServerLevelHeightAccessor(String worldName) {
            this.world = new FakeWorldRef(worldName);
        }

        public FakeWorldRef getWorld() {
            return world;
        }
    }

    private record FakeHydratedChunk(int chunkX, int chunkZ, LcaSectionBacking[] backings, Map<String, Object> residual) {}

    @AfterEach
    void cleanupHooks() {
        LeafAnvilAgentBootstrap.clearHooks();
        PaperDirectLcaHydrator.setCustomTargetAdapter(null);
    }

    private static long[] pack4BitLongs(int[] ordinals4096) {
        long[] longs = new long[256];
        for (int i = 0; i < 4096; i++) {
            int wordIdx = i >>> 4;
            int shift = (i & 15) << 2;
            longs[wordIdx] |= ((long) (ordinals4096[i] & 0xF)) << shift;
        }
        return longs;
    }

    private static void writeSampleModeAChunk(
            Path dir,
            int cx,
            int cz,
            int dataVersion,
            int[] section0Ords,
            byte[] residualNbtOrNull
    ) throws Exception {
        int sectionCount = 24;
        String[][] blockPal = new String[sectionCount][];
        int[][] preBlockIds = new int[sectionCount][];
        int[][] preBiomeIds = new int[sectionCount][];
        long[][] blockData = new long[sectionCount][];
        long[][] biomeData = new long[sectionCount][];
        byte[][] skyLight = new byte[sectionCount][];
        byte[][] blkLight = new byte[sectionCount][];

        preBlockIds[0] = new int[] {0, 1, 2};
        blockPal[0] = BLOCKS;
        blockData[0] = pack4BitLongs(section0Ords);
        preBiomeIds[0] = new int[] {0};
        for (int s = 1; s < sectionCount; s++) {
            preBlockIds[s] = new int[] {0};
            preBiomeIds[s] = new int[] {0};
        }

        try (LcaRegionFileStorage writer = new LcaRegionFileStorage(dir, false)) {
            writer.configureBufferedIo(true, 64, 4 * 1024 * 1024, true, 1);
            writer.bindPrioritizedDictionary(BLOCKS, BIOMES);
            writer.writeFreshChunkDirectOffHeapModeA(
                    cx, cz, dataVersion, 120L, 45L, "minecraft:full",
                    blockPal, null, null, null, null, preBlockIds, null, null,
                    blockData, null, preBiomeIds, biomeData, skyLight, blkLight, residualNbtOrNull, null
            );
            writer.flush();
        }
    }

    private static void writeNbtChunkWithResidual(
            Path dir,
            int cx,
            int cz,
            int dataVersion,
            int[] section0Ords,
            String customMarkerValue
    ) throws Exception {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("DataVersion", dataVersion);
        root.put("xPos", cx);
        root.put("yPos", -4);
        root.put("zPos", cz);
        root.put("Status", "minecraft:full");
        root.put("LastUpdate", 120L);
        root.put("InhabitedTime", 45L);
        root.put("CustomMarker", customMarkerValue);

        java.util.List<Object> sections = new java.util.ArrayList<>();
        Map<String, Object> sec0 = new LinkedHashMap<>();
        sec0.put("Y", (byte) -4);
        Map<String, Object> blockStates = new LinkedHashMap<>();
        java.util.List<Object> palette = new java.util.ArrayList<>();
        for (String b : BLOCKS) {
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("Name", b);
            palette.add(entry);
        }
        blockStates.put("palette", new Nbt.NbtList(Nbt.TAG_COMPOUND, palette));
        blockStates.put("data", pack4BitLongs(section0Ords));
        sec0.put("block_states", blockStates);
        Map<String, Object> biomes = new LinkedHashMap<>();
        biomes.put("palette", new Nbt.NbtList(Nbt.TAG_STRING, java.util.List.of("minecraft:plains")));
        sec0.put("biomes", biomes);
        sections.add(sec0);
        root.put("sections", new Nbt.NbtList(Nbt.TAG_COMPOUND, sections));

        byte[] rawNbt = Nbt.writeNamedRoot("", root);
        try (LcaRegionFileStorage writer = new LcaRegionFileStorage(dir, false)) {
            writer.configureBufferedIo(true, 64, 4 * 1024 * 1024, true, 1);
            try (java.io.DataOutputStream out = writer.getChunkDataOutputStream(cx, cz)) {
                out.write(rawNbt);
            }
            writer.flush();
        }
    }

    @Test
    @DisplayName("Paper -javaagent tryDirectHydrate3 hydrates Mode A off-heap slices with zero staging copies and surfaces telemetry")
    void agentBootstrapHydrateHookEndToEndAndTelemetry(@TempDir Path tempDir) throws Exception {
        Map<String, Integer> runtime = new HashMap<>();
        runtime.put("minecraft:air", 0);
        runtime.put("minecraft:stone", 1);
        runtime.put("minecraft:dirt", 2);
        Function<String, Integer> lookup = name -> runtime.getOrDefault(name, 0);

        int[] expectedOrds = new int[4096];
        for (int i = 0; i < 4096; i++) {
            expectedOrds[i] = (i % 29 == 0) ? 1 : ((i % 53 == 0) ? 2 : 0);
        }
        writeSampleModeAChunk(tempDir, 3, -2, 4790, expectedOrds, null);
        writeNbtChunkWithResidual(tempDir, 4, -2, 4790, expectedOrds, "leafanvil-paper-test");

        LcaInMemoryChunkCoordinator coord = new LcaInMemoryChunkCoordinator(
                new LcaWireStreamProtocol.ClientChunkSlabCache(16), false
        );
        coord.resetDirectLoadTelemetryForTests();

        PaperDirectLcaHydrator.setCustomTargetAdapter(
                (heightAccessor, containerFactory, tag, view, meta, backings, residual) -> {
                    Map<?, ?> tagMap = (Map<?, ?>) tag;
                    int cx = ((Number) tagMap.get("xPos")).intValue();
                    int cz = ((Number) tagMap.get("zPos")).intValue();
                    return new FakeHydratedChunk(cx, cz, backings, residual);
                }
        );
        MethodHandle hydrateMh = PaperDirectLcaHydrator.createBootstrapHydrateHandle(() -> coord);
        LeafAnvilAgentBootstrap.registerChunkCodecHooks(null, hydrateMh, null);

        long stagingBefore = LcaRegionReader.DirectOffHeapChunkView.totalHeapChunkStagingCopies();

        try (LcaRegionFileStorage reader = new LcaRegionFileStorage(tempDir, false)) {
            reader.configureBufferedIo(true, 64, 4 * 1024 * 1024, true, 1);
            PaperDirectLcaHydrator.bindWorldStorage(
                    coord, "world", "minecraft:overworld", reader, lookup, id -> BLOCKS[Math.min(id, 2)]);

            FakeServerLevelHeightAccessor level = new FakeServerLevelHeightAccessor("world");
            Map<String, Object> cleanTag = Map.of("xPos", 3, "zPos", -2, "DataVersion", 4790);
            Object res1 = LeafAnvilAgentBootstrap.tryDirectHydrate3(level, new Object(), cleanTag);
            assertNotNull(res1);
            assertTrue(res1 instanceof FakeHydratedChunk);
            FakeHydratedChunk chunk1 = (FakeHydratedChunk) res1;
            assertEquals(3, chunk1.chunkX());
            assertEquals(-2, chunk1.chunkZ());
            assertEquals(24, chunk1.backings().length);
            assertTrue(chunk1.backings()[0].isOffHeapModeABacked());
            assertNull(chunk1.residual());
            for (int pos = 0; pos < 4096; pos++) {
                int x = pos & 15;
                int z = (pos >>> 4) & 15;
                int y = (pos >>> 8) & 15;
                assertEquals(expectedOrds[pos], chunk1.backings()[0].getStateId(x, y, z));
            }

            Map<String, Object> residualTag = Map.of("xPos", 4, "zPos", -2, "DataVersion", 4790);
            Object res2 = LeafAnvilAgentBootstrap.tryDirectHydrate3(level, new Object(), residualTag);
            assertNotNull(res2);
            FakeHydratedChunk chunk2 = (FakeHydratedChunk) res2;
            assertNotNull(chunk2.residual());
            assertEquals("leafanvil-paper-test", chunk2.residual().get("CustomMarker"));

            assertEquals(
                    stagingBefore,
                    LcaRegionReader.DirectOffHeapChunkView.totalHeapChunkStagingCopies(),
                    "Zero heap chunk staging copies must occur during Paper direct off-heap hydration"
            );

            PaperLeafAnvilPlugin.DevTelemetrySnapshot snap = PaperLeafAnvilPlugin.snapshotTelemetry(coord);
            assertEquals(2L, snap.directOffHeapReads());
            assertEquals(2L, snap.directOffHeapActivations());
            assertEquals(1L, snap.fastNbtBypassed());
            assertEquals(1L, snap.fastNbtParsed());
            assertEquals(48L, snap.recalcBlockCountsSkipped());
            assertEquals(0L, snap.directLoadFallbacks());
            assertTrue(snap.toJson().contains("\"directOffHeapActivations\": 2"));
            assertTrue(snap.toLogSummary().contains("DirectLoad: reads=2 activations=2"));
        }
    }

    @Test
    @DisplayName("Paper -javaagent hydrate fails closed on legacy DataVersion, missing adapter, unbound world, and adapter faults")
    void agentBootstrapHydrateFailClosedPaths(@TempDir Path tempDir) throws Exception {
        Map<String, Integer> runtime = new HashMap<>();
        runtime.put("minecraft:air", 0);
        runtime.put("minecraft:stone", 1);
        runtime.put("minecraft:dirt", 2);
        Function<String, Integer> lookup = name -> runtime.getOrDefault(name, 0);

        int[] ords = new int[4096];
        ords[0] = 1;
        writeSampleModeAChunk(tempDir, 7, 8, 3953, ords, null);

        LcaInMemoryChunkCoordinator coord = new LcaInMemoryChunkCoordinator(
                new LcaWireStreamProtocol.ClientChunkSlabCache(16), false
        );
        coord.resetDirectLoadTelemetryForTests();
        MethodHandle hydrateMh = PaperDirectLcaHydrator.createBootstrapHydrateHandle(() -> coord);
        LeafAnvilAgentBootstrap.registerChunkCodecHooks(null, hydrateMh, null);

        try (LcaRegionFileStorage reader = new LcaRegionFileStorage(tempDir, false)) {
            reader.configureBufferedIo(true, 64, 4 * 1024 * 1024, true, 1);
            PaperDirectLcaHydrator.bindWorldStorage(
                    coord, "world", "minecraft:overworld", reader, lookup, id -> BLOCKS[Math.min(id, 2)]);

            FakeServerLevelHeightAccessor level = new FakeServerLevelHeightAccessor("world");
            FakeServerLevelHeightAccessor unboundLevel = new FakeServerLevelHeightAccessor("other_world");

            // 1. Unbound world returns null silently (no fallback error)
            assertNull(LeafAnvilAgentBootstrap.tryDirectHydrate3(
                    unboundLevel, new Object(), Map.of("xPos", 7, "zPos", 8, "DataVersion", 3953)));
            assertEquals(0L, coord.directLoadTelemetrySnapshot().directLoadFallbacks());

            // 2. Legacy DataVersion (tag newer than stored 3953) declines so DFU runs
            assertNull(LeafAnvilAgentBootstrap.tryDirectHydrate3(
                    level, new Object(), Map.of("xPos", 7, "zPos", 8, "DataVersion", 4790)));
            assertEquals(1L, coord.directLoadTelemetrySnapshot().directLoadFallbacks());

            // 3. Default (no custom adapter) fails closed cleanly to Paper's original parser
            PaperDirectLcaHydrator.setCustomTargetAdapter(null);
            assertNull(LeafAnvilAgentBootstrap.tryDirectHydrate3(
                    level, new Object(), Map.of("xPos", 7, "zPos", 8, "DataVersion", 3953)));
            assertEquals(2L, coord.directLoadTelemetrySnapshot().directLoadFallbacks());

            // 4. Adapter throwing an exception fails closed cleanly without throwing out of tryDirectHydrate3
            AtomicReference<Boolean> adapterCalled = new AtomicReference<>(false);
            PaperDirectLcaHydrator.setCustomTargetAdapter((ha, cf, tag, view, meta, backings, res) -> {
                adapterCalled.set(true);
                throw new IllegalStateException("simulated NMS mismatch");
            });
            assertNull(LeafAnvilAgentBootstrap.tryDirectHydrate3(
                    level, new Object(), Map.of("xPos", 7, "zPos", 8, "DataVersion", 3953)));
            assertTrue(adapterCalled.get());
            assertEquals(3L, coord.directLoadTelemetrySnapshot().directLoadFallbacks());
            assertEquals(0L, coord.directLoadTelemetrySnapshot().directOffHeapActivations());
        }
    }
}
