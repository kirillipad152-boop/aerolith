package dev.aerolith.gas;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The gas around one nozzle: a {@link GasGrid} placed in the world, kept centred on the jet as it moves, with the
 * solid cells of terrain and craft filled in by the caller and gas injected through the nozzle's cross-section. It does
 * not know about Minecraft; the world is whole-metre cells, cell {@code (x, y, z)} covering world
 * {@code [ox + x, ox + x + 1) × ...}, which is also how blocks sit.
 */
public final class GasDomain {
    public static final int DEFAULT_SIZE = 24;
    private static final int MARGIN = 4;
    private static final int MAX_SPRAY_CELLS = 8192;
    private static final int[] NO_OPEN_CELLS = new int[0];

    /** Extent in cells along x, y and z. */
    public final int nx, ny, nz;
    public final GasGrid grid;
    private int ox, oy, oz;
    private boolean placed;

    /** Cells held by terrain, which changes rarely, and by crafts, which move. Both are 1 for solid. */
    public final byte[] terrain, craft;
    /** Active sub-volume mask: 1 inside the union of sub-boxes, 0 outside (open exit / skipped). */
    public final byte[] region;
    /** Per solid cell: which body owns it (0 terrain, 1.. a craft the caller numbered) and which block of it. */
    public final short[] owner;
    public final long[] block;

    private List<GasLayout.Box> boxes;
    private boolean customRegion;
    private boolean regionDirty;

    private final int[] singleOpenCell = new int[1];
    private int[] injectXyz = new int[192];
    private int[] discXyz = new int[128];
    private int[] sprayCells = NO_OPEN_CELLS;

    private int stepsSinceTerrain = Integer.MAX_VALUE;
    private double smoothedMillis;
    private long lastTick = Long.MIN_VALUE;
    private double trappedMass;

    public GasDomain(int size) {
        this(size, size, size);
    }

    public GasDomain(int nx, int ny, int nz) {
        if (nx < 8 || ny < 8 || nz < 8) throw new IllegalArgumentException("A gas domain needs at least 8 cells each way");
        this.nx = nx;
        this.ny = ny;
        this.nz = nz;
        this.grid = new GasGrid(nx, ny, nz, 1f);
        int cells = nx * ny * nz;
        terrain = new byte[cells];
        craft = new byte[cells];
        region = new byte[cells];
        Arrays.fill(region, (byte) 1);
        boxes = List.of(new GasLayout.Box(0, 0, 0, nx, ny, nz));
        owner = new short[cells];
        block = new long[cells];
    }

    public int originX() { return ox; }
    public int originY() { return oy; }
    public int originZ() { return oz; }
    public boolean isPlaced() { return placed; }

    public int cell(int x, int y, int z) { return (z * ny + y) * nx + x; }

    public int cells() { return nx * ny * nz; }

    /** World cell to grid cell; returns false when it is outside. */
    public boolean contains(int wx, int wy, int wz) {
        int x = wx - ox, y = wy - oy, z = wz - oz;
        return placed && x >= 0 && y >= 0 && z >= 0 && x < nx && y < ny && z < nz;
    }

    /**
     * Moves or places the domain at exact world origin {@code (wantX, wantY, wantZ)}, shifting gas with it.
     *
     * @return true if the origin changed, so terrain must be sampled again
     */
    public boolean place(int wantX, int wantY, int wantZ) {
        if (!placed) {
            ox = wantX; oy = wantY; oz = wantZ;
            placed = true;
            stepsSinceTerrain = Integer.MAX_VALUE;
            regionDirty |= customRegion;
            return true;
        }
        if (ox == wantX && oy == wantY && oz == wantZ) return false;
        int dx = wantX - ox, dy = wantY - oy, dz = wantZ - oz;
        if (Math.abs(dx) >= nx || Math.abs(dy) >= ny || Math.abs(dz) >= nz) {
            grid.shift(nx, ny, nz);
        } else {
            grid.shift(dx, dy, dz);
        }
        ox = wantX; oy = wantY; oz = wantZ;
        stepsSinceTerrain = Integer.MAX_VALUE;
        regionDirty |= customRegion;
        return true;
    }

    /**
     * Sets the active combined boxes (in world coordinates) inside the domain bounds. Any cell outside the union
     * of boxes acts as an open-pressure exit and is skipped during simulation and terrain scanning.
     */
    public void setWorldBoxes(List<GasLayout.Box> worldBoxes) {
        if (worldBoxes == null || worldBoxes.isEmpty()) {
            List<GasLayout.Box> full = List.of(new GasLayout.Box(0, 0, 0, nx, ny, nz));
            if (full.equals(this.boxes)) return;
            this.boxes = full;
            this.customRegion = false;
            Arrays.fill(region, (byte) 1);
            regionDirty = true;
            return;
        }
        var local = new ArrayList<GasLayout.Box>(worldBoxes.size());
        for (var b : worldBoxes) {
            int x0 = Math.clamp(b.minX() - ox, 0, nx);
            int y0 = Math.clamp(b.minY() - oy, 0, ny);
            int z0 = Math.clamp(b.minZ() - oz, 0, nz);
            int x1 = Math.clamp(b.maxX() - ox, 0, nx);
            int y1 = Math.clamp(b.maxY() - oy, 0, ny);
            int z1 = Math.clamp(b.maxZ() - oz, 0, nz);
            if (x1 > x0 && y1 > y0 && z1 > z0) {
                local.add(new GasLayout.Box(x0, y0, z0, x1, y1, z1));
            }
        }
        if (local.isEmpty()) {
            local.add(new GasLayout.Box(0, 0, 0, nx, ny, nz));
        }
        if (local.equals(this.boxes)) return;
        this.boxes = List.copyOf(local);
        Arrays.fill(region, (byte) 0);
        boolean all = false;
        for (var b : local) {
            if (b.minX() == 0 && b.minY() == 0 && b.minZ() == 0 && b.maxX() == nx && b.maxY() == ny && b.maxZ() == nz) {
                Arrays.fill(region, (byte) 1);
                all = true;
                break;
            }
            for (int z = b.minZ(); z < b.maxZ(); z++) {
                for (int y = b.minY(); y < b.maxY(); y++) {
                    int row = (z * ny + y) * nx;
                    Arrays.fill(region, row + b.minX(), row + b.maxX(), (byte) 1);
                }
            }
        }
        this.customRegion = !all;
        this.regionDirty = true;
    }

    public List<GasLayout.Box> localBoxes() { return boxes; }

    public int[] packedLocalBoxes() {
        int[] packed = new int[boxes.size() * 6];
        for (int i = 0; i < boxes.size(); i++) {
            var b = boxes.get(i);
            int base = i * 6;
            packed[base] = b.minX();
            packed[base + 1] = b.minY();
            packed[base + 2] = b.minZ();
            packed[base + 3] = b.maxX();
            packed[base + 4] = b.maxY();
            packed[base + 5] = b.maxZ();
        }
        return packed;
    }

    /**
     * Places or moves the window so the plume has room ahead of the nozzle: the outlet sits a quarter of the way in
     * along the jet's dominant axis and in the middle across it. The window only moves once the outlet comes within
     * a few cells of an edge, so a craft that creeps does not shift it every tick.
     *
     * @return true if the window moved, so the terrain mask must be sampled again
     */
    public boolean follow(double outletX, double outletY, double outletZ, double axisX, double axisY, double axisZ) {
        int wantX = (int) Math.floor(outletX - nx / 2.0 + axisX * nx * 0.25);
        int wantY = (int) Math.floor(outletY - ny / 2.0 + axisY * ny * 0.25);
        int wantZ = (int) Math.floor(outletZ - nz / 2.0 + axisZ * nz * 0.25);
        if (!placed) {
            ox = wantX; oy = wantY; oz = wantZ;
            placed = true;
            stepsSinceTerrain = Integer.MAX_VALUE;
            return true;
        }
        int ix = (int) Math.floor(outletX) - ox, iy = (int) Math.floor(outletY) - oy, iz = (int) Math.floor(outletZ) - oz;
        boolean near = ix < MARGIN || iy < MARGIN || iz < MARGIN || ix >= nx - MARGIN || iy >= ny - MARGIN || iz >= nz - MARGIN;
        if (!near) return false;
        int dx = wantX - ox, dy = wantY - oy, dz = wantZ - oz;
        if (Math.abs(dx) >= nx || Math.abs(dy) >= ny || Math.abs(dz) >= nz) {
            // Teleported: nothing carries over.
            grid.shift(nx, ny, nz);
        } else {
            grid.shift(dx, dy, dz);
        }
        ox = wantX; oy = wantY; oz = wantZ;
        stepsSinceTerrain = Integer.MAX_VALUE;
        regionDirty |= customRegion;
        return true;
    }

    /** True when the terrain mask should be sampled again: after a move, and every {@code every} steps otherwise. */
    public boolean terrainDue(int every) {
        return stepsSinceTerrain >= every;
    }

    public void terrainSampled() { stepsSinceTerrain = 0; }

    public void clearCraft() {
        java.util.Arrays.fill(craft, (byte) 0);
    }

    /** Merges terrain and craft cells into the grid; walls are rebuilt only if something changed. */
    public boolean commitSolids() {
        return commitSolids(-1);
    }

    /**
     * As {@link #commitSolids()}, but the cell {@code fluidCell} (an index from {@link #cell}) stays open whatever the
     * masks say: the nozzle's mouth. Blocks are whole metres, so a rotated craft's own nozzle block can land in the cell
     * its outlet is in; that must not count as a wall.
     */
    public boolean commitSolids(int fluidCell) {
        boolean regionChanged = flushRegion();
        if (fluidCell < 0) return grid.setSolidsMerged(terrain, craft, NO_OPEN_CELLS) | regionChanged;
        singleOpenCell[0] = fluidCell;
        return grid.setSolidsMerged(terrain, craft, singleOpenCell) | regionChanged;
    }

    /** As {@link #commitSolids(int)} with several nozzles' mouths held open. */
    public boolean commitSolids(int[] fluidCells) {
        boolean regionChanged = flushRegion();
        return grid.setSolidsMerged(terrain, craft, fluidCells) | regionChanged;
    }

    private boolean flushRegion() {
        if (!regionDirty) return false;
        regionDirty = false;
        return grid.setRegion(region);
    }

    /**
     * Gas that has nowhere at all to go because the nozzle's mouth is covered: it is kept, one cubic metre's worth, and
     * the pressure it makes is what a sealed chamber of that size would have. It fades when the mouth opens.
     */
    public void trap(double massFlow, double seconds) {
        trappedMass += massFlow * seconds;
    }

    public void releaseTrapped(double seconds) {
        trappedMass = trappedMass <= 1e-6 ? 0 : trappedMass * Math.exp(-seconds / 0.25);
    }

    public double trappedGaugePascals() {
        return trappedMass * grid.soundSpeed() * grid.soundSpeed();
    }

    /**
     * Injects {@code massFlow} kg/s through a nozzle of the given radius, leaving along {@code axis} at {@code speed}
     * m/s and {@code temperatureExcess} kelvin above ambient. A jet is continuous, so the gas is laid along the path it
     * covers in one step (at most as far as the grid lets gas travel, a few cells) and stops at the first wall; dropping
     * a whole step's gas into one cell would make the plume a string of puffs. The flow is shared between the cells
     * of the nozzle's disc, which is one cell for an ordinary rocket nozzle, and between the cells along the path.
     */
    public int inject(double x, double y, double z, double axisX, double axisY, double axisZ, double radius,
                      double massFlow, double speed, double temperatureExcess, double seconds) {
        int path = (int) Math.clamp(Math.ceil(Math.min(speed, grid.maxSpeed()) * seconds), 1, 6);
        int discCount = discCells(x, y, z, axisX, axisY, axisZ, radius);
        int baseX = (int) Math.floor(x) - ox;
        int baseY = (int) Math.floor(y) - oy;
        int baseZ = (int) Math.floor(z) - oz;
        int needed = discCount * path * 3;
        if (injectXyz.length < needed) injectXyz = new int[needed];
        int count = 0;
        for (int d = 0; d < discCount; d++) {
            int dx = discXyz[d * 3] - baseX;
            int dy = discXyz[d * 3 + 1] - baseY;
            int dz = discXyz[d * 3 + 2] - baseZ;
            for (int k = 0; k < path; k++) {
                int px = (int) Math.floor(x + axisX * k) - ox + dx;
                int py = (int) Math.floor(y + axisY * k) - oy + dy;
                int pz = (int) Math.floor(z + axisZ * k) - oz + dz;
                if (px < 0 || py < 0 || pz < 0 || px >= nx || py >= ny || pz >= nz) break;
                if (grid.isSolid(px, py, pz)) break;
                if (k > 0) {
                    boolean dup = false;
                    for (int i = 0; i < count; i++) {
                        if (injectXyz[i * 3] == px && injectXyz[i * 3 + 1] == py && injectXyz[i * 3 + 2] == pz) {
                            dup = true;
                            break;
                        }
                    }
                    if (dup) continue;
                }
                injectXyz[count * 3] = px;
                injectXyz[count * 3 + 1] = py;
                injectXyz[count * 3 + 2] = pz;
                count++;
            }
        }
        if (count == 0) return 0;
        double each = massFlow / count;
        grid.injectBatch(injectXyz, count, each, axisX * speed, axisY * speed, axisZ * speed, temperatureExcess, 1, seconds);
        return count;
    }

    private int discCells(double x, double y, double z, double ax, double ay, double az, double radius) {
        int cx = (int) Math.floor(x) - ox, cy = (int) Math.floor(y) - oy, cz = (int) Math.floor(z) - oz;
        int count = 0;
        discXyz[0] = cx;
        discXyz[1] = cy;
        discXyz[2] = cz;
        count++;
        if (radius < 0.9) return count;
        int n = (int) Math.min(3, Math.ceil(radius));
        for (int dx = -n; dx <= n; dx++) for (int dy = -n; dy <= n; dy++) for (int dz = -n; dz <= n; dz++) {
            if (dx == 0 && dy == 0 && dz == 0) continue;
            double along = dx * ax + dy * ay + dz * az;
            double across2 = dx * dx + dy * dy + dz * dz - along * along;
            if (Math.abs(along) < 0.6 && across2 <= radius * radius + 0.25) {
                int needed = (count + 1) * 3;
                if (discXyz.length < needed) discXyz = Arrays.copyOf(discXyz, discXyz.length * 2);
                discXyz[count * 3] = cx + dx;
                discXyz[count * 3 + 1] = cy + dy;
                discXyz[count * 3 + 2] = cz + dz;
                count++;
            }
        }
        return count;
    }

    /**
     * Sprays {@code kgPerSecond} of water in a cone: from the world point along the axis, spreading by
     * {@code halfAngleRadians}, over {@code range} metres or up to the first solid. The water is shared equally among the
     * cells of the cone that hold gas (not solid); what evaporates is up to the heat in them, see
     * {@link GasGrid#addWater}. Returns how many cells got water.
     */
    public int sprayWater(double px, double py, double pz, double axisX, double axisY, double axisZ,
                          double kgPerSecond, double halfAngleRadians, double range) {
        double len = Math.sqrt(axisX * axisX + axisY * axisY + axisZ * axisZ);
        if (!placed || !(len > 1e-9) || !(kgPerSecond > 0) || !(range > 0)) return 0;
        double ax = axisX / len, ay = axisY / len, az = axisZ / len;
        double spread = Math.tan(Math.clamp(halfAngleRadians, 0.01, 1.2));
        // How far the spray gets before it meets a wall.
        double reach = range;
        for (double t = 0.5; t <= range; t += 0.5) {
            int cx = (int) Math.floor(px + ax * t) - ox, cy = (int) Math.floor(py + ay * t) - oy, cz = (int) Math.floor(pz + az * t) - oz;
            if (cx < 0 || cy < 0 || cz < 0 || cx >= nx || cy >= ny || cz >= nz) { reach = t; break; }
            int cell = cell(cx, cy, cz);
            if ((terrain[cell] | craft[cell]) != 0) { reach = t; break; }
        }
        double rMax = 0.3 + reach * spread;
        int x0 = (int) Math.floor(Math.min(px, px + ax * reach) - rMax) - ox, x1 = (int) Math.ceil(Math.max(px, px + ax * reach) + rMax) - ox;
        int y0 = (int) Math.floor(Math.min(py, py + ay * reach) - rMax) - oy, y1 = (int) Math.ceil(Math.max(py, py + ay * reach) + rMax) - oy;
        int z0 = (int) Math.floor(Math.min(pz, pz + az * reach) - rMax) - oz, z1 = (int) Math.ceil(Math.max(pz, pz + az * reach) + rMax) - oz;
        x0 = Math.max(0, x0); y0 = Math.max(0, y0); z0 = Math.max(0, z0);
        x1 = Math.min(nx, x1); y1 = Math.min(ny, y1); z1 = Math.min(nz, z1);
        if (x0 >= x1 || y0 >= y1 || z0 >= z1) return 0;
        int capacity = Math.min(MAX_SPRAY_CELLS, (x1 - x0) * (y1 - y0) * (z1 - z0));
        if (sprayCells.length < capacity) sprayCells = new int[capacity];
        int count = 0;
        for (int z = z0; z < z1 && count < MAX_SPRAY_CELLS; z++) for (int y = y0; y < y1 && count < MAX_SPRAY_CELLS; y++) for (int x = x0; x < x1 && count < MAX_SPRAY_CELLS; x++) {
            int cell = cell(x, y, z);
            if ((terrain[cell] | craft[cell]) != 0) continue;
            double dx = ox + x + 0.5 - px, dy = oy + y + 0.5 - py, dz = oz + z + 0.5 - pz;
            double s = dx * ax + dy * ay + dz * az;
            if (s < 0 || s > reach) continue;
            double perp2 = dx * dx + dy * dy + dz * dz - s * s;
            double r = 0.3 + s * spread;
            if (perp2 > r * r) continue;
            sprayCells[count++] = cell;
        }
        if (count == 0) return 0;
        grid.addUniformWater(sprayCells, count, kgPerSecond / count);
        return count;
    }

    /** Gauge pressure in the cell holding the world point, Pa; 0 outside the window. */
    public float gaugeAt(double wx, double wy, double wz) {
        int x = (int) Math.floor(wx) - ox, y = (int) Math.floor(wy) - oy, z = (int) Math.floor(wz) - oz;
        if (!placed || x < 0 || y < 0 || z < 0 || x >= nx || y >= ny || z >= nz) return 0;
        return grid.gaugePressure(x, y, z);
    }

    public void step(float dt) {
        long t = cpuNanos();
        grid.step(dt);
        double ms = (cpuNanos() - t) / 1e6;
        smoothedMillis = smoothedMillis == 0 ? ms : smoothedMillis * 0.8 + ms * 0.2;
        stepsSinceTerrain = stepsSinceTerrain == Integer.MAX_VALUE ? stepsSinceTerrain : stepsSinceTerrain + 1;
    }

    private static final java.lang.management.ThreadMXBean THREADS = java.lang.management.ManagementFactory.getThreadMXBean();
    private static final boolean CPU_TIME = THREADS.isCurrentThreadCpuTimeSupported();

    /**
     * CPU time of this thread, in nanoseconds, or the wall clock where that is not available. CPU time is what a step
     * costs the machine; wall time also counts the waiting when other threads (the game's) take the cores.
     */
    public static long cpuNanos() {
        return CPU_TIME ? THREADS.getCurrentThreadCpuTime() : System.nanoTime();
    }

    /** What a step has been costing lately, milliseconds; the server uses it to decide whether there is room for it. */
    public double expectedMillis() { return smoothedMillis; }

    /**
     * Called when a step is skipped for lack of time: the estimate fades so a domain that was once expensive (a cold
     * start, a sudden crowd of walls) is tried again in a few ticks instead of never. An expensive domain thereby runs
     * on every few-th tick, which averages out to the budget.
     */
    public void skipped() { smoothedMillis *= 0.85; }

    public long lastTick() { return lastTick; }
    public void markTick(long tick) { lastTick = tick; }
}
