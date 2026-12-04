package dev.aerolith.api;

import java.util.Objects;

import net.minecraft.world.phys.Vec3;

/** Gravity and fluid densities for Aerolith craft in one dimension. Distances are in metres (blocks). */
public record FlightEnvironment(Gravity gravity, Atmosphere atmosphere, double waterDensity) {
    public static final FlightEnvironment NORMAL =
            new FlightEnvironment(new UniformGravity(new Vec3(0, -9.81, 0)), Atmosphere.uniform(1.225), 1_000);
    public static final FlightEnvironment VACUUM =
            new FlightEnvironment(new UniformGravity(Vec3.ZERO), Atmosphere.uniform(0), 0);

    public FlightEnvironment {
        Objects.requireNonNull(gravity, "gravity");
        Objects.requireNonNull(atmosphere, "atmosphere");
        checkRange(waterDensity, 0, 100_000, "water density (kg/m³)");
    }

    /** Gravitational acceleration at a world coordinate, in m/s². */
    public Vec3 gravityAt(Vec3 position) {
        return gravity.at(position);
    }

    /** Air density at a world coordinate, in kg/m³. */
    public double airDensityAt(Vec3 position) {
        double altitude = gravity instanceof PlanetGravity planet
                ? position.distanceTo(planet.center()) - planet.radius() : position.y;
        return atmosphere.densityAt(altitude);
    }

    public sealed interface Gravity permits UniformGravity, PlanetGravity {
        Vec3 at(Vec3 position);
    }

    /** A constant world-space acceleration, including zero gravity or any direction. */
    public record UniformGravity(Vec3 acceleration) implements Gravity {
        public UniformGravity {
            checkVector(acceleration, 10_000, "gravity component (m/s²)");
        }

        @Override
        public Vec3 at(Vec3 position) {
            return acceleration;
        }
    }

    /**
     * Gravity toward {@code center}. Falls off with the square of distance outside {@code radius}
     * and decreases linearly toward zero inside it, as in a uniform sphere.
     */
    public record PlanetGravity(Vec3 center, double radius, double surfaceAcceleration) implements Gravity {
        public PlanetGravity {
            checkVector(center, 32_000_000, "planet center");
            checkRange(radius, 0, 64_000_000, "planet radius (m)");
            if (radius == 0) throw new IllegalArgumentException("planet radius must be positive");
            checkRange(surfaceAcceleration, 0, 10_000, "surface acceleration (m/s²)");
        }

        @Override
        public Vec3 at(Vec3 position) {
            Vec3 offset = center.subtract(position);
            double distance = offset.length();
            if (distance == 0) return Vec3.ZERO;
            double ratio = radius / distance;
            double strength = surfaceAcceleration * (distance < radius ? distance / radius : ratio * ratio);
            return offset.scale(strength / distance);
        }
    }

    /**
     * Density (kg/m³) at and below the reference altitude. Above it, density falls exponentially
     * with altitude divided by the scale height. Zero scale height means uniform density.
     * Altitudes are world Y for uniform gravity and height above the surface for planet gravity.
     * A finite vacuum altitude tapers density to zero over the last scale height above the reference altitude.
     * With a zero scale height the transition is abrupt. The three-argument profile has no vacuum cutoff.
     */
    public record Atmosphere(double density, double referenceAltitude, double scaleHeight, double vacuumAltitude) {
        public Atmosphere {
            checkRange(density, 0, 100_000, "air density (kg/m³)");
            checkRange(referenceAltitude, -Double.MAX_VALUE, Double.MAX_VALUE, "reference altitude (m)");
            checkRange(scaleHeight, 0, Double.MAX_VALUE, "scale height (m)");
            if (!(vacuumAltitude > referenceAltitude)) {
                throw new IllegalArgumentException("Vacuum altitude must exceed reference altitude");
            }
        }

        public Atmosphere(double density, double referenceAltitude, double scaleHeight) {
            this(density, referenceAltitude, scaleHeight, Double.POSITIVE_INFINITY);
        }

        public static Atmosphere uniform(double density) {
            return new Atmosphere(density, 0, 0);
        }

        public double densityAt(double altitude) {
            if (altitude >= vacuumAltitude) return 0;
            if (scaleHeight == 0) return density;
            double exponential = density * Math.exp(-Math.max(0, altitude - referenceAltitude) / scaleHeight);
            if (vacuumAltitude == Double.POSITIVE_INFINITY) return exponential;
            double t = Math.min(1, (vacuumAltitude - altitude) / Math.min(scaleHeight, vacuumAltitude - referenceAltitude));
            return exponential * t * t * (3 - 2 * t);
        }
    }

    private static void checkVector(Vec3 value, double magnitude, String name) {
        Objects.requireNonNull(value, name);
        checkRange(value.x, -magnitude, magnitude, name);
        checkRange(value.y, -magnitude, magnitude, name);
        checkRange(value.z, -magnitude, magnitude, name);
    }

    private static void checkRange(double value, double min, double max, String name) {
        if (!(value >= min && value <= max)) {
            throw new IllegalArgumentException(name + " must be in [" + min + ", " + max + "]");
        }
    }
}
