package dev.aerolith;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.AerolithEvents;
import dev.aerolith.api.FlightEnvironment;
import dev.aerolith.api.FlightTelemetry;
import dev.aerolith.api.PhysicsSteps;
import static dev.aerolith.api.PhysicsSteps.Result.*;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

/** End-to-end: a load accepted in the scoped callback affects precisely the frame reporting that sequence. */
final class PhysicsStepGameTests {
    private PhysicsStepGameTests() {}

    static void exactStep(GameTestHelper test) {
        var level = test.getLevel();
        var physics = WorldPhysics.of(level);
        var env = AerolithApi.getFlightEnvironment(level);
        AerolithApi.setFlightEnvironment(level, new FlightEnvironment(new FlightEnvironment.UniformGravity(Vec3.ZERO),
                FlightEnvironment.Atmosphere.uniform(0), 0));
        var craft = AerolithApi.createFromBlocks(level, Map.of(BlockPos.ZERO, Blocks.IRON_BLOCK.defaultBlockState()),
                test.absoluteVec(new Vec3(3, 70, 3)), null).orElseThrow();
        // Same public API as an add-on. An accepted queue call is no longer fabricated for the 65th push.
        test.assertFalse(craft.queueLoad(new Vec3(Double.NaN, 0, 0), craft.position()), "Invalid load acknowledged");
        for (int i = 0; i < 64; i++) test.assertTrue(craft.queueLoad(Vec3.ZERO, craft.position()), "Queue lost input " + i);
        test.assertFalse(craft.queueLoad(Vec3.ZERO, craft.position()), "Full legacy queue acknowledged another input");

        class Probe {
            PhysicsSteps.Input captured;
            PhysicsSteps.Accepted prior, completion;
            FlightTelemetry pose;
            boolean valid, budget, invalid, offThread;
            int callbacks, brokenCalls;
            boolean sawPending;
        }
        Probe p = new Probe();
        var async = !Boolean.getBoolean("aerolith.syncPhysics");
        physics.testStepDelayMs = async ? 160 : 0;
        var broken = PhysicsSteps.listen(level, input -> {
            p.brokenCalls++;
            throw new IllegalStateException("Intentional pre-step isolation GameTest");
        });
        var good = PhysicsSteps.listen(level, input -> {
            p.callbacks++;
            if (p.captured != null) return;
            p.captured = input;
            p.prior = PhysicsSteps.latestAccepted(level);
            var one = new Vec3(craft.mass() * 0.5 / PhysicsSteps.STEP_SECONDS, 0, 0);
            p.offThread = CompletableFuture.supplyAsync(() ->
                    input.forceAtCenter(craft, Vec3.ZERO) == WRONG_THREAD).join();
            p.invalid = input.forceAt(craft, Vec3.ZERO, null) == INVALID_INPUT
                    && input.forceAtCenter(craft, new Vec3(Double.NaN, 0, 0)) == INVALID_INPUT;
            p.valid = input.level() == level && input.submittedGameTick() == level.getGameTime()
                    && (p.prior == null || p.prior.sequence() < input.sequence())
                    && input.forceAtCenter(craft, one) == APPLIED
                    && input.forceAt(craft, one, craft.centerOfMass().add(0, 0.25, 0)) == APPLIED;
            p.budget = true;
            for (int i = 2; i < PhysicsSteps.MAX_FORCES_PER_CRAFT; i++) {
                p.budget &= input.forceAtCenter(craft, Vec3.ZERO) == APPLIED;
            }
            p.budget &= input.forceAtCenter(craft, Vec3.ZERO) == BODY_LIMIT;
        });
        AerolithEvents.StepListener post = seen -> {
            if (seen != level || p.captured == null) return;
            var stamp = PhysicsSteps.latestAccepted(level);
            if (stamp != null && stamp.sequence() == p.captured.sequence()) {
                p.completion = stamp;
                p.pose = craft.flightTelemetry();
            }
        };
        AerolithEvents.addPostStepListener(post);
        test.startSequence().thenWaitUntil(() -> {
            // While the target step is pending, the previously accepted clock does not advance.
            if (async && p.captured != null && p.completion == null
                    && level.getGameTime() > p.captured.submittedGameTick()) {
                p.sawPending |= p.callbacks == 1 && PhysicsSteps.latestAccepted(level) == p.prior;
            }
            test.assertTrue(p.completion != null, "Target step not yet applied");
        }).thenExecute(() -> {
            // Unregister before making assertions, including on a failed run.
            physics.testStepDelayMs = 0;
            good.close();
            broken.close();
            AerolithEvents.removePostStepListener(post);
            AerolithApi.setFlightEnvironment(level, env);
            var pose = p.pose;
            craft.setAnchored(true);
            var anchoredRefused = !craft.queueLoad(Vec3.ZERO, craft.position());
            craft.entity().discard();
            test.assertTrue(anchoredRefused && !craft.queueLoad(Vec3.ZERO, craft.position()), "Inactive legacy queue accepted");
            test.assertTrue(p.brokenCalls == 1 && p.valid && p.invalid && p.offThread && p.budget,
                    "Callback isolation, input validation or per-craft cap failed");
            test.assertTrue(p.captured.forceAtCenter(craft, Vec3.ZERO) == EXPIRED, "A stale token could be reused");
            test.assertTrue(pose != null && p.completion.sequence() == pose.step()
                    && p.completion.submittedGameTick() == p.captured.submittedGameTick()
                    && p.completion.submittedGameTick() == pose.sampledGameTick()
                    && p.completion.acceptedGameTick() == pose.acceptedGameTick(), "Output did not match the input step");
            test.assertTrue((!async || (p.sawPending && p.completion.ageTicks(p.completion.acceptedGameTick()) >= 1))
                    && p.completion.acceptanceAgeTicks(p.completion.acceptedGameTick()) == 0,
                    "An unfinished or aged sample was presented as fresh");
            test.assertTrue(Math.abs(pose.linearVelocityMetersPerSecond().x - 1) < 0.02
                            && pose.angularVelocityRadiansPerSecond().z < -0.02,
                    "One force step should produce 1 m/s and a negative Z rotation, got " + pose);
        }).thenSucceed();
    }
}
