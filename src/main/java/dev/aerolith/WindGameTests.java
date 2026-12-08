package dev.aerolith;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.FlightEnvironment;
import dev.aerolith.api.WindSample;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.phys.Vec3;

final class WindGameTests {
    private WindGameTests() {}

    static void windSampling(GameTestHelper test) {
        var level = test.getLevel();
        var originalEnvironment = AerolithApi.getFlightEnvironment(level);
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
        } finally {
            AerolithApi.setFlightEnvironment(level, originalEnvironment);
            AerolithApi.setWind(level, originalFixed);
            AerolithApi.setWeatherWindEnabled(level, originalWeather);
        }
        test.succeed();
    }
}
