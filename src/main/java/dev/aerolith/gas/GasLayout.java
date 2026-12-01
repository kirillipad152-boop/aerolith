package dev.aerolith.gas;

import java.util.ArrayList;
import java.util.List;

/**
 * How nozzles are shared out among gas domains and how big a domain is: the parts of the layout that do not need the
 * game, so they can be tested alone.
 */
public final class GasLayout {
    /** Outlets within this many metres of a group's share its box. */
    public static final double JOIN = 10;
    /** A box never spans more than this many metres between outlets, along any axis. */
    public static final int MAX_EXTENT = 30;
    /** The largest box: no side over {@code MAX_DIM} cells, no more than {@code MAX_CELLS} cells (about 25 ms a step). */
    public static final int MAX_DIM = 72, MAX_CELLS = 70_000;
    public static final int OPEN_SIZE = GasDomain.DEFAULT_SIZE;
    /** The pad box: short along the jet, wide across it. */
    public static final int PAD_ALONG = 16, PAD_ACROSS = 40;

    private GasLayout() {}

    /**
     * Sorts points ({@code {x, y, z}} each) into clusters, returning the indices of each: a point joins the first cluster
     * that has a point within {@link #JOIN} metres and would not stretch it past {@link #MAX_EXTENT} along any axis. Give
     * the points sorted, so that the result does not depend on the order the nozzles asked in.
     */
    public static List<List<Integer>> cluster(List<double[]> points) {
        var clusters = new ArrayList<List<Integer>>();
        for (int i = 0; i < points.size(); i++) {
            double[] p = points.get(i);
            List<Integer> home = null;
            for (var c : clusters) {
                double near = Double.MAX_VALUE;
                double[] min = p.clone(), max = p.clone();
                for (int j : c) {
                    double[] o = points.get(j);
                    near = Math.min(near, Math.sqrt((o[0] - p[0]) * (o[0] - p[0]) + (o[1] - p[1]) * (o[1] - p[1]) + (o[2] - p[2]) * (o[2] - p[2])));
                    for (int a = 0; a < 3; a++) { min[a] = Math.min(min[a], o[a]); max[a] = Math.max(max[a], o[a]); }
                }
                if (near <= JOIN && max[0] - min[0] <= MAX_EXTENT && max[1] - min[1] <= MAX_EXTENT && max[2] - min[2] <= MAX_EXTENT) {
                    home = c;
                    break;
                }
            }
            if (home == null) clusters.add(home = new ArrayList<>());
            home.add(i);
        }
        return clusters;
    }

    /**
     * The box a group needs, in cells along x, y and z: a cube in the open, a wide flat box over a pad (short along the
     * jet's dominant axis), with room for every outlet in it. Never more than the limits above.
     */
    public static int[] dimensions(int[] extent, int dominant, boolean pad) {
        int[] n = new int[3];
        for (int i = 0; i < 3; i++) {
            n[i] = pad ? (i == dominant ? Math.max(PAD_ALONG, extent[i] + 12) : Math.max(PAD_ACROSS, extent[i] + 30))
                    : Math.max(OPEN_SIZE, extent[i] + 20);
            n[i] = Math.min(n[i], MAX_DIM);
        }
        while ((long) n[0] * n[1] * n[2] > MAX_CELLS) {
            int widest = -1;
            for (int i = 0; i < 3; i++) {
                if (n[i] - 2 < Math.max(extent[i] + 8, 8)) continue;
                if (widest < 0 || n[i] > n[widest] || (n[i] == n[widest] && i != dominant)) widest = i;
            }
            if (widest < 0) break;
            n[widest] -= 2;
        }
        return n;
    }
}
