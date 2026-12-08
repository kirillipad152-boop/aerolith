package dev.aerolith.api;

import java.util.Objects;

import net.minecraft.world.phys.Vec3;

/**
 * Ambient wind at a point in the game world. Velocity is in world coordinates, in m/s (blocks/s),
 * and points in the direction the air moves. Density is in kg/m³.
 */
public record WindSample(Vec3 velocityMetersPerSecond, double airDensityKgPerCubicMeter) {
    public static final WindSample VACUUM = new WindSample(Vec3.ZERO, 0);

    public WindSample {
        Objects.requireNonNull(velocityMetersPerSecond, "velocityMetersPerSecond");
        if (!finite(velocityMetersPerSecond) || !Double.isFinite(airDensityKgPerCubicMeter)
                || airDensityKgPerCubicMeter < 0) {
            throw new IllegalArgumentException("Expected finite wind and non-negative finite air density");
        }
        if (airDensityKgPerCubicMeter == 0) velocityMetersPerSecond = Vec3.ZERO;
    }

    /** Wind speed in m/s, including any vertical component. */
    public double speedMetersPerSecond() {
        return magnitude(velocityMetersPerSecond);
    }

    /**
     * Speed of the wind perpendicular to a nonzero world-space axis, in m/s.
     * For a vertical in-game launch, pass (0, 1, 0). The axis need not be normalized.
     */
    public double crosswindMetersPerSecond(Vec3 axis) {
        Objects.requireNonNull(axis, "axis");
        if (!finite(axis)) throw new IllegalArgumentException("Wind axis must be finite and nonzero");
        double scale = Math.max(Math.abs(axis.x), Math.max(Math.abs(axis.y), Math.abs(axis.z)));
        if (scale == 0) throw new IllegalArgumentException("Wind axis must be finite and nonzero");
        Vec3 scaled = new Vec3(axis.x / scale, axis.y / scale, axis.z / scale);
        return magnitude(velocityMetersPerSecond.cross(scaled.scale(1 / magnitude(scaled))));
    }

    private static double magnitude(Vec3 v) {
        return Math.hypot(Math.hypot(v.x, v.y), v.z);
    }

    private static boolean finite(Vec3 v) {
        return Double.isFinite(v.x) && Double.isFinite(v.y) && Double.isFinite(v.z);
    }
}
