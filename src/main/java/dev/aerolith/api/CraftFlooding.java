package dev.aerolith.api;

import javax.annotation.Nullable;
import dev.aerolith.FloodCompartments;
import net.minecraft.core.BlockPos;

/**
 * Opt-in, bounded flooded-displacement model for Minecraft boat compartments. Never registers by default.
 * Coordinates are local block offsets, min/max inclusive; inlet must be on a face, not an edge.
 * See docs/compartments-and-mass.md. All methods require the owning server thread.
 */
public final class CraftFlooding {
    private CraftFlooding() {}

    public record State(double capacityCubicMeters, double floodedCubicMeters, boolean openToExterior,
            BlockPos inlet, double fillCubicMetersPerSecond) {}

    /** Register a fully enclosed rectangular air space with one designated breachable wall block. */
    public static boolean track(CraftHandle craft, BlockPos min, BlockPos max, BlockPos inlet, double rate) {
        return craft != null && FloodCompartments.track(craft.entity(), min, max, inlet, rate);
    }

    /** The last settled topology and fill on the submitted physics clock, not a water inventory. */
    @Nullable public static State sample(CraftHandle craft, BlockPos min) {
        return craft == null ? null : FloodCompartments.sample(craft.entity(), min);
    }

    /** Remove up to the requested cubic metres (e.g. a powered pump); returns actual drained volume. */
    public static double pump(CraftHandle craft, BlockPos min, double cubicMeters) {
        return craft == null ? 0 : FloodCompartments.pump(craft.entity(), min, cubicMeters);
    }

    /** Explicitly return this room to ordinary sealed/open cavity rules on the next submitted step. */
    public static boolean untrack(CraftHandle craft, BlockPos min) {
        return craft != null && FloodCompartments.untrack(craft.entity(), min);
    }
}
