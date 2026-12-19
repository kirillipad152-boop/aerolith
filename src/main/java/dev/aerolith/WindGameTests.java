package dev.aerolith;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.FlightEnvironment;
import dev.aerolith.api.WindSample;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.phys.Vec3;

final class WindGameTests {
    private WindGameTests() {}

    static void localWindDrivesCraft(GameTestHelper test) {
        var level = test.getLevel();
        var oldEnvironment = AerolithApi.getFlightEnvironment(level);
        boolean oldLocal = AerolithApi.isLocalWindEnabled(level);
        boolean oldWeather = AerolithApi.isWeatherWindEnabled(level);
        AerolithApi.setWeatherWindEnabled(level, false);
        var oldWind = AerolithApi.getWind(level);
        var air = new FlightEnvironment(new FlightEnvironment.UniformGravity(Vec3.ZERO),
                FlightEnvironment.Atmosphere.uniform(1.225), 0);
        var origin = test.absolutePos(new BlockPos(5,16,5));
        var p = Vec3.atCenterOf(origin);
        var wall = origin.west();
        var offsets = java.util.List.of(-1,0,1);
        var oldStates = offsets.stream().map(z -> level.getBlockState(wall.offset(0,0,z))).toList();
        AerolithApi.setFlightEnvironment(level, air);
        AerolithApi.setWind(level, new Vec3(12,0,0));
        AerolithApi.setLocalWindEnabled(level, true);
        for (int z : offsets) level.setBlockAndUpdate(wall.offset(0,0,z),
                net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
        var block = java.util.Map.of(BlockPos.ZERO, net.minecraft.world.level.block.Blocks.OAK_PLANKS.defaultBlockState());
        var lee = AerolithApi.createFromBlocks(level,block,p,null).orElseThrow();
        var open = AerolithApi.createFromBlocks(level,block,p.add(0,0,6),null).orElseThrow();
        long[] step = {-1};
        test.startSequence().thenWaitUntil(() -> {
            var a = lee.flightTelemetry(); var b = open.flightTelemetry();
            test.assertTrue(a != null && b != null && a.step() == b.step(), "Missing paired local wind telemetry");
            double va = a.linearVelocityMetersPerSecond().x, vb = b.linearVelocityMetersPerSecond().x;
            test.assertTrue(a.ambientWind().speedMetersPerSecond() < 4 && b.ambientWind().speedMetersPerSecond() > 11
                    && va > 0 && vb > 2*va, "Craft/telemetry mismatch: velocities=" + va + "," + vb
                    + "; wind=" + a.ambientWind() + "," + b.ambientWind());
            step[0]=a.step();
        }).thenExecute(() -> {
            for (int z : offsets) level.setBlockAndUpdate(wall.offset(0,0,z),
                    net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
        }).thenWaitUntil(() -> {
            var a=lee.flightTelemetry();
            test.assertTrue(a != null && a.step() > step[0] && a.ambientWind().speedMetersPerSecond() > 11,
                    "Removing the shelter did not update the craft's accepted wind");
        }).thenExecute(() -> {
            lee.entity().discard(); open.entity().discard();
            for (int z : offsets) level.setBlockAndUpdate(wall.offset(0,0,z),oldStates.get(z+1));
            AerolithApi.setLocalWindEnabled(level,oldLocal);
            AerolithApi.setFlightEnvironment(level,oldEnvironment);
            AerolithApi.setWind(level,oldWind);
            AerolithApi.setWeatherWindEnabled(level,oldWeather);
        }).thenSucceed();
    }

    static void windSampling(GameTestHelper test) {
        var level = test.getLevel();
        var originalEnvironment = AerolithApi.getFlightEnvironment(level);
        boolean originalLocal = AerolithApi.isLocalWindEnabled(level);
        boolean originalSupport = AerolithApi.isSupportedWindSleep(level);
        AerolithApi.setLocalWindEnabled(level, false);
        boolean originalWeather = AerolithApi.isWeatherWindEnabled(level);
        AerolithApi.setWeatherWindEnabled(level, false);
        var originalFixed = AerolithApi.getWind(level);
        var pad = Vec3.atCenterOf(test.absolutePos(new BlockPos(4, 4, 4)));
        var fixed = new Vec3(3, 5, 4);
        try {
            var profile = new FlightEnvironment.Atmosphere(1.225, pad.y, 20, pad.y + 120);
            AerolithApi.setFlightEnvironment(level,
                    new FlightEnvironment(FlightEnvironment.NORMAL.gravity(), profile, 1_000));
            AerolithApi.setWind(level, fixed);
            var padSample = AerolithApi.sampleWind(level, pad);
            test.assertTrue(padSample.velocityMetersPerSecond().equals(fixed)
                    && padSample.crosswindMetersPerSecond(new Vec3(0, 1, 0)) == 5,
                    "Fixed wind crosswind was not visible through the API");

            AerolithApi.setWeatherWindEnabled(level, true);
            var weather = AerolithApi.sampleWind(level, pad);
            test.assertTrue(AerolithApi.isWeatherWindEnabled(level) && weather.speedMetersPerSecond() >= 3
                    && weather.velocityMetersPerSecond().equals(AerolithApi.getWind(level)),
                    "Weather wind did not match the vector used by craft physics");
            test.assertTrue(AerolithApi.sampleWind(level, pad.add(0, 120, 0)).equals(WindSample.VACUUM),
                    "Wind must not block a launch in vacuum");

            AerolithApi.setWeatherWindEnabled(level, false);
            test.assertTrue(AerolithApi.getWind(level).equals(fixed), "Fixed wind was not restored");
            AerolithApi.setWeatherWindEnabled(level, true);
            AerolithApi.setWind(level, Vec3.ZERO);
            test.assertTrue(!AerolithApi.isWeatherWindEnabled(level) && AerolithApi.getWind(level).equals(Vec3.ZERO),
                    "Setting fixed wind did not exit weather mode");
            // Same world position; only the three immediately upwind solid blocks change.
            var wall = BlockPos.containing(pad).west();
            var old = java.util.stream.IntStream.rangeClosed(-1, 1)
                    .mapToObj(z -> level.getBlockState(wall.offset(0,0,z))).toList();
            try {
                AerolithApi.setWind(level, new Vec3(10,0,0));
                AerolithApi.setLocalWindEnabled(level, true);
                AerolithApi.setSupportedWindSleep(level, true);
                test.assertTrue(AerolithApi.isLocalWindEnabled(level) && AerolithApi.isSupportedWindSleep(level),
                        "Local wind controls not enabled");
                for (int z=-1; z<=1; z++) level.setBlockAndUpdate(wall.offset(0,0,z),
                        net.minecraft.world.level.block.Blocks.AIR.defaultBlockState());
                double open = AerolithApi.sampleWind(level,pad).speedMetersPerSecond();
                for (int z=-1; z<=1; z++) level.setBlockAndUpdate(wall.offset(0,0,z),
                        net.minecraft.world.level.block.Blocks.STONE.defaultBlockState());
                double sheltered = AerolithApi.sampleWind(level,pad).speedMetersPerSecond();
                test.assertTrue(sheltered > 0 && sheltered < 3 && open > sheltered,
                        "Upwind wall did not shelter the probe: open=" + open + ", lee=" + sheltered);
                test.assertTrue(AerolithApi.getWind(level).x == 10, "Local sampling altered the dimension wind");
                var remote = new Vec3(28_000_000.5,pad.y,28_000_000.5);
                int cx=(int)remote.x >> 4, cz=(int)remote.z >> 4;
                test.assertTrue(level.getChunkSource().getChunkNow(cx,cz) == null
                        && AerolithApi.sampleWind(level,remote).speedMetersPerSecond() == 10
                        && level.getChunkSource().getChunkNow(cx,cz) == null,
                        "Sampling unknown terrain must stay exposed and must not load it");
                AerolithApi.setFlightEnvironment(level, new FlightEnvironment(
                        new FlightEnvironment.PlanetGravity(pad.add(-50,0,0),50,9.81),
                        FlightEnvironment.Atmosphere.uniform(1.225),0));
                AerolithApi.setWeatherWindEnabled(level,true);
                var tangent = AerolithApi.sampleWind(level,pad).velocityMetersPerSecond();
                test.assertTrue(Math.abs(tangent.x) < 1e-8, "Local weather blew into the planet: " + tangent);
                AerolithApi.setWeatherWindEnabled(level,false);
                AerolithApi.setLocalWindEnabled(level, false);
                test.assertTrue(AerolithApi.sampleWind(level,pad).speedMetersPerSecond() == 10,
                        "Disabling local shelter did not restore dimension wind");
            } finally {
                for (int z=-1;z<=1;z++) level.setBlockAndUpdate(wall.offset(0,0,z),old.get(z+1));
            }
        } finally {
            AerolithApi.setLocalWindEnabled(level, originalLocal);
            AerolithApi.setSupportedWindSleep(level, originalSupport);
            AerolithApi.setFlightEnvironment(level, originalEnvironment);
            AerolithApi.setWind(level, originalFixed);
            AerolithApi.setWeatherWindEnabled(level, originalWeather);
        }
        test.succeed();
    }
}
