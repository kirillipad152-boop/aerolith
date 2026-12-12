package dev.aerolith.api;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import net.minecraft.world.phys.Vec3;

/** Experimental types for joining two Minecraft craft with a live physical constraint. */
public final class Docking {
    private Docking() {}

    /**
     * Port in the craft's local block coordinates, with the normal facing outward and right-angle up axis.
     * The vectors are normalized if necessary. Opposing normals and matching up axes make an aligned pair.
     */
    public record Port(Vec3 point, Vec3 outward, Vec3 up) {
        public Port {
            finite(point, "point");
            outward = unit(outward, "outward");
            up = unit(up, "up");
            double dot = outward.dot(up);
            if (Math.abs(dot) > 1e-6) throw new IllegalArgumentException("port axes must be perpendicular");
            up = unit(up.subtract(outward.scale(dot)), "up");
        }

        private static Vec3 unit(Vec3 vector, String name) {
            finite(vector, name);
            double size = Math.hypot(Math.hypot(vector.x, vector.y), vector.z);
            if (!(size >= 1e-9 && size <= 1e9)) throw new IllegalArgumentException(name + " is not a valid axis");
            return vector.scale(1.0 / size);
        }

        private static void finite(Vec3 vector, String name) {
            Objects.requireNonNull(vector, name);
            if (!Double.isFinite(vector.x) || !Double.isFinite(vector.y) || !Double.isFinite(vector.z)) {
                throw new IllegalArgumentException(name + " must be finite");
            }
        }
    }

    /** Relative point velocity is the second port's velocity minus the first's, including angular motion. */
    public record Sample(Vec3 firstPoint, Vec3 secondPoint, Vec3 relativeVelocityMetersPerSecond,
            double closingSpeedMetersPerSecond, double frameErrorRadians, double relativeSpinRadiansPerSecond) {
        public double gapMeters() { return firstPoint.distanceTo(secondPoint); }
        public double relativeSpeedMetersPerSecond() { return relativeVelocityMetersPerSecond.length(); }
    }

    /** Add-ons may tighten, but not loosen, these engineering limits for the in-game rigid capture. */
    public record Limits(double maxGapMeters, double maxSpeedMetersPerSecond, double maxFrameErrorRadians,
            double maxSpinRadiansPerSecond) {
        public static final Limits DEFAULT = new Limits(0.10, 0.30, Math.toRadians(8), 0.30);

        public Limits {
            range(maxGapMeters, 0.25, "maximum gap");
            range(maxSpeedMetersPerSecond, 1.5, "maximum relative point speed");
            range(maxFrameErrorRadians, Math.toRadians(30), "maximum orientation error");
            range(maxSpinRadiansPerSecond, 0.50, "maximum relative spin");
        }

        private static void range(double value, double maximum, String name) {
            if (!(value >= 0.0 && value <= maximum)) {
                throw new IllegalArgumentException(name + " must be in [0, " + maximum + "]");
            }
        }
    }

    public enum Status {
        CAPTURED, INVALID_CRAFT, PORT_OUTSIDE_HULL, INACTIVE, ALREADY_CONNECTED,
        GAP_TOO_LARGE, MOVING_TOO_FAST, MISALIGNED, SPINNING_TOO_FAST, ENGINE_UNAVAILABLE
    }

    /** The fresh measurement is available for both accepted and kinematically rejected requests. */
    public record Result(Status status, Optional<Sample> sample, Optional<Link> link) {}

    /** Live server-thread handle. A link is not saved and does not join plots or change ownership. */
    public interface Link {
        UUID firstCraft();
        UUID secondCraft();
        boolean isEngaged();

        /** Undock without a separation impulse; returns false if already released. */
        boolean release();
    }
}
