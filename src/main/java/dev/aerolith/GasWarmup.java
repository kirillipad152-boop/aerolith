package dev.aerolith;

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
        try (var grid = new dev.aerolith.gas.GasGrid(8, 8, 8, 1f)) {
            grid.setAmbient(1.225f);
            grid.inject(4, 4, 4, 20, 0, -30, 0, 1000, 1, 0.05);
            grid.step(0.05f);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger("Aerolith").warn("Gas warm-up failed", e);
        }
    }
}
