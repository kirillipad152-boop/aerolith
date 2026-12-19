package dev.aerolith.api;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import dev.aerolith.InternalApi;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.phys.Vec3;

/** Experimental server-thread articulation for two independently owned Minecraft craft. */
public final class MechanicalJoints {
    private MechanicalJoints() {}

    public sealed interface Spec permits Hinge, Suspension {}

    /**
     * The captured orientation is angle zero. Use {@link #free()} for unlimited rotation. For a
     * limited hinge pass signed radians in [-pi, pi], containing zero and allowing nonzero travel.
     */
    public record Hinge(boolean limited, double lowerRadians, double upperRadians) implements Spec {
        public Hinge {
            if (limited) limits(lowerRadians, upperRadians, Math.PI);
            else if (lowerRadians != 0 || upperRadians != 0) throw new IllegalArgumentException("free hinge has no stops");
        }
        public static Hinge free() { return new Hinge(false, 0, 0); }
        public static Hinge limited(double lower, double upper) { return new Hinge(true, lower, upper); }
    }

    /**
     * Prismatic guide, not a rope: only translation along its axis is free. Signed stops are
     * metres relative to the capture position (one block = one metre). The spring returns there;
     * stiffness is N/m, damping N·s/m. Rotation is locked. Defaults are illustrative, not universal.
     */
    public record Suspension(double lowerMeters, double upperMeters, double stiffness, double damping) implements Spec {
        public static final Suspension DEFAULT = new Suspension(-0.5, 0.5, 20_000, 2_000);
        public Suspension {
            limits(lowerMeters, upperMeters, 8);
            if (!(stiffness > 0 && stiffness <= 1e9 && damping >= 0 && damping <= 1e8)) {
                throw new IllegalArgumentException("expected 0 < stiffness <= 1e9 and 0 <= damping <= 1e8");
            }
        }
    }

    public enum Status {
        ATTACHED, INVALID_CRAFT, ANCHOR_OUTSIDE_HULL, INACTIVE, ALREADY_CONNECTED,
        GAP_TOO_LARGE, MOVING_TOO_FAST, ENGINE_UNAVAILABLE
    }

    /** Server-thread token. Release is idempotent; removal, unload or body replacement also invalidates the token. */
    public interface Link {
        UUID firstCraft();
        UUID secondCraft();
        boolean isEngaged();
        boolean release();
    }

    public record Result(Status status, Optional<Link> link) {}

    /**
     * Attach two nearby local anchors without snapping either body. The axis is expressed in the FIRST
     * craft's local coordinates; sign is relative motion of the second body along/about that axis.
     * Both anchors must lie on or very near their respective hull, with a world gap <=0.25 m.
     * The common pivot is the midpoint. Relative anchor speed must be at most 1.5 m/s and relative spin
     * at most 0.5 rad/s at installation. Requires two active craft in the same level. Rechecks fresh poses;
     * may wait for the current physics step. Refuses closed loops including fixed docking links.
     * The add-on owns permissions, placement, saving intent and reattachment. Ordinary collisions stay enabled.
     */
    public static Result tryAttach(ServerLevel level, CraftHandle first, Vec3 firstAnchor, CraftHandle second,
            Vec3 secondAnchor, Vec3 firstLocalAxis, Spec spec) {
        Objects.requireNonNull(level); Objects.requireNonNull(first); Objects.requireNonNull(second); Objects.requireNonNull(spec);
        finite(firstAnchor); finite(secondAnchor); finite(firstLocalAxis);
        double n = Math.hypot(Math.hypot(firstLocalAxis.x, firstLocalAxis.y), firstLocalAxis.z);
        if (!(n >= 1e-9 && n <= 1e9)) throw new IllegalArgumentException("invalid mechanical joint axis");
        return InternalApi.tryAttachJoint(level, first, firstAnchor, second, secondAnchor, firstLocalAxis.scale(1/n), spec);
    }

    /** Includes mechanical and fixed docking constraints. Server thread only. */
    public static boolean isLinked(CraftHandle craft) {
        return InternalApi.isMechanicallyLinked(Objects.requireNonNull(craft));
    }

    private static void limits(double min, double max, double bound) {
        if (!(min >= -bound && min <= 0 && max >= 0 && max <= bound && min < max)) {
            throw new IllegalArgumentException("signed stops must include zero, allow movement and fit +/-" + bound);
        }
    }
    private static void finite(Vec3 p) {
        Objects.requireNonNull(p);
        if (!Double.isFinite(p.x) || !Double.isFinite(p.y) || !Double.isFinite(p.z)) {
            throw new IllegalArgumentException("nonfinite joint geometry");
        }
    }
}
