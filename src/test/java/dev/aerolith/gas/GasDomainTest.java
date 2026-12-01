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
}
