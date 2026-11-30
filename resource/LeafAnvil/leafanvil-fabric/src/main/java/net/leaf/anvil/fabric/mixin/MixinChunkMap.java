package net.leaf.anvil.fabric.mixin;

import net.leaf.anvil.common.LcaInMemoryChunkCoordinator;
import net.leaf.anvil.common.LcaInMemoryChunkCoordinator.DirectOffHeapLoadCarrier;
import net.leaf.anvil.common.LcaInMemoryChunkCoordinator.WorldVoxelStorageBinding;
import net.leaf.anvil.common.LeafAnvilRuntime;
import net.leaf.anvil.fabric.DirectLcaChunkActivator;
import net.leaf.anvil.fabric.DirectLoadCompoundTagBridge;
import net.leaf.anvil.fabric.DirectLoadIOWorkerBridge;
import net.minecraft.SharedConstants;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Util;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.storage.SimpleRegionStorage;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.io.IOException;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Direct off-heap chunk load pipeline hook on Fabric {@link ChunkMap#readChunk(ChunkPos)}
 * ({@code anvil-api-ADR-007}).
 *
 * <p>Routes intercepted {@code IOWorker} reads through {@link DirectLoadIOWorkerBridge} in
 * {@code O(1)} on the I/O worker, runs single-pass off-heap {@code view.bind()} in parallel on
 * {@code Util.backgroundExecutor().forName("upgradeChunk")}, bypasses {@code upgradeChunkTag}
 * DataFixer traversal when {@code DataVersion >= currentVersion}, and fails closed to full NBT
 * decoding + {@code upgradeChunkTag} on legacy versions or errors ({@code REQ-RTP-S-004}).</p>
 *
 * @governedBy anvil-api-ADR-007
 * @governedBy leafanvil-ADR-005
 * @governedBy rtp-fabric-ADR-002
 * @governedBy ADR-115
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
@Mixin(ChunkMap.class)
public abstract class MixinChunkMap {

    @Unique
    private static final Logger LEAFANVIL_LOGGER = Logger.getLogger(MixinChunkMap.class.getName());

    @Shadow
    @Final
    private ServerLevel level;

    @Shadow
    private CompoundTag upgradeChunkTag(CompoundTag tag) {
        throw new AssertionError("Shadow method");
    }

    @Inject(method = "readChunk", at = @At("HEAD"), cancellable = true, require = 0)
    private void leafanvil$onReadChunk(
            ChunkPos pos,
            CallbackInfoReturnable<CompletableFuture<Optional<CompoundTag>>> cir
    ) {
        if (pos == null || this.level == null) {
            return;
        }
        SimpleRegionStorage storageSelf = (SimpleRegionStorage) (Object) this;
        if (!(storageSelf.chunkScanner() instanceof DirectLoadIOWorkerBridge ioBridge)) {
            return;
        }
        LeafAnvilRuntime rt = LeafAnvilRuntime.activeInstance();
        LcaInMemoryChunkCoordinator coord = rt != null ? rt.chunkCoordinator() : null;
        String worldKey = leafanvil$worldKey(this.level);
        Function<String, Integer> lookup = leafanvil$resolveCanonicalLookup(coord, this.level, worldKey);
        int currentDataVersion = SharedConstants.getCurrentVersion().dataVersion().version();

        CompletableFuture<Optional<CompoundTag>> future = ioBridge
                .leafanvil$loadDirectOrStandardAsync(pos, worldKey, lookup, coord)
                .thenApplyAsync(opt -> opt.flatMap(tag -> {
                    DirectOffHeapLoadCarrier carrier = DirectLoadCompoundTagBridge.getCarrier(tag);
                    if (carrier == null) {
                        return Optional.of(this.upgradeChunkTag(tag));
                    }
                    if (DirectLcaChunkActivator.bindCarrierOnWorker(tag, carrier, currentDataVersion, coord)) {
                        return Optional.of(tag);
                    }
                    try {
                        CompoundTag fallbackTag = DirectLcaChunkActivator.readStandardFallbackTag(carrier);
                        if (fallbackTag == null) {
                            return Optional.empty();
                        }
                        return Optional.of(this.upgradeChunkTag(fallbackTag));
                    } catch (IOException | RuntimeException ex) {
                        LEAFANVIL_LOGGER.log(
                                Level.WARNING,
                                "[LeafAnvil] Standard fallback read failed after direct off-heap decline for "
                                        + pos + ": " + ex.getMessage(),
                                ex
                        );
                        if (coord != null) {
                            coord.recordDirectLoadFallback();
                        }
                        return Optional.empty();
                    }
                }), Util.backgroundExecutor().forName("upgradeChunk"));
        cir.setReturnValue(future);
    }

    @Unique
    private static String leafanvil$worldKey(ServerLevel level) {
        return level.dimension().identifier().toString();
    }

    @Unique
    private static Function<String, Integer> leafanvil$resolveCanonicalLookup(
            LcaInMemoryChunkCoordinator coord,
            ServerLevel level,
            String worldKey
    ) {
        if (coord != null) {
            WorldVoxelStorageBinding binding = coord.getWorldVoxelStorageBinding(worldKey);
            if (binding == null) {
                Identifier id = level.dimension().identifier();
                if ("minecraft".equals(id.getNamespace())) {
                    binding = coord.getWorldVoxelStorageBinding(id.getPath());
                }
            }
            if (binding != null && binding.canonicalToRuntimeId() != null) {
                return binding.canonicalToRuntimeId();
            }
        }
        return DirectLcaChunkActivator.CANONICAL_TO_RUNTIME_LOOKUP;
    }
}
