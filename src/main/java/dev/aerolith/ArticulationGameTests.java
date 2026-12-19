package dev.aerolith;

import java.util.Map;
import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.CraftHandle;
import dev.aerolith.api.FlightEnvironment;
import dev.aerolith.api.MechanicalJoints;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** Exercise the public add-on entry point and JNI from a Minecraft dedicated GameTestServer. */
final class ArticulationGameTests {
    private static final Vec3 EAST = new Vec3(1, 0, 0);
    private static final Vec3 RIGHT = EAST.scale(0.875), LEFT = RIGHT.scale(-1);

    static void limitedHinge(GameTestHelper test) {
        var level = test.getLevel();
        var prior = AerolithApi.getFlightEnvironment(level);
        AerolithApi.setFlightEnvironment(level, FlightEnvironment.VACUUM);
        var origin = Vec3.atCenterOf(test.absolutePos(new BlockPos(4, 8, 4)));
        var a = cube(test, origin); var b = cube(test, origin.add(1.75, 0, 0));
        var hinge = MechanicalJoints.Hinge.limited(-0.15, 0.30);
        test.assertTrue(MechanicalJoints.tryAttach(level, a, RIGHT, b, RIGHT, EAST, hinge).status()
                == MechanicalJoints.Status.GAP_TOO_LARGE, "remote pivot not refused");
        var link = MechanicalJoints.tryAttach(level, a, RIGHT, b, LEFT, EAST, hinge).link().orElseThrow();
        test.assertTrue(MechanicalJoints.isLinked(a) && !AerolithApi.isDocked(a)
                && MechanicalJoints.tryAttach(level, b, LEFT, a, RIGHT, EAST, hinge).status()
                == MechanicalJoints.Status.ALREADY_CONNECTED, "wrong link status or cycle");
        // Give body B angular momentum about X without net linear impulse.
        Vec3 impulse = new Vec3(0, 0, b.mass()*0.4);
        test.assertTrue(b.applyImpulseAt(impulse, b.centerOfMass().add(0, 0.25, 0))
                && b.applyImpulseAt(impulse.scale(-1), b.centerOfMass().add(0, -0.25, 0)), "spin rejected");
        test.startSequence().thenWaitUntil(() -> {
            var relative = a.orientation().conjugate(new org.joml.Quaternionf()).mul(b.orientation());
            double angle = 2*Math.atan2(relative.x, relative.w);
            test.assertTrue(angle >= 0.26 && angle <= 0.35, "hinge did not articulate to its stop: " + angle);
        }).thenIdle(12).thenExecute(() -> {
            var q = a.orientation().conjugate(new org.joml.Quaternionf()).mul(b.orientation());
            double angle = 2*Math.atan2(q.w < 0 ? -q.x : q.x, Math.abs(q.w));
            test.assertTrue(angle > -0.19 && angle < 0.35 && Math.abs(q.y)+Math.abs(q.z) < 0.01
                    && Math.abs(a.position().distanceTo(b.position()) - 1.75) < 0.01,
                    "failed limit, transverse axes or anchor: " + q);
            b.setAnchored(true);
            test.assertTrue(!link.isEngaged() && !link.release() && !MechanicalJoints.isLinked(a), "anchor leaked joint");
            a.entity().discard(); b.entity().discard(); AerolithApi.setFlightEnvironment(level, prior);
        }).thenSucceed();
    }

    static void sprungGuide(GameTestHelper test) {
        var level = test.getLevel(); var prior = AerolithApi.getFlightEnvironment(level);
        AerolithApi.setFlightEnvironment(level, FlightEnvironment.VACUUM);
        var origin = Vec3.atCenterOf(test.absolutePos(new BlockPos(4, 8, 4)));
        var a = cube(test, origin); var b = cube(test, origin.add(1.75, 0, 0));
        double m = a.mass();
        var spring = new MechanicalJoints.Suspension(-0.25,0.30,50*m,7*m);
        var link = MechanicalJoints.tryAttach(level, a, RIGHT, b, LEFT, EAST, spring).link().orElseThrow();
        a.setLinearVelocity(EAST.scale(-2)); b.setLinearVelocity(EAST.scale(2));
        test.startSequence().thenWaitUntil(() -> {
            double d = b.position().x-a.position().x-1.75;
            test.assertTrue(d > 0.06 && d < 0.32, "spring did not deflect: " + d);
        }).thenWaitUntil(() -> {
            double d = b.position().x-a.position().x-1.75;
            test.assertTrue(Math.abs(d) < 0.01 && a.linearVelocity().distanceTo(b.linearVelocity()) < 0.035,
                    "spring did not damp: " + d);
        }).thenExecute(() -> {
            test.assertTrue(link.release() && !link.release() && !MechanicalJoints.isLinked(b), "joint not released");
            b.setLinearVelocity(EAST.scale(2));
        }).thenWaitUntil(() -> test.assertTrue(b.position().x-a.position().x > 2.10, "released suspension still coupled"))
        .thenExecute(() -> {
            a.entity().discard(); b.entity().discard(); AerolithApi.setFlightEnvironment(level, prior);
        }).thenSucceed();
    }

    private static CraftHandle cube(GameTestHelper test, Vec3 origin) {
        return AerolithApi.createFromBlocks(test.getLevel(), Map.of(BlockPos.ZERO, Blocks.IRON_BLOCK.defaultBlockState()),
                origin, null).orElseThrow();
    }
}
