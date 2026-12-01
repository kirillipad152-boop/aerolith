package dev.aerolith.gas;

import java.util.Arrays;

/**
 * A box of gas on a regular grid, advanced with a semi-implicit, mass-conserving pressure scheme. It has no dependency
 * on Minecraft: the caller fills in which cells are solid and where gas is injected, steps it, and reads pressure,
 * flow, heat and the load on walls back. Everything is in SI units; one cell is {@code h} metres.
 *
 * <h2>The model</h2>
 * The gas is isothermal for the purposes of pressure ({@code p = c² ρ}, with a fixed sound speed {@code c}), and carries
 * two passive tracers: heat (a temperature excess in kelvin, which never changes the pressure) and a fume fraction (how
 * much of the gas is exhaust rather than air). Mass flux density {@code F = ρ u} lives on the faces of the cells (a
 * staggered grid, so pressure and flux do not decouple), density in the cells.
 *
 * <p>A step advects the flux field with the flow (semi-Lagrangian, so it is stable at any speed), adds forces
 * (vorticity confinement, which keeps swirls alive on a coarse grid; buoyancy of hot gas), and then solves one
 * Helmholtz equation for the new pressure. That equation is the backward-Euler form of the acoustics, so the step is
 * stable however large it is compared with the time sound takes to cross a cell, which is what makes a 50 ms game tick
 * affordable: {@code p/c² − Δt² ∇²p = ρ − Δt ∇·F*}. Density is then updated from the flux difference, so mass is conserved
 * to rounding, and a closed cavity fed with gas builds pressure as it should.
 *
 * <h2>What it is not</h2>
 * It does not resolve shocks, supersonic cores or combustion. The speed of the gas inside the grid is capped at
 * {@code maxSpeed}; a source's mass flow is kept, and its heat, so a jet delivers the right mass and enthalpy and the
 * right back pressure when it is blocked, but not the right momentum. Thrust and the impact force of the fast core of a
 * plume remain the job of the caller's ray model.
 *
 * <h2>Cost</h2>
 * Only the part of the box where something is happening is stepped (the cells whose density or flow differ from still
 * ambient air, plus a margin), so a small plume in a large box costs what the plume costs. Walls are kept as masks that
 * are rebuilt only when a cell changes. The pressure solve is a preconditioned conjugate gradient started from the last
 * step's pressure; it dominates the cost, and {@link #phaseReport()} says by how much.
 */
public final class GasGrid {
    /** Cell size in metres. */
    public final float h;
    public final int nx, ny, nz;

    // Cell fields.
    private final float[] rho, p, heat, fume;
    private final byte[] solid;
    // Face fields: mass flux density rho*u normal to each face, kg/(m² s).
    private float[] fx, fy, fz;
    private float[] gx, gy, gz;
    // Scratch.
    private final float[] ux, uy, uz;
    private final float[] cu, cv, cw;
    private final float[] rhs, wx, wy, wz, wmag;
    /** Mass added to each cell this step, kg/(m³ s); taken into the pressure equation, then cleared. */
    private final float[] source;
    /** Heat and fume carried in by the sources this step, per kg/s of added gas; mixed in after the tracers have moved. */
    private final float[] sourceHeat, sourceFume;
    private int[] sourceCells = new int[64];
    private int sourceCount;
    private float[] heatNext, fumeNext;

    // Properties of the gas.
    private float soundSpeed = 293;
    private float ambientDensity = 1.225f;
    private float densityFloor = 1e-4f;
    private float maxSpeed = 60;
    private float vorticity = 0.25f;
    private float buoyancy = 0.0f;
    private float heatDecaySeconds = 6;
    private float gravity = 9.80665f;
    private int pressureIterations = 80;
    /** The residual the pressure solve stops at, in kilograms per cubic metre; times c² it is the noise left in the pressure. */
    private float pressureTolerance = 2e-4f;

    // The part of the box that is doing anything: everything outside it is still ambient air and is not touched.
    private int x0, x1, y0, y1, z0, z1;

    // Walls: rebuilt lazily when a cell changes.
    private int solidVersion = 1, builtVersion = 0;
    private final byte[] fluidMask;      // bit d set: the neighbour in direction d (-x +x -y +y -z +z) is a fluid cell
    private final byte[] openAir;        // 1: a fluid cell joined to the edge of the grid, i.e. to the open atmosphere
    private float farFieldSeconds = 0.15f;
    private int[] floodQueue;
    private int[] wallFacesX = new int[0], wallFacesY = new int[0], wallFacesZ = new int[0];

    private int stepCounter;
    private final long[] phaseNanos = new long[8];
    private static final String[] PHASES = {"scan", "velocity", "vorticity", "advect", "pressure", "tracers", "other"};

    /** Nanoseconds spent in each phase of {@link #step} since the grid was made, as percentages, for profiling. */
    public String phaseReport() {
        StringBuilder out = new StringBuilder();
        long total = 0;
        for (long n : phaseNanos) total += n;
        for (int i = 0; i < PHASES.length; i++) out.append(String.format(java.util.Locale.ROOT, "%s %.0f%%  ", PHASES[i], 100.0 * phaseNanos[i] / Math.max(1, total)));
        return out.toString();
    }

    private double massInjected;
    private int cellsLastStep;
    private int iterationsLastStep;
    private float residualLastStep;

    public GasGrid(int nx, int ny, int nz, float cellSizeMetres) {
        if (nx < 2 || ny < 2 || nz < 2) throw new IllegalArgumentException("A gas grid needs at least 2 cells each way");
        if ((long) nx * ny * nz > 4_000_000L) throw new IllegalArgumentException("Gas grid too large");
        this.nx = nx;
        this.ny = ny;
        this.nz = nz;
        this.h = cellSizeMetres;
        int cells = nx * ny * nz;
        rho = new float[cells];
        p = new float[cells];
        heat = new float[cells];
        fume = new float[cells];
        solid = new byte[cells];
        fluidMask = new byte[cells];
        openAir = new byte[cells];
        fx = new float[(nx + 1) * ny * nz];
        fy = new float[nx * (ny + 1) * nz];
        fz = new float[nx * ny * (nz + 1)];
        gx = new float[fx.length];
        gy = new float[fy.length];
        gz = new float[fz.length];
        ux = new float[fx.length];
        uy = new float[fy.length];
        uz = new float[fz.length];
        cu = new float[cells];
        cv = new float[cells];
        cw = new float[cells];
        rhs = new float[cells];
        source = new float[cells];
        sourceHeat = new float[cells];
        sourceFume = new float[cells];
        wx = new float[cells];
        wy = new float[cells];
        wz = new float[cells];
        wmag = new float[cells];
        heatNext = new float[cells];
        fumeNext = new float[cells];
        setAmbient(1.225f);
        x0 = 0; x1 = nx; y0 = 0; y1 = ny; z0 = 0; z1 = nz;
    }

    // ---- configuration -------------------------------------------------------------------------------------------

    /** Sets the air density the box is filled with and that flows in through its open sides. 0 means vacuum. */
    public void setAmbient(float density) {
        ambientDensity = Math.max(0, density);
        float start = Math.max(densityFloor, ambientDensity);
        Arrays.fill(rho, start);
        for (int i = 0; i < rho.length; i++) p[i] = soundSpeed * soundSpeed * rho[i];
    }

    public void setSoundSpeed(float metresPerSecond) { soundSpeed = metresPerSecond; }
    public void setMaxSpeed(float metresPerSecond) { maxSpeed = metresPerSecond; }
    public float maxSpeed() { return maxSpeed; }
    public void setVorticityConfinement(float strength) { vorticity = strength; }
    public void setBuoyancy(float coefficientPerKelvin) { buoyancy = coefficientPerKelvin; }
    public void setHeatDecaySeconds(float seconds) { heatDecaySeconds = seconds; }
    public void setPressureIterations(int iterations) { pressureIterations = iterations; }
    public void setPressureTolerance(float kgPerCubicMetre) { pressureTolerance = kgPerCubicMetre; }
    /** How fast gas that has left the active box thins out into the open atmosphere around it. */
    public void setFarFieldSeconds(float seconds) { farFieldSeconds = seconds; }

    /**
     * Changes the density of the air around without disturbing the gas in the box: the quiet air outside the active box
     * settles to it within a fraction of a second. Use it when a craft climbs through the atmosphere.
     */
    public void setAmbientDensity(float density) {
        ambientDensity = Math.max(0, density);
    }

    public float ambientDensity() { return ambientDensity; }

    /**
     * Replaces the set of solid cells (1 = solid) and reports whether it differs from the current one. Walls are only
     * rebuilt when it does, so a still pad and a still craft cost nothing here.
     */
    public boolean setSolids(byte[] mask) {
        if (mask.length != solid.length) throw new IllegalArgumentException("mask has the wrong size");
        boolean changed = false;
        for (int i = 0; i < mask.length; i++) {
            byte v = (byte) (mask[i] != 0 ? 1 : 0);
            if (solid[i] == v) continue;
            changed = true;
            solid[i] = v;
            if (v != 0) {
                rho[i] = Math.max(densityFloor, ambientDensity);
                p[i] = ambientPressure();
                heat[i] = 0;
                fume[i] = 0;
            }
        }
        if (changed) solidVersion++;
        return changed;
    }

    /**
     * Moves the window over the world by whole cells: what was at cell {@code (x + dx, y + dy, z + dz)} is now at
     * {@code (x, y, z)}. Gas, heat and flow move with the world; cells that come into view hold still ambient air. The
     * caller sets the solid cells again afterwards.
     */
    public void shift(int dx, int dy, int dz) {
        if (dx == 0 && dy == 0 && dz == 0) return;
        float base = Math.max(densityFloor, ambientDensity);
        float[] tmp = new float[rho.length];
        shiftCells(rho, tmp, dx, dy, dz, base);
        shiftCells(heat, tmp, dx, dy, dz, 0);
        shiftCells(fume, tmp, dx, dy, dz, 0);
        for (int i = 0; i < rho.length; i++) p[i] = soundSpeed * soundSpeed * rho[i];
        shiftFaces(fx, nx + 1, ny, nz, dx, dy, dz);
        shiftFaces(fy, nx, ny + 1, nz, dx, dy, dz);
        shiftFaces(fz, nx, ny, nz + 1, dx, dy, dz);
        Arrays.fill(solid, (byte) 0);
        solidVersion++;
        x0 = 0; x1 = nx; y0 = 0; y1 = ny; z0 = 0; z1 = nz;
    }

    private void shiftCells(float[] a, float[] tmp, int dx, int dy, int dz, float fill) {
        for (int z = 0; z < nz; z++) for (int y = 0; y < ny; y++) for (int x = 0; x < nx; x++) {
            int sx = x + dx, sy = y + dy, sz = z + dz;
            tmp[(z * ny + y) * nx + x] = sx < 0 || sy < 0 || sz < 0 || sx >= nx || sy >= ny || sz >= nz ? fill : a[(sz * ny + sy) * nx + sx];
        }
        System.arraycopy(tmp, 0, a, 0, a.length);
    }

    private void shiftFaces(float[] a, int ex, int ey, int ez, int dx, int dy, int dz) {
        float[] tmp = new float[a.length];
        for (int z = 0; z < ez; z++) for (int y = 0; y < ey; y++) for (int x = 0; x < ex; x++) {
            int sx = x + dx, sy = y + dy, sz = z + dz;
            if (sx < 0 || sy < 0 || sz < 0 || sx >= ex || sy >= ey || sz >= ez) continue;
            tmp[(z * ey + y) * ex + x] = a[(sz * ey + sy) * ex + sx];
        }
        System.arraycopy(tmp, 0, a, 0, a.length);
    }

    public float ambientPressure() { return soundSpeed * soundSpeed * Math.max(densityFloor, ambientDensity); }
    public float soundSpeed() { return soundSpeed; }

    public int index(int x, int y, int z) { return (z * ny + y) * nx + x; }
    public boolean inside(int x, int y, int z) { return x >= 0 && y >= 0 && z >= 0 && x < nx && y < ny && z < nz; }

    public void setSolid(int x, int y, int z, boolean value) {
        int c = index(x, y, z);
        byte next = (byte) (value ? 1 : 0);
        if (solid[c] == next) return;
        solid[c] = next;
        solidVersion++;
        if (value) {
            rho[c] = Math.max(densityFloor, ambientDensity);
            p[c] = ambientPressure();
            heat[c] = 0;
            fume[c] = 0;
        }
    }

    public boolean isSolid(int x, int y, int z) { return solid[index(x, y, z)] != 0; }

    /** Marks the whole box as fluid again. Gas already in it stays. */
    public void clearSolids() {
        Arrays.fill(solid, (byte) 0);
        solidVersion++;
    }

    // ---- injecting gas -------------------------------------------------------------------------------------------

    /**
     * Adds gas to one cell over {@code seconds}: {@code massFlow} kg/s leaving at {@code (vx, vy, vz)} m/s with
     * {@code temperatureExcess} kelvin above ambient. The velocity is capped at the grid's maximum speed.
     */
    public void inject(int x, int y, int z, double massFlow, double vx, double vy, double vz,
                       double temperatureExcess, double fumeFraction, double seconds) {
        int c = index(x, y, z);
        if (solid[c] != 0 || !(massFlow > 0)) return;
        double volume = (double) h * h * h;
        double dm = massFlow * seconds;
        // The new gas's mass goes into the pressure equation as a source, so that mass and the flux it drives are settled
        // together within the step. Its heat and fume are mixed in after the tracers have been carried along by the
        // flow: mixing them in first would let the flow carry the fresh gas away and replace it with cold air.
        double added = dm / volume;
        if (source[c] == 0) {
            if (sourceCount == sourceCells.length) sourceCells = Arrays.copyOf(sourceCells, sourceCount * 2);
            sourceCells[sourceCount++] = c;
        }
        source[c] += (float) (added / seconds);
        sourceHeat[c] += (float) (temperatureExcess * added / seconds);
        sourceFume[c] += (float) (fumeFraction * added / seconds);
        massInjected += dm;
        double speed = Math.sqrt(vx * vx + vy * vy + vz * vz);
        if (speed > maxSpeed) {
            double scale = maxSpeed / speed;
            vx *= scale; vy *= scale; vz *= scale;
        }
        // Momentum carried by the new gas, shared between the two faces of the cell along each axis.
        double momentum = dm / volume * 0.5;
        addFlux(fx, (z * ny + y) * (nx + 1) + x, momentum * vx, blockedFace(x - 1, y, z, x, y, z));
        addFlux(fx, (z * ny + y) * (nx + 1) + x + 1, momentum * vx, blockedFace(x, y, z, x + 1, y, z));
        addFlux(fy, (z * (ny + 1) + y) * nx + x, momentum * vy, blockedFace(x, y - 1, z, x, y, z));
        addFlux(fy, (z * (ny + 1) + y + 1) * nx + x, momentum * vy, blockedFace(x, y, z, x, y + 1, z));
        addFlux(fz, (z * ny + y) * nx + x, momentum * vz, blockedFace(x, y, z - 1, x, y, z));
        addFlux(fz, ((z + 1) * ny + y) * nx + x, momentum * vz, blockedFace(x, y, z, x, y, z + 1));
    }

    private static void addFlux(float[] array, int index, double value, boolean blocked) {
        if (!blocked) array[index] += (float) value;
    }

    /** A face is closed to flow if a solid cell is on either side of it. The outside of the box is not solid. */
    private boolean blockedFace(int ax, int ay, int az, int bx, int by, int bz) {
        return inside(ax, ay, az) && solid[index(ax, ay, az)] != 0 || inside(bx, by, bz) && solid[index(bx, by, bz)] != 0;
    }

    // ---- reading it back -----------------------------------------------------------------------------------------

    public float density(int x, int y, int z) { return rho[index(x, y, z)]; }
    public float pressure(int x, int y, int z) { return soundSpeed * soundSpeed * rho[index(x, y, z)]; }
    public float heat(int x, int y, int z) { return heat[index(x, y, z)]; }
    public float fume(int x, int y, int z) { return fume[index(x, y, z)]; }

    /** Pressure above ambient in a cell, pascals. */
    public float gaugePressure(int x, int y, int z) { return pressure(x, y, z) - ambientPressure(); }

    /** Velocity at the centre of a cell, m/s, written into {@code out}. */
    public void velocity(int x, int y, int z, float[] out) {
        float r = Math.max(densityFloor, rho[index(x, y, z)]);
        out[0] = 0.5f * (fx[(z * ny + y) * (nx + 1) + x] + fx[(z * ny + y) * (nx + 1) + x + 1]) / r;
        out[1] = 0.5f * (fy[(z * (ny + 1) + y) * nx + x] + fy[(z * (ny + 1) + y + 1) * nx + x]) / r;
        out[2] = 0.5f * (fz[(z * ny + y) * nx + x] + fz[((z + 1) * ny + y) * nx + x]) / r;
    }

    /** Total gas in the box beyond what the same fluid cells would hold at ambient density, kilograms. */
    public double excessMass() {
        double sum = 0;
        float base = Math.max(densityFloor, ambientDensity);
        for (int i = 0; i < rho.length; i++) if (solid[i] == 0) sum += rho[i] - base;
        return sum * (double) h * h * h;
    }

    public double massInjected() { return massInjected; }
    public int cellsLastStep() { return cellsLastStep; }
    public int iterationsLastStep() { return iterationsLastStep; }
    public float residualLastStep() { return residualLastStep; }

    /** The box the last step worked in, as {@code {x0, y0, z0, x1, y1, z1}} (upper bounds exclusive). */
    public int[] activeBox() { return new int[]{x0, y0, z0, x1, y1, z1}; }

    // ---- the step ------------------------------------------------------------------------------------------------

    /** Advances the gas by {@code dt} seconds. */
    public void step(float dt) {
        long t = System.nanoTime();
        if (builtVersion != solidVersion) rebuildWalls();
        findActiveBox();
        t = lap(0, t);
        cellsLastStep = (x1 - x0) * (y1 - y0) * (z1 - z0);
        if (cellsLastStep == 0) {
            decayTracers(dt);
            clearSources();
            return;
        }
        computeVelocities();
        t = lap(1, t);
        if (vorticity > 0) confineVorticity(dt);
        if (buoyancy > 0) addBuoyancy(dt);
        t = lap(2, t);
        advectFluxes(dt);
        zeroWallFaces();
        t = lap(3, t);
        solvePressure(dt);
        t = lap(4, t);
        advectTracers(dt);
        mixSources(dt);
        decayTracers(dt);
        clearSources();
        lap(5, t);
    }

    /** Weighs the heat and fume of this step's new gas in with what the cell now holds. */
    private void mixSources(float dt) {
        for (int i = 0; i < sourceCount; i++) {
            int c = sourceCells[i];
            float added = source[c] * dt;
            float total = Math.max(densityFloor, rho[c]);
            float before = Math.max(0, total - added);
            heat[c] = (heat[c] * before + sourceHeat[c] * dt) / total;
            fume[c] = (fume[c] * before + sourceFume[c] * dt) / total;
        }
    }

    private void clearSources() {
        for (int i = 0; i < sourceCount; i++) {
            int c = sourceCells[i];
            source[c] = 0;
            sourceHeat[c] = 0;
            sourceFume[c] = 0;
        }
        sourceCount = 0;
    }

    private long lap(int phase, long since) {
        long now = System.nanoTime();
        phaseNanos[phase] += now - since;
        return now;
    }

    // ---- walls ---------------------------------------------------------------------------------------------------

    /** Neighbour masks and the list of faces that touch a wall, for the current set of solid cells. */
    private void rebuildWalls() {
        int sy = nx, sz = nx * ny;
        int[] lx = new int[16], ly = new int[16], lz = new int[16];
        int cx = 0, cy = 0, cz = 0;
        for (int z = 0; z < nz; z++) for (int y = 0; y < ny; y++) for (int x = 0; x < nx; x++) {
            int c = (z * ny + y) * nx + x;
            int mask = 0;
            if (solid[c] == 0) {
                if (x > 0 && solid[c - 1] == 0) mask |= 1;
                if (x < nx - 1 && solid[c + 1] == 0) mask |= 2;
                if (y > 0 && solid[c - sy] == 0) mask |= 4;
                if (y < ny - 1 && solid[c + sy] == 0) mask |= 8;
                if (z > 0 && solid[c - sz] == 0) mask |= 16;
                if (z < nz - 1 && solid[c + sz] == 0) mask |= 32;
            }
            fluidMask[c] = (byte) mask;
        }
        for (int z = 0; z < nz; z++) for (int y = 0; y < ny; y++) for (int x = 0; x <= nx; x++) {
            boolean a = x > 0 && solid[(z * ny + y) * nx + x - 1] != 0, b = x < nx && solid[(z * ny + y) * nx + x] != 0;
            if (a || b) { if (cx == lx.length) lx = Arrays.copyOf(lx, cx * 2); lx[cx++] = (z * ny + y) * (nx + 1) + x; }
        }
        for (int z = 0; z < nz; z++) for (int y = 0; y <= ny; y++) for (int x = 0; x < nx; x++) {
            boolean a = y > 0 && solid[(z * ny + y - 1) * nx + x] != 0, b = y < ny && solid[(z * ny + y) * nx + x] != 0;
            if (a || b) { if (cy == ly.length) ly = Arrays.copyOf(ly, cy * 2); ly[cy++] = (z * (ny + 1) + y) * nx + x; }
        }
        for (int z = 0; z <= nz; z++) for (int y = 0; y < ny; y++) for (int x = 0; x < nx; x++) {
            boolean a = z > 0 && solid[((z - 1) * ny + y) * nx + x] != 0, b = z < nz && solid[(z * ny + y) * nx + x] != 0;
            if (a || b) { if (cz == lz.length) lz = Arrays.copyOf(lz, cz * 2); lz[cz++] = (z * ny + y) * nx + x; }
        }
        floodOpenAir();
        wallFacesX = Arrays.copyOf(lx, cx);
        wallFacesY = Arrays.copyOf(ly, cy);
        wallFacesZ = Arrays.copyOf(lz, cz);
        builtVersion = solidVersion;
    }

    /** Marks every fluid cell that can be reached from the faces of the grid: only those can lose gas to the atmosphere. */
    private void floodOpenAir() {
        Arrays.fill(openAir, (byte) 0);
        if (floodQueue == null) floodQueue = new int[rho.length];
        int[] queue = floodQueue;
        int head = 0, tail = 0;
        int sy = nx, sz = nx * ny;
        for (int z = 0; z < nz; z++) for (int y = 0; y < ny; y++) for (int x = 0; x < nx; x++) {
            if (x != 0 && y != 0 && z != 0 && x != nx - 1 && y != ny - 1 && z != nz - 1) continue;
            int c = (z * ny + y) * nx + x;
            if (solid[c] == 0 && openAir[c] == 0) { openAir[c] = 1; queue[tail++] = c; }
        }
        while (head < tail) {
            int c = queue[head++];
            int m = fluidMask[c];
            if ((m & 1) != 0 && openAir[c - 1] == 0) { openAir[c - 1] = 1; queue[tail++] = c - 1; }
            if ((m & 2) != 0 && openAir[c + 1] == 0) { openAir[c + 1] = 1; queue[tail++] = c + 1; }
            if ((m & 4) != 0 && openAir[c - sy] == 0) { openAir[c - sy] = 1; queue[tail++] = c - sy; }
            if ((m & 8) != 0 && openAir[c + sy] == 0) { openAir[c + sy] = 1; queue[tail++] = c + sy; }
            if ((m & 16) != 0 && openAir[c - sz] == 0) { openAir[c - sz] = 1; queue[tail++] = c - sz; }
            if ((m & 32) != 0 && openAir[c + sz] == 0) { openAir[c + sz] = 1; queue[tail++] = c + sz; }
        }
    }

    private void zeroWallFaces() {
        for (int f : wallFacesX) fx[f] = 0;
        for (int f : wallFacesY) fy[f] = 0;
        for (int f : wallFacesZ) fz[f] = 0;
    }

    // ---- the active box ------------------------------------------------------------------------------------------

    /**
     * The smallest box, with a margin, that holds every cell whose density or flow differs from still ambient air. The
     * tracers do not count: a faint trail of heat does not need the fluid solved around it.
     */
    private void findActiveBox() {
        int minX = nx, minY = ny, minZ = nz, maxX = -1, maxY = -1, maxZ = -1;
        float base = Math.max(densityFloor, ambientDensity);
        float dRho = Math.max(0.015f * base, 1e-3f);
        float dFlux = Math.max(2.5f * base, 1e-3f);
        for (int z = 0; z < nz; z++) for (int y = 0; y < ny; y++) {
            int row = (z * ny + y) * nx;
            int frow = (z * ny + y) * (nx + 1), yrow = (z * (ny + 1) + y) * nx, zrow = (z * ny + y) * nx;
            for (int x = 0; x < nx; x++) {
                int c = row + x;
                if (solid[c] != 0) continue;
                float d = rho[c] - base;
                // Both faces of the cell count, or the box would lean toward the side that is checked.
                boolean busy = d > dRho || d < -dRho
                        || Math.abs(fx[frow + x]) > dFlux || Math.abs(fx[frow + x + 1]) > dFlux
                        || Math.abs(fy[yrow + x]) > dFlux || Math.abs(fy[yrow + x + nx]) > dFlux
                        || Math.abs(fz[zrow + x]) > dFlux || Math.abs(fz[zrow + x + nx * ny]) > dFlux;
                if (!busy) continue;
                if (x < minX) minX = x;
                if (x > maxX) maxX = x;
                if (y < minY) minY = y;
                if (y > maxY) maxY = y;
                if (z < minZ) minZ = z;
                if (z > maxZ) maxZ = z;
            }
        }
        for (int i = 0; i < sourceCount; i++) {
            int c = sourceCells[i];
            int sx = c % nx, sy = (c / nx) % ny, sz = c / (nx * ny);
            minX = Math.min(minX, sx); maxX = Math.max(maxX, sx);
            minY = Math.min(minY, sy); maxY = Math.max(maxY, sy);
            minZ = Math.min(minZ, sz); maxZ = Math.max(maxZ, sz);
        }
        if (maxX < 0) {
            x0 = x1 = y0 = y1 = z0 = z1 = 0;
            return;
        }
        // Room for the gas to spread within one step (at most a few cells) and for the open boundary of the box.
        int margin = 3;
        x0 = Math.max(0, minX - margin); x1 = Math.min(nx, maxX + 1 + margin);
        y0 = Math.max(0, minY - margin); y1 = Math.min(ny, maxY + 1 + margin);
        z0 = Math.max(0, minZ - margin); z1 = Math.min(nz, maxZ + 1 + margin);
    }

    // ---- velocities ----------------------------------------------------------------------------------------------

    /** Face velocities and cell-centred velocities over the active box and one cell beyond it. */
    private void computeVelocities() {
        int ax0 = Math.max(0, x0 - 1), ax1 = Math.min(nx, x1 + 1), ay0 = Math.max(0, y0 - 1), ay1 = Math.min(ny, y1 + 1);
        int az0 = Math.max(0, z0 - 1), az1 = Math.min(nz, z1 + 1);
        float cap = maxSpeed;
        float floor = densityFloor;
        for (int z = az0; z < az1; z++) for (int y = ay0; y < ay1; y++) {
            int row = (z * ny + y) * nx, frow = (z * ny + y) * (nx + 1);
            for (int x = ax0; x <= ax1; x++) {
                int c = row + x;
                float left = x > 0 ? rho[c - 1] : rho[c < row + nx ? c : c - 1];
                float right = x < nx ? rho[c] : rho[c - 1];
                float r = Math.max(floor, 0.5f * (left + right));
                ux[frow + x] = Math.clamp(fx[frow + x] / r, -cap, cap);
            }
        }
        for (int z = az0; z < az1; z++) for (int y = ay0; y <= ay1; y++) {
            int yrow = (z * (ny + 1) + y) * nx;
            for (int x = ax0; x < ax1; x++) {
                int below = y > 0 ? (z * ny + y - 1) * nx + x : (z * ny + y) * nx + x;
                int above = y < ny ? (z * ny + y) * nx + x : below;
                float r = Math.max(floor, 0.5f * (rho[below] + rho[above]));
                uy[yrow + x] = Math.clamp(fy[yrow + x] / r, -cap, cap);
            }
        }
        for (int z = az0; z <= az1; z++) for (int y = ay0; y < ay1; y++) {
            int zrow = (z * ny + y) * nx;
            for (int x = ax0; x < ax1; x++) {
                int back = z > 0 ? ((z - 1) * ny + y) * nx + x : zrow + x;
                int front = z < nz ? zrow + x : back;
                float r = Math.max(floor, 0.5f * (rho[back] + rho[front]));
                uz[zrow + x] = Math.clamp(fz[zrow + x] / r, -cap, cap);
            }
        }
        for (int z = az0; z < az1; z++) for (int y = ay0; y < ay1; y++) {
            int row = (z * ny + y) * nx, frow = (z * ny + y) * (nx + 1);
            for (int x = ax0; x < ax1; x++) {
                int c = row + x;
                if (solid[c] != 0) { cu[c] = cv[c] = cw[c] = 0; continue; }
                cu[c] = 0.5f * (ux[frow + x] + ux[frow + x + 1]);
                cv[c] = 0.5f * (uy[(z * (ny + 1) + y) * nx + x] + uy[(z * (ny + 1) + y + 1) * nx + x]);
                cw[c] = 0.5f * (uz[(z * ny + y) * nx + x] + uz[((z + 1) * ny + y) * nx + x]);
            }
        }
    }

    // ---- forces --------------------------------------------------------------------------------------------------

    private void confineVorticity(float dt) {
        int sy = nx, sz = nx * ny;
        int lx0 = Math.max(1, x0), lx1 = Math.min(nx - 1, x1), ly0 = Math.max(1, y0), ly1 = Math.min(ny - 1, y1);
        int lz0 = Math.max(1, z0), lz1 = Math.min(nz - 1, z1);
        float k = 0.5f / h;
        for (int z = lz0; z < lz1; z++) for (int y = ly0; y < ly1; y++) {
            int row = (z * ny + y) * nx;
            for (int x = lx0; x < lx1; x++) {
                int c = row + x;
                if (solid[c] != 0) { wx[c] = wy[c] = wz[c] = wmag[c] = 0; continue; }
                float a = (cw[c + sy] - cw[c - sy] - (cv[c + sz] - cv[c - sz])) * k;
                float b = (cu[c + sz] - cu[c - sz] - (cw[c + 1] - cw[c - 1])) * k;
                float d = (cv[c + 1] - cv[c - 1] - (cu[c + sy] - cu[c - sy])) * k;
                wx[c] = a; wy[c] = b; wz[c] = d;
                wmag[c] = (float) Math.sqrt(a * a + b * b + d * d);
            }
        }
        float cap = 0.5f * maxSpeed / Math.max(dt, 1e-6f);
        float scale = vorticity * h;
        for (int z = lz0 + 1; z < lz1 - 1; z++) for (int y = ly0 + 1; y < ly1 - 1; y++) {
            int row = (z * ny + y) * nx;
            for (int x = lx0 + 1; x < lx1 - 1; x++) {
                int c = row + x;
                if (solid[c] != 0 || wmag[c] < 1e-3f) continue;
                float g0 = (wmag[c + 1] - wmag[c - 1]) * 0.5f / h;
                float g1 = (wmag[c + sy] - wmag[c - sy]) * 0.5f / h;
                float g2 = (wmag[c + sz] - wmag[c - sz]) * 0.5f / h;
                float len = (float) Math.sqrt(g0 * g0 + g1 * g1 + g2 * g2) + 1e-6f;
                g0 /= len; g1 /= len; g2 /= len;
                // f = eps * h * (N x w): pushes gas around the vortex core and so keeps the swirl from smearing out.
                float fxv = Math.clamp(scale * (g1 * wz[c] - g2 * wy[c]), -cap, cap);
                float fyv = Math.clamp(scale * (g2 * wx[c] - g0 * wz[c]), -cap, cap);
                float fzv = Math.clamp(scale * (g0 * wy[c] - g1 * wx[c]), -cap, cap);
                float r = 0.5f * rho[c] * dt;
                int fxi = (z * ny + y) * (nx + 1) + x;
                fx[fxi] += r * fxv;
                fx[fxi + 1] += r * fxv;
                int fyi = (z * (ny + 1) + y) * nx + x;
                fy[fyi] += r * fyv;
                fy[fyi + nx] += r * fyv;
                int fzi = (z * ny + y) * nx + x;
                fz[fzi] += r * fzv;
                fz[fzi + sz] += r * fzv;
            }
        }
    }

    private void addBuoyancy(float dt) {
        for (int z = z0; z < z1; z++) for (int y = Math.max(1, y0); y < y1; y++) for (int x = x0; x < x1; x++) {
            int below = index(x, y - 1, z), above = index(x, y, z);
            if (solid[below] != 0 || solid[above] != 0) continue;
            float hot = 0.5f * (heat[below] + heat[above]);
            if (hot <= 0.01f) continue;
            float r = 0.5f * (rho[below] + rho[above]);
            fy[(z * (ny + 1) + y) * nx + x] += r * buoyancy * gravity * hot * dt;
        }
    }

    // ---- advection -----------------------------------------------------------------------------------------------

    private static final float MAX_TRACE = 4f;

    private void advectFluxes(float dt) {
        float s = dt / h;
        // x faces sit at (x, y+.5, z+.5): the y and z velocities there are the mean of the two cells either side.
        for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) {
            int row = (z * ny + y) * nx, frow = (z * ny + y) * (nx + 1);
            for (int x = x0 + 1; x < x1; x++) {
                int c = row + x;
                float v = 0.5f * (cv[c - 1] + cv[c]), w = 0.5f * (cw[c - 1] + cw[c]);
                gx[frow + x] = sample(fx, nx + 1, ny, nz,
                        x - clampTrace(ux[frow + x] * s), y - clampTrace(v * s), z - clampTrace(w * s));
            }
        }
        int sy = nx;
        for (int z = z0; z < z1; z++) for (int y = y0 + 1; y < y1; y++) {
            int yrow = (z * (ny + 1) + y) * nx, row = (z * ny + y) * nx;
            for (int x = x0; x < x1; x++) {
                int c = row + x;
                float u = 0.5f * (cu[c - sy] + cu[c]), w = 0.5f * (cw[c - sy] + cw[c]);
                gy[yrow + x] = sample(fy, nx, ny + 1, nz,
                        x - clampTrace(u * s), y - clampTrace(uy[yrow + x] * s), z - clampTrace(w * s));
            }
        }
        int sz = nx * ny;
        for (int z = z0 + 1; z < z1; z++) for (int y = y0; y < y1; y++) {
            int row = (z * ny + y) * nx;
            for (int x = x0; x < x1; x++) {
                int c = row + x;
                float u = 0.5f * (cu[c - sz] + cu[c]), v = 0.5f * (cv[c - sz] + cv[c]);
                gz[row + x] = sample(fz, nx, ny, nz + 1,
                        x - clampTrace(u * s), y - clampTrace(v * s), z - clampTrace(uz[row + x] * s));
            }
        }
        // Faces on the edge of the active box keep what they have.
        for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) {
            gx[(z * ny + y) * (nx + 1) + x0] = fx[(z * ny + y) * (nx + 1) + x0];
            gx[(z * ny + y) * (nx + 1) + x1] = fx[(z * ny + y) * (nx + 1) + x1];
        }
        for (int z = z0; z < z1; z++) for (int x = x0; x < x1; x++) {
            gy[(z * (ny + 1) + y0) * nx + x] = fy[(z * (ny + 1) + y0) * nx + x];
            gy[(z * (ny + 1) + y1) * nx + x] = fy[(z * (ny + 1) + y1) * nx + x];
        }
        for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) {
            gz[(z0 * ny + y) * nx + x] = fz[(z0 * ny + y) * nx + x];
            gz[(z1 * ny + y) * nx + x] = fz[(z1 * ny + y) * nx + x];
        }
        float[] t;
        t = fx; fx = gx; gx = t;
        t = fy; fy = gy; gy = t;
        t = fz; fz = gz; gz = t;
    }

    private static float clampTrace(float cells) { return Math.clamp(cells, -MAX_TRACE, MAX_TRACE); }

    /**
     * Trilinear sample of a face array {@code (ex, ey, ez)} large, at a position given in the array's own index space
     * (a face coordinate along the face's axis, a cell index across it); clamped at the edges of the array.
     */
    private static float sample(float[] a, int ex, int ey, int ez, float x, float y, float z) {
        return sampleIndex(a, ex, ey, ez, x, y, z);
    }

    private static float sampleIndex(float[] a, int ex, int ey, int ez, float x, float y, float z) {
        x = Math.clamp(x, 0, ex - 1.001f); y = Math.clamp(y, 0, ey - 1.001f); z = Math.clamp(z, 0, ez - 1.001f);
        int i = (int) x, j = (int) y, k = (int) z;
        float fx0 = x - i, fy0 = y - j, fz0 = z - k;
        int base = (k * ey + j) * ex + i;
        int dy = ex, dz = ey * ex;
        float c00 = a[base] + (a[base + 1] - a[base]) * fx0;
        float c10 = a[base + dy] + (a[base + dy + 1] - a[base + dy]) * fx0;
        float c01 = a[base + dz] + (a[base + dz + 1] - a[base + dz]) * fx0;
        float c11 = a[base + dz + dy] + (a[base + dz + dy + 1] - a[base + dz + dy]) * fx0;
        float c0 = c00 + (c10 - c00) * fy0;
        float c1 = c01 + (c11 - c01) * fy0;
        return c0 + (c1 - c0) * fz0;
    }

    // ---- pressure ------------------------------------------------------------------------------------------------

    /** What lies beside a cell along one axis: gas inside the active box, a wall, or open ambient air. */
    private static final int GAS = 0, WALL = 1, OPEN = 2;

    private int side(int c, int coord, int lo, int hi, int stride, int size, boolean positive) {
        if (positive) {
            if (coord < hi - 1) return solid[c + stride] != 0 ? WALL : GAS;
            if (coord == size - 1) return OPEN;
            return solid[c + stride] != 0 ? WALL : OPEN;
        }
        if (coord > lo) return solid[c - stride] != 0 ? WALL : GAS;
        if (coord == 0) return OPEN;
        return solid[c - stride] != 0 ? WALL : OPEN;
    }

    // Scratch for the conjugate-gradient solve, one value per cell.
    private float[] cgQ, cgR, cgD, cgA, cgInv, cgDiag;
    private byte[] cgGas;

    /**
     * Solves for the pressure above ambient, {@code q}, from {@code q/c² − Δt² ∇²q = (ρ − ρ₀) − Δt ∇·F* + Δt S} with a
     * Jacobi-preconditioned conjugate gradient, then corrects the fluxes and the density from it. The matrix is
     * symmetric and positive definite. Written for the excess, a wall and the open air outside the active box are both
     * simply {@code q = 0}, so the stencil needs no test for them: those cells hold zero and the sum over all six
     * neighbours is right. (Only the diagonal knows how many of a cell's neighbours are gas and how many are open air a
     * half cell away.) Cells on the edge of the whole grid, where a neighbour would be in another row, use a masked
     * stencil instead. The excess is also what a float can carry well: tens to thousands of pascals, not 10⁵.
     */
    private void solvePressure(float dt) {
        float c2 = soundSpeed * soundSpeed;
        float k = dt * dt / (h * h);
        float pAmbient = ambientPressure();
        float rhoAmbient = pAmbient / c2;
        int cells = rho.length;
        if (cgQ == null) {
            cgQ = new float[cells]; cgR = new float[cells]; cgD = new float[cells]; cgA = new float[cells];
            cgInv = new float[cells]; cgDiag = new float[cells]; cgGas = new byte[cells];
        }
        int sy = nx, sz = nx * ny;
        float base = 1f / c2;
        // The one-cell shell around the box is the open air the matrix refers to: it must read as zero.
        zeroShell(cgQ); zeroShell(cgD);
        long fluid = 0;
        for (int z = z0; z < z1; z++) {
            boolean shellZ = z == z0 || z == z1 - 1;
            for (int y = y0; y < y1; y++) {
                int row = (z * ny + y) * nx;
                boolean shellRow = shellZ || y == y0 || y == y1 - 1;
                for (int x = x0; x < x1; x++) {
                    int c = row + x;
                    if (solid[c] != 0) { rhs[c] = 0; cgDiag[c] = 1; cgInv[c] = 0; cgGas[c] = 0; cgQ[c] = 0; continue; }
                    fluid++;
                    float b = (rho[c] - rhoAmbient) - dt * divergence(c, x, y, z) + dt * source[c];
                    int mask = fluidMask[c];
                    float diag;
                    if (!shellRow && x != x0 && x != x1 - 1) {
                        diag = base + k * Integer.bitCount(mask);
                    } else {
                        // On the edge of the active box a neighbour outside it is open air, not gas.
                        diag = base;
                        mask = 0;
                        for (int d = 0; d < 6; d++) {
                            boolean positive = (d & 1) != 0;
                            int axis = d >> 1;
                            int stride = axis == 0 ? 1 : axis == 1 ? sy : sz;
                            int coord = axis == 0 ? x : axis == 1 ? y : z;
                            int lo = axis == 0 ? x0 : axis == 1 ? y0 : z0, hi = axis == 0 ? x1 : axis == 1 ? y1 : z1;
                            int size = axis == 0 ? nx : axis == 1 ? ny : nz;
                            int kind = side(c, coord, lo, hi, stride, size, positive);
                            if (kind == GAS) { diag += k; mask |= 1 << d; }
                            else if (kind == OPEN) {
                                diag += 2 * k;
                                // The gas that has left the box sits in the cells beside it; its pressure pushes back.
                                boolean onGridEdge = positive ? coord == size - 1 : coord == 0;
                                if (!onGridEdge) b += 2 * k * (c2 * rho[positive ? c + stride : c - stride] - pAmbient);
                            }
                        }
                    }
                    cgDiag[c] = diag;
                    cgInv[c] = 1f / diag;
                    cgGas[c] = (byte) mask;
                    rhs[c] = b;
                    cgQ[c] = p[c] - pAmbient;
                }
            }
        }
        // r = b - A q, z = r / diag, d = z
        applyA(cgQ, cgA, k, sy, sz);
        double rz = 0;
        for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) {
            int row = (z * ny + y) * nx;
            for (int x = x0; x < x1; x++) {
                int c = row + x;
                float r = (rhs[c] - cgA[c]) * (solid[c] != 0 ? 0 : 1);
                float zz = r * cgInv[c];
                cgR[c] = r;
                cgD[c] = zz;
                rz += (double) r * zz;
            }
        }
        // Stop when the residual is below the tolerance in every cell on average (r·z is r² over the diagonal).
        double tolerance = (double) pressureTolerance * pressureTolerance * fluid / (base + 6 * k);
        int sweeps = 0;
        for (int it = 0; it < pressureIterations && rz > tolerance; it++) {
            applyA(cgD, cgA, k, sy, sz);
            double dq = 0;
            for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) {
                int row = (z * ny + y) * nx;
                for (int x = x0; x < x1; x++) dq += (double) cgD[row + x] * cgA[row + x];
            }
            if (dq <= 0) break;
            float alpha = (float) (rz / dq);
            for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) {
                int row = (z * ny + y) * nx;
                for (int x = x0; x < x1; x++) {
                    int c = row + x;
                    cgQ[c] += alpha * cgD[c];
                    cgR[c] -= alpha * cgA[c];
                }
            }
            double rzNew = 0;
            for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) {
                int row = (z * ny + y) * nx;
                for (int x = x0; x < x1; x++) rzNew += (double) cgR[row + x] * (cgR[row + x] * cgInv[row + x]);
            }
            float beta = (float) (rzNew / rz);
            rz = rzNew;
            for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) {
                int row = (z * ny + y) * nx;
                for (int x = x0; x < x1; x++) {
                    int c = row + x;
                    cgD[c] = cgR[c] * cgInv[c] + beta * cgD[c];
                }
            }
            sweeps++;
        }
        iterationsLastStep = sweeps;
        residualLastStep = (float) Math.sqrt(rz * (base + 6 * k) / Math.max(1, fluid));
        for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) {
            int row = (z * ny + y) * nx;
            for (int x = x0; x < x1; x++) if (solid[row + x] == 0) p[row + x] = pAmbient + cgQ[row + x];
        }
        correctFluxes(dt, pAmbient);
        exchangeWithShell(dt, c2);
        for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) {
            int row = (z * ny + y) * nx;
            for (int x = x0; x < x1; x++) {
                int c = row + x;
                if (solid[c] != 0) continue;
                float r = Math.max(densityFloor, rho[c] - dt * divergence(c, x, y, z) + dt * source[c]);
                rho[c] = r;
                p[c] = c2 * r;
            }
        }
    }

    /** Zero the layer of cells just outside the active box, within the grid. */
    private void zeroShell(float[] a) {
        int ax0 = Math.max(0, x0 - 1), ax1 = Math.min(nx, x1 + 1), ay0 = Math.max(0, y0 - 1), ay1 = Math.min(ny, y1 + 1);
        int az0 = Math.max(0, z0 - 1), az1 = Math.min(nz, z1 + 1);
        for (int z = az0; z < az1; z++) for (int y = ay0; y < ay1; y++) {
            int row = (z * ny + y) * nx;
            if (z < z0 || z >= z1 || y < y0 || y >= y1) Arrays.fill(a, row + ax0, row + ax1, 0f);
            else {
                if (ax0 < x0) a[row + ax0] = 0;
                if (ax1 > x1) a[row + x1] = 0;
            }
        }
    }

    /**
     * {@code dst = A src} over the active box: {@code diag * src − k * (the six neighbours of src)}. The neighbours of
     * a cell not on the edge of the grid are all read, since walls and open air hold zero; edge cells use the mask.
     */
    private void applyA(float[] src, float[] dst, float k, int sy, int sz) {
        for (int z = z0; z < z1; z++) {
            boolean edgeZ = z == 0 || z == nz - 1;
            for (int y = y0; y < y1; y++) {
                int row = (z * ny + y) * nx;
                if (edgeZ || y == 0 || y == ny - 1) {
                    for (int x = x0; x < x1; x++) dst[row + x] = maskedAt(src, row + x, k, sy, sz);
                    continue;
                }
                int xa = x0, xb = x1;
                if (xa == 0) { dst[row] = maskedAt(src, row, k, sy, sz); xa = 1; }
                if (xb == nx) { dst[row + nx - 1] = maskedAt(src, row + nx - 1, k, sy, sz); xb = nx - 1; }
                for (int x = xa; x < xb; x++) {
                    int c = row + x;
                    dst[c] = cgDiag[c] * src[c] - k * (src[c - 1] + src[c + 1] + src[c - sy] + src[c + sy] + src[c - sz] + src[c + sz]);
                }
            }
        }
    }

    private float maskedAt(float[] v, int c, float k, int sy, int sz) {
        int m = cgGas[c];
        float sum = 0;
        if ((m & 1) != 0) sum += v[c - 1];
        if ((m & 2) != 0) sum += v[c + 1];
        if ((m & 4) != 0) sum += v[c - sy];
        if ((m & 8) != 0) sum += v[c + sy];
        if ((m & 16) != 0) sum += v[c - sz];
        if ((m & 32) != 0) sum += v[c + sz];
        return cgDiag[c] * v[c] - k * sum;
    }

    private float divergence(int c, int x, int y, int z) {
        int fxi = (z * ny + y) * (nx + 1) + x;
        int fyi = (z * (ny + 1) + y) * nx + x;
        int fzi = c;
        return (fx[fxi + 1] - fx[fxi] + fy[fyi + nx] - fy[fyi] + fz[fzi + nx * ny] - fz[fzi]) / h;
    }

    /** Pressure of the cell just outside the box on the given side, or ambient where that is the edge of the grid. */
    private float outsidePressure(int outside, boolean inGrid, float pAmbient, float c2) {
        return inGrid ? c2 * rho[outside] : pAmbient;
    }

    /** F -= Δt ∇p on every open face of the active box; the open side sees the gas that already left the box. */
    private void correctFluxes(float dt, float pAmbient) {
        float half = 0.5f * h;
        float inv = dt / h;
        float c2 = soundSpeed * soundSpeed;
        for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) {
            int row = (z * ny + y) * nx, frow = (z * ny + y) * (nx + 1);
            for (int x = x0 + 1; x < x1; x++) {
                int a = row + x - 1, b = row + x;
                if (solid[a] == 0 && solid[b] == 0) fx[frow + x] -= inv * (p[b] - p[a]);
            }
            int bl = row + x0, ar = row + x1 - 1;
            if (solid[bl] == 0 && (x0 == 0 || solid[bl - 1] == 0)) fx[frow + x0] -= dt * (p[bl] - outsidePressure(bl - 1, x0 > 0, pAmbient, c2)) / half;
            if (solid[ar] == 0 && (x1 == nx || solid[ar + 1] == 0)) fx[frow + x1] -= dt * (outsidePressure(ar + 1, x1 < nx, pAmbient, c2) - p[ar]) / half;
        }
        for (int z = z0; z < z1; z++) {
            for (int y = y0 + 1; y < y1; y++) {
                int yrow = (z * (ny + 1) + y) * nx, row = (z * ny + y) * nx;
                for (int x = x0; x < x1; x++) {
                    int a = row + x - nx, b = row + x;
                    if (solid[a] == 0 && solid[b] == 0) fy[yrow + x] -= inv * (p[b] - p[a]);
                }
            }
            for (int x = x0; x < x1; x++) {
                int b = (z * ny + y0) * nx + x, a = (z * ny + y1 - 1) * nx + x;
                if (solid[b] == 0 && (y0 == 0 || solid[b - nx] == 0))
                    fy[(z * (ny + 1) + y0) * nx + x] -= dt * (p[b] - outsidePressure(b - nx, y0 > 0, pAmbient, c2)) / half;
                if (solid[a] == 0 && (y1 == ny || solid[a + nx] == 0))
                    fy[(z * (ny + 1) + y1) * nx + x] -= dt * (outsidePressure(a + nx, y1 < ny, pAmbient, c2) - p[a]) / half;
            }
        }
        for (int z = z0 + 1; z < z1; z++) for (int y = y0; y < y1; y++) {
            int row = (z * ny + y) * nx;
            for (int x = x0; x < x1; x++) {
                int a = row + x - nx * ny, b = row + x;
                if (solid[a] == 0 && solid[b] == 0) fz[row + x] -= inv * (p[b] - p[a]);
            }
        }
        for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) {
            int b = (z0 * ny + y) * nx + x, a = ((z1 - 1) * ny + y) * nx + x;
            if (solid[b] == 0 && (z0 == 0 || solid[b - nx * ny] == 0))
                fz[b] -= dt * (p[b] - outsidePressure(b - nx * ny, z0 > 0, pAmbient, c2)) / half;
            if (solid[a] == 0 && (z1 == nz || solid[a + nx * ny] == 0))
                fz[z1 * nx * ny + y * nx + x] -= dt * (outsidePressure(a + nx * ny, z1 < nz, pAmbient, c2) - p[a]) / half;
        }
    }

    /**
     * Mass that crossed the edge of the active box lands in the cell beside it, so nothing is lost in a sealed room,
     * however small the box is. If the cell is open to the atmosphere the gas just joins the atmosphere, as it would
     * far from a real nozzle; keeping it would make the box grow to the size of the whole grid for no gain.
     */
    private void exchangeWithShell(float dt, float c2) {
        float inv = dt / h;
        for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) {
            int row = (z * ny + y) * nx, frow = (z * ny + y) * (nx + 1);
            if (x0 > 0 && solid[row + x0 - 1] == 0 && solid[row + x0] == 0) shellMass(row + x0 - 1, -inv * fx[frow + x0], c2);
            if (x1 < nx && solid[row + x1] == 0 && solid[row + x1 - 1] == 0) shellMass(row + x1, inv * fx[frow + x1], c2);
        }
        for (int z = z0; z < z1; z++) for (int x = x0; x < x1; x++) {
            int lo = (z * ny + y0) * nx + x, hi = (z * ny + y1 - 1) * nx + x;
            if (y0 > 0 && solid[lo - nx] == 0 && solid[lo] == 0) shellMass(lo - nx, -inv * fy[(z * (ny + 1) + y0) * nx + x], c2);
            if (y1 < ny && solid[hi + nx] == 0 && solid[hi] == 0) shellMass(hi + nx, inv * fy[(z * (ny + 1) + y1) * nx + x], c2);
        }
        for (int y = y0; y < y1; y++) for (int x = x0; x < x1; x++) {
            int lo = (z0 * ny + y) * nx + x, hi = ((z1 - 1) * ny + y) * nx + x;
            if (z0 > 0 && solid[lo - nx * ny] == 0 && solid[lo] == 0) shellMass(lo - nx * ny, -inv * fz[lo], c2);
            if (z1 < nz && solid[hi + nx * ny] == 0 && solid[hi] == 0) shellMass(hi + nx * ny, inv * fz[z1 * nx * ny + y * nx + x], c2);
        }
    }

    private void shellMass(int cell, float deltaDensity, float c2) {
        // Cells joined to the open atmosphere take the gas away into it; only a closed cavity keeps what reaches it.
        if (openAir[cell] != 0) return;
        float r = Math.max(densityFloor, rho[cell] + deltaDensity);
        rho[cell] = r;
        p[cell] = c2 * r;
    }

    // ---- tracers -------------------------------------------------------------------------------------------------

    /** Heat and fume ride the flow; one trilinear lookup, shared, moves both. */
    private void advectTracers(float dt) {
        float s = dt / h;
        float cap = maxSpeed;
        int sy = nx, sz = nx * ny;
        for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) {
            int row = (z * ny + y) * nx;
            for (int x = x0; x < x1; x++) {
                int c = row + x;
                if (solid[c] != 0) { heatNext[c] = 0; fumeNext[c] = 0; continue; }
                float bx = x + 0.5f - clampTrace(Math.clamp(cu[c], -cap, cap) * s) - 0.5f;
                float by = y + 0.5f - clampTrace(Math.clamp(cv[c], -cap, cap) * s) - 0.5f;
                float bz = z + 0.5f - clampTrace(Math.clamp(cw[c], -cap, cap) * s) - 0.5f;
                bx = Math.clamp(bx, 0, nx - 1.001f); by = Math.clamp(by, 0, ny - 1.001f); bz = Math.clamp(bz, 0, nz - 1.001f);
                int i = (int) bx, j = (int) by, k = (int) bz;
                float tx = bx - i, ty = by - j, tz = bz - k;
                int base = (k * ny + j) * nx + i;
                float w000 = (1 - tx) * (1 - ty) * (1 - tz), w100 = tx * (1 - ty) * (1 - tz);
                float w010 = (1 - tx) * ty * (1 - tz), w110 = tx * ty * (1 - tz);
                float w001 = (1 - tx) * (1 - ty) * tz, w101 = tx * (1 - ty) * tz;
                float w011 = (1 - tx) * ty * tz, w111 = tx * ty * tz;
                heatNext[c] = w000 * heat[base] + w100 * heat[base + 1] + w010 * heat[base + sy] + w110 * heat[base + sy + 1]
                        + w001 * heat[base + sz] + w101 * heat[base + sz + 1] + w011 * heat[base + sz + sy] + w111 * heat[base + sz + sy + 1];
                fumeNext[c] = w000 * fume[base] + w100 * fume[base + 1] + w010 * fume[base + sy] + w110 * fume[base + sy + 1]
                        + w001 * fume[base + sz] + w101 * fume[base + sz + 1] + w011 * fume[base + sz + sy] + w111 * fume[base + sz + sy + 1];
            }
        }
        for (int z = z0; z < z1; z++) for (int y = y0; y < y1; y++) {
            int row = (z * ny + y) * nx;
            System.arraycopy(heatNext, row + x0, heat, row + x0, x1 - x0);
            System.arraycopy(fumeNext, row + x0, fume, row + x0, x1 - x0);
        }
    }

    /** Heat and fume fade with a time constant; done over the whole grid every 8 steps, not every step. */
    private void decayTracers(float dt) {
        if (heatDecaySeconds <= 0) return;
        if ((++stepCounter & 7) != 0) return;
        float keepHeat = (float) Math.exp(-8 * dt / heatDecaySeconds);
        float keepFume = (float) Math.exp(-8 * dt / (heatDecaySeconds * 2));
        for (int i = 0; i < heat.length; i++) {
            heat[i] *= keepHeat;
            fume[i] *= keepFume;
        }
        relaxFarField(8 * dt);
    }

    /**
     * Gas outside the active box that is joined to the open atmosphere thins out into it, with a short time constant;
     * gas in a closed cavity does not, so a room that is sealed stays full. Only cells that are not quiet are touched.
     */
    private void relaxFarField(float seconds) {
        if (farFieldSeconds <= 0) return;
        float keep = (float) Math.exp(-seconds / farFieldSeconds);
        float base = Math.max(densityFloor, ambientDensity);
        float pAmbient = ambientPressure();
        float c2 = soundSpeed * soundSpeed;
        for (int z = 0; z < nz; z++) for (int y = 0; y < ny; y++) {
            int row = (z * ny + y) * nx;
            boolean rowInside = z >= z0 && z < z1 && y >= y0 && y < y1;
            for (int x = 0; x < nx; x++) {
                if (rowInside && x >= x0 && x < x1) { x = x1 - 1; continue; }
                int c = row + x;
                float d = rho[c] - base;
                if (d == 0 || openAir[c] == 0) continue;
                float next = base + d * keep;
                rho[c] = next;
                p[c] = c2 * next;
            }
        }
    }

    // ---- loads on walls ------------------------------------------------------------------------------------------

    /** The gas's push and heating on one face of a solid cell. */
    public interface WallVisitor {
        /**
         * @param sx,sy,sz   the solid cell
         * @param nx,ny,nz   unit normal from the solid into the gas
         * @param gauge      gas pressure above ambient at that face, Pa
         * @param heatWatts  convective heat into the wall per face, W
         * @param area       face area, m²
         */
        void face(int sx, int sy, int sz, int nx, int ny, int nz, float gauge, float heatWatts, float area);
    }

    private static final float STANTON = 0.004f;
    private static final float SPECIFIC_HEAT = 1400f;
    private static final float NATURAL_CONVECTION = 8f;

    /**
     * Visits every face where gas touches a solid. The pressure load on the solid is {@code gauge * area} along
     * {@code -normal}. Heat uses a Stanton number on the flow speed along the wall, with a floor for still gas.
     */
    public void forEachWallFace(WallVisitor visitor) {
        float area = h * h;
        float[] v = new float[3];
        int lx0 = Math.max(0, x0 - 1), lx1 = Math.min(nx, x1 + 1), ly0 = Math.max(0, y0 - 1), ly1 = Math.min(ny, y1 + 1);
        int lz0 = Math.max(0, z0 - 1), lz1 = Math.min(nz, z1 + 1);
        for (int z = lz0; z < lz1; z++) for (int y = ly0; y < ly1; y++) {
            for (int x = lx0; x < lx1; x++) {
                if (solid[index(x, y, z)] == 0) continue;
                for (int d = 0; d < 6; d++) {
                    int axis = d >> 1, sign = (d & 1) == 0 ? -1 : 1;
                    int gx0 = x + (axis == 0 ? sign : 0), gy0 = y + (axis == 1 ? sign : 0), gz0 = z + (axis == 2 ? sign : 0);
                    if (!inside(gx0, gy0, gz0) || solid[index(gx0, gy0, gz0)] != 0) continue;
                    if (gx0 < x0 || gx0 >= x1 || gy0 < y0 || gy0 >= y1 || gz0 < z0 || gz0 >= z1) continue;
                    velocity(gx0, gy0, gz0, v);
                    float normalSpeed = axis == 0 ? v[0] : axis == 1 ? v[1] : v[2];
                    float speed2 = v[0] * v[0] + v[1] * v[1] + v[2] * v[2] - normalSpeed * normalSpeed;
                    float along = (float) Math.sqrt(Math.max(0, speed2));
                    float r = rho[index(gx0, gy0, gz0)];
                    float excess = heat[index(gx0, gy0, gz0)];
                    float coefficient = Math.max(NATURAL_CONVECTION, r * along * SPECIFIC_HEAT * STANTON);
                    float gauge = soundSpeed * soundSpeed * r - ambientPressure();
                    visitor.face(x, y, z, axis == 0 ? sign : 0, axis == 1 ? sign : 0, axis == 2 ? sign : 0,
                            gauge, coefficient * excess * area, area);
                }
            }
        }
    }

    /** The highest gauge pressure in any fluid cell, Pa. */
    public float peakGaugePressure() {
        float peak = 0;
        float pa = ambientPressure();
        for (int i = 0; i < rho.length; i++) if (solid[i] == 0) peak = Math.max(peak, soundSpeed * soundSpeed * rho[i] - pa);
        return peak;
    }

    /** Kinetic energy of the flow, joules; a probe for tests. */
    public double kineticEnergy() {
        double sum = 0;
        float[] v = new float[3];
        for (int z = 0; z < nz; z++) for (int y = 0; y < ny; y++) for (int x = 0; x < nx; x++) {
            if (solid[index(x, y, z)] != 0) continue;
            velocity(x, y, z, v);
            sum += 0.5 * rho[index(x, y, z)] * (v[0] * v[0] + v[1] * v[1] + v[2] * v[2]);
        }
        return sum * (double) h * h * h;
    }

    /** Sets the velocity of a cell directly, for tests that start from a flow. */
    public void setVelocity(int x, int y, int z, float vx, float vy, float vz) {
        float r = rho[index(x, y, z)];
        fx[(z * ny + y) * (nx + 1) + x] = r * vx;
        fx[(z * ny + y) * (nx + 1) + x + 1] = r * vx;
        fy[(z * (ny + 1) + y) * nx + x] = r * vy;
        fy[(z * (ny + 1) + y + 1) * nx + x] = r * vy;
        fz[(z * ny + y) * nx + x] = r * vz;
        fz[((z + 1) * ny + y) * nx + x] = r * vz;
    }

    /** Total mass of gas in fluid cells, kilograms. */
    public double totalMass() {
        double sum = 0;
        for (int i = 0; i < rho.length; i++) if (solid[i] == 0) sum += rho[i];
        return sum * (double) h * h * h;
    }
}
