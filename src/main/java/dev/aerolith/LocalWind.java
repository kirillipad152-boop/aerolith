package dev.aerolith;

import dev.aerolith.api.FlightEnvironment;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.phys.Vec3;

/** A deliberately bounded, instantaneous lee model for Minecraft blocks, not a fluid solve. */
final class LocalWind {
    static final double REACH = 12;
    private static final Vec3 UP = new Vec3(0, 1, 0);
    private static final Vec3 EAST = new Vec3(1, 0, 0);

    private LocalWind() {}

    static Vec3 sample(ExhaustFlow.LoadedTerrain terrain, FlightEnvironment environment, boolean weather,
                       Vec3 position, Vec3 ambient) {
        if (ambient.lengthSqr() == 0 || environment.airDensityAt(position) == 0) return Vec3.ZERO;
        Vec3 gravity = environment.gravityAt(position);
        Vec3 up = gravity.lengthSqr() > 1e-12 ? gravity.normalize().scale(-1) : UP;
        // Fixed winds remain world vectors; only weather follows the local horizontal.
        Vec3 flow = weather ? ambient.subtract(up.scale(ambient.dot(up))) : ambient;
        if (flow.lengthSqr() < 1e-16) return Vec3.ZERO;
        if (Math.abs(position.x) > 32_000_000 || Math.abs(position.y) > 32_000_000
                || Math.abs(position.z) > 32_000_000) return flow;
        Vec3 incoming = flow.normalize().scale(-REACH);
        Vec3 side = incoming.cross(up);
        if (side.lengthSqr() < 1e-12) side = Math.abs(incoming.x) < 0.5 * REACH
                ? incoming.cross(EAST) : incoming.cross(UP);
        side = side.normalize().scale(0.6);
        double c = exposure(terrain, position, incoming);
        double l = exposure(terrain, position.add(side), incoming);
        double r = exposure(terrain, position.subtract(side), incoming);
        if (c == 1 && l == 1 && r == 1) return flow;
        return flow.scale(0.5*c + 0.25*(l+r));
    }

    private static double exposure(ExhaustFlow.LoadedTerrain terrain, Vec3 start, Vec3 incoming) {
        Vec3 end = start.add(incoming);
        terrain.incomplete = false;
        Double hit = BlockGetter.traverseBlocks(start, end, terrain, (view, pos) -> {
            var state = view.getBlockState(pos);
            if (view.incomplete) return 1.0;   // unknown is never treated as shelter
            if (state.isAir()) return null;
            var clip = state.getCollisionShape(view, pos).clip(start, end, pos);
            if (view.incomplete) return 1.0;
            if (clip == null) return null;
            double fraction = Math.min(1, start.distanceTo(clip.getLocation()) / REACH);
            return 0.15 + 0.85 * fraction;    // retain residual ventilation; far obstructions fade out
        }, ignored -> 1.0);
        return hit;
    }
}
