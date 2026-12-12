package dev.aerolith.api;

import javax.annotation.Nullable;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

/**
 * An immutable, server-authoritative frame of a craft's last accepted native physics pose.
 * World coordinates and velocities use metres (one block), seconds and radians. Data is
 * historical: no prediction, terrain lookup, physics wait, or client interpolation is used.
 *
 * @param step per-dimension sequence number of the fixed 0.05 s simulated step
 * @param sampledGameTick server game tick when the worker was scheduled
 * @param acceptedGameTick server game tick when the pose was applied to the craft
 * @param centerOfMass world-space center of mass
 * @param rotation local-to-world rotation
 * @param linearVelocityMetersPerSecond world-space linear velocity at the center of mass
 * @param angularVelocityRadiansPerSecond world-space angular velocity
 * @param estimatedProperAccelerationMetersPerSecondSquared center-of-mass velocity change
 *        per simulated second minus gravity (endpoint average for radial fields); null when
 *        consecutive compatible samples are unavailable. This is a one-step average, not
 *        a peak load, force measurement, or an accelerometer away from the center of mass.
 *        Contacts, drag, applied impulses, and simulation limits can affect the estimate.
 * @param ambientWind wind used by the sampled step, with air density evaluated at the sampled
 *        center of mass; in vacuum the vector is zero
 * @param asleep whether the native body was sleeping at the end of the sampled step
 */
public record FlightTelemetry(
        long step, long sampledGameTick, long acceptedGameTick,
        Vec3 centerOfMass, Rotation rotation,
        Vec3 linearVelocityMetersPerSecond, Vec3 angularVelocityRadiansPerSecond,
        @Nullable Vec3 estimatedProperAccelerationMetersPerSecondSquared,
        WindSample ambientWind, boolean asleep) {
    private static final double STANDARD_GRAVITY = 9.80665;

    /** Immutable quaternion components; use {@link #orientation()} for a fresh mutable JOML quaternion. */
    public record Rotation(float x, float y, float z, float w) {}

    public Quaternionf orientation() {
        return new Quaternionf(rotation.x(), rotation.y(), rotation.z(), rotation.w());
    }

    public double speedMetersPerSecond() {
        return linearVelocityMetersPerSecond.length();
    }

    public double spinRadiansPerSecond() {
        return angularVelocityRadiansPerSecond.length();
    }

    /** Magnitude of the estimated center-of-mass load in standard g, or NaN if unavailable. */
    public double estimatedLoadFactorG() {
        Vec3 acceleration = estimatedProperAccelerationMetersPerSecondSquared;
        return acceleration == null ? Double.NaN : acceleration.length() / STANDARD_GRAVITY;
    }

    /**
     * Age of the sampled state in game ticks; pass the current game time of the craft's
     * dimension. This includes any worker backlog, even for a pose that was just accepted.
     */
    public long ageTicks(long currentGameTick) {
        return Math.max(0, currentGameTick - sampledGameTick);
    }

    /** Ticks since acceptance, including ticks without pose updates for sleeping bodies. */
    public long acceptanceAgeTicks(long currentGameTick) {
        return Math.max(0, currentGameTick - acceptedGameTick);
    }
}
