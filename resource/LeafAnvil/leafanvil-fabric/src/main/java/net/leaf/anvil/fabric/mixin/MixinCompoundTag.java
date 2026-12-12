package net.leaf.anvil.fabric.mixin;

import net.leaf.anvil.fabric.DirectLoadCompoundTagBridge;
import net.minecraft.nbt.CompoundTag;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Attaches a transient {@link net.leaf.anvil.common.LcaInMemoryChunkCoordinator.DirectOffHeapLoadCarrier}
 * reference to Mojang {@link CompoundTag} shells during zero-copy off-heap Mode A chunk loading
 * ({@code anvil-api-ADR-007}).
 *
 * @governedBy anvil-api-ADR-007
 * @governedBy leafanvil-ADR-005
 * @governedBy rtp-fabric-ADR-002
 * @governedBy ADR-115
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
@Mixin(CompoundTag.class)
public abstract class MixinCompoundTag implements DirectLoadCompoundTagBridge {

    @Unique
    private transient Object leafanvil$directLoadCarrier;

    @Override
    public Object leafanvil$getDirectLoadCarrier() {
        return this.leafanvil$directLoadCarrier;
    }

    @Override
    public void leafanvil$setDirectLoadCarrier(Object carrier) {
        this.leafanvil$directLoadCarrier = carrier;
    }
}
