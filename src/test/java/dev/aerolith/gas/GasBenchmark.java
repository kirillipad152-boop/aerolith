package dev.aerolith.gas;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import java.util.Locale;

/**
 * Prices the gas solver: milliseconds per 50 ms game tick for one engine's domain, by grid size. Single thread. Run with
 * {@code ./gradlew test -x cargoBuild --tests dev.aerolith.gas.GasBenchmark -i} and read the lines starting {@code BENCH}.
 */
@Tag("bench")
class GasBenchmark {
    private static final float DT = 0.05f;

    private record Result(double msPerStep, double worst, int cells, int iterations, double fillPercent) {}

    private static Result measure(int n, boolean plate, boolean vacuum, float jetMass, int warm, int steps) {
        var grid = new GasGrid(n, n, n, 1f);
        grid.setAmbient(vacuum ? 0f : 1.225f);
        int mid = n / 2;
        if (plate) for (int y = 1; y < n - 1; y++) for (int z = 1; z < n - 1; z++) grid.setSolid(mid + n / 5, y, z, true);
        for (int i = 0; i < warm; i++) { inject(grid, n, jetMass); grid.step(DT); }
        double total = 0, worst = 0;
        long cells = 0, iterations = 0;
        for (int i = 0; i < steps; i++) {
            inject(grid, n, jetMass);
            long t = System.nanoTime();
            grid.step(DT);
            double ms = (System.nanoTime() - t) / 1e6;
            total += ms;
            worst = Math.max(worst, ms);
            cells += grid.cellsLastStep();
            iterations += grid.iterationsLastStep();
        }
        System.out.println("BENCH   phases n=" + n + ": " + grid.phaseReport());
        double meanCells = cells / (double) steps;
        return new Result(total / steps, worst, (int) meanCells, (int) (iterations / steps), 100 * meanCells / ((double) n * n * n));
    }

    private static void inject(GasGrid grid, int n, float mass) {
        int mid = n / 2;
        // a nozzle 3 blocks wide: nine cells share the flow
        for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++)
            grid.inject(n / 6, mid + dy, mid + dz, mass / 9, 60, 0, 0, 2000, 1, DT);
    }

    @Test
    void priceOfOneEngine() {
        System.out.println("BENCH engine domains, single thread, ms per 50 ms tick (warm JIT)");
        measure(24, false, false, 280, 200, 50);
        for (int n : new int[]{16, 24, 32, 40, 48, 64}) {
            for (boolean plate : new boolean[]{false, true}) {
                var r = measure(n, plate, false, 280, 120, 120);
                System.out.printf(Locale.ROOT, "BENCH n=%d^3 %s: mean %.2f ms, worst %.2f ms, active %d cells (%.0f%% of box), %d CG iterations%n",
                        n, plate ? "jet on plate " : "free jet     ", r.msPerStep, r.worst, r.cells, r.fillPercent, r.iterations);
            }
        }
        var vac = measure(32, false, true, 280, 120, 120);
        System.out.printf(Locale.ROOT, "BENCH n=32^3 vacuum jet: mean %.2f ms, active %d cells (%.0f%%), %d CG iterations%n",
                vac.msPerStep, vac.cells, vac.fillPercent, vac.iterations);
        var quiet = new GasGrid(32, 32, 32, 1f);
        long t = System.nanoTime();
        for (int i = 0; i < 2000; i++) quiet.step(DT);
        System.out.printf(Locale.ROOT, "BENCH idle 32^3 box (nothing happening): %.4f ms per tick%n", (System.nanoTime() - t) / 2000 / 1e6);
    }

    /** A pad: the jet points down, the floor is {@code gap} cells below the outlet; one engine or a 3x3 cluster. */
    private static void pad(int nx, int ny, int nz, int gap, int engines) {
        var d = new GasDomain(nx, ny, nz);
        d.follow(100.5, 200.5, 300.5, 0, -1, 0);
        d.grid.setAmbient(1.225f);
        int cy = (int) Math.floor(200.5) - d.originY(), fy = cy - gap;
        for (int x = 0; x < nx; x++) for (int z = 0; z < nz; z++) d.terrain[d.cell(x, fy, z)] = 1;
        d.terrainSampled();
        double total = 0, worst = 0; long cells = 0, iterations = 0; int n = 0;
        for (int i = 0; i < 160; i++) {
            d.commitSolids();
            for (int e = 0; e < engines; e++) d.inject(100.5 + (e % 3 - 1) * 3, 200.5, 300.5 + (e / 3 - 1) * 3, 0, -1, 0, 0.42, 120, 3000, 2000, 0.1);
            long t = System.nanoTime();
            d.step(0.1f);
            double ms = (System.nanoTime() - t) / 1e6;
            if (i >= 80) { total += ms; worst = Math.max(worst, ms); cells += d.grid.cellsLastStep(); iterations += d.grid.iterationsLastStep(); n++; }
        }
        System.out.printf(Locale.ROOT, "BENCH pad %dx%dx%d gap %d, %d engine(s), step 0.1 s: mean %.2f ms, worst %.2f ms, active %d of %d cells, %d CG iterations%n",
                nx, ny, nz, gap, engines, total / n, worst, cells / n, d.cells(), iterations / n);
    }

    @Test
    void priceOfAPad() {
        System.out.println("BENCH pad domains, single thread, one step covers two ticks (0.1 s)");
        pad(24, 24, 24, 4, 1);
        for (int[] shape : new int[][]{{24, 24, 24}, {40, 16, 40}, {48, 16, 48}, {64, 16, 64}}) {
            pad(shape[0], shape[1], shape[2], 4, 1);
            pad(shape[0], shape[1], shape[2], 4, 9);
        }
    }
}
