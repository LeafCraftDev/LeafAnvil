package net.leaf.anvil.neoforge;

import net.leaf.anvil.common.LcaInMemoryChunkCoordinator.DirectOffHeapLoadCarrier;
import net.minecraft.nbt.CompoundTag;

/**
 * Mixin duck interface implemented by {@code CompoundTag} ({@code MixinCompoundTag}) to attach a
 * transient {@link DirectOffHeapLoadCarrier} between {@code IOWorker} off-heap slice lookup,
 * parallel {@code upgradeChunk} binding, and {@code SerializableChunkData#parse}/{@code #read}
 * activation without allocating synthetic NBT trees ({@code anvil-api-ADR-007}).
 *
 * @governedBy anvil-api-ADR-007
 * @governedBy leafanvil-ADR-002
 * @governedBy leafanvil-ADR-005
 * @governedBy rtp-neoforge-ADR-002
 * @governedBy ADR-115
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
public interface DirectLoadCompoundTagBridge {

    Object leafanvil$getDirectLoadCarrier();

    void leafanvil$setDirectLoadCarrier(Object carrier);

    static DirectOffHeapLoadCarrier getCarrier(CompoundTag tag) {
        if (((Object) tag) instanceof DirectLoadCompoundTagBridge bridge
                && bridge.leafanvil$getDirectLoadCarrier() instanceof DirectOffHeapLoadCarrier carrier) {
            return carrier;
        }
        return null;
    }

    static void attachCarrier(CompoundTag tag, DirectOffHeapLoadCarrier carrier) {
        if (((Object) tag) instanceof DirectLoadCompoundTagBridge bridge) {
            bridge.leafanvil$setDirectLoadCarrier(carrier);
        }
    }
}
