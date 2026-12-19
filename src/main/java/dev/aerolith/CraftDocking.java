package dev.aerolith;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import dev.aerolith.api.Docking;
import dev.aerolith.api.MechanicalJoints;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaterniond;
import org.joml.Vector3d;

/** Server-thread registry for live, nonpersistent craft-to-craft joints. */
final class CraftDocking {
    private final WorldPhysics physics;
    private final Map<CraftEntity, LinkedHashSet<Link>> links = new IdentityHashMap<>();

    CraftDocking(WorldPhysics physics) {
        this.physics = physics;
    }

    static boolean isDocked(CraftEntity craft) {
        return craft.level() instanceof ServerLevel level && WorldPhysics.isDocked(level, craft);
    }

    static boolean isLinked(CraftEntity craft) {
        return craft.level() instanceof ServerLevel level && WorldPhysics.isLinked(level, craft);
    }

    boolean hasDock(CraftEntity craft) {
        var set = links.get(craft);
        if (set != null) for (Link link : set) if (link.fixedDock) return true;
        return false;
    }

    boolean contains(CraftEntity craft) {
        return links.containsKey(craft);
    }

    /** Reject cycles instead of adding redundant 6-DOF constraints to a physical assembly. */
    boolean connected(CraftEntity first, CraftEntity second) {
        if (!contains(first) || !contains(second)) return false;
        var seen = Collections.newSetFromMap(new IdentityHashMap<CraftEntity, Boolean>());
        var next = new ArrayDeque<CraftEntity>();
        next.add(first);
        seen.add(first);
        while (!next.isEmpty()) {
            CraftEntity here = next.removeFirst();
            for (Link link : links.get(here)) {
                CraftEntity there = link.first == here ? link.second : link.first;
                if (there == second) return true;
                if (seen.add(there)) next.addLast(there);
            }
        }
        return false;
    }

    Docking.Link add(CraftEntity first, CraftEntity second, long nativeId) {
        return register(first, second, nativeId, true);
    }

    MechanicalJoints.Link addMechanical(CraftEntity first, CraftEntity second, long nativeId) {
        return register(first, second, nativeId, false);
    }

    private Link register(CraftEntity first, CraftEntity second, long nativeId, boolean fixedDock) {
        Link link = new Link(this, first, second, nativeId, fixedDock);
        links.computeIfAbsent(first, ignored -> new LinkedHashSet<>()).add(link);
        links.computeIfAbsent(second, ignored -> new LinkedHashSet<>()).add(link);
        return link;
    }

    void removeFor(CraftEntity craft) {
        var set = links.get(craft);
        if (set != null) for (Link link : List.copyOf(set)) remove(link);
    }

    void clear() {
        for (var set : links.values()) for (Link link : set) link.forget();
        links.clear();
    }

    private boolean remove(Link link) {
        physics.requireDockingThread();
        CraftEntity first = link.first, second = link.second;
        if (first == null || second == null) return false;
        for (CraftEntity craft : List.of(first, second)) {
            var set = links.get(craft);
            set.remove(link);
            if (set.isEmpty()) links.remove(craft);
        }
        link.forget();
        physics.releaseDock(link.nativeId, first, second);
        return true;
    }

    private static final class Link implements Docking.Link, MechanicalJoints.Link {
        private final boolean fixedDock;
        private final long nativeId;
        private final UUID firstId, secondId;
        private CraftDocking registry;
        private CraftEntity first, second;

        Link(CraftDocking registry, CraftEntity first, CraftEntity second, long nativeId, boolean fixedDock) {
            this.fixedDock = fixedDock;
            this.registry = registry;
            this.first = first;
            this.second = second;
            this.nativeId = nativeId;
            this.firstId = first.getUUID();
            this.secondId = second.getUUID();
        }

        void forget() {
            registry = null;
            first = null;
            second = null;
        }

        @Override public UUID firstCraft() { return firstId; }
        @Override public UUID secondCraft() { return secondId; }
        @Override public boolean isEngaged() { return registry != null; }
        @Override public boolean release() {
            return registry != null && registry.remove(this);
        }
    }

    static boolean validPair(ServerLevel level, CraftEntity first, CraftEntity second) {
        return first != second && first.level() == level && second.level() == level
                && first.isAddedToLevel() && second.isAddedToLevel() && !first.isRemoved() && !second.isRemoved()
                && first.hull() != null && second.hull() != null;
    }

    static boolean portInReach(CraftEntity entity, Docking.Port port) {
        // Allow a port's mating plane just outside the rendered hull, not arbitrary remote tethers.
        var box = entity.hull().localBounds.inflate(0.75);
        return box.contains(port.point());
    }

    static Docking.Result result(Docking.Status status, Docking.Sample sample, Docking.Link link) {
        return new Docking.Result(status, Optional.ofNullable(sample), Optional.ofNullable(link));
    }

    static Docking.Status gate(Docking.Sample sample, Docking.Limits limits) {
        if (!(sample.gapMeters() <= limits.maxGapMeters())) return Docking.Status.GAP_TOO_LARGE;
        if (!(sample.relativeSpeedMetersPerSecond() <= limits.maxSpeedMetersPerSecond())) return Docking.Status.MOVING_TOO_FAST;
        if (!(sample.frameErrorRadians() <= limits.maxFrameErrorRadians())) return Docking.Status.MISALIGNED;
        if (!(sample.relativeSpinRadiansPerSecond() <= limits.maxSpinRadiansPerSecond())) return Docking.Status.SPINNING_TOO_FAST;
        return Docking.Status.CAPTURED;
    }

    record Pose(Vec3 origin, Quaterniond orientation, Vec3 linearVelocity, Vec3 spin, Vec3 centerOfMass) {
        static Pose cached(CraftEntity craft) {
            return new Pose(craft.position(), new Quaterniond(craft.orientation(1.0F)).normalize(),
                    craft.comVelocity(), craft.angularVelocity(), craft.worldCenterOfMass());
        }

        static Pose nativeState(double[] data, int i) {
            return new Pose(vector(data, i),
                    new Quaterniond(data[i+3], data[i+4], data[i+5], data[i+6]).normalize(),
                    vector(data, i+7), vector(data, i+10), vector(data, i+13));
        }

        private static Vec3 vector(double[] data, int i) {
            return new Vec3(data[i], data[i+1], data[i+2]);
        }

        Vec3 rotate(Vec3 vector) {
            var transformed = orientation.transform(new Vector3d(vector.x, vector.y, vector.z));
            return new Vec3(transformed.x, transformed.y, transformed.z);
        }

        Vec3 pointVelocity(Vec3 point) {
            return linearVelocity.add(spin.cross(point.subtract(centerOfMass)));
        }
    }

    static Docking.Sample measure(Pose a, Docking.Port first, Pose b, Docking.Port second) {
        Vec3 pointA = a.origin.add(a.rotate(first.point())), pointB = b.origin.add(b.rotate(second.point()));
        Vec3 relativeVelocity = b.pointVelocity(pointB).subtract(a.pointVelocity(pointA));
        Vec3 normalA = a.rotate(first.outward()), normalB = b.rotate(second.outward());
        Vec3 upA = a.rotate(first.up()), upB = b.rotate(second.up());
        Vec3 acrossA = upA.cross(normalA), acrossB = upB.cross(normalB);
        // Trace of the rotation between two port frames after reversing B's outward face and across axis.
        double trace = -normalA.dot(normalB) + upA.dot(upB) - acrossA.dot(acrossB);
        double frameError = Math.acos(Math.max(-1, Math.min(1, (trace - 1) * 0.5)));
        Vec3 delta = pointB.subtract(pointA);
        double gap = delta.length();
        Vec3 line = gap > 1e-8 ? delta.scale(1.0 / gap) : normalA;
        return new Docking.Sample(pointA, pointB, relativeVelocity, -relativeVelocity.dot(line), frameError,
                b.spin.subtract(a.spin).length());
    }
}
