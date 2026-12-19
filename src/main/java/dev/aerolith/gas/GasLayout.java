package dev.aerolith.gas;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.function.IntPredicate;

/**
 * How nozzles are shared out among gas domains and how big a domain is: the parts of the layout that do not need the
 * game, so they can be tested alone.
 */
public final class GasLayout {
    /** Outlets within this many metres of a group's share its box. */
    public static final double JOIN = 10;
    /** A box never spans more than this many metres between outlets, along any axis. */
    public static final int MAX_EXTENT = 30;
    /** The largest box: no side over {@code MAX_DIM} cells, no more than {@code MAX_CELLS} cells (sparse brick solver). */
    public static final int MAX_DIM = 64, MAX_CELLS = 96_000;
    public static final int OPEN_ALONG = 48, OPEN_ACROSS = 20;
    public static final int OPEN_SIZE = OPEN_ACROSS;
    /** The pad box: deep enough ahead for trenches/deflectors, wide across for lateral wall jets. */
    public static final int PAD_ALONG = 18, PAD_ACROSS = 44;
    private static final int BRANCH_PROBE = 28;
    private static final double PAD_JOIN = 16;
    private static final double PAD_SPAN = 48;
    private static final double PAD_VERTICAL_SPAN = 8;

    private GasLayout() {}

    /** Axis-aligned world-space cell box {@code [min..max)} (upper bounds exclusive). */
    public record Box(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
        public int sizeX() { return Math.max(0, maxX - minX); }
        public int sizeY() { return Math.max(0, maxY - minY); }
        public int sizeZ() { return Math.max(0, maxZ - minZ); }
        public long cells() { return (long) sizeX() * sizeY() * sizeZ(); }

        public Box union(Box other) {
            return new Box(
                    Math.min(minX, other.minX), Math.min(minY, other.minY), Math.min(minZ, other.minZ),
                    Math.max(maxX, other.maxX), Math.max(maxY, other.maxY), Math.max(maxZ, other.maxZ));
        }

        public boolean contains(int x, int y, int z) {
            return x >= minX && x < maxX && y >= minY && y < maxY && z >= minZ && z < maxZ;
        }
    }

    /** Bounding grid plus 1..N combined rectangular sub-volumes covering only where gas/deflection can actually go. */
    public record VolumePlan(Box bounds, List<Box> boxes, boolean pad) {}

    /** World solid query used by {@link #planVolume} (free of Minecraft types so layout tests can run pure). */
    @FunctionalInterface
    public interface BlockProbe {
        boolean isSolid(int wx, int wy, int wz);
    }

    /**
     * Sorts points ({@code {x, y, z}} each) into clusters, returning the indices of each: a point joins the first cluster
     * that has a point within {@link #JOIN} metres and would not stretch it past {@link #MAX_EXTENT} along any axis. Give
     * the points sorted, so that the result does not depend on the order the nozzles asked in.
     */
    public static List<List<Integer>> cluster(List<double[]> points) {
        return cluster(points, new ArrayList<>());
    }

    private static List<List<Integer>> cluster(List<double[]> points, List<Cluster> groups) {
        var result = new ArrayList<List<Integer>>();
        // Most small craft have only a handful of nozzles, so avoid building a
        // spatial index until scanning past groups would be more expensive.
        var buckets = points.size() >= 64 ? new HashMap<Bucket, ArrayList<BucketGroup>>() : null;
        // Stored keys never change; this one is only used for lookups.
        var probe = buckets == null ? null : new Bucket(0, 0, 0);
        var range = buckets == null ? null : new SearchRange();
        double[][] positions = points.toArray(double[][]::new);
        for (int i = 0; i < positions.length; i++) {
            double[] p = positions[i];
            boolean finite = Double.isFinite(p[0]) && Double.isFinite(p[1]) && Double.isFinite(p[2]);
            Bucket at = finite && buckets != null ? Bucket.of(p) : null;
            Cluster home = null;
            if (at != null) {
                range.set(at, p, 16, JOIN, JOIN);
                int first = groups.size();
                search:
                for (int dx = range.x0; dx <= range.x1; dx++) for (int dy = range.y0; dy <= range.y1; dy++) for (int dz = range.z0; dz <= range.z1; dz++) {
                    probe.set(at.x + dx, at.y + dy, at.z + dz);
                    var local = buckets.get(probe);
                    if (local == null) continue;
                    for (BucketGroup candidates : local) {
                        var g = candidates.group;
                        if (g.index >= first || !g.fits(p)) continue;
                        for (double[] q : candidates.points) {
                            if (!near(p, q)) continue;
                            first = g.index;
                            home = g;
                            if (first == 0) break search;
                            break;
                        }
                    }
                }
            } else if (finite) {
                search:
                for (Cluster g : groups) {
                    if (!g.fits(p)) continue;
                    for (int j : g.members) {
                        if (near(p, positions[j])) {
                            home = g;
                            break search;
                        }
                    }
                }
            }
            if (home == null) {
                home = new Cluster(groups.size(), p);
                groups.add(home);
                result.add(home.members);
            }
            home.add(i, p);
            if (at != null) {
                var local = buckets.computeIfAbsent(at, unused -> new ArrayList<>());
                BucketGroup entry = null;
                for (BucketGroup group : local) {
                    if (group.group == home) {
                        entry = group;
                        break;
                    }
                }
                if (entry == null) {
                    entry = new BucketGroup(home, new ArrayList<>());
                    local.add(entry);
                }
                entry.points.add(p);
            }
        }
        return result;
    }

    /**
     * Merge nearby groups that can share a single pad field. Only actual downward,
     * ground-proximate sources may bridge the wider distance; ordinary free-air
     * grouping is unchanged. The merge is transitive, within a bounded footprint.
     */
    public static List<List<Integer>> clusterPads(List<double[]> points, IntPredicate onPad) {
        var components = new ArrayList<Cluster>();
        var basic = cluster(points, components);
        if (basic.size() < 2) return basic;
        int n = basic.size();
        int[] parents = new int[n], groupAt = new int[points.size()];
        for (int i = 0; i < n; i++) {
            parents[i] = i;
            for (int j : basic.get(i)) groupAt[j] = i;
        }
        // Each earlier outlet is examined in at most one neighboring bucket for a
        // given later one. A 32-block bucket is larger than the maximum pad link.
        var buckets = new HashMap<Bucket, ArrayList<PadBucketGroup>>();
        var probe = new Bucket(0, 0, 0);
        // Do not probe terrain for isolated sources or already-shared compact groups.
        var range = new SearchRange();
        byte[] padStatus = new byte[points.size()];
        boolean merged = false;
        for (int i = 0; i < points.size(); i++) {
            double[] p = points.get(i);
            if (!Double.isFinite(p[0]) || !Double.isFinite(p[1]) || !Double.isFinite(p[2])) continue;
            Bucket index = new Bucket((long) Math.floor(p[0] / 32), (long) Math.floor(p[1] / 32), (long) Math.floor(p[2] / 32));
            range.set(index, p, 32, PAD_JOIN, PAD_VERTICAL_SPAN);
            int a = find(parents, groupAt[i]);
            for (int dx = range.x0; dx <= range.x1; dx++) for (int dy = range.y0; dy <= range.y1; dy++) for (int dz = range.z0; dz <= range.z1; dz++) {
                probe.set(index.x + dx, index.y + dy, index.z + dz);
                var neighbor = buckets.get(probe);
                if (neighbor == null) continue;
                for (var entry : neighbor) {
                    int b = find(parents, entry.origin);
                    if (a == b) continue;
                    Cluster ca = components.get(a), cb = components.get(b);
                    if (!fitsPad(ca, cb)) continue;
                    for (int j : entry.members) {
                        double[] q = points.get(j);
                        double x = p[0] - q[0], y = p[1] - q[1], z = p[2] - q[2];
                        if (x*x + y*y + z*z > PAD_JOIN * PAD_JOIN) continue;
                        if (!onPad(i, onPad, padStatus)) break;
                        if (!onPad(j, onPad, padStatus)) continue;
                        int first = Math.min(a, b), second = Math.max(a, b);
                        var keep = components.get(first);
                        var other = components.get(second);
                        for (int k = 0; k < 3; k++) {
                            keep.min[k] = Math.min(keep.min[k], other.min[k]);
                            keep.max[k] = Math.max(keep.max[k], other.max[k]);
                        }
                        parents[second] = first;
                        a = first;
                        merged = true;
                        break;
                    }
                }
            }
            int origin = groupAt[i];
            var entries = buckets.computeIfAbsent(index, unused -> new ArrayList<>());
            PadBucketGroup home = null;
            for (var entry : entries) if (entry.origin == origin) {
                home = entry;
                break;
            }
            if (home == null) {
                home = new PadBucketGroup(origin, new ArrayList<>());
                entries.add(home);
            }
            home.members.add(i);
        }
        if (!merged) return basic;
        // Refill the original lists in outlet order, even when a late bridge joined earlier groups.
        for (var members : basic) members.clear();
        basic.clear();
        for (int i = 0; i < points.size(); i++) {
            var members = components.get(find(parents, groupAt[i])).members;
            if (members.isEmpty()) basic.add(members);
            members.add(i);
        }
        return basic;
    }

    private record PadBucketGroup(int origin, ArrayList<Integer> members) {}

    private static boolean onPad(int i, IntPredicate onPad, byte[] status) {
        if (status[i] == 0) status[i] = (byte) (onPad.test(i) ? 1 : -1);
        return status[i] > 0;
    }

    private static int find(int[] parents, int i) {
        while (parents[i] != i) {
            parents[i] = parents[parents[i]];
            i = parents[i];
        }
        return i;
    }

    private static boolean fitsPad(Cluster a, Cluster b) {
        for (int i = 0; i < 3; i++) {
            if (Math.max(a.max[i], b.max[i]) - Math.min(a.min[i], b.min[i]) > (i == 1 ? PAD_VERTICAL_SPAN : PAD_SPAN)) {
                return false;
            }
        }
        return true;
    }

    private static boolean near(double[] a, double[] b) {
        double x = a[0] - b[0], y = a[1] - b[1], z = a[2] - b[2];
        // Keep sqrt's rounding at the inclusive JOIN boundary.
        return Math.sqrt(x * x + y * y + z * z) <= JOIN;
    }

    /** Restrict lookups to bucket faces a source can reach; iteration order stays unchanged. */
    private static final class SearchRange {
        int x0, x1, y0, y1, z0, z1;

        void set(Bucket at, double[] p, int side, double reach, double verticalReach) {
            double x = p[0] - (double) at.x * side, y = p[1] - (double) at.y * side, z = p[2] - (double) at.z * side;
            // Include rounded equality on both sides. Within a power-of-two bucket
            // the offsets are at most its side; large/saturated bucket indices only
            // arise for inputs whose distinct doubles are already farther than JOIN.
            double guard = 4 * Math.ulp((double) side);
            x0 = x <= reach + guard ? -1 : 0; x1 = x >= side - reach - guard ? 1 : 0;
            y0 = y <= verticalReach + guard ? -1 : 0; y1 = y >= side - verticalReach - guard ? 1 : 0;
            z0 = z <= reach + guard ? -1 : 0; z1 = z >= side - reach - guard ? 1 : 0;
        }
    }

    /** Power-of-two side greater than JOIN, so any eligible pair is in neighboring buckets. */
    private static final class Bucket {
        long x, y, z;

        Bucket(long x, long y, long z) {
            set(x, y, z);
        }

        void set(long x, long y, long z) {
            this.x = x;
            this.y = y;
            this.z = z;
        }

        static Bucket of(double[] p) {
            return new Bucket((long) Math.floor(p[0] / 16), (long) Math.floor(p[1] / 16), (long) Math.floor(p[2] / 16));
        }

        @Override public boolean equals(Object other) {
            return other instanceof Bucket b && x == b.x && y == b.y && z == b.z;
        }

        @Override public int hashCode() {
            long mixed = x * 0x9e3779b97f4a7c15L ^ y * 0xc2b2ae3d27d4eb4fL ^ z * 0x165667b19e3779f9L;
            return (int) (mixed ^ (mixed >>> 32));
        }
    }

    private record BucketGroup(Cluster group, ArrayList<double[]> points) {}

    private static final class Cluster {
        final int index;
        final double[] min;
        final double[] max;
        final ArrayList<Integer> members = new ArrayList<>();

        Cluster(int index, double[] p) {
            this.index = index;
            min = p.clone();
            max = p.clone();
        }

        boolean fits(double[] p) {
            return Math.max(p[0], max[0]) - Math.min(p[0], min[0]) <= MAX_EXTENT
                    && Math.max(p[1], max[1]) - Math.min(p[1], min[1]) <= MAX_EXTENT
                    && Math.max(p[2], max[2]) - Math.min(p[2], min[2]) <= MAX_EXTENT;
        }

        void add(int i, double[] p) {
            members.add(i);
            for (int a = 0; a < 3; a++) {
                min[a] = Math.min(min[a], p[a]);
                max[a] = Math.max(max[a], p[a]);
            }
        }
    }

    /**
     * The box a group needs, in cells along x, y and z: elongated along the jet in open air, wide and deep over a pad,
     * with room for every outlet in it. Never more than the limits above.
     */
    public static int[] dimensions(int[] extent, int dominant, boolean pad) {
        int[] n = new int[3];
        for (int i = 0; i < 3; i++) {
            n[i] = pad ? (i == dominant ? Math.max(PAD_ALONG, extent[i] + 16) : Math.max(PAD_ACROSS, extent[i] + 32))
                    : (i == dominant ? Math.max(OPEN_ALONG, extent[i] + 24) : Math.max(OPEN_ACROSS, extent[i] + 24));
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

    /**
     * Automatically builds 1 or more combined axis-aligned boxes fitted to the nozzles and surrounding pad/trench walls.
     * In open air it yields a compact elongated box along the plume; near a pad or deflector it combines a tighter shaft
     * box around the nozzles with lateral/deflected arm boxes extending only along unobstructed channels.
     */
    public static VolumePlan planVolume(List<double[]> outlets, double ax, double ay, double az, BlockProbe probe) {
        if (outlets.isEmpty()) throw new IllegalArgumentException("At least one outlet is required");
        double len = Math.sqrt(ax * ax + ay * ay + az * az);
        if (len < 1e-6) { ax = 0; ay = -1; az = 0; }
        else { ax /= len; ay /= len; az /= len; }

        int minOx = Integer.MAX_VALUE, minOy = Integer.MAX_VALUE, minOz = Integer.MAX_VALUE;
        int maxOx = Integer.MIN_VALUE, maxOy = Integer.MIN_VALUE, maxOz = Integer.MIN_VALUE;
        double cx = 0, cy = 0, cz = 0;
        for (double[] o : outlets) {
            cx += o[0]; cy += o[1]; cz += o[2];
            int ix = (int) Math.floor(o[0]), iy = (int) Math.floor(o[1]), iz = (int) Math.floor(o[2]);
            minOx = Math.min(minOx, ix); maxOx = Math.max(maxOx, ix + 1);
            minOy = Math.min(minOy, iy); maxOy = Math.max(maxOy, iy + 1);
            minOz = Math.min(minOz, iz); maxOz = Math.max(maxOz, iz + 1);
        }
        cx /= outlets.size(); cy /= outlets.size(); cz /= outlets.size();

        double abx = Math.abs(ax), aby = Math.abs(ay), abz = Math.abs(az);
        int dom = abx >= aby && abx >= abz ? 0 : aby >= abz ? 1 : 2;
        int axisA = dom == 0 ? 1 : 0;
        int axisB = dom == 2 ? 1 : 2;

        // Find the actual impact down the centre first: the shoulders of a shaft are usually much higher
        // than its floor. Use an offset hit only when the centre spills into open air.
        int hitDist = -1, edgeDist = -1;
        int hitX = (int) Math.floor(cx), hitY = (int) Math.floor(cy), hitZ = (int) Math.floor(cz);
        int edgeX = hitX, edgeY = hitY, edgeZ = hitZ;
        int[][] offsets = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int d = 1; d <= 20; d++) {
            int x = (int) Math.floor(cx + ax * d), y = (int) Math.floor(cy + ay * d),
                    z = (int) Math.floor(cz + az * d);
            if (probe.isSolid(x, y, z)) {
                hitDist = d; hitX = x; hitY = y; hitZ = z;
                break;
            }
            if (edgeDist >= 0) continue;
            for (int[] off : offsets) {
                int wx = x + (axisA == 0 ? off[0] : axisB == 0 ? off[1] : 0);
                int wy = y + (axisA == 1 ? off[0] : axisB == 1 ? off[1] : 0);
                int wz = z + (axisA == 2 ? off[0] : axisB == 2 ? off[1] : 0);
                if (probe.isSolid(wx, wy, wz)) {
                    edgeDist = d; edgeX = wx; edgeY = wy; edgeZ = wz;
                    break;
                }
            }
        }
        if (hitDist < 0 && edgeDist >= 0) {
            hitDist = edgeDist; hitX = edgeX; hitY = edgeY; hitZ = edgeZ;
        }

        if (hitDist < 0) {
            // Open air: one compact box elongated forward along the jet axis.
            int ahead = Math.min(MAX_DIM - 8, OPEN_ALONG - 6);
            int behind = 6;
            int lat = Math.max(10, OPEN_ACROSS / 2);
            int[] min = {minOx - lat, minOy - lat, minOz - lat};
            int[] max = {maxOx + lat, maxOy + lat, maxOz + lat};
            double[] a = {ax, ay, az};
            for (int i = 0; i < 3; i++) {
                if (i == dom) {
                    int low = minOx_axis(minOx, minOy, minOz, i);
                    int high = maxOx_axis(maxOx, maxOy, maxOz, i);
                    min[i] = low - (a[i] >= 0 ? behind : ahead);
                    max[i] = high + (a[i] >= 0 ? ahead : behind);
                } else {
                    int drift = (int) Math.round(a[i] * ahead * 0.45);
                    if (drift >= 0) max[i] += Math.min(18, drift);
                    else min[i] += Math.max(-18, drift);
                }
            }
            Box b = fitBounds(new Box(min[0], min[1], min[2], max[0], max[1], max[2]), minOx, minOy, minOz, maxOx, maxOy, maxOz);
            return new VolumePlan(b, List.of(b), false);
        }

        // Pad / structure ahead: build a tight shaft box from nozzle to impact +2 m, then probe 4 lateral arms.
        var boxes = new ArrayList<Box>(5);
        int shaftLat = 7;
        int[] sMin = {minOx - shaftLat, minOy - shaftLat, minOz - shaftLat};
        int[] sMax = {maxOx + shaftLat, maxOy + shaftLat, maxOz + shaftLat};
        double[] aVec = {ax, ay, az};
        int forward = Math.min(24, hitDist + 3);
        int behind = 4;
        if (aVec[dom] >= 0) { sMin[dom] = minOx_axis(minOx, minOy, minOz, dom) - behind; sMax[dom] = Math.max(maxOx_axis(maxOx, maxOy, maxOz, dom), hitCoord(hitX, hitY, hitZ, dom) + 2) + 1; }
        else { sMax[dom] = maxOx_axis(maxOx, maxOy, maxOz, dom) + behind; sMin[dom] = Math.min(minOx_axis(minOx, minOy, minOz, dom), hitCoord(hitX, hitY, hitZ, dom) - 2); }
        if (sMax[dom] - sMin[dom] < Math.min(forward + behind, 12)) {
            if (aVec[dom] >= 0) sMax[dom] = sMin[dom] + Math.min(forward + behind, 12);
            else sMin[dom] = sMax[dom] - Math.min(forward + behind, 12);
        }
        // Adjust lateral bounds of the shaft slightly if jet is angled.
        for (int i : new int[]{axisA, axisB}) {
            int hc = hitCoord(hitX, hitY, hitZ, i);
            sMin[i] = Math.min(sMin[i], hc - shaftLat);
            sMax[i] = Math.max(sMax[i], hc + shaftLat + 1);
        }
        Box shaft = new Box(sMin[0], sMin[1], sMin[2], sMax[0], sMax[1], sMax[2]);
        boxes.add(shaft);

        // Start in the fluid immediately before impact, not up at a shaft shoulder.
        int ax0 = (int) Math.floor(cx + ax * Math.max(0, hitDist - 1));
        int ay0 = (int) Math.floor(cy + ay * Math.max(0, hitDist - 1));
        int az0 = (int) Math.floor(cz + az * Math.max(0, hitDist - 1));
        int armLow = aVec[dom] >= 0 ? Math.min(hitCoord(hitX, hitY, hitZ, dom) + 3, sMax[dom]) - 11
                : Math.max(hitCoord(hitX, hitY, hitZ, dom) - 2, sMin[dom]);
        int armHigh = aVec[dom] >= 0 ? Math.min(hitCoord(hitX, hitY, hitZ, dom) + 3, sMax[dom])
                : armLow + 12;

        int upstream = aVec[dom] >= 0 ? -1 : 1;
        int reachPosA = probeArm(probe, ax0, ay0, az0, axisA, +1, axisB, upstream, BRANCH_PROBE);
        int reachNegA = probeArm(probe, ax0, ay0, az0, axisA, -1, axisB, upstream, BRANCH_PROBE);
        int reachPosB = probeArm(probe, ax0, ay0, az0, axisB, +1, axisA, upstream, BRANCH_PROBE);
        int reachNegB = probeArm(probe, ax0, ay0, az0, axisB, -1, axisA, upstream, BRANCH_PROBE);

        // If all 4 lateral arms are fairly open (flat pad), combine into a wide horizontal pad slab;
        // otherwise keep asymmetric trench arm boxes so walls/solid ground aren't wasted.
        int anchorA = hitCoord(ax0, ay0, az0, axisA);
        int anchorB = hitCoord(ax0, ay0, az0, axisB);
        int slabWidthA = Math.max(6, Math.min(11, Math.min(reachPosB, reachNegB) > 12 ? 12 : 7));
        int slabWidthB = Math.max(6, Math.min(11, Math.min(reachPosA, reachNegA) > 12 ? 12 : 7));

        if (reachPosA >= 14 && reachNegA >= 14 && reachPosB >= 14 && reachNegB >= 14) {
            // Wide flat pad: add one slab spanning all lateral spread.
            int[] pMin = new int[3], pMax = new int[3];
            pMin[dom] = armLow; pMax[dom] = armHigh;
            pMin[axisA] = Math.min(sMin[axisA], anchorA - Math.min(20, reachNegA));
            pMax[axisA] = Math.max(sMax[axisA], anchorA + Math.min(20, reachPosA) + 1);
            pMin[axisB] = Math.min(sMin[axisB], anchorB - Math.min(20, reachNegB));
            pMax[axisB] = Math.max(sMax[axisB], anchorB + Math.min(20, reachPosB) + 1);
            boxes.add(new Box(pMin[0], pMin[1], pMin[2], pMax[0], pMax[1], pMax[2]));
        } else {
            // Trench / asymmetric pad: add arm box only where there is room past the shaft.
            addArmBox(boxes, dom, axisA, axisB, armLow, armHigh, anchorA, anchorB, reachNegA, reachPosA, slabWidthA, sMin[axisA], sMax[axisA]);
            addArmBox(boxes, dom, axisB, axisA, armLow, armHigh, anchorB, anchorA, reachNegB, reachPosB, slabWidthB, sMin[axisB], sMax[axisB]);
            ConnectedGasRoutes.extend(boxes, probe, ax0, ay0, az0, dom, axisA, axisB, upstream, armLow, armHigh);
        }

        Box bounds = boxes.getFirst();
        for (int i = 1; i < boxes.size(); i++) bounds = bounds.union(boxes.get(i));
        Box clamped = fitBounds(bounds, minOx, minOy, minOz, maxOx, maxOy, maxOz);
        var clipped = new ArrayList<Box>(boxes.size());
        for (Box b : boxes) {
            Box c = new Box(
                    Math.max(clamped.minX, b.minX), Math.max(clamped.minY, b.minY), Math.max(clamped.minZ, b.minZ),
                    Math.min(clamped.maxX, b.maxX), Math.min(clamped.maxY, b.maxY), Math.min(clamped.maxZ, b.maxZ));
            if (c.sizeX() > 0 && c.sizeY() > 0 && c.sizeZ() > 0) clipped.add(c);
        }
        if (clipped.isEmpty()) clipped.add(clamped);
        return new VolumePlan(clamped, List.copyOf(clipped), true);
    }

    private static void addArmBox(List<Box> out, int dom, int armAxis, int crossAxis, int domLow, int domHigh,
                                  int anchorArm, int anchorCross, int reachNeg, int reachPos, int halfCross,
                                  int shaftMinArm, int shaftMaxArm) {
        int aMin = Math.min(shaftMinArm, anchorArm - reachNeg);
        int aMax = Math.max(shaftMaxArm, anchorArm + reachPos + 1);
        if (aMin >= shaftMinArm && aMax <= shaftMaxArm) return;
        int[] bMin = new int[3], bMax = new int[3];
        bMin[dom] = domLow; bMax[dom] = domHigh;
        bMin[armAxis] = aMin; bMax[armAxis] = aMax;
        bMin[crossAxis] = anchorCross - halfCross;
        bMax[crossAxis] = anchorCross + halfCross + 1;
        out.add(new Box(bMin[0], bMin[1], bMin[2], bMax[0], bMax[1], bMax[2]));
    }

    /** Follow face-connected open cells in a small cross-section of a straight channel. */
    private static int probeArm(BlockProbe probe, int ox, int oy, int oz, int armAxis, int sign, int crossAxis,
                                int upstream, int maxReach) {
        // A clear centre line proves full reach. At an obstruction, restart the flood at the
        // origin: a connected detour can begin several slices before the obstruction.
        int straight = 0;
        for (; straight < maxReach; straight++) {
            int along = straight * sign;
            if (probe.isSolid(ox + (armAxis == 0 ? along : 0), oy + (armAxis == 1 ? along : 0),
                    oz + (armAxis == 2 ? along : 0))) break;
        }
        if (straight == maxReach || straight == 0) return straight;

        final int width = 5, all = (1 << 15) - 1;
        final int left = (1 << 0) | (1 << 5) | (1 << 10);
        final int right = left << 4;
        int from = 1 << 2;  // centre at impact level
        for (int d = 0; d < maxReach; d++) {
            int open = 0;
            for (int row = 0; row < 3; row++) for (int column = 0; column < width; column++) {
                int c = column - 2, h = row * upstream, along = d * sign;
                int x = ox + (armAxis == 0 ? along : crossAxis == 0 ? c : h);
                int y = oy + (armAxis == 1 ? along : crossAxis == 1 ? c : h);
                int z = oz + (armAxis == 2 ? along : crossAxis == 2 ? c : h);
                if (!probe.isSolid(x, y, z)) open |= 1 << (row * width + column);
            }
            int reached = from & open;
            if (reached == 0) return d;
            if (open == all) {
                from = all;
                continue;
            }
            // Flood laterally in this slice only after a face-connected entry from the preceding slice.
            while (true) {
                int spread = (reached | (reached & ~left) >>> 1 | (reached & ~right) << 1
                        | reached >>> width | reached << width) & open;
                if (spread == reached) break;
                reached = spread;
            }
            from = reached;
        }
        return maxReach;
    }

    private static int minOx_axis(int x, int y, int z, int a) { return a == 0 ? x : a == 1 ? y : z; }
    private static int maxOx_axis(int x, int y, int z, int a) { return a == 0 ? x : a == 1 ? y : z; }
    private static int hitCoord(int x, int y, int z, int a) { return a == 0 ? x : a == 1 ? y : z; }

    private static Box fitBounds(Box b, int minOx, int minOy, int minOz, int maxOx, int maxOy, int maxOz) {
        int[] min = {b.minX, b.minY, b.minZ};
        int[] max = {b.maxX, b.maxY, b.maxZ};
        int[] reqMin = {minOx - 4, minOy - 4, minOz - 4};
        int[] reqMax = {maxOx + 4, maxOy + 4, maxOz + 4};
        for (int i = 0; i < 3; i++) {
            min[i] = Math.min(min[i], reqMin[i]);
            max[i] = Math.max(max[i], reqMax[i]);
            while (max[i] - min[i] > MAX_DIM) {
                if (max[i] - reqMax[i] >= reqMin[i] - min[i] && max[i] > reqMax[i]) max[i]--;
                else if (min[i] < reqMin[i]) min[i]++;
                else break;
            }
        }
        while ((long) (max[0] - min[0]) * (max[1] - min[1]) * (max[2] - min[2]) > MAX_CELLS) {
            int widest = -1, bestSpan = 0;
            for (int i = 0; i < 3; i++) {
                int span = max[i] - min[i];
                if (span <= Math.max(8, reqMax[i] - reqMin[i])) continue;
                if (span > bestSpan) { bestSpan = span; widest = i; }
            }
            if (widest < 0) break;
            if (max[widest] - reqMax[widest] >= reqMin[widest] - min[widest] && max[widest] > reqMax[widest]) max[widest] -= 2;
            else min[widest] += 2;
        }
        return new Box(min[0], min[1], min[2], max[0], max[1], max[2]);
    }
}
