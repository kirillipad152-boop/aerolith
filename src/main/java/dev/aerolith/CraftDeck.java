package dev.aerolith;

import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;

/** The reference frame shared by the physics step and the player's ordinary movement. */
public final class CraftDeck {
    public static final int COAST_TRACKING_RANGE = 512;
    private CraftDeck() {}

    public interface PlayerFrame {
        CraftEntity aerolith$deck();
        void aerolith$deck(CraftEntity craft);
        Coast aerolith$coast();
        void aerolith$coast(Coast coast);
    }

    public static final class Coast {
        final CraftEntity craft;
        final Vec3 step;
        Vec3 origin;
        HullCollisions.Pose previousPose;
        long tick = Long.MIN_VALUE;

        Coast(CraftEntity craft, HullCollisions.Pose previousPose, Vec3 step) {
            this.craft = craft;
            this.previousPose = previousPose;
            this.origin = previousPose.origin;
            this.step = step;
        }
    }

    public static CraftEntity attached(Entity entity) {
        if (!(entity instanceof Player player) || player.isPassenger() || !player.isAlive()
                || player.isSpectator() || player.noPhysics) return null;
        Coast coast = coast(player);
        if (coast != null) return coast.craft;
        CraftEntity craft = ((PlayerFrame) player).aerolith$deck();
        return craft != null && craft.level() == player.level() && !craft.isRemoved() && craft.fastVacuumDeck()
                ? craft : null;
    }

    static void attach(Player player, CraftEntity craft) {
        ((PlayerFrame) player).aerolith$deck(craft);
        ((PlayerFrame) player).aerolith$coast(null);
    }

    static Coast coast(Player player) {
        Coast coast = ((PlayerFrame) player).aerolith$coast();
        return coast != null && coast.craft.level() == player.level() && !player.isPassenger()
                && player.isAlive() && !player.noPhysics && !player.isSpectator() ? coast : null;
    }

    public static boolean isCoasting(Player player) {
        return coast(player) != null;
    }

    public static Vec3 trackingOffset(ServerPlayer player, Entity craft) {
        Coast coast = coast(player);
        return coast != null && coast.craft == craft ? player.position().subtract(coast.previousPose.origin) : null;
    }

    static boolean startCoasting(Player player, CraftEntity craft, HullCollisions.Pose previousPose, Vec3 step) {
        // shortcut: use the same 512-block step bound as high-speed pose sync; upgrade both for faster EVA.
        if (player.getGravity() != 0 || !(step.lengthSqr() > 64 * 64 && step.lengthSqr() <= 512 * 512)) return false;
        ((PlayerFrame) player).aerolith$coast(new Coast(craft, previousPose, step));
        tickCoast(player);
        return true;
    }

    public static void tickCoast(Player player) {
        Coast coast = coast(player);
        if (coast == null) {
            ((PlayerFrame) player).aerolith$coast(null);
            return;
        }
        long now = player.level().getGameTime();
        if (coast.tick == now) return;
        Vec3 step = player.level().isClientSide() ? clientStep(player, coast, now) : coast.step;
        if (step == null) return;
        coast.tick = now;
        boolean vacuum = player.getGravity() == 0 && (!(player instanceof ServerPlayer server)
                || WorldPhysics.of(server.level()).environment().airDensityAt(player.position()) == 0);
        var movement = vacuum ? HullCollisions.coastMovement(player, coast, step) : new HullCollisions.CoastMovement(Vec3.ZERO, true);
        player.setPos(player.position().add(movement.displacement()));
        coast.origin = coast.origin.add(step);
        if (player instanceof ServerPlayer server) {
            server.connection.resetPosition();
            server.needsSync = true;
            if (movement.blocked()) {
                CraftDeckMove.endCoast(server);
                server.connection.teleport(server.getX(), server.getY(), server.getZ(), server.getYRot(), server.getXRot());
                attach(player, null);
            }
        }
    }

    private static Vec3 clientStep(Player player, Coast coast, long now) {
        CraftEntity craft = coast.craft;
        Vec3 delta = craft.position().subtract(coast.previousPose.origin);
        if (craft.isRemoved() || !craft.fastVacuumDeck()
                || player.position().distanceToSqr(coast.previousPose.origin) > COAST_TRACKING_RANGE * COAST_TRACKING_RANGE) return coast.step;
        Vec3 carrierStep = craft.deckStepAt(Vec3.ZERO);
        if (carrierStep.lengthSqr() <= 64 * 64) return coast.step;
        // Use the same snapshot cadence, not the same velocity, so a maneuver still separates ship and player.
        int ticks = (int) Math.round(delta.dot(carrierStep) / carrierStep.lengthSqr());
        if (ticks == 0 && delta.lengthSqr() < 1e-6 && now - coast.tick <= 2) return null;
        return ticks >= 1 && ticks <= 3 && carrierStep.scale(ticks).distanceToSqr(delta) < 1e-4 ? coast.step.scale(ticks) : coast.step;
    }

    public static boolean stepOffSeat(Player player, Entity seat) {
        attach(player, null);
        if (!(seat.getRootVehicle() instanceof CraftEntity craft) || !craft.fastVacuumDeck() || craft.isRemoved()) return false;
        var feet = HullCollisions.deckBelow(craft, player, 2);
        if (feet == null) return false;
        attach(player, craft);
        player.setPos(feet);
        player.setOnGround(true);
        if (player instanceof ServerPlayer server) server.connection.resetPosition();
        return true;
    }
}
