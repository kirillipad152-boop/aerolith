package dev.aerolith;

import java.util.Map;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.FlightEnvironment;
import dev.aerolith.api.FlightTelemetry;
import dev.aerolith.api.WindSample;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

final class FlightTelemetryGameTests {
    private FlightTelemetryGameTests() {}

    static void acceptedStateAndStaleness(GameTestHelper test) {
        var level = test.getLevel();
        var physics = WorldPhysics.of(level);
        var originalEnvironment = AerolithApi.getFlightEnvironment(level);
        boolean originalWeather = AerolithApi.isWeatherWindEnabled(level);
        AerolithApi.setWeatherWindEnabled(level, false);
        var originalFixed = AerolithApi.getWind(level);
        var vacuumWithGravity = new FlightEnvironment(FlightEnvironment.NORMAL.gravity(),
                FlightEnvironment.Atmosphere.uniform(0), 0);
        var wind = new Vec3(3, -1, 4);
        AerolithApi.setFlightEnvironment(level, vacuumWithGravity);
        AerolithApi.setWind(level, wind);

        var craft = AerolithApi.createFromBlocks(level, Map.of(BlockPos.ZERO, Blocks.IRON_BLOCK.defaultBlockState()),
                test.absoluteVec(new Vec3(6, 90, 6)), null).orElseThrow();
        test.assertTrue(craft.flightTelemetry() == null, "A new body must not claim to have accepted a physics step");
        boolean async = !Boolean.getBoolean("aerolith.syncPhysics");
        FlightTelemetry[] before = {null};
        boolean[] sawStale = {false};
        test.startSequence().thenWaitUntil(() -> {
            FlightTelemetry sample = craft.flightTelemetry();
            test.assertTrue(sample != null && sample.estimatedProperAccelerationMetersPerSecondSquared() != null
                            && sample.linearVelocityMetersPerSecond().y < -0.5,
                    "No consecutive free-fall telemetry samples");
        }).thenExecute(() -> {
            FlightTelemetry sample = craft.flightTelemetry();
            long now = level.getGameTime();
            test.assertTrue(sample == craft.flightTelemetry(), "Repeated reads must return the cached frame");
            test.assertTrue(sample.estimatedLoadFactorG() < 0.001,
                    "Free fall must not be reported as proper acceleration: " + sample.estimatedLoadFactorG());
            test.assertTrue(sample.linearVelocityMetersPerSecond().equals(craft.linearVelocity())
                            && sample.centerOfMass().equals(craft.centerOfMass())
                            && sample.orientation().equals(craft.orientation())
                            && sample.sampledGameTick() <= sample.acceptedGameTick()
                            && sample.acceptedGameTick() <= now && sample.ageTicks(now) >= sample.acceptanceAgeTicks(now),
                    "The instrument frame must reflect the accepted authoritative craft pose and timestamps");
            var mutable = sample.orientation();
            mutable.set(1, 0, 0, 0);
            test.assertTrue(!mutable.equals(sample.orientation()), "A caller changed the cached quaternion");
            test.assertTrue(sample.ambientWind().equals(WindSample.VACUUM), "Ambient wind cannot act in a vacuum");
            test.assertTrue(craft.applyCenterLoad(new Vec3(craft.mass(), 0, 0)),
                    "Could not apply a known one-step load");
        }).thenWaitUntil(() -> {
            FlightTelemetry sample = craft.flightTelemetry();
            test.assertTrue(sample != null && sample.linearVelocityMetersPerSecond().x > 0.9,
                    "No pose was accepted after applying a center load");
        }).thenExecute(() -> {
            FlightTelemetry sample = craft.flightTelemetry();
            Vec3 proper = sample.estimatedProperAccelerationMetersPerSecondSquared();
            test.assertTrue(proper != null && Math.abs(proper.x - 20) < 0.03 && Math.abs(proper.y) < 0.03,
                    "A 1 m/s change over 0.05 s must report 20 m/s² of non-gravitational acceleration: " + proper);
            before[0] = sample;
            if (async) physics.testStepDelayMs = 220;
        }).thenExecuteFor(12, () -> {
            FlightTelemetry sample = craft.flightTelemetry();
            if (async && sample != null && sample.acceptanceAgeTicks(level.getGameTime()) > 1) {
                sawStale[0] = true;
            }
        }).thenWaitUntil(() -> {
            if (!async) return;
            FlightTelemetry sample = craft.flightTelemetry();
            test.assertTrue(sample != null && sample.step() > before[0].step()
                            && sample.acceptedGameTick() - sample.sampledGameTick() > 1,
                    "A proven delayed pose must retain its older submission timestamp");
        }).thenExecute(() -> {
            physics.testStepDelayMs = 0;
            test.assertTrue(!async || sawStale[0], "No telemetry aging was observed while the physics worker was late");
            // Setting a velocity is not a measured physical load; it must break the derivative chain.
            test.assertTrue(craft.setLinearVelocity(new Vec3(4, 0, 0)), "Could not move the test craft");
            test.assertTrue(craft.flightTelemetry() == null, "A pending pre-mutation frame was reused as fresh");
            AerolithApi.setFlightEnvironment(level, FlightEnvironment.NORMAL);
        }).thenWaitUntil(() -> {
            FlightTelemetry sample = craft.flightTelemetry();
            test.assertTrue(sample != null && sample.linearVelocityMetersPerSecond().x > 3.5,
                    "The first valid pose after a motion discontinuity did not arrive");
        }).thenExecute(() -> {
            FlightTelemetry sample = craft.flightTelemetry();
            test.assertTrue(Double.isNaN(sample.estimatedLoadFactorG()), "A discontinuity manufactured a g-load");
            test.assertTrue(sample.ambientWind().velocityMetersPerSecond().equals(wind)
                            && sample.ambientWind().airDensityKgPerCubicMeter() == 1.225,
                    "The snapshot must use the environment and wind of that native step");
            test.assertTrue(craft.applyImpulseAt(new Vec3(craft.mass(), 0, 0), craft.centerOfMass().add(0, 0.4, 0)),
                    "Could not apply the off-center test impulse");
        }).thenWaitUntil(() -> {
            FlightTelemetry sample = craft.flightTelemetry();
            test.assertTrue(sample != null && sample.spinRadiansPerSecond() > 0.2
                            && sample.angularVelocityRadiansPerSecond().z < -0.2,
                    "The instrument must show actual native angular velocity");
        }).thenExecute(() -> {
            craft.setAnchored(true);
            test.assertTrue(craft.flightTelemetry() == null, "An anchored craft must not report active samples");
            craft.entity().discard();
            test.assertTrue(craft.flightTelemetry() == null, "A removed craft still reported an active sample");
            AerolithApi.setFlightEnvironment(level, originalEnvironment);
            AerolithApi.setWind(level, originalFixed);
            AerolithApi.setWeatherWindEnabled(level, originalWeather);
        }).thenSucceed();
    }
}
