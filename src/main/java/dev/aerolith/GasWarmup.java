package dev.aerolith;

import dev.aerolith.gas.GasDomain;

/**
 * Runs the gas solver on a throw-away domain in a background thread at start-up, so that the JVM has compiled it before
 * the first engine fires. On a cold JVM the first few steps are several times slower than the rest, which would
 * otherwise land in a game tick.
 */
final class GasWarmup {
    private GasWarmup() {}

    static void start() {
        var thread = new Thread(GasWarmup::run, "aerolith-gas-warmup");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    private static void run() {
        try {
            for (int round = 0; round < 3; round++) {
                var domain = new GasDomain(GasDomain.DEFAULT_SIZE);
                domain.follow(0.5, 0.5, 0.5, 0, -1, 0);
                domain.grid.setAmbient(1.225f);
                if (round == 1) {
                    // A pad under the nozzle, so the wall code is compiled as well.
                    for (int x = 4; x < domain.nx - 4; x++) for (int z = 4; z < domain.nz - 4; z++) domain.terrain[domain.cell(x, 4, z)] = 1;
                }
                for (int i = 0; i < 40; i++) {
                    domain.commitSolids();
                    domain.inject(0.5, 0.5, 0.5, 0, -1, 0, 0.42, 120, 3000, 2000, 0.1);
                    domain.step(0.1f);
                    domain.grid.forEachWallFace((a, b, c, d, e, f, g, h, k) -> {});
                    domain.grid.peakGaugePressure();
                }
            }
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger("Aerolith").warn("Gas warm-up failed", e);
        }
    }
}
