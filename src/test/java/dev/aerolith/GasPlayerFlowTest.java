package dev.aerolith;

import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GasPlayerFlowTest {
    @Test
    void dragPointsDownstreamAndScalesWithDensity() {
        var stream = new Vec3(19, 0, 0);
        var full = GasPlayerFlow.drag(stream, Vec3.ZERO, 1.2, 0.6, 0.1);
        var thin = GasPlayerFlow.drag(stream, Vec3.ZERO, 0.12, 0.6, 0.1);
        assertTrue(full.x > thin.x && thin.x > 0);
        assertEquals(0, full.z);
        assertEquals(Vec3.ZERO, GasPlayerFlow.drag(stream, Vec3.ZERO, 0, 0.6, 0.1));
    }

    @Test
    void dragSlowsSomeoneOutrunningTheGasWithoutOvershoot() {
        var kick = GasPlayerFlow.drag(new Vec3(8, 0, 0), new Vec3(0.6, 0, 0), 2, 0.6, 0.1);
        assertTrue(kick.x < 0 && kick.x > -0.2);
        assertEquals(Vec3.ZERO, GasPlayerFlow.drag(new Vec3(8, 0, 0), new Vec3(0.4, 0, 0), 2, 0.6, 0.1));
    }

    @Test
    void appliesABoundedImpulseWithoutCappingUnrelatedMotion() {
        assertEquals(0.32, GasPlayerFlow.limit(new Vec3(0, 0, 3), new Vec3(3, 0, 0)).x, 1e-12);
        assertEquals(0.1, GasPlayerFlow.limit(new Vec3(1.1, 0, 0), new Vec3(3, 0, 0)).x, 1e-12);
        assertEquals(Vec3.ZERO, GasPlayerFlow.limit(new Vec3(1.21, 0, 0), new Vec3(3, 0, 0)));
    }
}
