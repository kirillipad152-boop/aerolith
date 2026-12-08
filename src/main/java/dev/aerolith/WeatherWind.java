package dev.aerolith;

import net.minecraft.world.phys.Vec3;

/** Smooth, dimension-wide ambient wind. No chunk, biome, or craft lookups. */
final class WeatherWind {
    private static final double TURN = 2 * Math.PI;

    private WeatherWind() {}

    static Vec3 velocity(long worldSeed, int dimensionSalt, long tick, double rainLevel, double thunderLevel) {
        long hash = mix(worldSeed ^ ((long) dimensionSalt * 0x9E3779B97F4A7C15L));
        double bearing = (hash >>> 11) * 0x1.0p-53 * TURN;
        double phase = (mix(hash) >>> 11) * 0x1.0p-53 * TURN;
        double rain = clamp01(rainLevel);
        double thunder = Math.min(rain, clamp01(thunderLevel));
        // Long, slow changes in direction with shorter, smooth gusts. Minecraft weather fades in/out.
        double heading = bearing + 0.55 * Math.sin(cycle(tick, 7_200) + phase)
                + 0.12 * Math.sin(cycle(tick, 510) + bearing);
        double gust = 0.5 + 0.32 * Math.sin(cycle(tick, 173) + phase)
                + 0.18 * Math.sin(cycle(tick, 67) + bearing);
        double speed = 3 + 5 * rain + 6 * thunder + gust * (2 + 3 * rain + 4 * thunder);
        return new Vec3(speed * Math.cos(heading), 0, speed * Math.sin(heading));
    }

    private static double cycle(long tick, int period) {
        return TURN * Math.floorMod(tick, period) / period;
    }

    private static double clamp01(double x) {
        return Math.max(0, Math.min(1, x));
    }

    private static long mix(long x) {
        x = (x ^ (x >>> 30)) * 0xBF58476D1CE4E5B9L;
        x = (x ^ (x >>> 27)) * 0x94D049BB133111EBL;
        return x ^ (x >>> 31);
    }
}
