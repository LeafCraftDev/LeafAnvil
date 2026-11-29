package net.leaf.anvil.neoforge.mixin;

import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.github.dailystruggle.anvil.LcaRegionReader;
import net.leaf.anvil.common.LcaInMemoryChunkCoordinator;
import net.leaf.anvil.common.LcaInMemoryChunkCoordinator.DirectOffHeapLoadCarrier;
import net.leaf.anvil.common.NmsRegionStorageInterceptor;
import net.leaf.anvil.neoforge.DirectLoadCompoundTagBridge;
import net.leaf.anvil.neoforge.DirectLoadIOWorkerBridge;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.IOWorker;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

import java.io.IOException;
import java.util.Optional;
import java.util.SequencedMap;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * RYOW-safe zero-copy off-heap Mode A lookup hook on NeoForge {@link IOWorker}
 * ({@code anvil-api-ADR-007}).
 *
 * <p>Serializes on {@code IOWorker}'s consecutive executor, checks {@code pendingWrites} first so
 * uncommitted chunk writes always take precedence, then opens an {@code O(1)}
 * {@link LcaRegionReader.DirectOffHeapChunkView} without copying the chunk payload or blocking the
 * I/O worker with metadata decoding. Falls back cleanly to {@link #loadAsync(ChunkPos)} on pending
 * writes, Mode B / legacy {@code .mca} entries, or I/O errors ({@code REQ-RTP-S-004}).</p>
 *
 * @governedBy anvil-api-ADR-007
 * @governedBy leafanvil-ADR-005
 * @governedBy rtp-neoforge-ADR-002
 * @governedBy ADR-115
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
@Mixin(IOWorker.class)
public abstract class MixinIOWorker implements DirectLoadIOWorkerBridge {

    @Unique
    private static final Logger LEAFANVIL_LOGGER = Logger.getLogger(MixinIOWorker.class.getName());

    @Unique
    private static final Optional<CompoundTag> LEAFANVIL_FALLBACK_SENTINEL =
            Optional.of(new CompoundTag());

    @Shadow
    @Final
    private RegionFileStorage storage;

    @Shadow
    @Final
    private SequencedMap<ChunkPos, ?> pendingWrites;

    @Shadow
    public abstract CompletableFuture<Optional<CompoundTag>> loadAsync(ChunkPos pos);

    @Shadow
    private <T> CompletableFuture<T> submitTask(Supplier<T> supplier) {
        throw new AssertionError("Shadow method");
    }

    @Override
    public CompletableFuture<Optional<CompoundTag>> leafanvil$loadDirectOrStandardAsync(
            ChunkPos pos,
            String worldKey,
            Function<String, Integer> canonicalToRuntimeId,
            LcaInMemoryChunkCoordinator coordinator
    ) {
        if (pos == null) {
            return this.loadAsync(null);
        }
        LcaRegionFileStorage lcaStorage = NmsRegionStorageInterceptor.lookupInterceptedStorage(this.storage);
        if (lcaStorage == null) {
            return this.loadAsync(pos);
        }
        return this.submitTask(() -> {
            if (this.pendingWrites.containsKey(pos)) {
                return LEAFANVIL_FALLBACK_SENTINEL;
            }
            try {
                LcaRegionReader.DirectOffHeapChunkView view = lcaStorage.readDirectOffHeapChunkView(
                        pos.x(), pos.z(), canonicalToRuntimeId);
                if (view == null) {
                    if (!lcaStorage.doesChunkExist(pos.x(), pos.z())) {
                        return Optional.<CompoundTag>empty();
                    }
                    return LEAFANVIL_FALLBACK_SENTINEL;
                }
                CompoundTag carrierTag = new CompoundTag();
                DirectOffHeapLoadCarrier carrier = new DirectOffHeapLoadCarrier(
                        view, lcaStorage, worldKey, pos.x(), pos.z());
                DirectLoadCompoundTagBridge.attachCarrier(carrierTag, carrier);
                if (coordinator != null) {
                    coordinator.recordDirectOffHeapRead();
                }
                return Optional.of(carrierTag);
            } catch (IOException | RuntimeException ex) {
                LEAFANVIL_LOGGER.log(
                        Level.WARNING,
                        "[LeafAnvil] Direct off-heap lookup failed for " + pos
                                + "; falling back to standard IOWorker loadAsync: " + ex.getMessage(),
                        ex
                );
                if (coordinator != null) {
                    coordinator.recordDirectLoadFallback();
                }
                return LEAFANVIL_FALLBACK_SENTINEL;
            }
        }).thenCompose(res -> res == LEAFANVIL_FALLBACK_SENTINEL
                ? this.loadAsync(pos)
                : CompletableFuture.completedFuture(res));
    }
}
