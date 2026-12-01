package dev.aerolith.gas;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GasGroupingTest {
    private static List<double[]> grid(int perSide, double spacing, double x0, double y, double z0) {
        var out = new ArrayList<double[]>();
        for (int i = 0; i < perSide; i++) for (int k = 0; k < perSide; k++) out.add(new double[]{x0 + i * spacing, y, z0 + k * spacing});
        return out;
    }

    @Test
    void aClusterOfNineEnginesOnAPadIsOneGroup() {
        var clusters = GasLayout.cluster(grid(3, 3, 100, 70, 200));
        assertEquals(1, clusters.size());
        assertEquals(9, clusters.getFirst().size());
    }

    @Test
    void nozzlesFarApartGetTheirOwnGroups() {
        var points = new ArrayList<double[]>(grid(2, 3, 0, 70, 0));
        points.addAll(grid(2, 3, 200, 70, 0));
        var clusters = GasLayout.cluster(points);
        assertEquals(2, clusters.size());
        assertEquals(4, clusters.get(0).size());
        assertEquals(4, clusters.get(1).size());
    }

    @Test
    void aLongRowIsSplitSoNoGroupSpansMoreThanTheLimit() {
        var row = new ArrayList<double[]>();
        for (int i = 0; i < 20; i++) row.add(new double[]{i * 6.0, 70, 0});   // 114 m of engines, 6 m apart
        var clusters = GasLayout.cluster(row);
        assertTrue(clusters.size() >= 4, "split into several: " + clusters.size());
        int total = 0;
        for (var c : clusters) {
            total += c.size();
            double min = Double.MAX_VALUE, max = -Double.MAX_VALUE;
            for (int i : c) { min = Math.min(min, row.get(i)[0]); max = Math.max(max, row.get(i)[0]); }
            assertTrue(max - min <= GasLayout.MAX_EXTENT, "extent " + (max - min));
        }
        assertEquals(20, total, "every nozzle is in exactly one group");
    }

    @Test
    void theBoxHoldsEveryOutletAndNeverPassesTheCellLimit() {
        for (boolean pad : new boolean[]{false, true}) for (int dominant = 0; dominant < 3; dominant++) {
            for (int ex = 0; ex <= GasLayout.MAX_EXTENT; ex += 5) for (int ey = 0; ey <= GasLayout.MAX_EXTENT; ey += 5) for (int ez = 0; ez <= GasLayout.MAX_EXTENT; ez += 6) {
                int[] n = GasLayout.dimensions(new int[]{ex, ey, ez}, dominant, pad);
                String what = (pad ? "pad " : "open ") + "dominant " + dominant + " extent " + ex + "," + ey + "," + ez + " -> " + n[0] + "x" + n[1] + "x" + n[2];
                assertTrue((long) n[0] * n[1] * n[2] <= GasLayout.MAX_CELLS, "cell limit: " + what);
                assertTrue(n[0] >= ex + 8 && n[1] >= ey + 8 && n[2] >= ez + 8, "room for the outlets: " + what);
                assertTrue(n[0] <= GasLayout.MAX_DIM && n[1] <= GasLayout.MAX_DIM && n[2] <= GasLayout.MAX_DIM, "side limit: " + what);
            }
        }
    }

    @Test
    void oneEngineKeepsTheBoxesOfBefore() {
        assertEquals("24x48x24", dims(new int[]{0, 0, 0}, 1, false));
        assertEquals("48x24x24", dims(new int[]{0, 0, 0}, 0, false));
        assertEquals("44x18x44", dims(new int[]{0, 0, 0}, 1, true));
        assertEquals("18x44x44", dims(new int[]{0, 0, 0}, 0, true));
        assertEquals("44x18x44", dims(new int[]{4, 0, 4}, 1, true), "nine engines three metres apart still fit the pad box");
    }

    @Test
    void planVolumeBuildsCombinedBoxesAlongOpenTrenchAndStaysCompact() {
        // Nozzle at (100.5, 72.5, 200.5) pointing down into a pit at y=65 whose only exit is a +X trench (y=65..70, z=198..203).
        GasLayout.BlockProbe probe = (wx, wy, wz) -> {
            if (wy <= 64) return true;
            if (wx >= 96 && wx <= 104 && wz >= 196 && wz <= 204 && wy <= 71) {
                boolean openShaft = Math.abs(wx - 100) <= 1 && Math.abs(wz - 200) <= 1 && wy >= 65;
                boolean openTrenchMouth = wx > 101 && Math.abs(wz - 200) <= 2 && wy >= 65 && wy <= 69;
                return !openShaft && !openTrenchMouth;
            }
            return false;
        };
        var plan = GasLayout.planVolume(List.of(new double[]{100.5, 72.5, 200.5}), 0, -1, 0, probe);
        assertTrue(plan.pad(), "ground/pit ahead triggers pad layout");
        assertTrue(plan.boxes().size() >= 2, "combines shaft and open trench arm boxes: " + plan.boxes().size());
        assertTrue(plan.bounds().maxX() >= 115, "+X trench reaches far along open side: " + plan.bounds().maxX());
        assertTrue(plan.bounds().minX() >= 91, "closed -X side stays compact: " + plan.bounds().minX());
        assertTrue(plan.bounds().cells() <= GasLayout.MAX_CELLS);
    }

    @Test
    void planVolumeInOpenAirFitsSingleElongatedBox() {
        var plan = GasLayout.planVolume(List.of(new double[]{100.5, 120.5, 200.5}), 0, -1, 0, (wx, wy, wz) -> false);
        assertTrue(!plan.pad(), "empty air stays open-air mode");
        assertEquals(1, plan.boxes().size(), "open air uses one slim box");
        assertTrue(plan.bounds().sizeY() > plan.bounds().sizeX(), "elongated along jet axis");
        assertTrue(plan.bounds().cells() <= GasLayout.MAX_CELLS);
    }

    private static String dims(int[] extent, int dominant, boolean pad) {
        int[] n = GasLayout.dimensions(extent, dominant, pad);
        return n[0] + "x" + n[1] + "x" + n[2];
    }
}
