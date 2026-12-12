package dev.aerolith.gas;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GasGridTest {
    private static final float DT = 0.05f;

    private static GasGrid box(int n) {
        var grid = new GasGrid(n, n, n, 1f);
        grid.setAmbient(1.225f);
        return grid;
    }

    private static void run(GasGrid grid, int steps) {
        for (int i = 0; i < steps; i++) grid.step(DT);
    }

    @Test
    void aQuietBoxStaysQuietAndExactlyAmbient() {
        var grid = box(16);
        double mass = grid.totalMass();
        run(grid, 40);
        assertEquals(mass, grid.totalMass(), mass * 1e-6);
        assertEquals(0, grid.cellsLastStep(), "nothing is happening, so nothing is stepped");
        assertEquals(0, grid.peakGaugePressure(), 1e-3);
    }

    @Test
    void bulkSolidMaskComparesBinaryStateAcrossGroupsAndPartialTail() {
        try (var grid = new GasGrid(5, 5, 5, 1f)) {
            byte[] mask = new byte[125];
            mask[63] = -1;
            mask[64] = 2;
            mask[124] = 1;
            assertTrue(grid.setSolids(mask));
            assertTrue(grid.isSolid(3, 2, 2));
            assertTrue(grid.isSolid(4, 2, 2));
            assertTrue(grid.isSolid(4, 4, 4));
            mask[63] = 1;
            mask[64] = -2;
            assertFalse(grid.setSolids(mask), "different nonzero values have the same topology");
            mask[64] = 0;
            assertTrue(grid.setSolids(mask));
            assertFalse(grid.isSolid(4, 2, 2));
            assertFalse(grid.setSolids(mask), "repeated refresh has no change");
        }
    }

    @Test
    void wallFacesFollowEditsEvenBeforeSteppingAndAtAPartialBrickEdge() {
        try (var grid = new GasGrid(9, 7, 9, 1f)) {
            grid.inject(6, 4, 6, 20, 0, 0, 0, 500, 1, DT);
            grid.step(DT);
            assertEquals(0, grid.collectWallFaces(0f, 0f).length);
            grid.setSolid(8, 6, 8, true);
            for (int i = 0; i < 2; i++) {
                double[] faces = grid.collectWallFaces(0f, 0f);
                assertEquals(3 * 7, faces.length, "only the three inward faces of the corner exist");
                int normals = 0;
                for (int f = 0; f < faces.length; f += 7) {
                    assertEquals(grid.index(8, 6, 8), (int) faces[f]);
                    for (int a = 0; a < 3; a++) if (faces[f + a + 1] == -1) normals |= 1 << a;
                }
                assertEquals(7, normals);
                grid.step(DT);
            }
            grid.clearSolids();
            assertEquals(0, grid.collectWallFaces(0f, 0f).length);
            grid.shift(2, 0, 0);
            grid.step(DT);
            assertEquals(0, grid.collectWallFaces(0f, 0f).length);
        }
    }

    @Test
    void cachedPressureMatrixMatchesRebuildingDuringFlight() {
        try (var warm = new GasGrid(23, 15, 17, 1f); var rebuilt = new GasGrid(23, 15, 17, 1f)) {
            GasGrid[] grids = {warm, rebuilt};
            for (int t = 0; t < 32; t++) {
                for (var g : grids) {
                    if (t == 8 || t == 12) g.setSolid(7, 7, 8, t == 8);
                    if (t == 16) g.shift(2, 1, -1);
                    if (t == 20) g.setSoundSpeed(215);
                    if (t == 24) g.setAmbientDensity(0.7f);
                    g.inject(4 + t / 12, 7, 8, 63, 35, -12, 8, 700, 1, DT);
                    if (g == rebuilt) g.setSoundSpeed(g.soundSpeed()); // invalidate without changing the equation
                    g.step(t < 12 || t > 24 ? DT : 2 * DT);
                }
                assertEquals(rebuilt.iterationsLastStep(), warm.iterationsLastStep());
                assertEquals(rebuilt.residualLastStep(), warm.residualLastStep());
                assertEquals(rebuilt.kineticEnergy(), warm.kineticEnergy());
                assertEquals(rebuilt.peakGaugePressureLastStep(), warm.peakGaugePressureLastStep());
            }
        }
    }

    @Test
    void aClosedBoxFedWithGasKeepsEveryKilogramAndBuildsPressure() {
        var grid = box(12);
        // walls all round: a sealed room
        for (int x = 0; x < 12; x++) for (int y = 0; y < 12; y++) for (int z = 0; z < 12; z++) {
            if (x == 0 || y == 0 || z == 0 || x == 11 || y == 11 || z == 11) grid.setSolid(x, y, z, true);
        }
        double before = grid.totalMass();
        double fed = 0;
        for (int i = 0; i < 60; i++) {
            grid.inject(5, 5, 5, 20, 0, 0, 0, 0, 1, DT);
            fed += 20 * DT;
            grid.step(DT);
        }
        assertEquals(before + fed, grid.totalMass(), (before + fed) * 2e-4, "mass is conserved");
        // 10 cells inside each way: 1000 m³ of room, 60 kg added: density up by about 6 %
        float expected = (float) (grid.soundSpeed() * grid.soundSpeed() * fed / 1000.0);
        float measured = grid.gaugePressure(5, 5, 5);
        assertTrue(measured > 0.5f * expected && measured < 2f * expected, "pressure " + measured + " vs about " + expected);
    }

    @Test
    void aSealedCavityThatCannotVentOverpressuresFarFasterThanAnOpenOne() {
        // The same engine, once into a cell walled in on every side and once into the open.
        float sealed, open;
        {
            var grid = box(16);
            for (int dx = -1; dx <= 1; dx++) for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) {
                if (dx != 0 || dy != 0 || dz != 0) grid.setSolid(8 + dx, 8 + dy, 8 + dz, true);
            }
            for (int i = 0; i < 6; i++) { grid.inject(8, 8, 8, 280, 60, 0, 0, 2000, 1, DT); grid.step(DT); }
            sealed = grid.gaugePressure(8, 8, 8);
        }
        {
            var grid = box(16);
            for (int i = 0; i < 6; i++) { grid.inject(8, 8, 8, 280, 60, 0, 0, 2000, 1, DT); grid.step(DT); }
            open = grid.peakGaugePressure();
        }
        assertTrue(sealed > 10 * open, "sealed " + sealed + " Pa vs open " + open + " Pa");
        assertTrue(sealed > 1e6, "a blocked 280 kg/s engine passes a megapascal within a third of a second: " + sealed);
        assertTrue(open < 1e6, "an open nozzle does not: " + open);
    }

    @Test
    void anOpenBoxReachesASteadyStateWithAPlumeDownstreamOfTheSource() {
        var grid = box(20);
        double early = 0, late = 0;
        for (int i = 0; i < 400; i++) {
            grid.inject(5, 10, 10, 30, 40, 0, 0, 500, 1, DT);
            grid.step(DT);
            if (i >= 280 && i < 340) early += grid.peakGaugePressure();
            if (i >= 340) late += grid.peakGaugePressure();
        }
        assertTrue(Math.abs(early - late) < 0.35 * Math.max(early, late), "pressure is steady: " + early + " vs " + late);
        assertTrue(grid.peakGaugePressure() < 5e4, "bounded: " + grid.peakGaugePressure());
        assertTrue(grid.heat(12, 10, 10) > grid.heat(5, 4, 10) + 1, "the hot plume lies along the jet axis, not beside it");
        assertTrue(grid.fume(12, 10, 10) > 0.05, "exhaust reaches downstream");
        assertTrue(grid.density(5, 10, 10) < 3 * 1.225, "no pile-up at the nozzle");
    }

    @Test
    void aJetOnAPlatePressesHardestWhereItHitsAndHeatsItThere() {
        var grid = box(24);
        // a plate: a layer of solid cells at x = 14
        for (int y = 2; y < 22; y++) for (int z = 2; z < 22; z++) grid.setSolid(14, y, z, true);
        for (int i = 0; i < 120; i++) { grid.inject(8, 12, 12, 30, 60, 0, 0, 800, 1, DT); grid.step(DT); }
        double[] centre = new double[2], ring = new double[2], heatCentre = new double[1], heatRing = new double[1];
        grid.forEachWallFace((sx, sy, sz, nx, ny, nz, gauge, watts, area) -> {
            if (sx != 14 || nx != -1) return;
            boolean near = Math.abs(sy - 12) <= 1 && Math.abs(sz - 12) <= 1;
            boolean far = Math.abs(sy - 12) >= 5 || Math.abs(sz - 12) >= 5;
            if (near) { centre[0] += gauge; centre[1]++; heatCentre[0] += watts; }
            if (far) { ring[0] += gauge; ring[1]++; heatRing[0] += watts; }
        });
        assertTrue(centre[1] > 0 && ring[1] > 0, "gas reaches the plate");
        double centreMean = centre[0] / centre[1], ringMean = ring[0] / ring[1];
        assertTrue(centreMean > 40, "stagnation pressure where the jet hits: " + centreMean + " Pa");
        assertTrue(centreMean > ringMean + 25, "and less away from it: " + centreMean + " vs " + ringMean);
        assertTrue(heatCentre[0] / centre[1] > heatRing[0] / ring[1], "the hot core heats the middle most");
        // beside the jet's axis the gas runs along the plate
        float[] v = new float[3];
        double lateral = 0;
        for (int dz : new int[]{-3, 3}) { grid.velocity(13, 12, 12 + dz, v); lateral += Math.abs(v[2]); }
        assertTrue(lateral > 0.5, "gas runs along the plate: " + lateral);
    }

    @Test
    void vorticityConfinementKeepsASwirlAliveThatPlainAdvectionSmearsOut() {
        double energyOff = swirlEnergy(0f), energyOn = swirlEnergy(0.6f);
        assertTrue(energyOn > energyOff * 1.15, "with confinement " + energyOn + " vs without " + energyOff);
    }

    private static double swirlEnergy(float confinement) {
        var grid = new GasGrid(20, 20, 20, 1f);
        grid.setAmbient(1.225f);
        grid.setVorticityConfinement(confinement);
        // a vortex about the vertical axis through the centre, rigid core and decaying outside it
        for (int x = 0; x < 20; x++) for (int z = 0; z < 20; z++) for (int y = 5; y < 15; y++) {
            double dx = x + 0.5 - 10, dz = z + 0.5 - 10, r = Math.hypot(dx, dz);
            if (r < 0.5 || r > 7) continue;
            double speed = 12 * (r < 3 ? r / 3 : 3 / r);
            grid.setVelocity(x, y, z, (float) (-dz / r * speed), 0, (float) (dx / r * speed));
        }
        for (int i = 0; i < 40; i++) grid.step(DT);
        return grid.kineticEnergy();
    }

    @Test
    void longRunsStayFiniteAndInsideTheCap() {
        var grid = box(18);
        for (int x = 4; x < 9; x++) for (int y = 4; y < 14; y++) grid.setSolid(x, y, 9, true);
        for (int i = 0; i < 300; i++) {
            grid.inject(3, 9, 6, 150, 3000, 200, 100, 2500, 1, DT);
            grid.step(DT);
        }
        float[] v = new float[3];
        for (int x = 0; x < 18; x++) for (int y = 0; y < 18; y++) for (int z = 0; z < 18; z++) {
            if (grid.isSolid(x, y, z)) continue;
            float d = grid.density(x, y, z);
            assertTrue(Float.isFinite(d) && d > 0, "density at " + x + "," + y + "," + z + " = " + d);
            grid.velocity(x, y, z, v);
            for (float c : v) assertTrue(Float.isFinite(c) && Math.abs(c) < 400, "velocity " + c);
            assertTrue(Float.isFinite(grid.heat(x, y, z)));
        }
        assertFalse(Float.isNaN(grid.peakGaugePressure()));
    }

    @Test
    void anAmbientOfVacuumLetsAJetExpandAndThinOut() {
        var grid = new GasGrid(20, 20, 20, 1f);
        grid.setAmbient(0f);
        for (int i = 0; i < 200; i++) { grid.inject(4, 10, 10, 30, 60, 0, 0, 800, 1, DT); grid.step(DT); }
        assertTrue(grid.excessMass() < 30 * 200 * DT, "the plume leaves the box rather than piling up");
        assertTrue(grid.density(10, 10, 10) < 5f);
    }

    @Test
    void aJetAlongAnAxisIsMirrorSymmetricAcrossIt() {
        // Indexing mistakes in the kernels show up as a lopsided plume. (The grid has an odd size and the nozzle sits on
        // the middle cell, so the box is symmetric too. Pressure beside a jet is only tens of pascals, no larger than
        // the solver's noise, so the check is on heat and velocity, which are strong and exactly determined at first.)
        var grid = new GasGrid(25, 25, 25, 1f);
        grid.setAmbient(1.225f);
        for (int i = 0; i < 25; i++) {
            for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) grid.inject(4, 12 + dy, 12 + dz, 20, 50, 0, 0, 1500, 1, DT);
            grid.step(DT);
        }
        float[] a = new float[3], b = new float[3];
        int compared = 0;
        for (int x : new int[]{6, 8, 10}) for (int d = 1; d <= 3; d++) {
            for (int axis = 0; axis < 2; axis++) {
                int dy = axis == 0 ? d : 0, dz = axis == 1 ? d : 0;
                float h1 = grid.heat(x, 12 + dy, 12 + dz), h2 = grid.heat(x, 12 - dy, 12 - dz);
                if (Math.max(h1, h2) > 20) {
                    assertEquals(h1, h2, 0.02f * Math.max(h1, h2), "heat mirror at x=" + x + " d=" + d + " axis " + axis);
                    compared++;
                }
                grid.velocity(x, 12 + dy, 12 + dz, a);
                grid.velocity(x, 12 - dy, 12 - dz, b);
                assertEquals(a[0], b[0], 0.02f * Math.max(1f, Math.abs(a[0])), "velocity mirror at x=" + x + " d=" + d);
                assertEquals(axis == 0 ? a[1] : a[2], -(axis == 0 ? b[1] : b[2]), 0.05f * Math.max(1f, Math.abs(axis == 0 ? a[1] : a[2])) + 0.1f, "spreading velocity is opposite");
            }
        }
        assertTrue(compared >= 6, "the plume is wide enough to compare: " + compared);
    }

    @Test
    void heatAndSmokeTakeTheSamePathInADiagonalPlume() {
        try (var grid = new GasGrid(23, 17, 15, 1f)) {
            grid.setHeatDecaySeconds(0);
            for (int i = 0; i < 16; i++) {
                grid.inject(4, 5, 6, 40, 35, 18, 12, 512, 0.5, DT);
                grid.step(DT);
            }
            int plume = 0;
            for (int z = 0; z < grid.nz; z++) for (int y = 0; y < grid.ny; y++) for (int x = 0; x < grid.nx; x++) {
                float heat = grid.heat(x, y, z);
                assertEquals(1024f * grid.fume(x, y, z), heat, 1e-5f);
                if (heat > 1) plume++;
            }
            assertTrue(plume > 8);
        }
    }

    @Test
    void theSamePlumeInABiggerBoxLooksTheSameNearTheNozzle() {
        float small = nozzlePressure(20), large = nozzlePressure(32);
        assertTrue(Math.abs(small - large) < 0.25f * Math.max(Math.abs(small), Math.abs(large)) + 30, small + " Pa in a small box vs " + large + " Pa in a large one");
    }

    private static float nozzlePressure(int n) {
        var grid = new GasGrid(n, n, n, 1f);
        grid.setAmbient(1.225f);
        float sum = 0;
        for (int i = 0; i < 160; i++) {
            for (int dy = -1; dy <= 1; dy++) for (int dz = -1; dz <= 1; dz++) grid.inject(4, n / 2 + dy, n / 2 + dz, 20, 50, 0, 0, 1500, 1, DT);
            grid.step(DT);
            if (i >= 120) sum += grid.gaugePressure(5, n / 2, n / 2);
        }
        return sum / 40;
    }

    @Test
    void aSealedPocketKeepsItsGasWhileOpenAirLosesIt() {
        // A closed room with a small active box in it: gas reaching the edge of the box must stay in the room.
        var room = box(20);
        for (int x = 4; x <= 15; x++) for (int y = 4; y <= 15; y++) for (int z = 4; z <= 15; z++) {
            if (x == 4 || x == 15 || y == 4 || y == 15 || z == 4 || z == 15) room.setSolid(x, y, z, true);
        }
        for (int i = 0; i < 100; i++) { room.inject(6, 10, 10, 12, 30, 0, 0, 0, 1, DT); room.step(DT); }
        double fedRoom = 12 * 100 * DT;
        assertEquals(fedRoom, room.excessMass(), fedRoom * 0.01, "a sealed room keeps all the gas it was given");
        var open = box(20);
        for (int i = 0; i < 100; i++) { open.inject(6, 10, 10, 12, 30, 0, 0, 0, 1, DT); open.step(DT); }
        assertTrue(open.excessMass() < 0.25 * fedRoom, "open air carries it off: " + open.excessMass() + " of " + fedRoom + " kg left");
    }

    @Test
    void verticalJetOnPlateIsSymmetricAlongXAndZ() {
        int nx = 41, ny = 29, nz = 41;
        var grid = new GasGrid(nx, ny, nz, 1f);
        grid.setAmbient(1.225f);
        for (int x = 0; x < nx; x++) for (int z = 0; z < nz; z++) for (int y = 0; y <= 4; y++) grid.setSolid(x, y, z, true);
        // Add a symmetric pyramid ridge under the nozzle (centered at 20,20)
        for (int r = 1; r <= 4; r++) {
            for (int dx = -r; dx <= r; dx++) for (int dz = -r; dz <= r; dz++) {
                grid.setSolid(20 + dx, 9 - r, 20 + dz, true);
            }
        }
        for (int i = 0; i < 60; i++) {
            grid.inject(20, 20, 20, 30, 0, -50, 0, 1500, 1, DT);
            grid.step(DT);
        }
        for (int d = 2; d <= 10; d += 2) {
            float hxPos = grid.heat(20 + d, 6, 20), hxNeg = grid.heat(20 - d, 6, 20);
            float hzPos = grid.heat(20, 6, 20 + d), hzNeg = grid.heat(20, 6, 20 - d);
            assertEquals(hxPos, hxNeg, 0.08f * Math.max(1f, Math.max(hxPos, hxNeg)) + 5f,
                    "X symmetry at d=" + d + ": +x=" + hxPos + " -x=" + hxNeg);
            assertEquals(hzPos, hzNeg, 0.08f * Math.max(1f, Math.max(hzPos, hzNeg)) + 5f,
                    "Z symmetry at d=" + d + ": +z=" + hzPos + " -z=" + hzNeg);
            assertEquals(hxPos, hzPos, 0.08f * Math.max(1f, Math.max(hxPos, hzPos)) + 5f,
                    "XZ symmetry at d=" + d + ": +x=" + hxPos + " +z=" + hzPos);
        }
    }

    private static final double PER_KG = 2.26e6 + 4186.0 * 80.0, CP = 1400.0;

    /** A small cloud of hot gas: nine cells fed 20 kg/s each at 2000 K above ambient for a second. */
    private static GasGrid hotCloud() {
        var grid = box(12);
        for (int i = 0; i < 20; i++) {
            for (int x = 5; x <= 7; x++) for (int z = 5; z <= 7; z++) grid.inject(x, 5, z, 20, 0, 0, 0, 2000, 1, DT);
            grid.step(DT);
        }
        return grid;
    }

    private static double gasEnergy(GasGrid g) {
        double e = 0;
        for (int x = 0; x < 12; x++) for (int y = 0; y < 12; y++) for (int z = 0; z < 12; z++) e += g.density(x, y, z) * CP * g.heat(x, y, z);
        return e;
    }

    private static void spray(GasGrid g, double kgPerSecondEach) {
        int[] xyz = new int[3 * 27];
        double[] each = new double[27];
        int n = 0;
        for (int x = 4; x <= 8; x++) for (int y = 4; y <= 6; y++) for (int z = 4; z <= 8 && n < 27; z++) {
            if (n == 27) break;
            xyz[n * 3] = x; xyz[n * 3 + 1] = y; xyz[n * 3 + 2] = z; each[n] = kgPerSecondEach; n++;
        }
        g.addWater(xyz, each, n);
    }

    @Test
    void uniformSprayReadsOnlyItsPrefixAndMatchesPerCellRates() {
        try (var packed = hotCloud(); var xyz = hotCloud()) {
            int a = packed.index(5, 5, 6), b = packed.index(7, 5, 6);
            int[] cells = {a, b, -1}, coords = {5, 5, 6, 7, 5, 6};
            assertThrows(IllegalArgumentException.class, () -> packed.addUniformWater(cells, 3, 5));
            assertThrows(IllegalArgumentException.class, () -> packed.addUniformWater(cells, 4, 5));
            for (int count : new int[]{2, 1, 2}) {
                packed.addUniformWater(cells, count, 5);
                xyz.addWater(coords, new double[]{5, 5}, count);
                packed.step(DT);
                xyz.step(DT);
                assertTrue(packed.steamKgPerSecond() > 0);
                assertEquals(xyz.steamKgPerSecond(), packed.steamKgPerSecond());
                assertEquals(xyz.totalMass(), packed.totalMass());
                assertEquals(xyz.heat(7, 5, 6), packed.heat(7, 5, 6));
            }
        }
    }

    @Test
    void waterSprayedIntoHotGasTakesItsLatentHeatAndLeavesSteam() {
        var dry = hotCloud();
        var wet = hotCloud();
        double energyBefore = gasEnergy(wet), massBefore = wet.totalMass();
        spray(wet, 4);                    // 108 kg/s in all
        wet.step(DT);
        dry.step(DT);
        double steam = wet.steamKgPerSecond();
        assertTrue(steam > 5, "a cloud this hot evaporates much of 108 kg/s: " + steam);
        assertEquals(steam * PER_KG, wet.latentWatts(), wet.latentWatts() * 1e-4, "the heat taken is the latent heat of what evaporated");
        // The gas that is left holds the heat the dry cloud holds, less what evaporation took, plus the steam's own warmth.
        double took = (gasEnergy(dry) - gasEnergy(wet)) / DT;
        double expected = steam * (PER_KG - CP * 80);
        assertEquals(expected, took, 0.08 * expected, "energy balance: " + took + " W gone from the gas against " + expected + " W expected");
        assertEquals(steam * DT, wet.totalMass() - dry.totalMass(), steam * DT * 0.02 + 1e-3, "the steam adds its mass");
        assertTrue(energyBefore > 0 && wet.totalMass() > massBefore);
    }

    @Test
    void waterInColdAirDoesNothing() {
        var grid = box(12);
        double mass = grid.totalMass();
        spray(grid, 50);
        run(grid, 5);
        assertEquals(0, grid.steamKgPerSecond(), 1e-9);
        assertEquals(mass, grid.totalMass(), mass * 1e-6, "water that finds nothing to cool is lost, not added to the gas");
    }

    @Test
    void evaporationCoolsTheGasOnlyDownToTheTemperatureOfSteam() {
        var grid = hotCloud();
        spray(grid, 1000);                // far more water than the gas can evaporate
        grid.step(DT);
        for (int x = 4; x <= 8; x++) for (int y = 4; y <= 6; y++) for (int z = 4; z <= 8; z++) {
            assertTrue(grid.heat(x, y, z) >= 79.0f, "no cell is cooled below the steam temperature (80 K above ambient): " + grid.heat(x, y, z));
        }
        assertTrue(grid.steamKgPerSecond() > 0);
        assertTrue(grid.steamKgPerSecond() * DT < 27 * 1000 * DT, "and not all of that water evaporates");
    }
}
