package dev.aerolith.api;

import java.util.Objects;

import net.minecraft.world.phys.Vec3;

/**
 * A steady nozzle specified in SI units. Coordinates and axis are craft-local (block centres at integer offsets)
 * for craft-mounted nozzles, or world-space for a fixed nozzle. Put the outlet just outside its collision shape.
 * The half-angle is a nominal value at 1.225 kg/m³ ambient density. The sampled plume expands farther in thinner air.
 */
public record ExhaustJet(Vec3 outlet, Vec3 axis, double radiusMeters, double halfAngleRadians, double rangeMeters,
        double massFlowKgPerSecond, double speedMetersPerSecond, double temperatureKelvin, double specificHeatJoulesPerKgKelvin) {
    public ExhaustJet {
        Objects.requireNonNull(outlet, "outlet");
        Objects.requireNonNull(axis, "axis");
        if (!Double.isFinite(outlet.lengthSqr()) || !Double.isFinite(axis.lengthSqr()) || axis.lengthSqr() < 1e-12) {
            throw new IllegalArgumentException("Exhaust needs a finite outlet and a finite, nonzero axis");
        }
        axis = axis.scale(1 / Math.sqrt(axis.lengthSqr()));
        check(radiusMeters, 0, 8, "radius");
        check(halfAngleRadians, 0, Math.PI / 4, "half angle");
        check(rangeMeters, 0.01, 64, "range");
        check(massFlowKgPerSecond, 0, 1_000_000, "mass flow");
        check(speedMetersPerSecond, 0.01, 100_000, "exhaust speed");
        check(temperatureKelvin, 0, 100_000, "temperature");
        check(specificHeatJoulesPerKgKelvin, 0.01, 1_000_000, "specific heat");
    }

    /**
     * In-game Merlin 1D Vacuum preset: 981 kN and 348 s at nominal vacuum thrust.
     * The effective exhaust speed includes pressure thrust; geometry and thermal inputs are game approximations.
     */
    public static ExhaustJet merlinVacuum(Vec3 outlet, Vec3 axis) {
        double effectiveSpeed = 9.80665 * 348;
        return new ExhaustJet(outlet, axis, 0.6, Math.toRadians(12), 64,
                981_000 / effectiveSpeed, effectiveSpeed, 2_200, 1_400);
    }

    private static void check(double value, double min, double max, String name) {
        if (!(value >= min && value <= max)) {
            throw new IllegalArgumentException("Exhaust " + name + " must be in [" + min + ", " + max + "]");
        }
    }
}
