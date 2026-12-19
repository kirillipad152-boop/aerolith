import dev.aerolith.gas.GasDomain;
import dev.aerolith.gas.GasGrid;
import dev.aerolith.gas.GasLayout;

import java.io.DataOutputStream;
import java.io.OutputStream;
import java.security.DigestOutputStream;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/** Run against each packaged JAR with the same worker count; checksums exclude all clocks. */
public class GasStepBench {
    // A caller-thread clock does not count native pool workers.
    private static final boolean SINGLE = "1".equals(System.getenv("AEROLITH_THREADS"));

    private static long now() { return SINGLE ? GasDomain.cpuNanos() : System.nanoTime(); }

    public static void main(String[] args) throws Exception {
        List<String> all = List.of("free", "pad", "wet-pad", "mouth", "moving", "large-wet", "moving-walls", "idle-walls", "sealed-settle");
        for (String scene : args.length == 0 ? all : List.of(args)) {
            if (!all.contains(scene)) throw new IllegalArgumentException("Unknown scene: " + scene);
            if (scene.equals("sealed-settle")) sealedSettle();
            else run(scene);
        }
    }

    private static void run(String scene) throws Exception {
        boolean moving = scene.equals("moving"), pad = !scene.equals("free");
        boolean idle = scene.equals("idle-walls");
        boolean movingWalls = idle || scene.equals("moving-walls");
        boolean large = scene.equals("large-wet") || movingWalls;
        boolean wet = scene.equals("wet-pad") || moving || scene.equals("large-wet");
        boolean mouth = scene.equals("mouth");
        GasDomain d = large ? new GasDomain(64, 22, 64) : moving ? new GasDomain(25, 17, 23)
                : pad ? new GasDomain(40, 16, 40) : new GasDomain(24);
        d.place(0, 0, 0);
        int x = d.nx / 2, y = d.ny - 4, z = d.nz / 2;
        int[] open = new int[mouth ? 9 : 0];
        for (int e = 0; e < open.length; e++) {
            open[e] = d.cell(x + (e % 3 - 1) * 3, y, z + (e / 3 - 1) * 3);
            d.craft[open[e]] = 1;
        }
        if (pad) {
            for (int k = 0; k < d.nz; k++) for (int i = 0; i < d.nx; i++)
                d.terrain[d.cell(i, y - 4, k)] = 1;
        }
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        var digest = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), sha));
        long work = 0, solve = 0, walls = 0, cells = 0, iterations = 0;
        double steam = 0;
        int warm = 32, steps = 64;
        try (GasGrid g = d.grid) {
            g.setAmbient(moving ? 0f : 1.225f);
            for (int t = 0; t < warm + steps; t++) {
                if (moving) {
                    if (t == 31) d.place(2, 0, -1);
                    if (t == 15 || t == 55) d.setWorldBoxes(List.of(
                            new GasLayout.Box(4, 0, 2, 21, 17, 21), new GasLayout.Box(t / 8, 2, 0, 25, 9, 12)));
                    if (t == 58) g.setAmbientDensity(0.7f);
                    d.craft[d.cell(x + 2, y - 1, z)] = (byte) ((t / 8) & 1);
                }
                if (movingWalls) {
                    // Toggle two adjacent positions for a craft deck. Test both a busy
                    // pressure solve and a quiet domain that still needs new topology.
                    int oldY = y - 2 + ((t & 1) ^ 1);
                    int newY = y - 2 + (t & 1);
                    for (int dz = -4; dz <= 4; dz++) for (int dx = -4; dx <= 4; dx++) {
                        d.craft[d.cell(x + dx, oldY, z + dz)] = 0;
                        d.craft[d.cell(x + dx, newY, z + dz)] = 1;
                    }
                }
                float dt = moving && (t & 4) == 0 ? 0.05f : 0.10f;
                long a = now();
                d.commitSolids(open);
                int engines = pad && !moving ? 9 : 1;
                for (int e = 0; e < engines; e++) {
                    double dx = engines == 1 ? 0 : (e % 3 - 1) * 3;
                    double dz = engines == 1 ? 0 : (e / 3 - 1) * 3;
                    if (!idle && (!moving || t < 69 || t > 76))
                        d.inject(x + 0.5 + dx, y + 0.5, z + 0.5 + dz, 0, -1, 0, 0.42, 120, 3000, 2000, dt);
                }
                if (wet) for (int sign = -1; sign <= 1; sign += 2) {
                    int hits = d.sprayWater(x + 0.5 + 5 * sign, y + 1.5, z + 0.5,
                            -sign, -0.5, 0, 150, t % 3 == 0 ? 0.22 : 0.52, 16);
                    if (hits == 0) throw new AssertionError("water missed the domain");
                }
                long b = now();
                g.step(dt);
                long c = now();
                double[] faces = g.collectWallFaces(300, 1000);
                long end = now();
                if (t >= warm) {
                    work += end - a; solve += c - b; walls += end - c;
                    cells += g.cellsLastStep(); iterations += g.iterationsLastStep();
                }
                steam += g.steamKgPerSecond() * dt;
                digest.writeInt(g.cellsLastStep());
                digest.writeInt(g.iterationsLastStep());
                for (int edge : g.activeBox()) digest.writeInt(edge);
                digest.writeFloat(g.residualLastStep());
                digest.writeFloat(g.peakGaugePressureLastStep());
                digest.writeDouble(g.massInjected());
                digest.writeDouble(g.steamKgPerSecond());
                digest.writeDouble(g.latentWatts());
                digest.writeInt(faces.length);
                for (double v : faces) digest.writeDouble(v);
                if (t == 0 || t == 32 || t == 59 || t == warm + steps - 1) fields(g, digest);
            }
        }
        if ((wet ? !(steam > 0) : steam != 0) || (idle ? iterations != 0 || cells != 0 : iterations == 0)) {
            throw new AssertionError(scene);
        }
        System.out.printf(Locale.ROOT, "%s work=%.3f solver=%.3f walls=%.3f ms/step cells=%.0f iterations=%.2f "
                        + "steam=%.6f kg sha256=%s%n", scene, work / 1e6 / steps, solve / 1e6 / steps,
                walls / 1e6 / steps, (double) cells / steps, (double) iterations / steps, steam, HexFormat.of().formatHex(sha.digest()));
    }

    /** A closed chamber filled uniformly, then vented and disturbed. Exercises zero-PCG-sweep
     *  steps and the first nonzero sweep after them, without changing solver settings. */
    private static void sealedSettle() throws Exception {
        int nx = 24, ny = 12, nz = 24;
        int settleStart = 16, vent = 80, end = 104;
        long work = 0;
        int settled = 0, restarted = 0;
        MessageDigest sha = MessageDigest.getInstance("SHA-256");
        var out = new DataOutputStream(new DigestOutputStream(OutputStream.nullOutputStream(), sha));
        try (GasGrid g = new GasGrid(nx, ny, nz, 1.0f)) {
            byte[] mask = new byte[nx * ny * nz];
            for (int z = 0; z < nz; z++) for (int y = 0; y < ny; y++) for (int x = 0; x < nx; x++) {
                if (x == 0 || x == nx - 1 || y == 0 || y == ny - 1 || z == 0 || z == nz - 1)
                    mask[(z * ny + y) * nx + x] = 1;
            }
            g.setSolids(mask);
            // A drop in the exterior pressure does not disturb air trapped in a sealed room.
            g.setAmbient(1.30f);
            g.setAmbientDensity(1.225f);
            for (int t = 0; t < end; t++) {
                if (t == vent) {
                    g.setSolid(0, ny / 2, nz / 2, false);
                    g.inject(nx / 2, ny / 2, nz / 2, 0.5, 10, 0, 0, 300, 0.1, 0.1);
                }
                long a = now();
                g.step(0.1f);
                long elapsed = now() - a;
                if (t >= settleStart && t < vent) {
                    work += elapsed;
                    if (g.iterationsLastStep() == 0 && g.cellsLastStep() > 0) settled++;
                }
                if (t >= vent && g.iterationsLastStep() > 0) restarted++;
                out.writeInt(g.cellsLastStep());
                out.writeInt(g.iterationsLastStep());
                out.writeFloat(g.residualLastStep());
                if (t == 0 || t == settleStart || t == vent - 1 || t == vent || t == end - 1) fields(g, out);
            }
        }
        if (settled == 0 || restarted == 0) throw new AssertionError("settled=" + settled + ", restarted=" + restarted);
        System.out.printf(Locale.ROOT, "sealed-settle work=%.3f ms/step settled=%d/%d restarted=%d/%d sha256=%s%n",
                work / 1e6 / (vent - settleStart), settled, vent - settleStart, restarted, end - vent,
                HexFormat.of().formatHex(sha.digest()));
    }

    private static void fields(GasGrid g, DataOutputStream out) throws Exception {
        float[] v = new float[3];
        for (int z = 0; z < g.nz; z++) for (int y = 0; y < g.ny; y++) for (int x = 0; x < g.nx; x++) {
            field(out, g.density(x, y, z)); field(out, g.pressure(x, y, z));
            field(out, g.heat(x, y, z)); field(out, g.fume(x, y, z));
            g.velocity(x, y, z, v);
            for (float a : v) field(out, a);
        }
    }

    private static void field(DataOutputStream out, float v) throws java.io.IOException {
        if (!Float.isFinite(v)) throw new AssertionError("nonfinite gas field");
        out.writeFloat(v);
    }
}
