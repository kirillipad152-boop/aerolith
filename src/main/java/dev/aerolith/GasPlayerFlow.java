package dev.aerolith;

import dev.aerolith.gas.GasDomain;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.UUID;
import java.util.function.Predicate;

/** Couples freshly resolved grid flow to players, on the server thread only. */
final class GasPlayerFlow {
    private static final double MAX_KICK = 0.32;
    private static final double MAX_ALONG_SPEED = 1.2;
    private static final double REFERENCE_MASS = 80.0;
    private static final double DRAG_COEFFICIENT = 1.0;
    private static final double DEAD_ZONE = 1.0;

    private GasPlayerFlow() {}

    static void apply(ServerLevel level, GasDomain domain, double dt, Predicate<UUID> alreadyPushed) {
        if (level.players().isEmpty() || domain.grid.cellsLastStep() == 0) return;
        int[] box = domain.grid.activeBox();
        int ox = domain.originX(), oy = domain.originY(), oz = domain.originZ();
        var affected = new AABB(ox + box[0], oy + box[1], oz + box[2], ox + box[3], oy + box[4], oz + box[5]);
        float[] flow = new float[3];
        for (var player : level.players()) {
            var bounds = player.getBoundingBox();
            if (!bounds.intersects(affected) || !player.isAlive() || player.isSpectator() || player.noPhysics
                    || player.getAbilities().flying || player.isPassenger()
                    || alreadyPushed.test(player.getUUID())) continue;
            double resistance = player.getAttributeValue(Attributes.KNOCKBACK_RESISTANCE);
            if (resistance >= 1) continue;
            Vec3 velocity = player.getDeltaMovement();
            // Two equal-area body samples so a thin flow near the ground can push the legs without treating the whole
            // player as immersed. Drop samples in solid/outside cells, never interpolate through a wall.
            double area = DRAG_COEFFICIENT * Math.min(1.0, bounds.getXsize() * bounds.getYsize()) * 0.5;
            Vec3 lower = drag(domain, box, player.getX(), bounds.minY + bounds.getYsize() * 0.25, player.getZ(), velocity, area, dt, flow);
            Vec3 upper = drag(domain, box, player.getX(), bounds.minY + bounds.getYsize() * 0.75, player.getZ(), velocity, area, dt, flow);
            Vec3 kick = limit(velocity, lower.add(upper).scale(1 - resistance));
            if (kick.lengthSqr() > 0) {
                player.push(kick);
                player.syncVelocity = true;
            }
        }
    }

    private static Vec3 drag(GasDomain domain, int[] box, double wx, double wy, double wz, Vec3 velocity,
                             double area, double dt, float[] flow) {
        int x = (int) Math.floor(wx) - domain.originX(), y = (int) Math.floor(wy) - domain.originY(),
                z = (int) Math.floor(wz) - domain.originZ();
        if (x < box[0] || y < box[1] || z < box[2] || x >= box[3] || y >= box[4] || z >= box[5]) return Vec3.ZERO;
        int index = domain.cell(x, y, z);
        if (domain.region[index] == 0 || (domain.terrain[index] | domain.craft[index]) != 0) return Vec3.ZERO;
        domain.grid.velocity(x, y, z, flow);
        if (flow[0] * flow[0] + flow[1] * flow[1] + flow[2] * flow[2] < DEAD_ZONE * DEAD_ZONE) return Vec3.ZERO;
        return drag(new Vec3(flow[0], flow[1], flow[2]), velocity, domain.grid.density(x, y, z), area, dt);
    }

    static Vec3 drag(Vec3 gasVelocity, Vec3 velocityPerTick, double density, double area, double dt) {
        Vec3 relative = gasVelocity.subtract(velocityPerTick.scale(1 / GasWorld.TICK_SECONDS));
        double relativeSpeed = relative.length();
        if (!(relativeSpeed > 0) || !(density > 0) || !Double.isFinite(relativeSpeed * density)) return Vec3.ZERO;
        // Quadratic drag over the completed simulation interval. The implicit factor cannot overshoot the gas velocity.
        double factor = 0.5 * density * area * relativeSpeed * dt / REFERENCE_MASS;
        return relative.scale(GasWorld.TICK_SECONDS * (factor / (1 + factor)));
    }

    static Vec3 limit(Vec3 velocity, Vec3 kick) {
        double length = kick.length();
        if (!(length > 1e-4) || !Double.isFinite(length)) return Vec3.ZERO;
        Vec3 direction = kick.scale(1 / length);
        double room = MAX_ALONG_SPEED - velocity.dot(direction);
        return room > 0 ? direction.scale(Math.min(Math.min(length, MAX_KICK), room)) : Vec3.ZERO;
    }
}
