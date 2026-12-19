package dev.aerolith.gas;

import java.util.Arrays;
import java.util.List;

/**
 * Finds a sparse extension to the ordinary impact shaft/arms. This only chooses simulation cells;
 * it never copies a flow, heat or pressure value between cells. The solver still has real terrain
 * between adjacent cells, including walls inside a selected tile.
 */
final class ConnectedGasRoutes {
    private static final int RADIUS = 28, SIDE = RADIUS * 2 + 3, LAYER = SIDE * SIDE;
    private static final int TILE = 4, TILES = (RADIUS * 2 + 1 + TILE - 1) / TILE;
    // Independent limits on queue, terrain reads, and overlay subvolumes, even for a huge open room.
    private static final int OPEN_LIMIT = 768, PROBE_LIMIT = 2048, MAX_BOXES = 16;
    private static final ThreadLocal<Work> WORK = ThreadLocal.withInitial(Work::new);

    private static final class Work {
        final byte[] seen = new byte[LAYER * 3];
        final int[] queue = new int[OPEN_LIMIT], rows = new int[TILES];
    }

    static void extend(List<GasLayout.Box> boxes, GasLayout.BlockProbe terrain, int ox, int oy, int oz,
                       int dominant, int a, int b, int upstream, int low, int high) {
        if (terrain.isSolid(ox, oy, oz)) return;
        Work work = WORK.get();
        Arrays.fill(work.seen, (byte) 0);
        Arrays.fill(work.rows, 0);
        int start = (RADIUS + 1) * SIDE + RADIUS + 1;
        int head = 0, tail = 1, layerEnd = 1, probes = 1;
        work.queue[0] = start;
        work.seen[start] = 1;
        final int[] origin = {ox, oy, oz};
        for (int steps = 0; head < tail && steps < RADIUS; steps++) {
            while (head < layerEnd) {
                int here = work.queue[head++];
                for (int d = 0; d < 6; d++) {
                    int next = here + switch (d) {
                        case 0 -> 1; case 1 -> -1; case 2 -> SIDE; case 3 -> -SIDE;
                        case 4 -> LAYER; default -> -LAYER;
                    };
                    // The outer sentinel row/column cannot be reached in RADIUS face steps.
                    if (next < 0 || next >= work.seen.length || work.seen[next] != 0) continue;
                    if (++probes > PROBE_LIMIT) return; // open field: use existing arms, not a truncated biased flood
                    work.seen[next] = 1;
                    int da = next % SIDE - RADIUS - 1, db = (next % LAYER) / SIDE - RADIUS - 1;
                    int dh = next / LAYER * upstream;
                    int x = ox + (a == 0 ? da : b == 0 ? db : dh);
                    int y = oy + (a == 1 ? da : b == 1 ? db : dh);
                    int z = oz + (a == 2 ? da : b == 2 ? db : dh);
                    if (terrain.isSolid(x, y, z)) continue;
                    boolean covered = false;
                    for (var box : boxes) if (box.contains(x, y, z)) { covered = true; break; }
                    if (!covered) {
                        // Do not grow an artificial halo around a corridor that simply opens into an
                        // outdoor field. A narrow passage or an elbow has banks on at least two sides.
                        int banks = 0;
                        for (int side = 0; side < 4; side++) {
                            int axis = side < 2 ? a : b, sign = (side & 1) == 0 ? 1 : -1;
                            for (int dist = 1; dist <= 3; dist++) {
                                if (++probes > PROBE_LIMIT) return;
                                int off = sign * dist;
                                if (terrain.isSolid(x + (axis == 0 ? off : 0), y + (axis == 1 ? off : 0),
                                        z + (axis == 2 ? off : 0))) { banks++; break; }
                            }
                            if (banks >= 2) break;
                        }
                        if (banks < 2) continue;
                        work.rows[(db + RADIUS) / TILE] |= 1 << ((da + RADIUS) / TILE);
                    }
                    if (tail == OPEN_LIMIT) return;
                    work.queue[tail++] = next;
                }
            }
            layerEnd = tail;
        }
        int oldCount = boxes.size();
        // Greedily coalesce adjacent selected tiles; the one-cell collar includes the real tunnel walls
        // and avoids placing an artificial open field boundary against the middle of the channel.
        for (int row = 0; row < TILES; row++) while (work.rows[row] != 0) {
            if (boxes.size() == MAX_BOXES) {
                boxes.subList(oldCount, boxes.size()).clear();
                return;
            }
            int begin = Integer.numberOfTrailingZeros(work.rows[row]);
            int width = Integer.numberOfTrailingZeros(~(work.rows[row] >>> begin));
            int mask = ((1 << width) - 1) << begin;
            int endRow = row;
            while (endRow < TILES && (work.rows[endRow] & mask) == mask) work.rows[endRow++] &= ~mask;
            int[] mn = new int[3], mx = new int[3];
            mn[dominant] = low; mx[dominant] = high;
            mn[a] = origin[a] + begin * TILE - RADIUS - 1;
            mx[a] = origin[a] + Math.min(RADIUS + 1, (begin + width) * TILE - RADIUS) + 1;
            mn[b] = origin[b] + row * TILE - RADIUS - 1;
            mx[b] = origin[b] + Math.min(RADIUS + 1, endRow * TILE - RADIUS) + 1;
            boxes.add(new GasLayout.Box(mn[0], mn[1], mn[2], mx[0], mx[1], mx[2]));
        }
    }

    private ConnectedGasRoutes() {}
}
