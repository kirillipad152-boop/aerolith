package dev.aerolith;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

import dev.aerolith.api.AerolithEvents;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.level.block.BedBlock;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.piston.PistonMovingBlockEntity;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.BedPart;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.neoforged.neoforge.common.NeoForge;

final class CraftStaging {
    private static final ScopedValue<Boolean> STAGING = ScopedValue.newInstance();
    private CraftStaging() {}

    static CraftEntity split(CraftEntity parent, Set<BlockPos> offsets, ServerPlayer actor) {
        if (!(parent.level() instanceof ServerLevel level) || !level.getServer().isSameThread()
                || STAGING.isBound() || offsets.isEmpty() || offsets.size() > Hull.MAX_BLOCKS) return null;
        return ScopedValue.where(STAGING, true).call(() -> split(level, parent, offsets, actor));
    }

    private static boolean eligible(ServerLevel level, CraftEntity parent, ServerPlayer actor) {
        return !parent.isRemoved() && parent.level() == level && parent.plotLevel() != null
                && parent.hull() != null && !parent.hullDirty() && !parent.anchored() && !parent.isVehicle()
                && !CraftDocking.isDocked(parent)
                && parent.staffHolder() < 0 && (actor == null || actor.level() == level
                && !actor.isSpectator() && parent.canEdit(actor));
    }

    private record Part(List<CraftBlock> blocks, List<CraftBlock> fluids) {
        Part() { this(new ArrayList<>(), new ArrayList<>()); }

        void add(CraftBlock block) {
            (CraftEntity.isFluid(block.state()) ? fluids : blocks).add(block);
        }

        boolean valid() {
            if (blocks.stream().noneMatch(b -> CraftEntity.solid(b.state())) || !Hull.connected(blocks)) return false;
            if (fluids.isEmpty()) return true;
            int minX = Integer.MAX_VALUE, minY = minX, minZ = minX;
            int maxX = Integer.MIN_VALUE, maxY = maxX, maxZ = maxX;
            for (var b : blocks) {
                var p = b.offset();
                minX = Math.min(minX, p.getX()); maxX = Math.max(maxX, p.getX());
                minY = Math.min(minY, p.getY()); maxY = Math.max(maxY, p.getY());
                minZ = Math.min(minZ, p.getZ()); maxZ = Math.max(maxZ, p.getZ());
            }
            for (var b : fluids) {
                var p = b.offset();
                if (p.getX() < minX || p.getX() > maxX || p.getY() < minY || p.getY() > maxY
                        || p.getZ() < minZ || p.getZ() > maxZ) return false;
            }
            return true;
        }
    }

    private static BlockPos companion(CraftBlock block) {
        var state = block.state();
        var p = block.offset();
        if (state.getBlock() instanceof BedBlock) {
            var facing = state.getValue(BlockStateProperties.HORIZONTAL_FACING);
            return p.relative(state.getValue(BlockStateProperties.BED_PART) == BedPart.FOOT ? facing : facing.getOpposite());
        }
        if (state.getBlock() instanceof ChestBlock && state.getValue(BlockStateProperties.CHEST_TYPE) != ChestType.SINGLE) {
            return p.relative(ChestBlock.getConnectedDirection(state));
        }
        if (state.hasProperty(BlockStateProperties.DOUBLE_BLOCK_HALF)) {
            return state.getValue(BlockStateProperties.DOUBLE_BLOCK_HALF) == DoubleBlockHalf.LOWER ? p.above() : p.below();
        }
        return null;
    }

    private static CraftEntity split(ServerLevel level, CraftEntity parent, Set<BlockPos> offsets, ServerPlayer actor) {
        if (!eligible(level, parent, actor)) return null;
        WorldPhysics physics = WorldPhysics.of(level);
        if (!physics.hasSpace() || !physics.isSimulated(parent)) return null;
        // Never rebuild the parent from an entity pose older than a step the native solver has already completed.
        physics.finishPoseBeforeHullEdit();
        if (!eligible(level, parent, actor)) return null;
        Set<BlockPos> stable = new HashSet<>();
        for (var offset : offsets) stable.add(offset.immutable());
        stable = Set.copyOf(stable);
        if (!parent.cells().keySet().containsAll(stable)) return null;
        if (NeoForge.EVENT_BUS.post(new AerolithEvents.CraftStageEvent(level, InternalApi.handle(parent), stable, actor)).isCanceled()
                || !eligible(level, parent, actor) || !parent.cells().keySet().containsAll(stable)) return null;

        var keep = new Part();
        var take = new Part();
        for (var cell : parent.cells().entrySet()) {
            var block = new CraftBlock(cell.getKey(), cell.getValue());
            boolean moved = stable.contains(cell.getKey());
            var companion = companion(block);
            if (companion != null && parent.cells().containsKey(companion) && stable.contains(companion) != moved) return null;
            (moved ? take : keep).add(block);
        }
        if (!keep.valid() || !take.valid() || !physics.hasSpace()) return null;

        ServerLevel plot = parent.plotLevel();
        var moved = new ArrayList<Plots.Moved>(stable.size());
        for (var offset : stable) {
            BlockPos pos = parent.plotPos(offset);
            if (plot.getBlockEntity(pos) instanceof PistonMovingBlockEntity) return null;
            moved.add(Plots.capture(plot, pos, offset));
        }

        double[] nativeState = physics.stagingState(parent);
        if (nativeState == null) return null;
        CraftEntity child = Aerolith.CRAFT.get().create(level, EntitySpawnReason.TRIGGERED);
        if (child == null) return null;
        int id = Plots.allocate(plot);
        BlockPos origin = PlotGrid.origin(id, stable);
        var chunks = new LongOpenHashSet();
        for (var off : stable) chunks.add(PlotGrid.chunkKey(origin.offset(off)));
        boolean started = false, committed = false;
        int erased = 0;
        try {
            Plots.write(plot, origin, moved);
            for (var block : moved) if (!matches(plot, origin, block)) return null;
            child.start(parent.position(), parent.ownerId(), id, origin, chunks);
            started = true;
            child.inheritExtraMass(parent, take.blocks());
            child.inheritMotion(parent);
            child.stageNativeVelocity(nativeState);
            child.setPos(child.position());
            child.setOldPosAndRot();
            // The join veto and native binding must succeed before removing anything from the live parent.
            if (!level.addFreshEntity(child) || !eligible(level, parent, actor)
                    || child.anchored() || CraftDocking.isDocked(child)
                    || !child.position().equals(parent.position()) || !child.orientation(1).equals(parent.orientation(1))) return null;
            nativeState = physics.stagingState(parent); // A join listener may have applied motion or ballast.
            if (nativeState == null) return null;
            child.inheritExtraMass(parent, take.blocks());
            child.stageNativeVelocity(nativeState);
            if (child.speed() > child.flightSpeedLimit()) child.recordFlightSpeedLimit(Math.nextUp(child.speed()));
            if (!physics.bind(child)) return null;
            for (var block : moved) {
                if (!matches(plot, parent.plotOrigin(), block) || !matches(plot, origin, block)) return null;
            }
            for (var block : moved) {
                erased++;
                BlockPos pos = parent.plotPos(block.offset());
                Plots.erase(plot, pos);
                if (!plot.getBlockState(pos).isAir()) return null;
            }
            // Recompute state-dependent shapes on the original piece after its neighbors have left.
            var fences = new ArrayList<BlockPos>();
            for (var b : keep.blocks()) if (Materials.fenceLike(b.state())) fences.add(parent.plotPos(b.offset()));
            Plots.refreshFences(plot, fences);
            parent.stageNativeVelocity(nativeState); // Shift from the old COM exactly once during the rebuild.
            parent.clearDirty();
            parent.editAfterStage(parent.cellBlocks(false), parent.cellBlocks(true));
            committed = true;
        } finally {
            if (!committed) {
                // Storage rollback before freeing the proposed child plot; never turn contents into drops.
                if (erased != 0) {
                    Plots.write(plot, parent.plotOrigin(), moved.subList(0, erased));
                }
                if (started) child.discard();
                else {
                    for (long key : chunks) PlotChunks.discard(plot, key);
                    Plots.release(plot, id);
                }
            }
        }
        parent.flushChanges();
        NeoForge.EVENT_BUS.post(new AerolithEvents.CraftSplitEvent(level, InternalApi.handle(parent), InternalApi.handle(child)));
        return child;
    }

    private static boolean matches(ServerLevel plot, BlockPos origin, Plots.Moved expected) {
        var actual = Plots.capture(plot, origin.offset(expected.offset()), expected.offset());
        // Plot population updates the local arms of fences; this is the same fence with different neighbors.
        if (actual.state() != expected.state() && (!Materials.fenceLike(expected.state())
                || actual.state().getBlock() != expected.state().getBlock())) return false;
        return Objects.equals(withoutCoordinates(expected.entity()), withoutCoordinates(actual.entity()));
    }

    private static CompoundTag withoutCoordinates(CompoundTag tag) {
        if (tag == null) return null;
        var copy = tag.copy();
        copy.remove("x");
        copy.remove("y");
        copy.remove("z");
        return copy;
    }
}
