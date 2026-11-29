package dev.aerolith.api;

import java.util.List;

import javax.annotation.Nullable;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

/** An instantaneous, read-only nozzle sample. Coordinates are world-space unless explicitly marked otherwise. */
public record ExhaustSample(ResourceKey<Level> dimension, long gameTick, Status status, List<Ray> rays, List<PlayerExposure> players) {
    public static final double REFERENCE_TEMPERATURE_KELVIN = 293.15;

    public ExhaustSample {
        rays = List.copyOf(rays);
        players = List.copyOf(players);
    }

    public ExhaustSample(ResourceKey<Level> dimension, long gameTick, Status status, List<Ray> rays) {
        this(dimension, gameTick, status, rays, List.of());
    }

    public enum Status {
        COMPLETE,
        /** Known surfaces were checked, but some terrain along the rays was unloaded. No chunks were requested. */
        TERRAIN_INCOMPLETE,
        /** No partial result: the level's call budget or the number of nearby hulls was exceeded. */
        BUDGET_EXHAUSTED
    }

    /** A segment travelling to its first known solid hit or tracing limit. Zero deflections means direct exhaust. */
    public record Ray(Vec3 start, Vec3 end, @Nullable Impact impact, int deflections,
            double radiusMetersAtEnd, double temperatureKelvinAtEnd) {
        public Ray(Vec3 start, Vec3 end, @Nullable Impact impact, int deflections) {
            this(start, end, impact, deflections, 0, impact == null ? REFERENCE_TEMPERATURE_KELVIN : impact.temperatureKelvin());
        }

        public Ray(Vec3 start, Vec3 end, @Nullable Impact impact) {
            this(start, end, impact, 0);
        }
    }

    /** Total incident force and estimated heat absorbed by one player. Sampling does not change the player. */
    public record PlayerExposure(ServerPlayer player, Vec3 forceNewtons, double depositedHeatingWatts) {}

    /** {@code block} is a craft-local block offset if {@code craft} is present, otherwise a world block position. */
    public record Impact(@Nullable CraftHandle craft, BlockPos block, BlockState state, Vec3 surfaceNormal,
            Vec3 forceNewtons, double massFlowKgPerSecond, double temperatureKelvin, double specificHeatJoulesPerKgKelvin) {
        private static final double HEAT_TRANSFER_FRACTION = 0.05;

        /** Sensible heat available if the intercepted gas cools to the given surface temperature, not absorbed heat. */
        public double availableHeatingWatts(double surfaceTemperatureKelvin) {
            if (!(surfaceTemperatureKelvin >= 0 && Double.isFinite(surfaceTemperatureKelvin))) {
                throw new IllegalArgumentException("Surface temperature must be finite and nonnegative");
            }
            return massFlowKgPerSecond * specificHeatJoulesPerKgKelvin
                    * Math.max(0, temperatureKelvin - surfaceTemperatureKelvin);
        }

        /** Estimated power deposited at this hit; use this rather than summing available heat across deflections. */
        public double depositedHeatingWatts() {
            return HEAT_TRANSFER_FRACTION * availableHeatingWatts(REFERENCE_TEMPERATURE_KELVIN);
        }

        /** Temperature passed to the outgoing flow after depositing heat against a 20 °C reference surface. */
        public double outgoingTemperatureKelvin() {
            return temperatureKelvin - HEAT_TRANSFER_FRACTION * Math.max(0, temperatureKelvin - REFERENCE_TEMPERATURE_KELVIN);
        }
    }
}
