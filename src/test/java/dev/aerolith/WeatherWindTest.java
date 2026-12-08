package dev.aerolith;

import dev.aerolith.api.WindSample;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

final class WeatherWindTest {
    @Test
    void deterministicAndDistinctBySeedAndDimension() {
        var a = WeatherWind.velocity(42, 3, 250, 1, 1);
        assertEquals(a, WeatherWind.velocity(42, 3, 250, 1, 1));
        assertNotEquals(a, WeatherWind.velocity(43, 3, 250, 1, 1));
        assertNotEquals(a, WeatherWind.velocity(42, 4, 250, 1, 1));
    }

    @Test
    void stormWindIsStrongerAndGustsDoNotJumpBetweenTicks() {
        var previous = WeatherWind.velocity(123, 77, 0, 1, 1);
        for (long tick = 1; tick <= 7_200; tick++) {
            var clear = WeatherWind.velocity(123, 77, tick, 0, 0);
            var rain = WeatherWind.velocity(123, 77, tick, 1, 0);
            var storm = WeatherWind.velocity(123, 77, tick, 1, 1);
            assertTrue(clear.length() < rain.length() && rain.length() < storm.length());
            assertTrue(storm.length() <= 23.000001);
            assertEquals(0.0, storm.y);
            assertTrue(previous.distanceTo(storm) < 0.5);
            previous = storm;
        }
    }

    @Test
    void launchCheckUsesPerpendicularComponentNotTotalSpeed() {
        var sample = new WindSample(new Vec3(3, 12, 4), 1.225);
        assertEquals(13, sample.speedMetersPerSecond(), 1e-12);
        assertEquals(5, sample.crosswindMetersPerSecond(new Vec3(0, 2, 0)), 1e-12);
        assertEquals(5, sample.crosswindMetersPerSecond(new Vec3(0, 1e-300, 0)), 1e-12);
        assertEquals(0, sample.crosswindMetersPerSecond(new Vec3(3, 12, 4)), 1e-12);
        assertThrows(IllegalArgumentException.class, () -> sample.crosswindMetersPerSecond(Vec3.ZERO));
        assertThrows(IllegalArgumentException.class, () -> sample.crosswindMetersPerSecond(new Vec3(Double.NaN, 1, 0)));
    }

    @Test
    void vacuumCannotHaveWind() {
        var vacuum = new WindSample(new Vec3(10, 0, 0), 0);
        assertEquals(WindSample.VACUUM, vacuum);
        assertEquals(0, vacuum.crosswindMetersPerSecond(new Vec3(0, 1, 0)), 1e-12);
    }
}
