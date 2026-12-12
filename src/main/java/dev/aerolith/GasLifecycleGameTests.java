package dev.aerolith;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.ExhaustJet;
import dev.aerolith.api.GasSample;

import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

final class GasLifecycleGameTests {
    private GasLifecycleGameTests() {}

    static void stopCoolsWithoutReplayingLoads(GameTestHelper test) {
        var level = test.getLevel();
        var key = new Object();
        var floor = new BlockPos(5, 1, 5);
        for (int x = -2; x <= 2; x++) for (int z = -2; z <= 2; z++) {
            test.setBlock(floor.offset(x, 0, z), Blocks.STONE);
        }
        var outlet = Vec3.atCenterOf(test.absolutePos(floor.above(4)));
        var down = new Vec3(0, -1, 0);
        var firing = new ExhaustJet(outlet, down, .36, 0, 12, 12, 60, 1_100, 1_005);
        var off = new ExhaustJet(outlet, down, .36, 0, 12, 0, 60, 1_100, 1_005);
        // The overlay's actual path is the observer; it must show a new residual
        // frame with no firing mouths, rather than a stale firing snapshot.
        GasTelemetry.wanted = true;
        float[] hot = new float[1];
        test.startSequence().thenExecuteFor(15, () -> AerolithApi.simulateGas(level, null, key, firing))
                .thenWaitUntil(() -> {
                    AerolithApi.simulateGas(level, null, key, firing);
                    var views = GasWorld.of(level).views(outlet, 6);
                    var lit = views.stream().filter(v -> v.nozzles() > 0 && peak(v) > 40).findFirst().orElse(null);
                    test.assertTrue(lit != null, "Waiting for a gas snapshot with an actually hot plume");
                    hot[0] = peak(lit);
                })
                .thenExecute(() -> {
                    var stopped = AerolithApi.simulateGas(level, null, key, off);
                    test.assertTrue(stopped.status() == GasSample.Status.COMPLETE && stopped.activeCells() == 0
                            && stopped.walls().isEmpty() && stopped.outletGaugePascals() == 0, "A stop exposed a previous nozzle load");
                })
                .thenWaitUntil(() -> {
                    var views = GasWorld.of(level).views(outlet, 6);
                    test.assertTrue(views.stream().anyMatch(v -> v.nozzles() == 0 && v.outlets().length == 0
                            && peak(v) > 40), "Waiting for a real residual frame with the nozzle off");
                })
                .thenIdle(20)
                .thenExecute(() -> {
                    float after = 0;
                    for (var view : GasWorld.of(level).views(outlet, 6)) {
                        test.assertTrue(view.outlets().length == 0, "The stopped nozzle resumed injecting");
                        after = Math.max(after, peak(view));
                    }
                    Aerolith.LOG.info("Gas shutdown GameTest peak tracer: before {} K, later {} K", hot[0], after);
                    test.assertTrue(after < hot[0], "The residual local gas did not cool");
                    test.assertTrue(level.getBlockState(test.absolutePos(floor)).is(Blocks.STONE), "Gas destroyed terrain without a caller");
                })
                .thenIdle(62)
                .thenExecute(() -> {
                    GasTelemetry.wanted = false;
                    test.assertTrue(GasWorld.of(level).views(outlet, 6).isEmpty(), "An expired residual domain still publishes an overlay");
                })
                .thenSucceed();
    }

    private static float peak(GasTelemetry.View view) {
        float peak = 0;
        for (float heat : view.heat()) peak = Math.max(peak, heat);
        return peak;
    }
}
