package dev.aerolith.gas;

import java.lang.ref.Cleaner;
import java.util.Locale;

/**
 * A box of gas on a regular grid, advanced with a semi-implicit, mass-conserving pressure scheme in the native Rust
 * solver ({@link NativeGas}). It has no dependency on Minecraft: the caller fills in which cells are solid and where
 * gas is injected, steps it, and reads pressure, flow, heat and the load on walls back. Everything is in SI units; one
 * cell is {@code h} metres.
 */
public final class GasGrid implements AutoCloseable {
    private static final Cleaner CLEANER = Cleaner.create();
    private static final String[] PHASES = {"scan", "velocity", "vorticity", "advect", "pressure", "tracers", "other"};

    /** Cell size in metres. */
    public final float h;
    public final int nx, ny, nz;

    private final long handle;
    private final Cleaner.Cleanable cleanable;
    private final int cellCount;
    private final double[] stepMeta = new double[11];

    private float soundSpeed = 293f;
    private float ambientDensity = 1.225f;
    private final float densityFloor = 1e-4f;
    private float maxSpeed = 60f;

    private int x0, x1, y0, y1, z0, z1;
    private double massInjected;
    private int cellsLastStep;
    private int iterationsLastStep;
    private float residualLastStep;
    private float peakGaugeLastStep;
    private boolean closed;

    private record NativeCleanup(long handle) implements Runnable {
        @Override
        public void run() {
            NativeGas.destroy(handle);
        }
    }

    public GasGrid(int nx, int ny, int nz, float cellSizeMetres) {
        if (nx < 2 || ny < 2 || nz < 2) throw new IllegalArgumentException("A gas grid needs at least 2 cells each way");
        if ((long) nx * ny * nz > 4_000_000L) throw new IllegalArgumentException("Gas grid too large");
        this.nx = nx;
        this.ny = ny;
        this.nz = nz;
        this.h = cellSizeMetres;
        this.cellCount = nx * ny * nz;
        this.handle = NativeGas.create(nx, ny, nz, cellSizeMetres);
        this.cleanable = CLEANER.register(this, new NativeCleanup(this.handle));
        this.x0 = 0; this.x1 = nx; this.y0 = 0; this.y1 = ny; this.z0 = 0; this.z1 = nz;
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            cleanable.clean();
        }
    }

    /** Nanoseconds spent in each phase of {@link #step} since the grid was made, as percentages, for profiling. */
    public String phaseReport() {
        long[] phaseNanos = NativeGas.phaseNanos(handle);
        StringBuilder out = new StringBuilder();
        long total = 0;
        for (long n : phaseNanos) total += n;
        for (int i = 0; i < PHASES.length && i < phaseNanos.length; i++) {
            out.append(String.format(Locale.ROOT, "%s %.0f%%  ", PHASES[i], 100.0 * phaseNanos[i] / Math.max(1, total)));
        }
        return out.toString();
    }

    // ---- configuration -------------------------------------------------------------------------------------------

    /** Sets the air density the box is filled with and that flows in through its open sides. 0 means vacuum. */
    public void setAmbient(float density) {
        ambientDensity = Math.max(0, density);
        NativeGas.setAmbient(handle, ambientDensity);
    }

    public void setSoundSpeed(float metresPerSecond) {
        soundSpeed = metresPerSecond;
        NativeGas.setSoundSpeed(handle, metresPerSecond);
    }

    public void setMaxSpeed(float metresPerSecond) {
        maxSpeed = metresPerSecond;
        NativeGas.setMaxSpeed(handle, metresPerSecond);
    }

    public float maxSpeed() { return maxSpeed; }

    public void setVorticityConfinement(float strength) { NativeGas.setVorticity(handle, strength); }
    public void setBuoyancy(float coefficientPerKelvin) { NativeGas.setBuoyancy(handle, coefficientPerKelvin); }
    public void setHeatDecaySeconds(float seconds) { NativeGas.setHeatDecaySeconds(handle, seconds); }
    public void setPressureIterations(int iterations) { NativeGas.setPressureIterations(handle, iterations); }
    public void setPressureTolerance(float kgPerCubicMetre) { NativeGas.setPressureTolerance(handle, kgPerCubicMetre); }
    /** How fast gas that has left the active box thins out into the open atmosphere around it. */
    public void setFarFieldSeconds(float seconds) { NativeGas.setFarFieldSeconds(handle, seconds); }

    /**
     * Changes the density of the air around without disturbing the gas in the box: the quiet air outside the active box
     * settles to it within a fraction of a second. Use it when a craft climbs through the atmosphere.
     */
    public void setAmbientDensity(float density) {
        ambientDensity = Math.max(0, density);
        NativeGas.setAmbientDensity(handle, ambientDensity);
    }

    public float ambientDensity() { return ambientDensity; }

    /**
     * Replaces the set of solid cells (1 = solid) and reports whether it differs from the current one. Walls are only
     * rebuilt when it does, so a still pad and a still craft cost nothing here.
     */
    public boolean setSolids(byte[] mask) {
        if (mask.length != cellCount) throw new IllegalArgumentException("mask has the wrong size");
        return NativeGas.setSolids(handle, mask);
    }

    /** Merges terrain and craft masks directly in native code with zero intermediate Java allocation. */
    boolean setSolidsMerged(byte[] terrain, byte[] craft, int[] openCells) {
        if (terrain.length != cellCount || craft.length != cellCount) {
            throw new IllegalArgumentException("mask has the wrong size");
        }
        return NativeGas.setSolidsMerged(handle, terrain, craft, openCells);
    }

    /**
     * Defines the active simulation region inside the bounding grid (1 = inside, 0 = open exterior).
     * Cells outside the region are skipped by active bricks and act as open-pressure exits.
     */
    public boolean setRegion(byte[] mask) {
        if (mask.length != cellCount) throw new IllegalArgumentException("region mask has the wrong size");
        return NativeGas.setRegion(handle, mask);
    }

    /**
     * Moves the window over the world by whole cells: what was at cell {@code (x + dx, y + dy, z + dz)} is now at
     * {@code (x, y, z)}. Gas, heat and flow move with the world; cells that come into view hold still ambient air. The
     * caller sets the solid cells again afterwards.
     */
    public void shift(int dx, int dy, int dz) {
        if (dx == 0 && dy == 0 && dz == 0) return;
        NativeGas.shift(handle, dx, dy, dz);
        x0 = 0; x1 = nx; y0 = 0; y1 = ny; z0 = 0; z1 = nz;
    }

    public float ambientPressure() { return soundSpeed * soundSpeed * Math.max(densityFloor, ambientDensity); }
    public float soundSpeed() { return soundSpeed; }

    public int index(int x, int y, int z) { return (z * ny + y) * nx + x; }
    public boolean inside(int x, int y, int z) { return x >= 0 && y >= 0 && z >= 0 && x < nx && y < ny && z < nz; }

    public void setSolid(int x, int y, int z, boolean value) {
        NativeGas.setSolid(handle, x, y, z, value);
    }

    public boolean isSolid(int x, int y, int z) {
        return NativeGas.isSolid(handle, x, y, z);
    }

    /** Marks the whole box as fluid again. Gas already in it stays. */
    public void clearSolids() {
        NativeGas.clearSolids(handle);
    }

    // ---- injecting gas -------------------------------------------------------------------------------------------

    /**
     * Adds gas to one cell over {@code seconds}: {@code massFlow} kg/s leaving at {@code (vx, vy, vz)} m/s with
     * {@code temperatureExcess} kelvin above ambient. The velocity is capped at the grid's maximum speed.
     */
    /**
     * Sprays water into cells for the coming step: {@code kgPerSecond[i]} into cell {@code xyz[3i..3i+2]}. In a cell with hot
     * gas it evaporates, taking {@code 2.26 MJ/kg + 0.33 MJ/kg} from the gas and leaving steam (mass and smoke) behind;
     * where the gas is not hotter than the steam, or has run out of heat, the rest of the water is lost.
     */
    public void addWater(int[] xyz, double[] kgPerSecond, int count) {
        if (count > 0) NativeGas.addWaterBatch(handle, xyz, kgPerSecond, count);
    }

    void addUniformWater(int[] cells, int count, double kgPerCellPerSecond) {
        NativeGas.addUniformWater(handle, cells, count, kgPerCellPerSecond);
    }

    /** Steam made in the last step, kg/s. */
    public double steamKgPerSecond() { return NativeGas.steamRate(handle); }

    /** Heat the last step's evaporation took from the gas, W. */
    public double latentWatts() { return NativeGas.latentWatts(handle); }

    public void inject(int x, int y, int z, double massFlow, double vx, double vy, double vz,
                       double temperatureExcess, double fumeFraction, double seconds) {
        NativeGas.inject(handle, x, y, z, massFlow, vx, vy, vz, temperatureExcess, fumeFraction, seconds);
        if (massFlow > 0 && !isSolid(x, y, z)) massInjected += massFlow * seconds;
    }

    void injectBatch(int[] xyz, int count, double massEach, double vx, double vy, double vz,
                     double temperatureExcess, double fumeFraction, double seconds) {
        if (count <= 0 || !(massEach > 0)) return;
        NativeGas.injectBatch(handle, xyz, count, massEach, vx, vy, vz, temperatureExcess, fumeFraction, seconds);
    }

    // ---- reading it back -----------------------------------------------------------------------------------------

    public float density(int x, int y, int z) {
        return inside(x, y, z) ? NativeGas.density(handle, x, y, z) : Math.max(densityFloor, ambientDensity);
    }
    public float pressure(int x, int y, int z) { return soundSpeed * soundSpeed * density(x, y, z); }
    public float heat(int x, int y, int z) { return inside(x, y, z) ? NativeGas.heat(handle, x, y, z) : 0f; }
    public float fume(int x, int y, int z) { return inside(x, y, z) ? NativeGas.fume(handle, x, y, z) : 0f; }

    /** Pressure above ambient in a cell, pascals. */
    public float gaugePressure(int x, int y, int z) { return pressure(x, y, z) - ambientPressure(); }

    /** Velocity at the centre of a cell, m/s, written into {@code out}. */
    public void velocity(int x, int y, int z, float[] out) {
        NativeGas.velocity(handle, x, y, z, out);
    }

    /** Total gas in the box beyond what the same fluid cells would hold at ambient density, kilograms. */
    public double excessMass() { return NativeGas.excessMass(handle); }

    public double massInjected() { return massInjected; }
    public int cellsLastStep() { return cellsLastStep; }
    public int iterationsLastStep() { return iterationsLastStep; }
    public float residualLastStep() { return residualLastStep; }

    /** Peak gauge pressure computed during the most recent {@link #step} without an extra JNI roundtrip. */
    public float peakGaugePressureLastStep() { return peakGaugeLastStep; }

    /** The box the last step worked in, as {@code {x0, y0, z0, x1, y1, z1}} (upper bounds exclusive). */
    public int[] activeBox() { return new int[]{x0, y0, z0, x1, y1, z1}; }

    // ---- the step ------------------------------------------------------------------------------------------------

    /** Advances the gas by {@code dt} seconds. */
    public void step(float dt) {
        NativeGas.step(handle, dt, stepMeta);
        cellsLastStep = (int) stepMeta[0];
        iterationsLastStep = (int) stepMeta[1];
        residualLastStep = (float) stepMeta[2];
        x0 = (int) stepMeta[3];
        y0 = (int) stepMeta[4];
        z0 = (int) stepMeta[5];
        x1 = (int) stepMeta[6];
        y1 = (int) stepMeta[7];
        z1 = (int) stepMeta[8];
        peakGaugeLastStep = (float) stepMeta[9];
        massInjected = stepMeta[10];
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

    /**
     * Visits every face where gas touches a solid. The pressure load on the solid is {@code gauge * area} along
     * {@code -normal}. Heat uses a Stanton number on the flow speed along the wall, with a floor for still gas.
     */
    /** As {@link WallVisitor}, with the shear stress of the gas running along the wall, Pa. */
    public interface ShearVisitor {
        void face(int sx, int sy, int sz, int nx, int ny, int nz, float gauge, float heatWatts, float area, float shearPascals);
    }

    public void forEachWallFace(WallVisitor visitor) {
        forEachWallFaceShear((sx, sy, sz, nx, ny, nz, gauge, watts, area, shear) -> visitor.face(sx, sy, sz, nx, ny, nz, gauge, watts, area));
    }

    public void forEachWallFaceShear(ShearVisitor visitor) {
        double[] flat = NativeGas.collectWallFaces(handle, 0f, 0f);
        float area = h * h;
        for (int i = 0; i < flat.length; i += 7) {
            int cell = (int) flat[i];
            int sx = cell % nx;
            int sy = (cell / nx) % ny;
            int sz = cell / (nx * ny);
            visitor.face(sx, sy, sz, (int) flat[i + 1], (int) flat[i + 2], (int) flat[i + 3],
                    (float) flat[i + 4], (float) flat[i + 5], area, (float) flat[i + 6]);
        }
    }

    /** Returns packed wall face records {@code {cell, nx, ny, nz, gauge, watts}} above thresholds in one JNI call. */
    public double[] collectWallFaces(float minGauge, float minWatts) {
        return NativeGas.collectWallFaces(handle, minGauge, minWatts);
    }

    /** Fills top telemetry cells sorted by intensity in one JNI call and returns the count written. */
    public int collectTelemetry(int maxCells, float minGauge, float minHeat,
                                int[] outCells, float[] outGauge, float[] outHeat) {
        return NativeGas.collectTelemetry(handle, maxCells, minGauge, minHeat, outCells, outGauge, outHeat);
    }

    /** The highest gauge pressure in any fluid cell, Pa. */
    public float peakGaugePressure() { return NativeGas.peakGaugePressure(handle); }

    /** Kinetic energy of the flow, joules; a probe for tests. */
    public double kineticEnergy() { return NativeGas.kineticEnergy(handle); }

    /** Sets the velocity of a cell directly, for tests that start from a flow. */
    public void setVelocity(int x, int y, int z, float vx, float vy, float vz) {
        NativeGas.setVelocity(handle, x, y, z, vx, vy, vz);
    }

    /** Total mass of gas in fluid cells, kilograms. */
    public double totalMass() { return NativeGas.totalMass(handle); }
}
