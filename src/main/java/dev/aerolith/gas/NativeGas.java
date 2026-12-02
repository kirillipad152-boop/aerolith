package dev.aerolith.gas;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;

/**
 * Loads the shared {@code aerolith_physics} native library and exposes the JNI entry points for {@link GasGrid}.
 */
public final class NativeGas {
    static {
        load();
    }

    private NativeGas() {}

    /** Triggers loading of the native physics library if it has not been loaded yet. */
    public static void ensureLoaded() {}

    static native long create(int nx, int ny, int nz, float cellSizeMetres);
    static native void destroy(long handle);

    static native void setAmbient(long handle, float density);
    static native void setAmbientDensity(long handle, float density);
    static native void setSoundSpeed(long handle, float metresPerSecond);
    static native void setMaxSpeed(long handle, float metresPerSecond);
    static native void setVorticity(long handle, float strength);
    static native void setBuoyancy(long handle, float coefficientPerKelvin);
    static native void setHeatDecaySeconds(long handle, float seconds);
    static native void setPressureIterations(long handle, int iterations);
    static native void setPressureTolerance(long handle, float kgPerCubicMetre);
    static native void setFarFieldSeconds(long handle, float seconds);

    static native boolean setSolids(long handle, byte[] mask);
    static native boolean setSolidsMerged(long handle, byte[] terrain, byte[] craft, int[] openCells);
    static native void setSolid(long handle, int x, int y, int z, boolean value);
    static native boolean isSolid(long handle, int x, int y, int z);
    static native void clearSolids(long handle);
    static native boolean setRegion(long handle, byte[] mask);
    static native void shift(long handle, int dx, int dy, int dz);

    static native void inject(long handle, int x, int y, int z, double massFlow, double vx, double vy, double vz,
                              double temperatureExcess, double fumeFraction, double seconds);
    static native void injectBatch(long handle, int[] xyz, int count, double massEach, double vx, double vy, double vz,
                                   double temperatureExcess, double fumeFraction, double seconds);
    static native void setVelocity(long handle, int x, int y, int z, float vx, float vy, float vz);

    static native void step(long handle, float dt, double[] outMeta);

    static native float density(long handle, int x, int y, int z);
    static native float heat(long handle, int x, int y, int z);
    static native float fume(long handle, int x, int y, int z);
    static native void velocity(long handle, int x, int y, int z, float[] out);

    static native void addWaterBatch(long handle, int[] xyz, double[] kgPerSecond, int count);
    static native void addUniformWater(long handle, int[] cells, int count, double kgPerCellPerSecond);
    static native double steamRate(long handle);
    static native double latentWatts(long handle);

    static native double excessMass(long handle);
    static native double totalMass(long handle);
    static native float peakGaugePressure(long handle);
    static native double kineticEnergy(long handle);
    static native long[] phaseNanos(long handle);
    static native double[] collectWallFaces(long handle, float minGauge, float minWatts);
    static native int collectTelemetry(long handle, int maxCells, float minGauge, float minHeat,
                                       int[] outCells, float[] outGauge, float[] outHeat);

    private static void load() {
        String osName = System.getProperty("os.name");
        String archName = System.getProperty("os.arch");
        String osKey = osName.toLowerCase(Locale.ROOT);
        String os = osKey.startsWith("linux") ? "linux"
                : osKey.startsWith("mac") ? "macos"
                : osKey.startsWith("windows") ? "windows" : null;
        String arch = switch (archName.toLowerCase(Locale.ROOT)) {
            case "amd64", "x86_64" -> "x86_64";
            case "arm64", "aarch64" -> "aarch64";
            default -> null;
        };
        if (os == null || arch == null) {
            throw new UnsatisfiedLinkError("Aerolith native physics does not support " + osName + " / " + archName
                    + ". Use a 64-bit x86 or ARM JVM on Linux (glibc), macOS, or Windows.");
        }

        String filename = System.mapLibraryName("aerolith_physics");
        String resource = "/natives/" + os + "-" + arch + "/" + filename;
        Path library;
        try (InputStream stream = NativeGas.class.getResourceAsStream(resource)) {
            if (stream == null) {
                throw new UnsatisfiedLinkError("Aerolith is missing " + resource
                        + ". Install a jar built for this platform, or build Aerolith on it.");
            }
            Path directory = Files.createTempDirectory("aerolith-");
            directory.toFile().deleteOnExit();
            library = directory.resolve(filename);
            library.toFile().deleteOnExit();
            Files.copy(stream, library);
        } catch (IOException failure) {
            throw loadError("Aerolith could not extract " + resource + "; check that java.io.tmpdir is writable.", failure);
        }

        try {
            System.load(library.toAbsolutePath().toString());
        } catch (UnsatisfiedLinkError failure) {
            throw loadError("Aerolith could not load " + resource
                    + "; check native dependencies and that java.io.tmpdir allows loading libraries.", failure);
        }
    }

    private static UnsatisfiedLinkError loadError(String message, Throwable cause) {
        UnsatisfiedLinkError error = new UnsatisfiedLinkError(message);
        error.initCause(cause);
        return error;
    }
}
