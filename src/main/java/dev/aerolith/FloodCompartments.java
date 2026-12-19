package dev.aerolith;

import java.util.ArrayList;
import javax.annotation.Nullable;
import dev.aerolith.api.CraftFlooding;
import net.minecraft.core.BlockPos;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.FluidTags;
import net.minecraft.world.phys.Vec3;

/** Internal bounded compartment tracker. Ordinary craft allocate none of this state. */
public final class FloodCompartments {
    private static final int LIMIT = 4, SIDE_LIMIT = 8, VOLUME_LIMIT = 256;
    private final ArrayList<Room> rooms = new ArrayList<>();
    private long installedOn;
    private boolean dirty;
    private boolean installedNonzero;

    private static ServerLevel level(CraftEntity craft) {
        if (craft == null || !(craft.level() instanceof ServerLevel level)) return null;
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Flooding requires the server thread");
        return !craft.isRemoved() && craft.hull() != null ? level : null;
    }

    private static final class Room {
        final BlockPos min, max, inlet;
        final double rate;
        final int capacity;
        double flooded;
        Hull checked;
        boolean open;
        double correction;

        Room(BlockPos min, BlockPos max, BlockPos inlet, double rate) {
            this.min = min.immutable(); this.max = max.immutable(); this.inlet = inlet.immutable(); this.rate = rate;
            capacity = (max.getX()-min.getX()+1) * (max.getY()-min.getY()+1) * (max.getZ()-min.getZ()+1);
        }

        boolean overlaps(Room other) {
            return min.getX() <= other.max.getX() && max.getX() >= other.min.getX()
                    && min.getY() <= other.max.getY() && max.getY() >= other.min.getY()
                    && min.getZ() <= other.max.getZ() && max.getZ() >= other.min.getZ();
        }

        /** Checked only at registration, on restoration or on a new collision hull. */
        boolean inspect(CraftEntity craft) {
            checked = craft.hull();
            boolean inletSealed = false;
            BlockPos.MutableBlockPos cursor = new BlockPos.MutableBlockPos();
            for (int y = min.getY()-1; y <= max.getY()+1; y++) {
                for (int z = min.getZ()-1; z <= max.getZ()+1; z++) {
                    for (int x = min.getX()-1; x <= max.getX()+1; x++) {
                        int outside = outside(x, min.getX(), max.getX()) + outside(y, min.getY(), max.getY())
                                + outside(z, min.getZ(), max.getZ());
                        if (outside > 1) continue; // corners/edges don't open a face-connected air space
                        cursor.set(x, y, z);
                        var block = craft.cells().get(cursor);
                        if (outside == 0) {
                            if (block != null && !block.isAir()) return false;
                        } else {
                            boolean sealed = block != null && Materials.sealsCavity(block);
                            if (cursor.equals(inlet)) inletSealed = sealed;
                            else if (!sealed) return false; // catastrophic/unmodelled second breach: vanilla fallback
                        }
                    }
                }
            }
            boolean nativeSealed = contains(craft.hull().cavities, min);
            if (inletSealed && !nativeSealed) return false; // e.g. core hull detector exceeded limits
            open = !nativeSealed;
            return true;
        }

        double factor() {
            // Native sealed cavities already supply 100% displacement. After an exterior breach they supply 0%.
            // Only apply the signed difference; never change collider drag, body mass or registered ballast.
            return (open ? 1.0 : 0.0) - flooded / capacity;
        }

        void write(double[] out, int i) {
            out[i] = (min.getX()+max.getX()) * .5; out[i+1] = (min.getY()+max.getY()) * .5;
            out[i+2] = (min.getZ()+max.getZ()) * .5; out[i+3] = (max.getX()-min.getX()+1) * .5;
            out[i+4] = (max.getY()-min.getY()+1) * .5; out[i+5] = (max.getZ()-min.getZ()+1) * .5;
            out[i+6] = correction;
        }
    }

    private static int outside(int n, int low, int high) { return n < low || n > high ? 1 : 0; }

    private static boolean contains(double[] cavities, BlockPos p) {
        for (int i = 0; i < cavities.length; i += 6) {
            if (Math.abs(p.getX()-cavities[i]) < cavities[i+3] && Math.abs(p.getY()-cavities[i+1]) < cavities[i+4]
                    && Math.abs(p.getZ()-cavities[i+2]) < cavities[i+5]) return true;
        }
        return false;
    }

    @Nullable private static Room room(BlockPos min, BlockPos max, BlockPos inlet, double rate) {
        if (min == null || max == null || inlet == null || !PlotGrid.validOffset(min) || !PlotGrid.validOffset(max)
                || !PlotGrid.validOffset(inlet) || !(rate > 0 && rate <= 100.0)) return null;
        int x = max.getX()-min.getX()+1, y = max.getY()-min.getY()+1, z = max.getZ()-min.getZ()+1;
        if (x < 1 || y < 1 || z < 1 || x > SIDE_LIMIT || y > SIDE_LIMIT || z > SIDE_LIMIT || x*y*z > VOLUME_LIMIT) return null;
        if (outside(inlet.getX(), min.getX(), max.getX()) + outside(inlet.getY(), min.getY(), max.getY())
                + outside(inlet.getZ(), min.getZ(), max.getZ()) != 1
                || inlet.getX() < min.getX()-1 || inlet.getX() > max.getX()+1
                || inlet.getY() < min.getY()-1 || inlet.getY() > max.getY()+1
                || inlet.getZ() < min.getZ()-1 || inlet.getZ() > max.getZ()+1) return null;
        return new Room(min, max, inlet, rate);
    }

    public static boolean track(CraftEntity craft, BlockPos min, BlockPos max, BlockPos inlet, double rate) {
        if (level(craft) == null || craft.needsSettling()) return false;
        Room room = room(min, max, inlet, rate);
        if (room == null || !room.inspect(craft) || room.open) return false;
        var wall = craft.cells().get(inlet); // an empty doorway into another sealed room isn't an intact hatch
        if (wall == null || !Materials.sealsCavity(wall)) return false;
        if (craft.floodCompartments == null) craft.floodCompartments = new FloodCompartments();
        return craft.floodCompartments.add(room);
    }

    private boolean add(Room room) {
        if (rooms.size() >= LIMIT || rooms.stream().anyMatch(room::overlaps)) return false;
        rooms.add(room); dirty = true;
        return true;
    }

    @Nullable private static Room find(CraftEntity craft, BlockPos min) {
        if (level(craft) == null || min == null || craft.floodCompartments == null) return null;
        for (Room room : craft.floodCompartments.rooms) if (room.min.equals(min)) return room;
        return null;
    }

    @Nullable public static CraftFlooding.State sample(CraftEntity craft, BlockPos min) {
        Room room = find(craft, min);
        return room == null ? null : new CraftFlooding.State(room.capacity, room.flooded, room.open, room.inlet, room.rate);
    }

    public static double pump(CraftEntity craft, BlockPos min, double volume) {
        Room room = find(craft, min);
        if (room == null || !Double.isFinite(volume) || volume <= 0) return 0;
        double drained = Math.min(volume, room.flooded);
        room.flooded -= drained;
        return drained;
    }

    public static boolean untrack(CraftEntity craft, BlockPos min) {
        Room room = find(craft, min);
        if (room == null) return false;
        craft.floodCompartments.rooms.remove(room); craft.floodCompartments.dirty = true;
        return true;
    }

    /** Returns false while that world chunk is unavailable. A readout must never request or generate terrain. */
    private static boolean wetAtInlet(ServerLevel level, CraftEntity craft, BlockPos inlet) {
        Vec3 point = craft.position().add(Hull.rotate(craft.orientation(1.0f), Vec3.atLowerCornerOf(inlet)));
        BlockPos p = BlockPos.containing(point);
        var chunk = level.getChunkSource().getChunkNow(p.getX() >> 4, p.getZ() >> 4);
        if (chunk == null) return false;
        var fluid = chunk.getFluidState(p);
        if (!fluid.is(FluidTags.WATER)) return false;
        return chunk.getFluidState(p.above()).is(FluidTags.WATER) || point.y - p.getY() < fluid.getOwnHeight();
    }

    /** Exactly once per scheduled fixed physics step, including parked craft. No catch-up on missed server ticks. */
    void advance(ServerLevel level, CraftEntity craft, long world, long body, double dt, boolean waterEnabled) {
        int count = 0;
        for (int i = rooms.size()-1; i >= 0; i--) {
            Room room = rooms.get(i);
            if (room.checked != craft.hull() && !room.inspect(craft)) { rooms.remove(i); dirty = true; continue; }
            if (waterEnabled && room.open && room.flooded < room.capacity && wetAtInlet(level, craft, room.inlet)) {
                room.flooded = Math.min(room.capacity, room.flooded + room.rate * dt);
            }
            double correction = room.factor();
            if (correction != room.correction) { room.correction = correction; dirty = true; }
            if (correction != 0.0) count++;
        }
        if (dirty || body != installedOn) {
            if (count != 0 || body == installedOn && installedNonzero) {
                double[] values = new double[7*count];
                int i = 0;
                for (Room room : rooms) if (room.correction != 0.0) { room.write(values, i); i += 7; }
                NativePhysics.setFloodDisplacement(world, body, values);
            }
            installedOn = body; installedNonzero = count != 0; dirty = false;
        }
        if (rooms.isEmpty()) craft.floodCompartments = null;
    }

    /** Whole rooms can follow a fragment without changing local offsets; a cut through a room drops its virtual water. */
    static void inherit(CraftEntity parent, CraftEntity child) {
        if (parent.floodCompartments == null) return;
        CompoundTag snapshot = new CompoundTag();
        parent.floodCompartments.save(snapshot);
        child.floodCompartments = load(child, snapshot);
    }

    boolean hasFill() {
        for (Room room : rooms) if (room.flooded > 0.0) return true;
        return false;
    }

    void save(CompoundTag tag) {
        if (rooms.isEmpty()) return;
        ListTag list = new ListTag();
        for (Room room : rooms) {
            CompoundTag saved = new CompoundTag();
            saved.putLong("Min", room.min.asLong()); saved.putLong("Max", room.max.asLong());
            saved.putLong("Inlet", room.inlet.asLong()); saved.putDouble("Rate", room.rate); saved.putDouble("Filled", room.flooded);
            list.add(saved);
        }
        tag.put("FloodRooms", list);
    }

    @Nullable static FloodCompartments load(CraftEntity craft, CompoundTag tag) {
        ListTag list = tag.getListOrEmpty("FloodRooms");
        if (list.isEmpty() || list.size() > LIMIT || craft.hull() == null) return null;
        var result = new FloodCompartments();
        for (int i = 0; i < list.size(); i++) {
            CompoundTag saved = list.getCompoundOrEmpty(i);
            if (!saved.contains("Min") || !saved.contains("Max") || !saved.contains("Inlet")) continue;
            Room room = room(BlockPos.of(saved.getLongOr("Min", 0)), BlockPos.of(saved.getLongOr("Max", 0)),
                    BlockPos.of(saved.getLongOr("Inlet", 0)), saved.getDoubleOr("Rate", Double.NaN));
            double fill = saved.getDoubleOr("Filled", Double.NaN);
            if (room == null || !(fill >= 0 && fill <= room.capacity) || !room.inspect(craft)) continue;
            room.flooded = fill;
            result.add(room);
        }
        return result.rooms.isEmpty() ? null : result;
    }

    private FloodCompartments() {}
}
