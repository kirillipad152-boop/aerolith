package dev.aerolith.api;

import java.util.List;

import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.Vec3;

/**
 * The result of one tick of the gas simulation around a nozzle. Pressures are gauge pressures in pascals (above the
 * surrounding air); forces are in newtons and heat in watts, on faces one metre square.
 *
 * <p>The gas model is the part of the exhaust that depends on the surroundings: how pressure builds up in a pocket or
 * under a craft, how the gas runs along walls and swirls, how hot gas pools around a pad. It deliberately leaves out the
 * fast core of the plume, whose thrust and direct impact the ray model of {@link AerolithApi#sampleExhaust} gives.
 *
 * @param status             {@link Status#COMPLETE}, or why there is no result
 * @param outletGaugePascals pressure in the cell at the nozzle's outlet: near zero for a free nozzle, rising steeply as
 *                           the way out is closed, which is how a blocked nozzle shows itself
 * @param peakGaugePascals   the highest pressure anywhere in the simulated volume
 * @param activeCells        how many cells were stepped, a measure of what the tick cost
 * @param millis             wall-clock time the simulation took this tick, in milliseconds
 * @param walls              where the gas pushes and heats solid surfaces, largest first
 */
public record GasSample(Status status, double outletGaugePascals, double peakGaugePascals, int activeCells,
                        double millis, List<WallLoad> walls) {
    public GasSample {
        walls = List.copyOf(walls);
    }

    public enum Status {
        COMPLETE,
        /** Some terrain around the nozzle was not loaded; it counted as air. No chunks were requested. */
        TERRAIN_INCOMPLETE,
        /** There was no time left in this tick's gas budget: use the ray model instead. */
        BUDGET_EXHAUSTED
    }

    /**
     * The load on one block face-set. For a craft, {@code block} is the block's craft-local offset and {@code craft}
     * is that craft; for terrain {@code craft} is null and {@code block} is the world position. {@code shearPascals} is the
     * highest shear stress of the gas running along the block's faces: what tears loose soil and sand away.
     */
    public record WallLoad(@Nullable CraftHandle craft, BlockPos block, Vec3 forceNewtons, double heatWatts, double shearPascals) {
        public WallLoad(@Nullable CraftHandle craft, BlockPos block, Vec3 forceNewtons, double heatWatts) {
            this(craft, block, forceNewtons, heatWatts, 0);
        }
    }
}
