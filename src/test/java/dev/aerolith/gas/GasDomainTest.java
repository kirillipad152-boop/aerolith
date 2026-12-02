package dev.aerolith.gas;

import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GasDomainTest {
    private static final float DT = 0.05f;

    private static GasDomain domain(double x, double y, double z, double ax, double ay, double az) {
        var d = new GasDomain(32);
        d.follow(x, y, z, ax, ay, az);
        d.grid.setAmbient(1.225f);
        return d;
    }

    private static void fire(GasDomain d, double x, double y, double z, double ax, double ay, double az, int steps, double mass) {
        for (int i = 0; i < steps; i++) {
            d.commitSolids();
            d.inject(x, y, z, ax, ay, az, 0.42, mass, 3000, 2000, DT);
            d.step(DT);
        }
    }

    @Test
    void theOutletSitsAQuarterOfTheWayInAlongTheJetAndInTheMiddleAcrossIt() {
        var d = domain(100.5, 200.5, 300.5, 0, -1, 0);
        // a jet pointing down: the window reaches further below the nozzle than above it
        int cellY = (int) Math.floor(200.5) - d.originY();
        assertTrue(cellY > 32 / 2 && cellY < 32 - 5, "outlet cell y = " + cellY);
        assertEquals(16, (int) Math.floor(100.5) - d.originX(), 1);
    }

    @Test
    void aBlockedNozzleBuildsFarMorePressureThanAnOpenOneAndTheBlockageIsMonotone() {
        double open = outletGauge(0), partly = outletGauge(2), mostly = outletGauge(3), sealed = outletGauge(4);
        assertTrue(open < partly && partly < mostly && mostly <= sealed, open + " < " + partly + " < " + mostly + " <= " + sealed);
        assertTrue(sealed > 20 * Math.max(open, 1), "a sealed pocket against an open nozzle: " + sealed + " vs " + open);
        assertTrue(sealed > 1.0e6, "a sealed 280 kg/s chamber passes a megapascal in under a second: " + sealed);
        assertTrue(open < 2.0e5, "an open nozzle stays near ambient: " + open);
    }

    /** Pressure at the outlet cell with {@code walls} of its four side faces closed (a pocket around the nozzle). */
    private static double outletGauge(int walls) {
        var d = domain(100.5, 200.5, 300.5, 0, -1, 0);
        int cx = (int) Math.floor(100.5) - d.originX(), cy = (int) Math.floor(200.5) - d.originY(), cz = (int) Math.floor(300.5) - d.originZ();
        int[][] sides = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int i = 0; i < walls; i++) d.terrain[d.cell(cx + sides[i][0], cy, cz + sides[i][1])] = 1;
        d.terrain[d.cell(cx, cy - 1, cz)] = 1;           // the ground one cell below the nozzle
        if (walls == 4) d.terrain[d.cell(cx, cy + 1, cz)] = 1; // and the nozzle's own block above
        d.terrainSampled();
        fire(d, 100.5, 200.5, 300.5, 0, -1, 0, 20, 280);
        return d.gaugeAt(100.5, 200.5, 300.5);
    }

    @Test
    void movingTheWindowKeepsTheGasWhereItWas() {
        var d = domain(100.5, 200.5, 300.5, 1, 0, 0);
        fire(d, 100.5, 200.5, 300.5, 1, 0, 0, 30, 60);
        float hot = d.grid.heat((int) Math.floor(104.5) - d.originX(), (int) Math.floor(200.5) - d.originY(), (int) Math.floor(300.5) - d.originZ());
        assertTrue(hot > 200, "the plume is hot ahead of the nozzle: " + hot);
        // and continuous: no gaps in the first cells ahead of the nozzle
        for (int k = 1; k <= 8; k++) {
            float h = d.grid.heat((int) Math.floor(100.5 + k) - d.originX(), (int) Math.floor(200.5) - d.originY(), (int) Math.floor(300.5) - d.originZ());
            assertTrue(h > 50, "hot gas " + k + " cells ahead of the nozzle: " + h);
        }
        int before = d.originX();
        // the craft creeps 3 blocks: not enough to move the window
        assertTrue(!d.follow(103.5, 200.5, 300.5, 1, 0, 0) || d.originX() != before);
        // it jumps 20 blocks: the window follows, and the hot gas is still at the same world place
        assertTrue(d.follow(120.5, 200.5, 300.5, 1, 0, 0));
        assertTrue(d.originX() != before);
        float still = d.grid.heat((int) Math.floor(104.5) - d.originX(), (int) Math.floor(200.5) - d.originY(), (int) Math.floor(300.5) - d.originZ());
        if (104 - d.originX() >= 0) assertEquals(hot, still, 1e-3, "heat stays put in the world");
    }

    @Test
    void aMovingCraftsWallsAreTrackedAndAStillPadCostsNoRebuild() {
        var d = domain(100.5, 200.5, 300.5, 0, -1, 0);
        int cx = 16, cy = (int) Math.floor(200.5) - d.originY() - 3, cz = 16;
        d.terrain[d.cell(cx, cy, cz)] = 1;
        d.terrainSampled();
        assertTrue(d.commitSolids(), "first commit changes the walls");
        assertTrue(!d.commitSolids(), "the same walls again change nothing");
        d.clearCraft();
        d.craft[d.cell(cx + 2, cy, cz)] = 1;
        assertTrue(d.commitSolids(), "a craft cell appearing does");
    }

    @Test
    void anOpenWindowInVacuumLetsThePlumeSpreadAndThin() {
        var d = new GasDomain(32);
        d.follow(100.5, 200.5, 300.5, 1, 0, 0);
        d.grid.setAmbient(0f);
        fire(d, 100.5, 200.5, 300.5, 1, 0, 0, 60, 60);
        int cy = (int) Math.floor(200.5) - d.originY(), cz = (int) Math.floor(300.5) - d.originZ();
        float near = d.grid.density((int) Math.floor(103.5) - d.originX(), cy, cz);
        float far = d.grid.density((int) Math.floor(121.5) - d.originX(), cy, cz);
        assertTrue(near > 3 * far, "density falls off along the plume in vacuum: " + near + " then " + far);
        assertTrue(near > 5e-4f, "gas reaches the cells ahead of the nozzle: " + near);
    }

    @Test
    void aCoveredMouthKeepsItsGasAsPressureAndForgetsItOnceOpen() {
        var d = domain(100.5, 200.5, 300.5, 0, -1, 0);
        for (int i = 0; i < 6; i++) d.trap(47, DT);
        double sealed = d.trappedGaugePascals();
        assertTrue(sealed > 1e6, "47 kg/s into a sealed metre passes a megapascal within a third of a second: " + sealed);
        for (int i = 0; i < 40; i++) d.releaseTrapped(DT);
        assertTrue(d.trappedGaugePascals() < 1e3, "it is gone when the mouth opens: " + d.trappedGaugePascals());
    }

    @Test
    void theMouthCellStaysOpenEvenIfTheMasksCallItSolid() {
        var d = domain(100.5, 200.5, 300.5, 0, -1, 0);
        int cx = (int) Math.floor(100.5) - d.originX(), cy = (int) Math.floor(200.5) - d.originY(), cz = (int) Math.floor(300.5) - d.originZ();
        d.craft[d.cell(cx, cy, cz)] = 1;
        d.commitSolids(d.cell(cx, cy, cz));
        assertTrue(!d.grid.isSolid(cx, cy, cz), "the nozzle's own block must not wall in its mouth");
        d.commitSolids();
        assertTrue(d.grid.isSolid(cx, cy, cz), "without the exception it is a wall");
    }

    @Test
    void aStillOverlappingMouthResetsItsGasWithoutActuallyClosingTheHole() {
        var d = new GasDomain(12);
        try (var g = d.grid) {
            int mouth = d.cell(6, 6, 6);
            d.craft[mouth] = -1;
            d.commitSolids(mouth);
            g.inject(6, 6, 6, 80, 0, 0, 0, 2000, 1, DT);
            g.step(DT);
            assertTrue(g.heat(6, 6, 6) > 10);
            assertTrue(d.commitSolids(new int[]{mouth, mouth, -1}), "legacy merge reports an opened mouth");
            assertEquals(0f, g.heat(6, 6, 6));
            assertEquals(g.ambientDensity(), g.density(6, 6, 6));
            assertTrue(!g.isSolid(6, 6, 6));
            assertEquals(-1, d.craft[mouth], "the caller's mask must not be used as native scratch");
        }
    }

    @Test
    void largeAndClippedSpraysKeepTheSameCellLimit() {
        var d = new GasDomain(48, 24, 48);
        d.place(0, 0, 0);
        try (var grid = d.grid) {
            assertEquals(8192, d.sprayWater(24.5, 23.5, 24.5, 0, -1, 0, 240, 1.2, 45));
            assertEquals(1, d.sprayWater(8.5, 5.5, 8.5, 0, -1, 0, 15, 0.02, 0.3));
            assertEquals(0, d.sprayWater(-20, 5.5, 8.5, -1, 0, 0, 15, 0.5, 12));
            grid.step(DT);
            assertEquals(0, grid.steamKgPerSecond(), "all three sprays hit cold air or missed");
        }
    }

    @Test
    void aWideFlatDomainPlacesTheOutletAQuarterInAlongItsShortAxis() {
        var d = new GasDomain(40, 16, 40);
        d.follow(100.5, 200.5, 300.5, 0, -1, 0);
        assertEquals(20, (int) Math.floor(100.5) - d.originX(), 1);
        assertEquals(12, (int) Math.floor(200.5) - d.originY(), 1, "four cells below the top edge, twelve to the floor");
        assertEquals(20, (int) Math.floor(300.5) - d.originZ(), 1);
        assertEquals(40 * 16 * 40, d.cells());
        assertTrue(d.contains(100, 200, 300) && !d.contains(100, 200 + 5, 300) && !d.contains(100 + 25, 200, 300));
        d.terrain[d.cell(39, 15, 39)] = 1;
        assertEquals(1, d.terrain[(39 * 16 + 15) * 40 + 39], "x runs fastest, then y, then z");
    }

    @Test
    void aJetOnAPadRunsAlongItAndTheWideBoxHoldsTheWallJetThatACubeLosesAtItsEdge() {
        var wide = new GasDomain(40, 16, 40);
        wide.follow(100.5, 200.5, 300.5, 0, -1, 0);
        wide.grid.setAmbient(1.225f);
        int cx = (int) Math.floor(100.5) - wide.originX(), cy = (int) Math.floor(200.5) - wide.originY(), cz = (int) Math.floor(300.5) - wide.originZ();
        for (int x = 0; x < 40; x++) for (int z = 0; z < 40; z++) wide.terrain[wide.cell(x, cy - 4, z)] = 1;   // the pad, four blocks under the nozzle
        wide.terrainSampled();
        fire(wide, 100.5, 200.5, 300.5, 0, -1, 0, 60, 120);
        float east = wide.grid.heat(cx + 11, cy - 3, cz), west = wide.grid.heat(cx - 11, cy - 3, cz);
        float north = wide.grid.heat(cx, cy - 3, cz + 11), south = wide.grid.heat(cx, cy - 3, cz - 11);
        assertTrue(east > 5 && west > 5 && north > 5 && south > 5, "hot gas runs eleven cells out along the pad: " + east + " " + west + " " + north + " " + south);
        assertEquals(east, west, 0.35 * Math.max(east, west) + 1, "symmetric east-west");
        assertEquals(north, south, 0.35 * Math.max(north, south) + 1, "symmetric north-south");
    }

    @Test
    void verticalJetInPadPyramidIsSymmetricInGridAndTelemetry() {
        var d = new GasDomain(44, 18, 44);
        d.follow(100.5, 200.5, 300.5, 0, -1, 0);
        d.grid.setAmbient(1.225f);
        int cx = (int) Math.floor(100.5) - d.originX();
        int cy = (int) Math.floor(200.5) - d.originY();
        int cz = (int) Math.floor(300.5) - d.originZ();
        int floorY = Math.max(0, cy - 11);
        for (int x = 0; x < 44; x++) for (int z = 0; z < 44; z++) for (int y = 0; y <= floorY; y++) d.terrain[d.cell(x, y, z)] = 1;
        for (int r = 1; r <= 3; r++) {
            for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) {
                d.terrain[d.cell(cx + dx, floorY + 4 - r, cz + dz)] = 1;
            }
        }
        d.terrainSampled();
        fire(d, 100.5, 200.5, 300.5, 0, -1, 0, 80, 287);
        int floorAir = floorY + 1;
        float east = d.grid.heat(cx + 10, floorAir, cz), west = d.grid.heat(cx - 10, floorAir, cz);
        float north = d.grid.heat(cx, floorAir, cz + 10), south = d.grid.heat(cx, floorAir, cz - 10);
        int[] cells = new int[1200];
        float[] g = new float[1200], h = new float[1200];
        int n = d.grid.collectTelemetry(1200, 150f, 40f, cells, g, h);
        int nPosX = 0, nNegX = 0, nPosZ = 0, nNegZ = 0;
        for (int i = 0; i < n; i++) {
            int px = cells[i] & 255, pz = (cells[i] >> 16) & 255;
            if (px > cx + 2) nPosX++;
            if (px < cx - 2) nNegX++;
            if (pz > cz + 2) nPosZ++;
            if (pz < cz - 2) nNegZ++;
        }
        assertTrue(east > 5 && west > 5 && north > 5 && south > 5,
                "east=" + east + " west=" + west + " north=" + north + " south=" + south
                        + " counts +x=" + nPosX + " -x=" + nNegX + " +z=" + nPosZ + " -z=" + nNegZ);
        assertEquals(east, west, 0.35 * Math.max(east, west) + 5,
                "E/W: east=" + east + " west=" + west + " +x=" + nPosX + " -x=" + nNegX);
        assertEquals(north, south, 0.35 * Math.max(north, south) + 5,
                "N/S: north=" + north + " south=" + south + " +z=" + nPosZ + " -z=" + nNegZ);
        assertTrue(nPosX > 20 && nNegX > 20 && nPosZ > 20 && nNegZ > 20,
                "telemetry shows all 4 sides: +x=" + nPosX + " -x=" + nNegX + " +z=" + nPosZ + " -z=" + nNegZ);
    }

    @Test
    void combinedRegionMaskFlowsThroughTrenchArmAndSkipsOutsideCells() {
        var d = new GasDomain(32, 24, 24);
        d.place(0, 0, 0);
        d.setWorldBoxes(List.of(
                new GasLayout.Box(0, 0, 0, 16, 24, 16),
                new GasLayout.Box(12, 0, 4, 32, 10, 12)
        ));
        d.grid.setAmbient(1.225f);
        // Solid floor y <= 1 everywhere, shaft wall at x = 2..3 blocking -X escape so plume turns into +X trench arm.
        for (int x = 0; x < 32; x++) {
            for (int z = 0; z < 24; z++) {
                d.terrain[d.cell(x, 0, z)] = 1;
                d.terrain[d.cell(x, 1, z)] = 1;
            }
        }
        for (int z = 4; z <= 12; z++) {
            for (int y = 2; y <= 9; y++) {
                d.terrain[d.cell(4, y, z)] = 1;
            }
        }
        d.terrainSampled();
        fire(d, 8.5, 16.5, 8.5, 0, -1, 0, 60, 200);
        float inArmHeat = d.grid.heat(22, 4, 8);
        assertTrue(inArmHeat > 20, "hot exhaust reaches inside the +X trench arm: " + inArmHeat);
        assertTrue(d.grid.gaugePressure(28, 4, 8) > -15_000f,
                "open exit vents without strong negative pressure bounce: " + d.grid.gaugePressure(28, 4, 8));
        assertEquals(0f, d.grid.heat(24, 18, 8), 1e-6f, "cells outside combined boxes stay untouched");
        assertEquals(0f, d.grid.gaugePressure(24, 18, 8), 1f, "cells outside combined boxes remain at ambient pressure");
    }

    /** Total heat that reaches the solid cells of a pad box after a minute of a jet, with or without a deluge. */
    private static double padHeat(boolean deluge, double[] steamOut) {
        var d = new GasDomain(40, 16, 40);
        d.follow(100.5, 200.5, 300.5, 0, -1, 0);
        d.grid.setAmbient(1.225f);
        int cy = (int) Math.floor(200.5) - d.originY();
        for (int x = 0; x < 40; x++) for (int z = 0; z < 40; z++) d.terrain[d.cell(x, cy - 4, z)] = 1;
        d.terrainSampled();
        double heat = 0, steam = 0;
        for (int i = 0; i < 60; i++) {
            d.commitSolids();
            d.inject(100.5, 200.5, 300.5, 0, -1, 0, 0.42, 120, 3000, 2000, DT);
            // two deluge nozzles on either side of the jet, 3 m up and 5 m out, aiming at its axis
            if (deluge) {
                d.sprayWater(105.5, 202.5, 300.5, -1, -0.45, 0, 150, 0.45, 16);
                d.sprayWater(95.5, 202.5, 300.5, 1, -0.45, 0, 150, 0.45, 16);
            }
            d.step(DT);
            if (i >= 30) {
                double[] sum = {0};
                d.grid.forEachWallFace((sx, sy, sz, nx, ny, nz, gauge, watts, area) -> sum[0] += watts);
                heat += sum[0];
                steam += d.grid.steamKgPerSecond();
            }
        }
        steamOut[0] = steam / 30;
        return heat / 30;
    }

    @Test
    void aDelugeBesideTheJetCarriesHeatAwayAsSteamSoLessReachesThePad() {
        double[] none = {0}, steam = {0};
        double dry = padHeat(false, none), wet = padHeat(true, steam);
        System.out.printf("DELUGE pad wall heat dry %.1f kW, with deluge %.1f kW, steam %.1f kg/s%n", dry / 1e3, wet / 1e3, steam[0]);
        assertEquals(0, none[0], 1e-9);
        assertTrue(steam[0] > 1, "the sprays make steam: " + steam[0]);
        assertTrue(wet < 0.9 * dry, "the heat on the pad falls with a deluge: " + wet + " against " + dry);
    }

    @Test
    void theWallJetOnAPadShearsTheSurfaceMostWhereItIsFastestAndFadesWithDistance() {
        var d = new GasDomain(40, 16, 40);
        d.follow(100.5, 200.5, 300.5, 0, -1, 0);
        d.grid.setAmbient(1.225f);
        int cx = (int) Math.floor(100.5) - d.originX(), cy = (int) Math.floor(200.5) - d.originY(), cz = (int) Math.floor(300.5) - d.originZ();
        for (int x = 0; x < 40; x++) for (int z = 0; z < 40; z++) d.terrain[d.cell(x, cy - 4, z)] = 1;
        d.terrainSampled();
        fire(d, 100.5, 200.5, 300.5, 0, -1, 0, 60, 120);
        double[] near = {0, 0}, far = {0, 0};
        float[] peak = {0};
        d.grid.forEachWallFaceShear((sx, sy, sz, nx, ny, nz, gauge, watts, area, shear) -> {
            if (ny != 1 || sy != cy - 4) return;      // the top face of the pad
            double r = Math.hypot(sx - cx, sz - cz);
            if (r >= 2 && r <= 6) { near[0] += shear; near[1]++; }
            if (r >= 14 && r <= 18) { far[0] += shear; far[1]++; }
            peak[0] = Math.max(peak[0], shear);
        });
        double nearMean = near[0] / Math.max(1, near[1]), farMean = far[0] / Math.max(1, far[1]);
        System.out.printf("SHEAR pad near %.2f Pa far %.3f Pa peak %.2f Pa%n", nearMean, farMean, peak[0]);
        assertTrue(nearMean > 0.3, "the wall jet shears the pad near the plume by pascals: " + nearMean);
        assertTrue(farMean < 0.5 * nearMean, "and much less far out: " + farMean + " against " + nearMean);
        assertTrue(peak[0] < 5000, "and the numbers are finite and sane: " + peak[0]);
    }

    /** A jet down onto a flat pad or onto a 45 degree staircase that falls away to +x: what the cushion under the nozzle is and how much gas leaves sideways. */
    private static double[] deflect(boolean ramp, boolean wall) {
        var d = new GasDomain(40, 16, 40);
        d.follow(100.5, 200.5, 300.5, 0, -1, 0);
        d.grid.setAmbient(1.225f);
        int cx = (int) Math.floor(100.5) - d.originX(), cy = (int) Math.floor(200.5) - d.originY(), cz = (int) Math.floor(300.5) - d.originZ();
        int floor = cy - 4;
        for (int x = 0; x < 40; x++) for (int z = 0; z < 40; z++) {
            int top = floor;
            if (ramp && x > cx) top = floor - (x - cx);               // falls one block per block: 45 degrees
            if (wall && x < cx - 1) top = floor + 6;                   // a bank on the other side
            for (int y = Math.max(0, top - 3); y <= top; y++) d.terrain[d.cell(x, y, z)] = 1;
        }
        d.terrainSampled();
        double outlet = 0, peak = 0, flux = 0; int n = 0;
        for (int i = 0; i < 80; i++) {
            d.commitSolids();
            d.inject(100.5, 200.5, 300.5, 0, -1, 0, 0.42, 120, 3000, 2000, DT);
            d.step(DT);
            if (i >= 40) {
                outlet += d.gaugeAt(100.5, 200.5, 300.5);
                float[] p = {0};
                d.grid.forEachWallFace((sx, sy, sz, nx, ny, nz, gauge, watts, area) -> p[0] = Math.max(p[0], gauge));
                peak += p[0];
                // mass flux, kg/s, through the plane six cells to +x of the axis
                double through = 0;
                float[] v = new float[3];
                for (int y = 0; y < 16; y++) for (int z = 0; z < 40; z++) {
                    int x = cx + 6;
                    if (d.grid.isSolid(x, y, z)) continue;
                    d.grid.velocity(x, y, z, v);
                    through += Math.max(0, v[0]) * d.grid.density(x, y, z);
                }
                flux += through;
                n++;
            }
        }
        return new double[]{outlet / n, peak / n, flux / n};
    }

    @Test
    void measureADeflectorRampAgainstAFlatPad() {
        double[] flat = deflect(false, false), ramp = deflect(true, false), bank = deflect(true, true);
        System.out.printf("DEFLECT flat: outlet %.0f Pa, peak wall %.0f Pa, flux to +x %.1f kg/s%n", flat[0], flat[1], flat[2]);
        System.out.printf("DEFLECT ramp: outlet %.0f Pa, peak wall %.0f Pa, flux to +x %.1f kg/s%n", ramp[0], ramp[1], ramp[2]);
        System.out.printf("DEFLECT ramp with a bank behind: outlet %.0f Pa, peak wall %.0f Pa, flux to +x %.1f kg/s%n", bank[0], bank[1], bank[2]);
        assertTrue(ramp[1] < 1.0e6 && flat[1] < 1.0e6, "pressures stay sane");
    }

    /** A jet down into a trench 3 wide and 8 deep that is open at +x only: with a flat bottom, or with a deflector that slopes the bottom up behind the jet. */
    private static double[] trench(boolean deflector, int width) {
        var d = new GasDomain(48, 24, 48);
        d.follow(100.5, 200.5, 300.5, 0, -1, 0);
        d.grid.setAmbient(1.225f);
        int cx = (int) Math.floor(100.5) - d.originX(), cy = (int) Math.floor(200.5) - d.originY(), cz = (int) Math.floor(300.5) - d.originZ();
        int rim = cy - 2, bottom = rim - 8;
        for (int x = 0; x < 48; x++) for (int z = 0; z < 48; z++) {
            boolean inside = Math.abs(z - cz) <= width / 2 && x >= cx - 3;          // the channel, closed at -x, open at +x
            if (!inside) for (int y = 0; y <= rim; y++) d.terrain[d.cell(x, y, z)] = 1;     // the ground
            else {
                int floor = bottom;
                if (deflector && x < cx + 5) floor = bottom + Math.max(0, Math.min(6, (cx + 5 - x)));   // a ramp that rises behind the jet
                for (int y = 0; y <= floor; y++) d.terrain[d.cell(x, y, z)] = 1;
            }
        }
        d.terrainSampled();
        double outlet = 0, peak = 0, flux = 0; int n = 0;
        for (int i = 0; i < 100; i++) {
            d.commitSolids();
            d.inject(100.5, 200.5, 300.5, 0, -1, 0, 0.42, 120, 3000, 2000, DT);
            d.step(DT);
            if (i >= 50) {
                outlet += d.gaugeAt(100.5, 200.5, 300.5);
                float[] p = {0};
                d.grid.forEachWallFace((sx, sy, sz, nx, ny, nz, gauge, watts, area) -> p[0] = Math.max(p[0], gauge));
                peak += p[0];
                double through = 0;
                float[] v = new float[3];
                for (int y = 0; y < 24; y++) for (int z = 0; z < 48; z++) {
                    int x = cx + 8;
                    if (d.grid.isSolid(x, y, z)) continue;
                    d.grid.velocity(x, y, z, v);
                    through += Math.max(0, v[0]) * d.grid.density(x, y, z);
                }
                flux += through;
                n++;
            }
        }
        return new double[]{outlet / n, peak / n, flux / n};
    }

    @Test
    void measureADeflectorInATrenchAgainstAFlatBottom() {
        for (int width : new int[]{3, 7}) {
            double[] flat = trench(false, width), deflector = trench(true, width);
            System.out.printf("TRENCH %d wide, flat bottom: nozzle %.0f Pa, peak wall %.0f Pa, flux out %.1f kg/s%n", width, flat[0], flat[1], flat[2]);
            System.out.printf("TRENCH %d wide, deflector:   nozzle %.0f Pa, peak wall %.0f Pa, flux out %.1f kg/s%n", width, deflector[0], deflector[1], deflector[2]);
        }
    }
}
