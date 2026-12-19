package dev.aerolith.gas;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Random;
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
    void tenSeparatedPadSourcesShareOneBoundedVolume() {
        var points = new ArrayList<double[]>();
        for (int x = -22; x <= 22; x += 11) for (int z : new int[]{-6, 6}) {
            points.add(new double[]{x + .5, 75.5, z + .5});
        }
        assertEquals(10, GasLayout.cluster(points).size(), "without pad links the old groups stay separate");
        var groups = GasLayout.clusterPads(points, i -> true);
        assertEquals(1, groups.size());
        assertEquals(10, groups.getFirst().size());
        int[] probes = {0};
        var plan = GasLayout.planVolume(points, 0, -1, 0, (x, y, z) -> {
            probes[0]++;
            return y <= 70;
        });
        assertTrue(plan.pad());
        assertEquals(new GasLayout.Box(-29, 68, -20, 30, 80, 21), plan.bounds());
        assertTrue(probes[0] < 200, "clear pad arms need only centre-line probes: " + probes[0]);
        for (var p : points) assertTrue(plan.boxes().stream().anyMatch(b -> b.contains(
                (int) Math.floor(p[0]), (int) Math.floor(p[1]), (int) Math.floor(p[2]))));
        assertTrue(plan.bounds().cells() <= GasLayout.MAX_CELLS);
        assertEquals(GasLayout.cluster(points), GasLayout.clusterPads(points, i -> false));
    }

    @Test
    void padMergesPreserveInterleavedGroupAndOutletOrder() {
        var points = List.of(new double[]{0,75,0}, new double[]{-28,75,0}, new double[]{60,75,0},
                new double[]{-14,75,0}, new double[]{61,75,0}, new double[]{1,75,0}, new double[]{44,75,0});
        assertEquals(List.of(List.of(0,1,3,5), List.of(2,4,6)), GasLayout.clusterPads(points, i -> true));
    }

    @Test
    void nearPadComponentsMergeThroughABridgeButDoNotGrowWithoutBound() {
        // The middle outlet at x=14 is visited last: both older components must be joined.
        var bridge = List.of(new double[]{0,75,0}, new double[]{28,75,0}, new double[]{14,75,0});
        assertEquals(List.of(List.of(0,1,2)), GasLayout.clusterPads(bridge, i -> true));
        assertEquals(3, GasLayout.clusterPads(bridge, i -> i != 2).size());
        var row = new ArrayList<double[]>();
        for (int x = -55; x <= 55; x += 11) row.add(new double[]{x,75,0});
        var groups = GasLayout.clusterPads(row, i -> true);
        assertTrue(groups.size() > 1);
        assertEquals(row.size(), groups.stream().mapToInt(List::size).sum());
        for (var g : groups) assertTrue(row.get(g.getLast())[0] - row.get(g.getFirst())[0] <= 48);
    }

    @Test
    void disconnectedStationsDoNotRequireTerrainQueries() {
        var points = List.of(new double[]{0,75,0}, new double[]{80,75,0});
        assertEquals(2, GasLayout.clusterPads(points, i -> {
            throw new AssertionError("Isolated outlets must not query pad terrain");
        }).size());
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
    void spatialClusteringMatchesTheFirstFittingClusterAtBucketAndExtentBoundaries() {
        var points = new ArrayList<double[]>();
        for (double x : new double[]{-29, -19, -10, -1, 4, 1, 10, 20, -32, -16, 16, -0.0, Math.nextUp(26d)}) {
            points.add(new double[]{x, 0, 0});
        }
        // Activate the spatial path without moving the tie at x=1.
        for (int i = 0; i < 80; i++) points.add(new double[]{64 + i * 32, 0, 0});
        points.add(new double[]{Double.NaN, 0, 0});
        points.add(new double[]{Double.NEGATIVE_INFINITY, 0, 0});
        points.add(new double[]{Double.MAX_VALUE, 0, 0});
        points.add(new double[]{Double.MAX_VALUE, 0, 0});
        assertEquals(legacyCluster(points), GasLayout.cluster(points));
        assertEquals(List.of(0, 1, 2, 3, 5), GasLayout.cluster(points).getFirst().subList(0, 5));
    }

    @Test
    void spatialAndSmallListClusteringMatchTheOriginalOnRandomizedLayouts() {
        var random = new Random(0x1451_3604);
        for (int count : new int[]{8, 63, 64, 250, 2048}) {
            var points = new ArrayList<double[]>();
            for (int i = 0; i < count; i++) {
                int cluster = random.nextInt(50);
                points.add(new double[]{
                        (cluster / 7 - 3) * 23 + random.nextDouble(-18, 18),
                        (cluster % 3 - 1) * 13 + random.nextDouble(-11, 11),
                        (cluster % 7 - 3) * 27 + random.nextDouble(-20, 20)
                });
            }
            points.sort(Comparator.<double[]>comparingDouble(p -> p[0]).thenComparingDouble(p -> p[2]).thenComparingDouble(p -> p[1]));
            assertEquals(legacyCluster(points), GasLayout.cluster(points), "outlets=" + count);
        }
    }

    @Test
    void bucketFacePruningKeepsRoundedBoundaryPairsOnAllAxes() {
        for (int axis = 0; axis < 3; axis++) for (double at : new double[]{-32, -16, 0, 16, 32, 29_999_984}) {
            for (int sign : new int[]{-1, 1}) for (boolean pad : new boolean[]{false, true}) {
                double reach = pad ? axis == 1 ? 8 : 16 : GasLayout.JOIN;
                for (double q : new double[]{at - sign * reach, Math.nextDown(at - sign * reach),
                        Math.nextUp(at - sign * reach)}) {
                    var points = new ArrayList<double[]>();
                    double[] p0 = {0, 0, 0}, p1 = {0, 0, 0}; p0[axis] = at; p1[axis] = q;
                    points.add(p0); points.add(p1);
                    // Force the hash index on; the isolated padding cannot join these two.
                    for (int i = 0; i < 63; i++) points.add(new double[]{500 + 64 * i, 500, 500});
                    assertEquals(legacyCluster(points), GasLayout.cluster(points));
                    if (pad) {
                        // A pad pair must satisfy the distance gate AND its smaller vertical span.
                        double diff = p0[axis] - p1[axis];
                        boolean want = Math.sqrt(diff * diff) <= GasLayout.JOIN
                                || (diff * diff <= 16 * 16 && (axis != 1 || Math.abs(diff) <= 8));
                        assertEquals(want, GasLayout.clusterPads(points, i -> true).getFirst().size() == 2);
                    }
                }
            }
        }
    }

    /** Original scan: no spatial assumptions, evaluates distance against each existing member. */
    private static List<List<Integer>> legacyCluster(List<double[]> points) {
        var clusters = new ArrayList<List<Integer>>();
        for (int i = 0; i < points.size(); i++) {
            double[] p = points.get(i);
            List<Integer> home = null;
            for (var c : clusters) {
                double near = Double.MAX_VALUE;
                double[] min = p.clone(), max = p.clone();
                for (int j : c) {
                    double[] o = points.get(j);
                    double x = o[0] - p[0], y = o[1] - p[1], z = o[2] - p[2];
                    near = Math.min(near, Math.sqrt(x * x + y * y + z * z));
                    for (int a = 0; a < 3; a++) {
                        min[a] = Math.min(min[a], o[a]);
                        max[a] = Math.max(max[a], o[a]);
                    }
                }
                if (near <= GasLayout.JOIN
                        && max[0] - min[0] <= GasLayout.MAX_EXTENT && max[1] - min[1] <= GasLayout.MAX_EXTENT
                        && max[2] - min[2] <= GasLayout.MAX_EXTENT) {
                    home = c;
                    break;
                }
            }
            if (home == null) clusters.add(home = new ArrayList<>());
            home.add(i);
        }
        return clusters;
    }

    @Test
    void openAirReachFollowsTheDominantAxisAtAnyWorldPosition() {
        for (int axis = 0; axis < 3; axis++) for (int sign : new int[]{-1, 1}) {
            double[] dir = new double[3];
            dir[axis] = sign;
            var outlets = List.of(new double[]{0.25, 0.5, 0.75}, new double[]{2.25, 1.5, 3.75});
            var near = GasLayout.planVolume(outlets, dir[0], dir[1], dir[2], (x, y, z) -> false);
            int[] tip = {0, 0, 0};
            tip[axis] = 32 * sign;
            assertTrue(near.bounds().contains(tip[0], tip[1], tip[2]));
            for (int offset : new int[]{-18_432, 18_432}) {
                int dx = offset + 17, dy = 73, dz = -offset - 1_095;
                var shifted = outlets.stream().map(p -> new double[]{p[0] + dx, p[1] + dy, p[2] + dz}).toList();
                var actual = GasLayout.planVolume(shifted, dir[0], dir[1], dir[2], (x, y, z) -> false);
                var b = near.bounds();
                var expected = new GasLayout.Box(b.minX()+dx, b.minY()+dy, b.minZ()+dz,
                        b.maxX()+dx, b.maxY()+dy, b.maxZ()+dz);
                assertEquals(new GasLayout.VolumePlan(expected, List.of(expected), false), actual,
                        "axis=" + axis + ", sign=" + sign + ", x offset=" + offset);
            }
        }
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
    void planTracksTheActualDeepVentNotTheShallowShaftShoulder() {
        GasLayout.BlockProbe probe = (x, y, z) -> y <= 63 || y <= 73 && y >= 64
                && !(Math.abs(x) <= 1 && Math.abs(z) <= 1)
                && !(x >= 2 && y <= 66 && Math.abs(z) <= 1);
        var plan = GasLayout.planVolume(List.of(new double[]{0.5, 76.5, 0.5}), 0, -1, 0, probe);
        assertTrue(plan.pad());
        assertTrue(plan.boxes().stream().anyMatch(b -> b.contains(25, 64, 0)));
        assertTrue(plan.boxes().stream().noneMatch(b -> b.contains(-10, 64, 0)));
        assertTrue(plan.bounds().cells() <= GasLayout.MAX_CELLS);
    }

    @Test
    void connectedDetourBeforeACentreObstructionKeepsTheArmOpen() {
        GasLayout.BlockProbe probe = (x, y, z) -> y <= 63 || y <= 73
                && !(Math.abs(x) <= 1 && Math.abs(z) <= 1)
                && !(x >= 2 && y == 64 && (x != 5 && z == 0 || x >= 4 && x <= 6 && z == 1));
        var plan = GasLayout.planVolume(List.of(new double[]{0.5, 76.5, 0.5}), 0, -1, 0, probe);
        assertTrue(plan.boxes().stream().anyMatch(b -> b.contains(25, 64, 0)));
    }

    @Test
    void isolatedPocketInNextSliceDoesNotExtendATunnel() {
        GasLayout.BlockProbe probe = (x, y, z) -> y <= 63 || y <= 73 && y >= 64
                && !(Math.abs(x) <= 1 && Math.abs(z) <= 1)
                && !(x >= 2 && x <= 4 && y == 64 && z == 0)
                && !(x >= 5 && y == 65 && z == 1);
        var plan = GasLayout.planVolume(List.of(new double[]{0.5, 76.5, 0.5}), 0, -1, 0, probe);
        assertTrue(plan.pad());
        assertTrue(plan.boxes().stream().noneMatch(b -> b.contains(14, 65, 1)));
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
