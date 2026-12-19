package dev.aerolith;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import dev.aerolith.api.CraftTransferPassenger;
import dev.aerolith.mixin.EntityManagerTransferAccess;
import dev.aerolith.mixin.EntityTransferAccess;
import dev.aerolith.mixin.ServerLevelAccess;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.CommonHooks;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import org.joml.Quaternionf;

/** Relocation of a live plot and its existing mount tree. */
public final class CraftTransfer {
    private static final ScopedValue<Boolean> ACTIVE = ScopedValue.newInstance();
    private static final ScopedValue<CraftEntity> KEEP_PLOT = ScopedValue.newInstance();
    private static final ScopedValue<PlayerMove> PLAYER_MOVE = ScopedValue.newInstance();

    private record Move(Entity entity, Entity vehicle, Vec3 from, Vec3 to) {}
    private record PlayerMove(ServerPlayer player, TeleportTransition transition, Set<UUID> reservations) {}

    private CraftTransfer() {}

    public static boolean relocate(CraftEntity craft, Vec3 origin, Quaternionf turn) {
        if (!(craft.level() instanceof ServerLevel level) || !level.getServer().isSameThread() || ACTIVE.isBound()
                || !canRelocate(craft) || !validPosition(level, origin)
                || !Float.isFinite(turn.lengthSquared()) || turn.lengthSquared() < 1e-12f) return false;
        WorldPhysics physics = WorldPhysics.of(level);
        if (!physics.betweenSteps() || !physics.isSimulated(craft)) return false;
        Quaternionf delta = new Quaternionf(turn).normalize();
        Quaternionf rotation = new Quaternionf(delta).mul(craft.orientation(1)).normalize();
        var target = new HullCollisions.Pose(origin, rotation);
        var bounds = target.worldBounds(craft.hull().localBounds).deflate(1e-5);
        if (!level.getWorldBorder().isWithinBounds(bounds)
                || !level.hasChunksAt(BlockPos.containing(bounds.getMinPosition()), BlockPos.containing(bounds.getMaxPosition()))) {
            return false;
        }
        for (var box : craft.hull().bodyBoxes) {
            var inside = target.worldBounds(box).deflate(1e-5);
            if (!level.noBlockCollision(craft, inside) || HullCollisions.overlapsCraft(level, inside, craft)) return false;
        }

        // Include impulses already applied by other post-step listeners. Never sweep the space between portals.
        double[] nativeState = physics.stagingState(craft);
        if (nativeState == null) return false;
        Vec3 linear = Hull.rotate(delta, new Vec3(nativeState[7], nativeState[8], nativeState[9]));
        Vec3 angular = Hull.rotate(delta, new Vec3(nativeState[10], nativeState[11], nativeState[12]));
        double[] state = {origin.x, origin.y, origin.z, rotation.x, rotation.y, rotation.z, rotation.w,
                linear.x, linear.y, linear.z, angular.x, angular.y, angular.z};
        craft.moveQueuedPushes(craft.position(), origin, delta);
        craft.setTransferPose(state, craft.flightSpeedLimit());
        physics.rebuild(craft);
        craft.syncRelocation();
        for (Entity rider : craft.getIndirectPassengers()) {
            rider.getVehicle().positionRider(rider);
            rider.setOldPosAndRot();
            rider.needsSync = true;
            if (rider instanceof ServerPlayer player) {
                player.connection.resetPosition();
                level.getChunkSource().move(player);
            }
        }
        return true;
    }

    static boolean move(CraftEntity craft, ServerLevel destination, Vec3 centerOfMass, Vec3 linearVelocity,
            Quaternionf orientation, Vec3 angularVelocity) {
        if (!(craft.level() instanceof ServerLevel source) || source == destination || ACTIVE.isBound()
                || source.getServer() != destination.getServer() || !source.getServer().isSameThread()
                || source.getServer().getLevel(destination.dimension()) != destination) return false;
        return ScopedValue.where(ACTIVE, true).call(() ->
                move(craft, source, destination, centerOfMass, linearVelocity, orientation, angularVelocity));
    }

    private static boolean move(CraftEntity craft, ServerLevel source, ServerLevel destination, Vec3 centerOfMass,
            Vec3 linear, Quaternionf orientation, Vec3 angular) {
        double speed = Math.hypot(Math.hypot(linear.x, linear.y), linear.z);
        float norm = orientation.lengthSquared();
        if (!validPosition(destination, centerOfMass) || !Double.isFinite(speed) || !Double.isFinite(angular.lengthSqr())
                || !Float.isFinite(norm) || norm <= 0.0f || !canMoveCraft(craft)) return false;

        Quaternionf rotation = new Quaternionf(orientation).normalize();
        Vec3 origin = centerOfMass.subtract(Hull.rotate(rotation, craft.localCom()));
        if (!validPosition(destination, origin)) return false;
        Vec3 priorOrigin = craft.position();
        Quaternionf priorRotation = craft.orientation(1f);
        Quaternionf turn = new Quaternionf(rotation).mul(new Quaternionf(priorRotation).conjugate());
        double[] state = {origin.x, origin.y, origin.z, rotation.x, rotation.y, rotation.z, rotation.w,
                linear.x, linear.y, linear.z, angular.x, angular.y, angular.z};
        List<Entity> tree = craft.getSelfAndPassengers().toList();
        List<Move> moves = new ArrayList<>(tree.size());
        for (Entity entity : tree) {
            Vec3 from = entity.position();
            Vec3 to = entity == craft ? origin : origin.add(Hull.rotate(turn, from.subtract(priorOrigin)));
            Move move = new Move(entity, entity.getVehicle(), from, to);
            if (!validPosition(destination, to) || !canMove(move, craft, source, destination)) return false;
            moves.add(move);
        }

        WorldPhysics destinationPhysics = WorldPhysics.of(destination);
        if (!destinationPhysics.hasSpace() || !destinationPhysics.ready()) return false;
        // Ask both veto hooks while every entity and mount link is still in the source.
        for (Move move : moves) {
            if (!CommonHooks.onTravelToDimension(move.entity, destination.dimension())
                    || NeoForge.EVENT_BUS.post(new EntityJoinLevelEvent(move.entity, destination)).isCanceled()) return false;
        }
        if (!canMoveCraft(craft) || !destinationPhysics.hasSpace() || !tree.equals(craft.getSelfAndPassengers().toList())
                || !priorRotation.equals(craft.orientation(1f))) return false;
        for (Move move : moves) {
            if (!canMove(move, craft, source, destination) || !move.from.equals(move.entity.position())) return false;
        }

        double[] prior = craft.nativeState();
        double priorLimit = craft.flightSpeedLimit();
        List<Move> staged = new ArrayList<>();
        Set<UUID> sourceIds = knownUuids(source);
        for (Move move : moves) {
            if (move.entity instanceof ServerPlayer) continue;
            staged.add(move);
            detach(move.entity, craft);
            // Keep the source slot available until a failure can no longer require a rollback.
            sourceIds.add(move.entity.getUUID());
            changeLevel(move.entity, destination);
            if (move.entity == craft) {
                craft.setTransferPose(state, Math.max(speed, priorLimit));
            } else {
                move.entity.setPos(move.to);
                move.entity.setOldPosAndRot();
            }
            if (!add(move.entity, destination)) {
                restore(staged, craft, source, destination, prior, priorLimit);
                return false;
            }
        }
        // No player has been moved yet, so a failed native bind or a new UUID conflict can still roll back.
        Set<UUID> reservations = new HashSet<>();
        Set<UUID> known = knownUuids(destination);
        if (!destinationPhysics.bind(craft) || !reservePlayers(moves, known, reservations)) {
            known.removeAll(reservations);
            restore(staged, craft, source, destination, prior, priorLimit);
            return false;
        }

        craft.moveQueuedPushes(priorOrigin, origin, turn);
        try {
            for (Move move : moves) {
                if (!(move.entity instanceof ServerPlayer player)) continue;
                TeleportTransition transition = new TeleportTransition(destination, move.to, Vec3.ZERO,
                        player.getYRot(), player.getXRot(), TeleportTransition.DO_NOTHING).transitionAsPassenger();
                ScopedValue.where(PLAYER_MOVE, new PlayerMove(player, transition, reservations)).run(() -> {
                    if (player.teleport(transition) != player || destination.getEntity(player.getId()) != player) {
                        throw new IllegalStateException("Prepared craft passenger could not enter " + destination.dimension().identifier());
                    }
                });
            }
        } finally {
            known.removeAll(reservations);
            for (Move move : staged) sourceIds.remove(move.entity.getUUID());
        }
        destination.resetEmptyTime();
        return true;
    }

    private static boolean reservePlayers(List<Move> moves, Set<UUID> known, Set<UUID> reservations) {
        for (Move move : moves) {
            if (!(move.entity instanceof ServerPlayer)) continue;
            UUID id = move.entity.getUUID();
            if (!known.add(id)) return false;
            reservations.add(id);
        }
        return true;
    }

    private static boolean canMoveCraft(CraftEntity craft) {
        return canRelocate(craft) && craft.staffHolder() == -1;
    }

    private static boolean canRelocate(CraftEntity craft) {
        return !craft.isRemoved() && craft.hull() != null && !craft.hullDirty() && !craft.anchored()
                && !CraftDocking.isLinked(craft) && !craft.isPassenger() && craft.plotId() >= 0
                && Plots.craftAt(craft.plotOrigin()) == craft;
    }

    private static boolean canMove(Move move, CraftEntity craft, ServerLevel source, ServerLevel destination) {
        Entity entity = move.entity;
        if (entity.isRemoved() || entity.level() != source || !entity.isAddedToLevel()
                || source.getEntity(entity.getId()) != entity || entity.getVehicle() != move.vehicle
                || manager(destination).isLoaded(entity.getUUID()) || destination.getEntity(entity.getId()) != null) return false;
        if (entity instanceof ServerPlayer player) {
            return !player.isVehicle() && !player.isFakePlayer() && player.isAlive() && !player.hasDisconnected()
                    && !player.isChangingDimension() && player.getCamera() == player && player.connection != null
                    && player.connection.isAcceptingMessages() && usesVanillaTeleport(player);
        }
        return entity == craft || entity instanceof CraftTransferPassenger && entity.isAlwaysTicking() && !entity.isMultipartEntity();
    }

    private static boolean usesVanillaTeleport(ServerPlayer player) {
        try {
            return player.getClass().getMethod("teleport", TeleportTransition.class).getDeclaringClass() == ServerPlayer.class;
        } catch (NoSuchMethodException inaccessible) {
            return false;
        }
    }

    private static boolean validPosition(ServerLevel level, Vec3 position) {
        return Double.isFinite(position.x) && Double.isFinite(position.y) && Double.isFinite(position.z)
                && Level.isInSpawnableBounds(BlockPos.containing(position)) && level.getWorldBorder().isWithinBounds(position);
    }

    private static void restore(List<Move> staged, CraftEntity craft, ServerLevel source, ServerLevel destination,
            double[] prior, double priorLimit) {
        for (Move move : staged) {
            Entity entity = move.entity;
            if (destination.getEntity(entity.getId()) == entity) detach(entity, craft);
            changeLevel(entity, source);
            if (entity == craft) craft.setTransferPose(prior, priorLimit);
            else {
                entity.setPos(move.from);
                entity.setOldPosAndRot();
            }
            if (!knownUuids(source).remove(entity.getUUID()) || !add(entity, source)) {
                throw new IllegalStateException("Source UUID changed during craft transfer: " + entity.getUUID());
            }
        }
        WorldPhysics.of(source).bind(craft);
    }

    private static void detach(Entity entity, CraftEntity craft) {
        Runnable remove = () -> ((EntityTransferAccess) entity).aerolith$levelCallback()
                .onRemove(Entity.RemovalReason.CHANGED_DIMENSION);
        // Entity#setRemoved ejects riders. Detach from the level index and tracker while preserving the mount links.
        if (entity == craft) ScopedValue.where(KEEP_PLOT, craft).run(remove);
        else remove.run();
    }

    private static void changeLevel(Entity entity, ServerLevel level) {
        ((EntityTransferAccess) entity).aerolith$setLevel(level);
    }

    private static boolean add(Entity entity, ServerLevel level) {
        if (!manager(level).addNewEntityWithoutEvent(entity)) return false;
        entity.onAddedToLevel();
        return true;
    }

    private static PersistentEntitySectionManager<Entity> manager(ServerLevel level) {
        return ((ServerLevelAccess) level).aerolith$entityManager();
    }

    private static Set<UUID> knownUuids(ServerLevel level) {
        return ((EntityManagerTransferAccess) manager(level)).aerolith$knownUuids();
    }

    static boolean keepsPlot(CraftEntity craft) {
        return KEEP_PLOT.isBound() && KEEP_PLOT.get() == craft;
    }

    /** The vanilla teleport is still responsible for networking and the player's normal dimension lifecycle. */
    public static boolean preparedPlayer(Entity entity, TeleportTransition transition) {
        return PLAYER_MOVE.isBound() && PLAYER_MOVE.get().player == entity && PLAYER_MOVE.get().transition == transition;
    }

    public static boolean addPreparedPlayer(ServerPlayer player, ServerLevel level) {
        if (!PLAYER_MOVE.isBound() || PLAYER_MOVE.get().player != player || PLAYER_MOVE.get().transition.newLevel() != level
                || player.level() != level || player.isAddedToLevel()) return false;
        UUID id = player.getUUID();
        // Consume the reservation immediately before registration; callbacks cannot claim it during the player's leave.
        if (!PLAYER_MOVE.get().reservations.remove(id) || !knownUuids(level).remove(id) || !add(player, level)) {
            throw new IllegalStateException("Prepared craft passenger UUID changed: " + id);
        }
        return true;
    }
}
