package dev.aerolith;

import dev.aerolith.gas.NativeGas;

final class NativePhysics {
    static {
        NativeGas.ensureLoaded();
    }

    private NativePhysics() {}

    static native long createWorld();
    static native void destroyWorld(long world);
    // Pose: origin xyz, quaternion xyzw, COM velocity xyz and world angular velocity xyz.
    // A box adds half extents, friction and restitution to its local center; -1 friction consumes its grid (X fastest, then Y, Z).
    // A mass adds half extents and density to its own; masses have no shape to collide with.
    static long addBody(long world, double[] state, double[] boxes, double[] frictionCells, double[] masses, double[] surfaces) {
        return addBodyWithCavities(world, state, boxes, frictionCells, masses, NO_MASSES, surfaces, NO_CAVITIES);
    }

    private static final double[] NO_CAVITIES = {};
    private static final double[] NO_MASSES = {};
    static final long[] NO_WATCHES = {};

    // {@code extra} is mass added on top of {@code masses}, as for {@link #setExtraMass}; the pose and velocity are those of the total.
    static native long addBodyWithCavities(long world, double[] state, double[] boxes, double[] frictionCells,
            double[] masses, double[] extra, double[] surfaces, double[] cavities);
    /** Sets the mass added on top of the hull's own: records of center, half extents and density, none to remove it. */
    static native void setExtraMass(long world, long body, double[] masses);
    // Signed cave displacement delta: up to 4 local center/half-extent/fraction records, never mass or drag.
    static native void setFloodDisplacement(long world, long body, double[] correction);
    static native void removeBody(long world, long body);
    // Two pose records, each followed by the world COM, independent of movement and sleep.
    static native double[] dockingState(long world, long first, long second);
    static native long addDock(long world, long first, long second, double x, double y, double z);
    static native long addMechanicalJoint(long world, long first, long second, int kind,
            double x, double y, double z, double ax, double ay, double az,
            double min, double max, double stiffness, double damping);
    static native void removeDock(long world, long dock);
    static native void setActive(long world, long body, boolean active);
    // Gravity tag and vector, planet radius and gravity, air density/reference altitude/scale, water density, optional vacuum altitude.
    static native void setLocalWinds(long world, boolean supportedWindSleep, double[] idsAndWind);
    static native void setEnvironment(long world, double[] configuration);
    static native void setFlightBounds(long world, double minX, double minY, double minZ, double maxX, double maxY, double maxZ);
    static native void setSpeedLimit(long world, long body, double metersPerSecond);
    static native void setLinearVelocity(long world, long body, double vx, double vy, double vz);
    static native void setThrottle(long world, long body, double throttle);
    static native void setControls(long world, long body, double pitch, double yaw, double roll);
    // How far the flaps are down, 0 to 1.
    static native void setFlaps(long world, long body, double flaps);
    static native void impulse(long world, long body, double ix, double iy, double iz);
    static native void staffPull(long world, long body, double ix, double iy, double iz, double qx, double qy, double qz, double qw);
    // World-space impulse applied at a world-space point: it adds torque by the lever arm to the COM change.
    static native void impulseAt(long world, long body, double ix, double iy, double iz, double px, double py, double pz);
    // The same spread over the coming tick, for what stands on the body; a still load leaves a body at rest alone.
    static native void loadAt(long world, long body, double ix, double iy, double iz, double px, double py, double pz, boolean still);
    static native void loadAtCenter(long world, long body, double ix, double iy, double iz);
    static native void wake(long world, long body);
    static native void setTerrain(long world, long key, double[] boxes);
    static native void setWater(long world, long key, double[] cells);
    /** Length of one record of {@link #step}. */
    static final int RECORD = 15;
    // Output: for every body that moved, its handle, its pose in the same format, and 1 if it is asleep now.
    static native double[] step(long world, double windX, double windY, double windZ);
    // Pose count and pose values, then per watched body: id, count, and local application point xyz and force xyz in N.
    static native double[] stepWithAirLoads(long world, double windX, double windY, double windZ, long[] watched);
}
