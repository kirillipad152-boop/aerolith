package dev.aerolith;

import java.util.Map;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.CraftHandle;
import dev.aerolith.api.Docking;
import dev.aerolith.api.FlightEnvironment;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

final class CraftDockingGameTests {
    private static final Vec3 UP = new Vec3(0, 1, 0), EAST = new Vec3(1, 0, 0), WEST = new Vec3(-1, 0, 0);
    private static final Docking.Port RIGHT = new Docking.Port(EAST.scale(0.5), EAST, UP);
    private static final Docking.Port LEFT = new Docking.Port(WEST.scale(0.5), WEST, UP);

    private static CraftHandle cube(GameTestHelper test, Vec3 origin) {
        return AerolithApi.createFromBlocks(test.getLevel(), Map.of(BlockPos.ZERO, Blocks.IRON_BLOCK.defaultBlockState()),
                origin, null).orElseThrow();
    }

    private static Docking.Result request(GameTestHelper test, CraftHandle a, CraftHandle b) {
        return AerolithApi.tryDockCrafts(test.getLevel(), a, RIGHT, b, LEFT, Docking.Limits.DEFAULT);
    }

    static void jointsShareMomentumAndRelease(GameTestHelper test) {
        var level = test.getLevel();
        var originalEnvironment = AerolithApi.getFlightEnvironment(level);
        AerolithApi.setFlightEnvironment(level, FlightEnvironment.VACUUM);
        Vec3 origin = Vec3.atCenterOf(test.absolutePos(new BlockPos(4, 8, 4)));
        CraftHandle a = cube(test, origin), b = cube(test, origin.add(1.05, 0, 0));
        var preview = AerolithApi.sampleDocking(level, a, RIGHT, b, LEFT).orElseThrow();
        test.assertTrue(Math.abs(preview.gapMeters() - 0.05) < 1e-8 && preview.frameErrorRadians() < 1e-8,
                "Unexpected preview for opposing ports: " + preview);
        var twist = new Docking.Port(LEFT.point(), LEFT.outward(), new Vec3(0, 0, 1));
        var twistResult = AerolithApi.tryDockCrafts(level, a, RIGHT, b, twist, Docking.Limits.DEFAULT);
        test.assertTrue(twistResult.status() == Docking.Status.MISALIGNED
                && Math.abs(twistResult.sample().orElseThrow().frameErrorRadians() - Math.PI / 2) < 1e-8,
                "A quarter-turn key error was not rejected");
        test.assertTrue(b.setLinearVelocity(EAST.scale(0.80)), "Unable to set the separating velocity");
        var tooFast = request(test, a, b);
        test.assertTrue(tooFast.status() == Docking.Status.MOVING_TOO_FAST
                && Math.abs(tooFast.sample().orElseThrow().closingSpeedMetersPerSecond() + 0.8) < 1e-8,
                "Request used stale cache or ignored unsafe point speed: " + tooFast);
        test.assertTrue(b.setLinearVelocity(Vec3.ZERO), "Unable to reset the separating velocity");
        var upper = b.centerOfMass().add(UP.scale(0.25));
        var lower = b.centerOfMass().subtract(UP.scale(0.25));
        Vec3 torque = EAST.scale(b.mass() / 8.0);
        test.assertTrue(b.applyImpulseAt(torque, upper) && b.applyImpulseAt(torque.scale(-1), lower),
                "Unable to spin the second body");
        var spinning = request(test, a, b);
        test.assertTrue(spinning.status() == Docking.Status.SPINNING_TOO_FAST
                && spinning.sample().orElseThrow().relativeSpeedMetersPerSecond() > 0.1,
                "Capture failed to include angular motion in the point velocity: " + spinning);
        b.applyImpulseAt(torque.scale(-1), upper);
        b.applyImpulseAt(torque, lower);
        a.setLinearVelocity(EAST.scale(0.15));
        b.setLinearVelocity(EAST.scale(0.15));

        Vec3 startA = a.position(), startB = b.position();
        Docking.Result captured = request(test, a, b);
        test.assertTrue(captured.status() == Docking.Status.CAPTURED && a.position().equals(startA)
                && b.position().equals(startB), "Capture failed or snapped craft transforms: " + captured);
        Docking.Link link = captured.link().orElseThrow();
        test.assertTrue(link.isEngaged() && AerolithApi.isDocked(a) && AerolithApi.isDocked(b)
                && link.firstCraft().equals(a.uuid()) && link.secondCraft().equals(b.uuid()), "Link was not registered");
        test.assertTrue(request(test, b, a).status() == Docking.Status.ALREADY_CONNECTED,
                "Reversed duplicates may not add an extra constraint");
        Vec3 impulse = EAST.scale(a.mass());
        test.assertTrue(a.applyImpulse(impulse), "Failed to impulse first body");
        double target = 0.15 + impulse.x / (a.mass() + b.mass());
        test.startSequence().thenWaitUntil(() -> {
            test.assertTrue(Math.abs(a.linearVelocity().x - target) < 0.01 && Math.abs(b.linearVelocity().x - target) < 0.01,
                    "The joint failed to share momentum: " + a.linearVelocity() + " vs " + b.linearVelocity());
            test.assertTrue(Math.abs(a.position().distanceTo(b.position()) - 1.05) < 0.003,
                    "The link did not preserve the captured gap");
        }).thenExecute(() -> {
            test.assertTrue(link.release() && !link.release() && !link.isEngaged()
                    && !AerolithApi.isDocked(a) && !AerolithApi.isDocked(b), "Undock did not invalidate the link");
            test.assertTrue(b.applyImpulse(impulse), "Unable to send the second craft away");
        }).thenWaitUntil(() -> {
            test.assertTrue(b.position().distanceTo(a.position()) > 1.15 && Math.abs(a.linearVelocity().x - target) < 0.01,
                    "Undocked bodies remained coupled");
        }).thenExecute(() -> {
            a.entity().discard();
            b.entity().discard();
            AerolithApi.setFlightEnvironment(level, originalEnvironment);
        }).thenSucceed();
    }

    static void removesLinksOnBodyReplacementAndDiscard(GameTestHelper test) {
        Vec3 origin = Vec3.atCenterOf(test.absolutePos(new BlockPos(4, 7, 4)));
        CraftHandle a = cube(test, origin), b = cube(test, origin.add(1.06, 0, 0)), c = cube(test, origin.add(2.12, 0, 0));
        Docking.Link first = request(test, a, b).link().orElseThrow();
        Docking.Link second = request(test, b, c).link().orElseThrow();
        test.assertTrue(request(test, a, c).status() == Docking.Status.ALREADY_CONNECTED,
                "A transitive cycle was not rejected");
        a.setAnchored(true); // Rebuilds the native rigid body.
        test.assertTrue(!first.isEngaged() && !first.release() && !AerolithApi.isDocked(a) && second.isEngaged(),
                "Anchor/body rebuild broke the wrong links or left a stale reference");
        test.assertTrue(request(test, a, b).status() == Docking.Status.INACTIVE, "An anchored craft was captured");
        b.entity().discard();
        test.startSequence().thenWaitUntil(() -> {
            test.assertTrue(!second.isEngaged() && !second.release() && !AerolithApi.isDocked(c),
                    "A removed entity leaked a link");
        }).thenExecute(() -> {
            a.entity().discard();
            c.entity().discard();
        }).thenSucceed();
    }
}
