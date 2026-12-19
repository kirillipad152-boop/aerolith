package dev.aerolith;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.function.BooleanSupplier;

import dev.aerolith.api.DephysicalizeResult;
import dev.aerolith.api.DephysicalizeResult.Status;

import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import it.unimi.dsi.fastutil.longs.LongSet;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.Rotation;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.BlockSnapshot;
import net.neoforged.neoforge.event.level.BlockEvent;

/** Moving a structure between the world and a craft's plot, with the data of its block entities. */
final class StructureTransfer {
    private static final BlockState AIR = Blocks.AIR.defaultBlockState();
    private static final int QUIET = Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS;

    /** A block to turn into another, with the block entity data it has and the data it should get. */
    private record Change(BlockPos pos, BlockState before, BlockState after, CompoundTag beforeEntity, CompoundTag afterEntity) {}

    private static final ScopedValue<Boolean> DOCKING = ScopedValue.newInstance();
    private static final double MAX_CELL_SNAP = 0.125;
    private static final float MIN_QUARTER_TURN_DOT = (float) Math.cos(Math.toRadians(1.0));

    private static final long MAX_SCAN = (long) (2 * PlotGrid.REACH + 1) * (2 * PlotGrid.REACH + 1) * (2 * PlotGrid.REACH + 1);

    /** True while a craft is turned back into blocks: those blocks go where the craft still stands. */
    static boolean docking;

    private StructureTransfer() {}

    static CraftEntity assemble(ServerLevel level, ServerPlayer player, BlockPos a, BlockPos b) {
        int x = Math.min(a.getX(), b.getX()), y = Math.min(a.getY(), b.getY()), z = Math.min(a.getZ(), b.getZ());
        int dx = Math.abs(a.getX() - b.getX()), dy = Math.abs(a.getY() - b.getY()), dz = Math.abs(a.getZ() - b.getZ());
        // No limit on the shape of the area, only on how many cells one assembly may scan and how many blocks it may hold.
        if ((long) (dx + 1) * (dy + 1) * (dz + 1) > MAX_SCAN) {
            AssemblerItem.message(player, "too_large");
            return null;
        }
        ServerLevel plot = Plots.level(level.getServer());
        if (plot == null) {
            AssemblerItem.message(player, "no_plot");
            return null;
        }
        if (Plots.isPlot(level) && (Plots.inGrid(a) || Plots.inGrid(b))) {
            AssemblerItem.message(player, "in_plot");
            return null;
        }
        return assemble(level, player, BlockPos.betweenClosed(a, b), new BlockPos(x + dx / 2, y + dy / 2, z + dz / 2));
    }

    /**
     * The blocks touching the one at {@code start}, up to {@code radius} blocks away from it on each axis, as a craft. This is
     * what the survival assembler block does; open water and air are left out, and what the structure stands on, if it is
     * ground, comes along: pick a radius that ends before it.
     */
    static CraftEntity assembleConnected(ServerLevel level, ServerPlayer player, BlockPos start, int radius) {
        if (Plots.level(level.getServer()) == null) {
            AssemblerItem.message(player, "no_plot");
            return null;
        }
        if (Plots.isPlot(level) && Plots.inGrid(start)) {
            AssemblerItem.message(player, "in_plot");
            return null;
        }
        LongOpenHashSet seen = new LongOpenHashSet();
        ArrayDeque<BlockPos> queue = new ArrayDeque<>();
        List<BlockPos> found = new ArrayList<>();
        int minX = start.getX(), minY = start.getY(), minZ = start.getZ(), maxX = minX, maxY = minY, maxZ = minZ;
        seen.add(start.asLong());
        queue.add(start);
        while (!queue.isEmpty()) {
            BlockPos at = queue.remove();
            BlockState state = level.getBlockState(at);
            if (state.isAir() || CraftEntity.isFluid(state)) continue;
            if (found.size() == Hull.MAX_BLOCKS) {
                AssemblerItem.message(player, "too_large");
                return null;
            }
            found.add(at);
            minX = Math.min(minX, at.getX());
            minY = Math.min(minY, at.getY());
            minZ = Math.min(minZ, at.getZ());
            maxX = Math.max(maxX, at.getX());
            maxY = Math.max(maxY, at.getY());
            maxZ = Math.max(maxZ, at.getZ());
            for (Direction face : Direction.values()) {
                BlockPos next = at.relative(face);
                if (Math.abs(next.getX() - start.getX()) <= radius && Math.abs(next.getY() - start.getY()) <= radius
                        && Math.abs(next.getZ() - start.getZ()) <= radius && level.isInWorldBounds(next) && level.isLoaded(next)
                        && seen.add(next.asLong())) {
                    queue.add(next);
                }
            }
        }
        return assemble(level, player, found, new BlockPos((minX + maxX) / 2, (minY + maxY) / 2, (minZ + maxZ) / 2));
    }

    /** The blocks at {@code cells} as one craft that has its origin at {@code anchor}. */
    static CraftEntity assemble(ServerLevel level, ServerPlayer player, Iterable<BlockPos> cells, BlockPos anchor) {
        ServerLevel plot = Plots.level(level.getServer());
        if (plot == null) {
            AssemblerItem.message(player, "no_plot");
            return null;
        }
        WorldPhysics physics = WorldPhysics.of(level);
        if (!physics.hasSpace()) {
            AssemblerItem.message(player, "capacity");
            return null;
        }
        List<CraftBlock> blocks = new ArrayList<>();
        List<Plots.Moved> moved = new ArrayList<>();
        List<Change> removals = new ArrayList<>();
        boolean solid = false;
        for (BlockPos cursor : cells) {
            if (!accessible(level, player, cursor)) return null;
            BlockState state = level.getBlockState(cursor);
            // Open water stays where it is: a box around a raft would otherwise carry off the sea under it.
            if (state.isAir() || CraftEntity.isFluid(state)) continue;
            if (HullCollisions.overlapsCraft(level, new AABB(cursor).deflate(0.01), null)) {
                AssemblerItem.at(player, "obstructed", cursor);
                return null;
            }
            if (blocks.size() == Hull.MAX_BLOCKS) {
                AssemblerItem.message(player, "too_large");
                return null;
            }
            BlockPos position = cursor.immutable();
            BlockPos offset = position.subtract(anchor);
            if (!PlotGrid.validOffset(offset)) {
                AssemblerItem.message(player, "too_large");
                return null;
            }
            Plots.Moved block = Plots.capture(level, position, offset);
            blocks.add(new CraftBlock(offset, state));
            moved.add(block);
            removals.add(new Change(position, state, AIR, block.entity(), null));
            solid |= CraftEntity.solid(state);
        }
        // What stands on other blocks (redstone dust, levers, torches) goes first. Taking a wire out tells the wires next to it,
        // and one whose floor was already taken out would break before its turn, which would fail the whole assembly.
        removals.sort(Comparator.comparingInt(change -> Materials.hasCollision(change.before()) ? 1 : 0));
        if (blocks.isEmpty() || !solid) {
            AssemblerItem.message(player, "empty");
            return null;
        }
        if (!Hull.connected(blocks)) {
            AssemblerItem.message(player, "disconnected");
            return null;
        }
        for (Change removal : removals) {
            if (NeoForge.EVENT_BUS.post(new net.neoforged.neoforge.event.level.block.BreakBlockEvent(level, removal.pos, removal.before, player)).isCanceled()) {
                AssemblerItem.at(player, "permission", removal.pos);
                return null;
            }
        }
        if (!physics.ready()) {
            AssemblerItem.message(player, "failed");
            return null;
        }
        CraftEntity craft = Aerolith.CRAFT.get().create(level, net.minecraft.world.entity.EntitySpawnReason.TRIGGERED);
        if (craft == null) {
            AssemblerItem.message(player, "failed");
            return null;
        }
        int id = Plots.allocate(plot);
        BlockPos origin = PlotGrid.origin(id, blocks.stream().map(CraftBlock::offset).toList());
        LongSet chunks = new LongOpenHashSet();
        for (Plots.Moved block : moved) chunks.add(PlotGrid.chunkKey(origin.offset(block.offset())));
        Plots.write(plot, origin, moved);
        craft.start(Vec3.atCenterOf(anchor), player.getUUID(), id, origin, chunks);
        // Discarding the craft clears the plot again, so a failure here leaves nothing behind.
        if (!level.addFreshEntity(craft) || !physics.bind(craft) || replace(level, removals, null, craft, null) != null) {
            craft.discard();
            AssemblerItem.message(player, "failed");
            return null;
        }
        notifyNeighbors(level, removals);
        NeoForge.EVENT_BUS.post(new dev.aerolith.api.AerolithEvents.CraftAssembledEvent(level, InternalApi.handle(craft), player));
        AssemblerItem.message(player, "assembled", blocks.size(), craft.getId());
        return craft;
    }

    /** A craft made straight from blocks, without taking them from the world; for tests and tools. */
    static CraftEntity create(ServerLevel level, List<CraftBlock> blocks, Vec3 origin, java.util.UUID owner) {
        if (blocks.size() > Hull.MAX_BLOCKS || blocks.stream().noneMatch(b -> CraftEntity.solid(b.state()))) return null;
        ServerLevel plot = Plots.level(level.getServer());
        WorldPhysics physics = WorldPhysics.of(level);
        CraftEntity craft = Aerolith.CRAFT.get().create(level, net.minecraft.world.entity.EntitySpawnReason.TRIGGERED);
        if (plot == null || craft == null || !physics.hasSpace() || !physics.ready()) return null;
        int id = Plots.allocate(plot);
        BlockPos plotOrigin = PlotGrid.origin(id, blocks.stream().map(CraftBlock::offset).toList());
        LongSet chunks = new LongOpenHashSet();
        List<Plots.Moved> moved = new ArrayList<>(blocks.size());
        for (CraftBlock block : blocks) {
            moved.add(new Plots.Moved(block.offset(), block.state(), null));
            chunks.add(PlotGrid.chunkKey(plotOrigin.offset(block.offset())));
        }
        Plots.write(plot, plotOrigin, moved);
        craft.start(origin, owner, id, plotOrigin, chunks);
        if (!level.addFreshEntity(craft) || !physics.bind(craft)) {
            craft.discard();
            return null;
        }
        NeoForge.EVENT_BUS.post(new dev.aerolith.api.AerolithEvents.CraftAssembledEvent(level, InternalApi.handle(craft), null));
        return craft;
    }

    static boolean dock(ServerLevel level, ServerPlayer player, CraftEntity craft) {
        DephysicalizeResult result = dock(level, player, craft, false);
        switch (result.status()) {
            case RESTORED -> AssemblerItem.message(player, "recovered");
            case INVALID_CRAFT, BUSY, FAILED -> AssemblerItem.message(player, "failed");
            case OCCUPIED -> AssemblerItem.message(player, "occupied");
            case NOT_PARKED -> AssemblerItem.message(player, "stationary");
            case OBSTRUCTED -> AssemblerItem.at(player, "obstructed", result.position());
            case UNLOADED -> AssemblerItem.at(player, "unloaded", result.position());
            case PERMISSION_DENIED -> {
                if (result.position() == null) AssemblerItem.message(player, "owner");
                else AssemblerItem.at(player, "permission", result.position());
            }
            default -> { }
        }
        return result.succeeded();
    }

    static DephysicalizeResult dephysicalize(ServerLevel level, ServerPlayer player, CraftEntity craft) {
        return dock(level, player, craft, true);
    }

    private static DephysicalizeResult dock(ServerLevel level, ServerPlayer player, CraftEntity craft, boolean strict) {
        if (DOCKING.isBound()) return result(Status.BUSY);
        return ScopedValue.where(DOCKING, true).call(() -> prepareDock(level, player, craft, strict));
    }

    private static DephysicalizeResult prepareDock(ServerLevel level, ServerPlayer player, CraftEntity craft, boolean strict) {
        if (craft.isRemoved() || craft.level() != level || player.level() != level) return result(Status.INVALID_CRAFT);
        if (!craft.canEdit(player)) return result(Status.PERMISSION_DENIED);
        if (strict) {
            var guard = parked(craft);
            if (guard != null) return result(guard);
        }
        if (NeoForge.EVENT_BUS.post(new dev.aerolith.api.AerolithEvents.CraftDisassembleEvent(
                level, InternalApi.handle(craft), player)).isCanceled()) return result(Status.VETOED);
        if (craft.isVehicle()) return result(Status.OCCUPIED);
        if (strict) {
            var guard = parked(craft);
            if (guard != null) return result(guard);
        } else if (craft.speed() > 0.6 || craft.spin() > 0.45) {
            return result(Status.NOT_PARKED);
        }
        ServerLevel plot = craft.plotLevel();
        if (plot == null || craft.hull() == null) return result(Status.INVALID_CRAFT);
        // Existing pending plot edits must be reflected in the hull and synchronized before copying.
        craft.settle();
        if (craft.isRemoved() || craft.hull() == null) return result(Status.INVALID_CRAFT);
        if (strict && craft.floodCompartments != null && craft.floodCompartments.hasFill()) return result(Status.LOOSE_FLUID);
        if (strict && craft.extraMass() != 0.0) return result(Status.EXTRA_MASS);

        Vec3 origin = craft.position();
        var orientation = craft.orientation(1.0f);
        BlockPos anchor = dockingAnchor(craft);
        Rotation rotation = dockingRotation(craft);
        if (strict && (!quarterTurnAligned(orientation, rotation)
                || !(origin.distanceToSqr(Vec3.atCenterOf(anchor)) <= MAX_CELL_SNAP * MAX_CELL_SNAP))) {
            return new DephysicalizeResult(Status.MISALIGNED, anchor);
        }
        List<Change> placements = new ArrayList<>();
        List<Plots.Moved> sources = strict ? new ArrayList<>() : List.of();
        for (var cell : craft.cells().entrySet()) {
            BlockPos offset = cell.getKey();
            BlockPos pos = anchor.offset(offset.rotate(rotation));
            if (CraftEntity.isFluid(cell.getValue())) {
                // Legacy recovery leaves plot fluid behind. Strict conversion will never silently discard it.
                if (strict) return new DephysicalizeResult(Status.LOOSE_FLUID, pos);
                continue;
            }
            if (strict) {
                Vec3 local = new Vec3(offset.getX(), offset.getY(), offset.getZ());
                Vec3 actual = origin.add(Hull.rotate(orientation, local));
                if (!(actual.distanceToSqr(Vec3.atCenterOf(pos)) <= MAX_CELL_SNAP * MAX_CELL_SNAP)) {
                    return new DephysicalizeResult(Status.MISALIGNED, pos);
                }
            }
            Status access = availability(level, player, pos);
            if (access != null) return new DephysicalizeResult(access, pos);
            if (strict && ((Plots.isPlot(level) && Plots.inGrid(pos))
                    || (pos.getX() & 15) == 0 && !WorldPhysics.chunkLoaded(level, pos.west())
                    || (pos.getX() & 15) == 15 && !WorldPhysics.chunkLoaded(level, pos.east())
                    || (pos.getZ() & 15) == 0 && !WorldPhysics.chunkLoaded(level, pos.north())
                    || (pos.getZ() & 15) == 15 && !WorldPhysics.chunkLoaded(level, pos.south()))) {
                return new DephysicalizeResult(Status.UNLOADED, pos);
            }
            BlockState prior = level.getBlockState(pos);
            BlockState restored = cell.getValue().rotate(rotation);
            if (!prior.isAir()
                    || strict && HullCollisions.overlapsCraft(level, new AABB(pos).deflate(0.01), craft)
                    || !Materials.fenceLike(restored) && obstructed(level, craft, pos, restored)) {
                return new DephysicalizeResult(Status.OBSTRUCTED, pos);
            }
            Plots.Moved source = Plots.capture(plot, craft.plotPos(offset), offset);
            if (strict) {
                if (source.state() != cell.getValue() || source.state().hasBlockEntity() != (source.entity() != null)) {
                    return new DephysicalizeResult(Status.FAILED, pos);
                }
                sources.add(source);
            }
            placements.add(new Change(pos, prior, restored, null, source.entity()));
        }
        placements.sort(Comparator.comparingInt(change -> Materials.hasCollision(change.after()) ? 0 : 1));
        BooleanSupplier verify = strict ? () -> {
            // Placement listeners may interact with the source. Never discard newer data than we copied.
            if (parked(craft) != null || craft.level() != level || craft.plotLevel() != plot || craft.extraMass() != 0.0
                    || craft.floodCompartments != null && craft.floodCompartments.hasFill()
                    || !origin.equals(craft.position()) || !orientation.equals(craft.orientation(1.0f))
                    || craft.cells().size() != sources.size()) return false;
            for (Plots.Moved source : sources) {
                BlockPos from = craft.plotPos(source.offset());
                if (plot.getBlockState(from) != source.state()
                        || !Objects.equals(Plots.capture(plot, from, source.offset()).entity(), source.entity())) return false;
            }
            return true;
        } : null;
        if (placements.isEmpty()) return result(Status.INVALID_CRAFT);
        DephysicalizeResult failure;
        docking = true;
        try {
            failure = replace(level, placements, player, craft, verify);
        } finally {
            docking = false;
        }
        if (failure != null) return failure;
        craft.discard();
        notifyNeighbors(level, placements);
        return result(Status.RESTORED);
    }

    private static DephysicalizeResult result(Status status) {
        return new DephysicalizeResult(status, null);
    }

    private static Status parked(CraftEntity craft) {
        if (craft.isRemoved() || craft.hull() == null) return Status.INVALID_CRAFT;
        if (craft.isVehicle()) return Status.OCCUPIED;
        // An anchored craft has no in-flight native pose and cannot receive queued forces.
        if (!craft.anchored() || craft.staffHolder() >= 0) return Status.NOT_PARKED;
        return null;
    }

    private static boolean quarterTurnAligned(org.joml.Quaternionf orientation, Rotation rotation) {
        float angle = switch (rotation) {
            case COUNTERCLOCKWISE_90 -> (float) (Math.PI / 2);
            case CLOCKWISE_90 -> (float) (-Math.PI / 2);
            case CLOCKWISE_180 -> (float) Math.PI;
            default -> 0;
        };
        return Math.abs(new org.joml.Quaternionf().rotateY(angle).dot(orientation)) >= MIN_QUARTER_TURN_DOT;
    }

    static BlockPos dockingAnchor(CraftEntity craft) {
        // At a half-block surface the center sits on the snapping tie, slightly below it under contact slop.
        return BlockPos.containing(craft.position().add(0, 0.075, 0));
    }

    private static Rotation dockingRotation(CraftEntity craft) {
        var rotation = craft.orientation(1.0f);
        Vec3 forward = Hull.rotate(rotation, new Vec3(0, 0, 1));
        if (Math.hypot(forward.x, forward.z) < 0.15) {
            Vec3 right = Hull.rotate(rotation, new Vec3(1, 0, 0));
            forward = new Vec3(-right.z, 0, right.x);
        }
        int quarterTurns = Math.floorMod((int) Math.round(Math.atan2(forward.x, forward.z) / (Math.PI / 2)), 4);
        return switch (quarterTurns) {
            case 1 -> Rotation.COUNTERCLOCKWISE_90;
            case 2 -> Rotation.CLOCKWISE_180;
            case 3 -> Rotation.CLOCKWISE_90;
            default -> Rotation.NONE;
        };
    }

    private static boolean accessible(ServerLevel level, ServerPlayer player, BlockPos pos) {
        Status denied = availability(level, player, pos);
        if (denied != null) AssemblerItem.at(player, denied == Status.UNLOADED ? "unloaded" : "permission", pos);
        return denied == null;
    }

    private static Status availability(ServerLevel level, ServerPlayer player, BlockPos pos) {
        if (!WorldPhysics.chunkLoaded(level, pos) || level.isOutsideBuildHeight(pos)) return Status.UNLOADED;
        if (!player.getAbilities().mayBuild || !level.getWorldBorder().isWithinBounds(pos)
                || !level.mayInteract(player, pos) || !player.mayUseItemAt(pos, Direction.UP, player.getMainHandItem())) {
            return Status.PERMISSION_DENIED;
        }
        return null;
    }

    private static boolean load(ServerLevel level, BlockPos pos, CompoundTag tag) {
        BlockEntity entity = level.getBlockEntity(pos);
        if (entity == null || !Objects.equals(BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(entity.getType()).toString(),
                tag.getStringOr("id", ""))) return false;
        entity.loadWithComponents(net.minecraft.world.level.storage.TagValueInput.create(
                net.minecraft.util.ProblemReporter.DISCARDING, level.registryAccess(), tag));
        entity.setChanged();
        return true;
    }

    private static boolean obstructed(ServerLevel level, CraftEntity craft, BlockPos pos, BlockState placed) {
        List<AABB> shapes = Materials.entityBoxes(placed);
        if (shapes.isEmpty()) shapes = Materials.boxes(placed);
        return shapes.stream().anyMatch(box -> !level.getEntities(craft, box.move(pos).deflate(0.001),
                entity -> !entity.isSpectator() && (entity instanceof LivingEntity || entity instanceof CraftEntity)).isEmpty());
    }

    /** Null on success; on interruption restores every block we still own, including its block entity. */
    private static DephysicalizeResult replace(ServerLevel level, List<Change> plan, ServerPlayer placing,
            CraftEntity craft, BooleanSupplier verifySource) {
        if (level.captureBlockSnapshots) return result(Status.BUSY);
        int written = 0;
        boolean committed = false;
        Change inFlight = null;
        List<BlockSnapshot> checkpoints = placing == null ? List.of() : new ArrayList<>(plan.size());
        try {
            for (Change change : plan) {
                if (level.getBlockState(change.pos) != change.before) return new DephysicalizeResult(Status.OBSTRUCTED, change.pos);
                if (placing != null) checkpoints.add(BlockSnapshot.create(level.dimension(), level, change.pos));
                inFlight = change;
                // A block entity is removed before its block so that a chest does not drop what it holds.
                if (change.beforeEntity != null) level.removeBlockEntity(change.pos);
                if (!level.setBlock(change.pos, change.after, QUIET)) return new DephysicalizeResult(Status.FAILED, change.pos);
                inFlight = null;
                written++;
                if (change.afterEntity != null && !load(level, change.pos, change.afterEntity)) {
                    return new DephysicalizeResult(Status.FAILED, change.pos);
                }
            }
            if (placing != null) {
                List<Integer> fences = new ArrayList<>();
                for (int i = 0; i < plan.size(); i++) if (Materials.fenceLike(plan.get(i).after)) fences.add(i);
                fences.sort(Comparator.<Integer>comparingInt(i -> plan.get(i).pos.getY()).reversed());
                for (int i : fences) {
                    Change change = plan.get(i);
                    BlockState connected = Plots.connectedFenceState(level, change.pos, change.after);
                    if (obstructed(level, craft, change.pos, connected)) {
                        return new DephysicalizeResult(Status.OBSTRUCTED, change.pos);
                    }
                    if (connected != change.after) {
                        if (!level.setBlock(change.pos, connected, QUIET)) return new DephysicalizeResult(Status.FAILED, change.pos);
                        plan.set(i, new Change(change.pos, change.before, connected, change.beforeEntity, change.afterEntity));
                    }
                }
                for (BlockSnapshot snapshot : checkpoints) {
                    BlockState against = level.getBlockState(snapshot.getPos().below());
                    if (NeoForge.EVENT_BUS.post(new BlockEvent.EntityPlaceEvent(snapshot, against, placing)).isCanceled()) {
                        return new DephysicalizeResult(Status.VETOED, snapshot.getPos());
                    }
                }
            }
            for (Change change : plan) {
                if (level.getBlockState(change.pos) != change.after) return new DephysicalizeResult(Status.OBSTRUCTED, change.pos);
            }
            if (verifySource != null) for (Change change : plan) {
                if (!change.after.canSurvive(level, change.pos)) {
                    return new DephysicalizeResult(Status.UNSUPPORTED_BLOCK, change.pos);
                }
                if (change.afterEntity != null && !sameSavedEntity(level, change)) {
                    return new DephysicalizeResult(Status.FAILED, change.pos);
                }
            }
            if (verifySource != null && !verifySource.getAsBoolean()) return result(Status.FAILED);
            committed = true;
            return null;
        } catch (RuntimeException failure) {
            Aerolith.LOG.warn("Aerolith rolled back an interrupted structure transfer", failure);
            return result(Status.FAILED);
        } finally {
            if (!committed) {
                if (inFlight != null && inFlight.beforeEntity != null && level.getBlockState(inFlight.pos) == inFlight.before) {
                    // Its block entity was taken off but the block never changed; asking for it makes a fresh one.
                    load(level, inFlight.pos, inFlight.beforeEntity);
                }
                for (int i = written - 1; i >= 0; i--) {
                    Change change = plan.get(i);
                    if (level.getBlockState(change.pos) == change.after) {
                        if (change.afterEntity != null) level.removeBlockEntity(change.pos);
                        if (!level.setBlock(change.pos, change.before, QUIET)) {
                            Aerolith.LOG.error("Could not roll back Aerolith block at {}", change.pos);
                        } else if (change.beforeEntity != null) {
                            load(level, change.pos, change.beforeEntity);
                        }
                    }
                }
            }
        }
    }

    private static boolean sameSavedEntity(ServerLevel level, Change change) {
        BlockEntity restored = level.getBlockEntity(change.pos);
        if (restored == null) return false;
        CompoundTag actual = restored.saveWithFullMetadata(level.registryAccess());
        // The entity's location belongs to the new world cell; all other fields and components must round trip.
        CompoundTag expected = change.afterEntity.copy();
        expected.putInt("x", change.pos.getX());
        expected.putInt("y", change.pos.getY());
        expected.putInt("z", change.pos.getZ());
        return expected.equals(actual);
    }

    private static void notifyNeighbors(ServerLevel level, List<Change> plan) {
        for (Change change : plan) {
            level.markAndNotifyBlock(change.pos, level.getChunkAt(change.pos), change.before, level.getBlockState(change.pos), Block.UPDATE_NEIGHBORS, 512);
        }
    }
}
