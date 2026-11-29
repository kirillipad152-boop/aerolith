package dev.aerolith.api;

import java.util.List;

import net.minecraft.world.phys.Vec3;

/** Immutable world-space exhaust data for client renderers. No renderer or particle system is required. */
public record ExhaustVisual(ExhaustSample.Status status, double resultantForceNewtons, double depositedHeatingWatts,
        List<Line> lines, List<Hotspot> hotspots) {
    public ExhaustVisual {
        lines = List.copyOf(lines);
        hotspots = List.copyOf(hotspots);
    }

    /** Radius of this representative stream tube at {@code end}, not the radius of the entire plume. */
    public record Line(Vec3 start, Vec3 end, boolean hit, int deflections,
            double radiusMetersAtEnd, double temperatureKelvinAtEnd) {}

    /** One marker per heated block; position and surface normal are in world coordinates. */
    public record Hotspot(Vec3 at, Vec3 normal, double watts) {}
}
