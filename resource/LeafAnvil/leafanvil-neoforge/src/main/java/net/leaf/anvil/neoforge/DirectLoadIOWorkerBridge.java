package net.leaf.anvil.neoforge;

import net.leaf.anvil.common.LcaInMemoryChunkCoordinator;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.ChunkPos;

import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;

/**
 * Mixin duck interface implemented by {@code IOWorker} ({@code MixinIOWorker}) providing a
 * RYOW-safe zero-copy off-heap Mode A chunk lookup serialized on {@code IOWorker}'s task queue
 * with automatic fail-closed fallback to standard {@code loadAsync} ({@code anvil-api-ADR-007}).
 *
 * @governedBy anvil-api-ADR-007
 * @governedBy leafanvil-ADR-005
 * @governedBy rtp-neoforge-ADR-002
 * @governedBy ADR-115
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
public interface DirectLoadIOWorkerBridge {

    CompletableFuture<Optional<CompoundTag>> leafanvil$loadDirectOrStandardAsync(
            ChunkPos pos,
            String worldKey,
            Function<String, Integer> canonicalToRuntimeId,
            LcaInMemoryChunkCoordinator coordinator
    );
}
