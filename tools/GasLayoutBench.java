import dev.aerolith.gas.GasLayout;

import java.lang.management.ManagementFactory;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** Times the server-thread clustering used before gas is stepped, without Minecraft or JNI. */
public final class GasLayoutBench {
    private static long now() {
        return ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime();
    }

    public static void main(String[] args) {
        for (int n : new int[]{64, 512, 1024, 2048}) run("spread", n);
        run("clustered", 2048);
        run("dense", 2048);
    }

    private static void run(String scene, int n) {
        var points = new ArrayList<double[]>(n);
        for (int i = 0; i < n; i++) {
            points.add(switch (scene) {
                case "spread" -> new double[]{(i % 64) * 32 - 1024, 60, (i / 64) * 32 - 512};
                case "clustered" -> new double[]{(i / 32 % 8) * 48 + i % 4, 60, (i / 256) * 48 + (i % 32) / 4};
                default -> new double[]{i % 16, 60 + (i / 256) % 8, (i / 16) % 16};
            });
        }
        points.sort(Comparator.<double[]>comparingDouble(p -> p[0])
                .thenComparingDouble(p -> p[2]).thenComparingDouble(p -> p[1]));
        for (int i = 0; i < 8; i++) GasLayout.cluster(points);
        long[] times = new long[13];
        int groups = 0;
        long hash = 0;
        for (int t = 0; t < times.length; t++) {
            long start = now();
            List<List<Integer>> result = GasLayout.cluster(points);
            times[t] = now() - start;
            groups = result.size();
            int seen = 0;
            hash = 0;
            for (var group : result) {
                hash = 31 * hash - 1;
                for (int i : group) {
                    hash = 31 * hash + i;
                    seen++;
                }
            }
            if (seen != n) throw new AssertionError(scene + " lost " + (n - seen) + " outlets");
        }
        Arrays.sort(times);
        System.out.printf(Locale.ROOT, "%s n=%d cpu=%.3f ms groups=%d hash=%016x%n",
                scene, n, times[times.length / 2] / 1e6, groups, hash);
    }
}
