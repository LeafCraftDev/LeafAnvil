package net.leaf.anvil.paper;

import io.github.dailystruggle.anvil.LcaDecodedChunkMeta;
import io.github.dailystruggle.anvil.LcaModeABlockSection;
import io.github.dailystruggle.anvil.LcaRegionFileStorage;
import io.github.dailystruggle.anvil.LcaRegionReader.DirectOffHeapChunkView;
import io.github.dailystruggle.anvil.LcaSectionBacking;
import io.github.dailystruggle.anvil.Nbt;
import net.leaf.anvil.common.LcaInMemoryChunkCoordinator;
import net.leaf.anvil.common.LcaInMemoryChunkCoordinator.DirectOffHeapLoadCarrier;
import net.leaf.anvil.common.LcaInMemoryChunkCoordinator.WorldVoxelStorageBinding;
import org.bukkit.Bukkit;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.Map;
import java.util.Optional;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.IntFunction;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Reflection-safe direct off-heap `.lca` Mode A chunk hydrator for Paper and Folia `-javaagent`
 * mode (`leafanvil-ADR-005`, `leafanvil-ADR-006`, `anvil-api-ADR-007`).
 *
 * <p>Connects {@link net.leaf.anvil.agent.LeafAnvilAgentBootstrap#tryDirectHydrate3(Object, Object, Object)}
 * on bytecode-transformed {@code SerializableChunkData#parse} to zero-copy off-heap
 * {@link DirectOffHeapChunkView} and {@link LcaSectionBacking#fromOffHeapModeASlice} construction.
 * Any missing storage binding, primary/region tick-thread call (`S-005`), legacy `DataVersion`
 * requiring DFU, or unmatched NMS `SerializableChunkData` signature fails closed cleanly (`S-004`)
 * by returning {@code null} so Paper's original parser executes untouched.</p>
 *
 * @governedBy leafanvil-ADR-002
 * @governedBy leafanvil-ADR-005
 * @governedBy leafanvil-ADR-006
 * @governedBy anvil-api-ADR-007
 * @governedBy ADR-115
 * @trace REQ-RTP-S-002
 * @trace REQ-RTP-S-004
 * @trace REQ-RTP-S-005
 */
public final class PaperDirectLcaHydrator {

    private static final Logger LOGGER = Logger.getLogger(PaperDirectLcaHydrator.class.getName());
    private static final byte[] EMPTY_FRAME_BYTES = new byte[0];

    private static final Map<Object, DirectOffHeapLoadCarrier> CARRIER_BY_TAG =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final AtomicBoolean LOGGED_ADAPTER_FALLBACK_ONCE = new AtomicBoolean(false);

    /**
     * Strategy interface that builds a runtime {@code SerializableChunkData} instance from
     * pre-built off-heap {@link LcaSectionBacking} instances and optional decoded residual NBT.
     *
     * <p>Implementations return {@code null} to fail closed into Paper's standard parser.</p>
     */
    @FunctionalInterface
    public interface HydrationTargetAdapter {
        Object constructSerializableChunkData(
                Object heightAccessor,
                Object containerFactory,
                Object sourceTag,
                DirectOffHeapChunkView view,
                LcaDecodedChunkMeta meta,
                LcaSectionBacking[] backings,
                Map<String, Object> residualRootOrNull
        ) throws Throwable;
    }

    private static volatile HydrationTargetAdapter customTargetAdapter;

    private PaperDirectLcaHydrator() {
    }

    /**
     * Registers or clears a custom {@link HydrationTargetAdapter} (used by version-specific Paper
     * bridges and unit tests). Passing {@code null} restores the default reflective adapter.
     */
    public static void setCustomTargetAdapter(HydrationTargetAdapter adapter) {
        customTargetAdapter = adapter;
    }

    /**
     * Attaches a {@link DirectOffHeapLoadCarrier} to an opaque NMS `CompoundTag` instance using
     * a weak key map so no carrier leaks after GC (`S-002`).
     */
    public static void attachCarrier(Object tag, DirectOffHeapLoadCarrier carrier) {
        if (tag == null) {
            return;
        }
        if (carrier == null) {
            CARRIER_BY_TAG.remove(tag);
        } else {
            CARRIER_BY_TAG.put(tag, carrier);
        }
    }

    /**
     * Retrieves an attached {@link DirectOffHeapLoadCarrier} for {@code tag}, or {@code null}.
     */
    public static DirectOffHeapLoadCarrier getCarrier(Object tag) {
        return tag == null ? null : CARRIER_BY_TAG.get(tag);
    }

    /**
     * Binds an intercepted world's voxel {@link LcaRegionFileStorage} onto the coordinator under
     * both the Bukkit world name and optional dimension key (`minecraft:overworld`, etc.).
     */
    public static void bindWorldStorage(
            LcaInMemoryChunkCoordinator coordinator,
            String worldName,
            String dimensionKeyOrNull,
            LcaRegionFileStorage voxelStorage
    ) {
        bindWorldStorage(coordinator, worldName, dimensionKeyOrNull, voxelStorage, null, null);
    }

    /**
     * Binds an intercepted world's voxel {@link LcaRegionFileStorage} with explicit canonical
     * block-state ID mappers.
     */
    public static void bindWorldStorage(
            LcaInMemoryChunkCoordinator coordinator,
            String worldName,
            String dimensionKeyOrNull,
            LcaRegionFileStorage voxelStorage,
            Function<String, Integer> canonicalToRuntimeId,
            IntFunction<String> runtimeIdToCanonical
    ) {
        if (coordinator == null || voxelStorage == null) {
            return;
        }
        if (worldName != null && !worldName.isEmpty()) {
            coordinator.bindWorldVoxelStorage(worldName, voxelStorage, canonicalToRuntimeId, runtimeIdToCanonical);
        }
        if (dimensionKeyOrNull != null
                && !dimensionKeyOrNull.isEmpty()
                && !dimensionKeyOrNull.equalsIgnoreCase(worldName)) {
            coordinator.bindWorldVoxelStorage(
                    dimensionKeyOrNull, voxelStorage, canonicalToRuntimeId, runtimeIdToCanonical);
        }
    }

    /**
     * Creates a {@link MethodHandle} with signature {@code (Object, Object, Object) -> Object}
     * suitable for {@link net.leaf.anvil.agent.LeafAnvilAgentBootstrap#registerChunkCodecHooks}.
     */
    public static MethodHandle createBootstrapHydrateHandle(
            Supplier<LcaInMemoryChunkCoordinator> coordinatorSupplier
    ) throws NoSuchMethodException, IllegalAccessException {
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        MethodHandle target = lookup.findStatic(
                PaperDirectLcaHydrator.class,
                "dispatchFromBootstrap",
                MethodType.methodType(Object.class, Supplier.class, Object.class, Object.class, Object.class)
        );
        return target.bindTo(coordinatorSupplier);
    }

    private static Object dispatchFromBootstrap(
            Supplier<LcaInMemoryChunkCoordinator> coordinatorSupplier,
            Object heightAccessor,
            Object containerFactory,
            Object tag
    ) {
        LcaInMemoryChunkCoordinator coordinator =
                coordinatorSupplier != null ? coordinatorSupplier.get() : null;
        return tryDirectHydrate(coordinator, heightAccessor, containerFactory, tag);
    }

    /**
     * Attempts zero-copy off-heap Mode A chunk hydration from a `-javaagent` intercepted
     * {@code SerializableChunkData#parse(LevelHeightAccessor, PalettedContainerFactory, CompoundTag)}
     * call. Returns {@code null} on any miss, tick-thread guard, legacy DataVersion, or fault so
     * Paper's original parser runs seamlessly (`S-004`, `S-005`).
     */
    @SuppressWarnings("unchecked")
    public static Object tryDirectHydrate(
            LcaInMemoryChunkCoordinator coordinator,
            Object heightAccessor,
            Object containerFactory,
            Object tag
    ) {
        if (coordinator == null || heightAccessor == null || tag == null) {
            return null;
        }
        if (isPrimaryServerTickThread()) {
            return null;
        }
        DirectOffHeapLoadCarrier carrier = CARRIER_BY_TAG.remove(tag);
        DirectOffHeapChunkView view = null;
        int chunkX = 0;
        int chunkZ = 0;
        try {
            if (carrier != null) {
                view = carrier.view();
                chunkX = carrier.chunkX();
                chunkZ = carrier.chunkZ();
                coordinator.recordDirectOffHeapRead();
            } else {
                String worldKey = resolveWorldKey(heightAccessor);
                if (worldKey == null) {
                    return null;
                }
                WorldVoxelStorageBinding binding = coordinator.getWorldVoxelStorageBinding(worldKey);
                if (binding == null || binding.voxelStorage() == null) {
                    return null;
                }
                Integer xObj = readTagInt(tag, "xPos");
                Integer zObj = readTagInt(tag, "zPos");
                if (xObj == null || zObj == null) {
                    return null;
                }
                chunkX = xObj;
                chunkZ = zObj;
                view = binding.voxelStorage().readDirectOffHeapChunkView(
                        chunkX, chunkZ, binding.canonicalToRuntimeId());
                if (view == null) {
                    return null;
                }
                coordinator.recordDirectOffHeapRead();
            }

            if (view == null) {
                return null;
            }

            long bindStart = System.nanoTime();
            view.bind();
            coordinator.recordDirectBindNanos(System.nanoTime() - bindStart);

            Integer tagDataVersion = readTagInt(tag, "DataVersion");
            if (tagDataVersion != null && tagDataVersion > 0 && view.dataVersion() < tagDataVersion) {
                coordinator.recordDirectLoadFallback();
                return null;
            }

            LcaDecodedChunkMeta meta = view.directMeta();
            if (meta == null) {
                coordinator.recordDirectLoadFallback();
                return null;
            }

            long activateStart = System.nanoTime();
            LcaSectionBacking[] backings = buildOffHeapSectionBackings(view);
            if (backings == null || backings.length == 0) {
                coordinator.recordDirectLoadFallback();
                return null;
            }

            Map<String, Object> residualRoot = null;
            byte[] residualBytes = meta.residualNbtBytes();
            if (residualBytes == null || residualBytes.length <= 4) {
                coordinator.recordFastNbtBypassed();
            } else {
                Nbt.NamedTag parsed = Nbt.readNamedRoot(residualBytes);
                if (parsed != null && parsed.value instanceof Map<?, ?> map) {
                    residualRoot = (Map<String, Object>) map;
                }
                coordinator.recordFastNbtParsed();
            }

            HydrationTargetAdapter adapter = customTargetAdapter;
            Object hydrated;
            if (adapter != null) {
                hydrated = adapter.constructSerializableChunkData(
                        heightAccessor, containerFactory, tag, view, meta, backings, residualRoot);
            } else {
                hydrated = invokeReflectiveDirectFactoryIfSupported(
                        heightAccessor, containerFactory, tag, view, meta, backings, residualRoot);
            }

            if (hydrated == null) {
                coordinator.recordDirectLoadFallback();
                return null;
            }

            for (int i = 0; i < backings.length; i++) {
                coordinator.recordRecalcBlockCountsSkipped();
            }
            coordinator.recordDirectOffHeapActivation(System.nanoTime() - activateStart);
            return hydrated;
        } catch (Throwable t) {
            LOGGER.log(
                    Level.WARNING,
                    "[LeafAnvil] Paper direct off-heap hydrate failed for ("
                            + chunkX + "," + chunkZ + "); falling back to standard Paper parse: "
                            + t.getMessage(),
                    t
            );
            coordinator.recordDirectLoadFallback();
            return null;
        }
    }

    /**
     * Constructs zero-copy {@link LcaSectionBacking} entries directly over the mapped off-heap
     * Mode A sections of a bound {@link DirectOffHeapChunkView}.
     */
    static LcaSectionBacking[] buildOffHeapSectionBackings(DirectOffHeapChunkView view) {
        int secCount = view.sectionCount();
        LcaSectionBacking[] backings = new LcaSectionBacking[secCount];
        for (int s = 0; s < secCount; s++) {
            int uniformId = view.resolveUniformRuntimeStateId(s);
            if (uniformId >= 0) {
                int nonEmpty = (uniformId != 0) ? LcaSectionBacking.BULK_4096_CAPACITY : 0;
                backings[s] = LcaSectionBacking.fromColdSectionFrame(
                        EMPTY_FRAME_BYTES,
                        uniformId,
                        nonEmpty,
                        0,
                        0,
                        PaperDirectLcaHydrator::isStateNonEmpty,
                        PaperDirectLcaHydrator::isStateRandomTickingBlock,
                        PaperDirectLcaHydrator::isStateRandomTickingFluid
                );
            } else {
                LcaModeABlockSection.OffHeapModeASlice slice = view.trySliceOffHeapModeASection(s);
                if (slice == null) {
                    return null;
                }
                backings[s] = LcaSectionBacking.fromOffHeapModeASlice(
                        slice,
                        PaperDirectLcaHydrator::isStateNonEmpty,
                        PaperDirectLcaHydrator::isStateRandomTickingBlock,
                        PaperDirectLcaHydrator::isStateRandomTickingFluid
                );
            }
        }
        return backings;
    }

    private static Object invokeReflectiveDirectFactoryIfSupported(
            Object heightAccessor,
            Object containerFactory,
            Object sourceTag,
            DirectOffHeapChunkView view,
            LcaDecodedChunkMeta meta,
            LcaSectionBacking[] backings,
            Map<String, Object> residualRoot
    ) {
        // Default runtime Paper/Moonrise builds vary across 1.21.4..26.1+ (PalettedContainerFactory vs
        // RegistryAccess and Moonrise-patched SerializableChunkData record fields). Fail closed with
        // a one-time diagnostic unless a version-matched HydrationTargetAdapter is installed.
        if (LOGGED_ADAPTER_FALLBACK_ONCE.compareAndSet(false, true)) {
            LOGGER.log(
                    Level.INFO,
                    "[LeafAnvil] Paper -javaagent direct off-heap hydrate validated Mode A view; "
                            + "deferring SerializableChunkData construction to Paper/Moonrise parser "
                            + "(no version-specific Paper target adapter installed)."
            );
        }
        return null;
    }

    private static boolean isPrimaryServerTickThread() {
        try {
            if (Bukkit.getServer() != null && Bukkit.isPrimaryThread()) {
                return true;
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "[LeafAnvil] Bukkit primary-thread probe unavailable in standalone environment", t);
        }
        return false;
    }

    private static String resolveWorldKey(Object heightAccessor) {
        if (heightAccessor == null) {
            return null;
        }
        if (heightAccessor instanceof org.bukkit.World bukkitWorld) {
            return bukkitWorld.getName();
        }
        try {
            Method getWorld = findZeroArgMethod(heightAccessor.getClass(), "getWorld");
            if (getWorld != null) {
                Object worldObj = getWorld.invoke(heightAccessor);
                if (worldObj instanceof org.bukkit.World bw) {
                    return bw.getName();
                }
                if (worldObj != null) {
                    Method getName = findZeroArgMethod(worldObj.getClass(), "getName");
                    if (getName != null) {
                        Object name = getName.invoke(worldObj);
                        if (name instanceof String s && !s.isEmpty()) {
                            return s;
                        }
                    }
                }
            }
            Method dimension = findZeroArgMethod(heightAccessor.getClass(), "dimension");
            if (dimension != null) {
                Object dimKey = dimension.invoke(heightAccessor);
                if (dimKey != null) {
                    Method loc = findZeroArgMethod(dimKey.getClass(), "identifier");
                    if (loc == null) {
                        loc = findZeroArgMethod(dimKey.getClass(), "location");
                    }
                    if (loc != null) {
                        Object id = loc.invoke(dimKey);
                        if (id != null) {
                            return id.toString();
                        }
                    }
                }
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "[LeafAnvil] World key probe failed on " + heightAccessor.getClass().getName(), t);
        }
        return null;
    }

    private static Integer readTagInt(Object tag, String key) {
        if (tag == null || key == null) {
            return null;
        }
        if (tag instanceof Map<?, ?> map) {
            Object val = map.get(key);
            return val instanceof Number num ? num.intValue() : null;
        }
        try {
            Method getIntOr = findMethod(tag.getClass(), "getIntOr", String.class, int.class);
            if (getIntOr != null) {
                Object val = getIntOr.invoke(tag, key, Integer.MIN_VALUE);
                if (val instanceof Integer iv && iv != Integer.MIN_VALUE) {
                    return iv;
                }
            }
            Method getInt = findMethod(tag.getClass(), "getInt", String.class);
            if (getInt != null) {
                Object val = getInt.invoke(tag, key);
                if (val instanceof Integer iv) {
                    return iv;
                }
                if (val instanceof Optional<?> opt && opt.isPresent() && opt.get() instanceof Integer iv) {
                    return iv;
                }
            }
        } catch (Throwable t) {
            LOGGER.log(Level.FINE, "[LeafAnvil] CompoundTag int read failed for key " + key, t);
        }
        return null;
    }

    private static Method findZeroArgMethod(Class<?> cls, String name) {
        try {
            Method m = cls.getMethod(name);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        try {
            Method m = cls.getMethod(name, params);
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    private static boolean isStateNonEmpty(int stateId) {
        return stateId != 0;
    }

    private static boolean isStateRandomTickingBlock(int stateId) {
        return false;
    }

    private static boolean isStateRandomTickingFluid(int stateId) {
        return false;
    }
}
