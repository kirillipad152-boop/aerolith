package dev.aerolith;

import java.util.List;
import java.util.UUID;

import dev.aerolith.api.FlightEnvironment;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.protocol.game.ServerboundAcceptTeleportationPacket;
import net.minecraft.network.protocol.game.ServerboundClientTickEndPacket;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerInputPacket;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Input;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

public final class FastRaftCollisionGameTests {
    @SuppressWarnings("removal")
    public static void fastVacuumDeckWalksAndRestoresItsPassenger(GameTestHelper test) {
        var level = test.getLevel();
        var players = level.getServer().getPlayerList();
        var physics = WorldPhysics.of(level);
        var environment = physics.environment();
        Vec3 origin = new Vec3(160_000.5, 200, 160_000.5);
        CraftEntity craft = craft(test, origin, planks(BlockPos.ZERO), planks(new BlockPos(0, 0, 1)));
        ServerPlayer player = test.makeMockServerPlayerInLevel();
        ServerPlayer returning = null;
        try {
            physics.environment(FlightEnvironment.VACUUM);
            craft.setPassengerChunkLoading(false);
            test.assertTrue(player.startRiding(craft, true, false), "Player did not mount");
            ackTeleport(player, 2);
            player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
            pose(craft, origin.add(400, 0, 0), new Quaternionf());
            player.connection.handlePlayerInput(new ServerboundPlayerInputPacket(new Input(false, false, false, false, false, true, false)));
            test.assertTrue(CraftDeck.attached(player) == craft && !player.isPassenger(),
                    "Shift could not dismount onto the deck in an unloaded chunk");
            player.connection.handlePlayerInput(new ServerboundPlayerInputPacket(Input.EMPTY));
            Vec3 feet = player.position().subtract(craft.position());
            pose(craft, origin.add(800, 0, 0), new Quaternionf());
            test.assertTrue(player.position().subtract(craft.position()).distanceToSqr(feet) < 1.0e-8, "Unloaded deck left the player behind");
            new CraftDeckMove(craft.getId(), false, feet.add(0, 0, .2), 0, 0, true, false).apply(player);
            test.assertTrue(Math.abs(player.getZ() - craft.getZ() - feet.z - .2) < 1.0e-4, "Local walking packet was not accepted");
            test.assertFalse(WorldPhysics.chunkLoaded(level, player.blockPosition()), "Walking on the deck loaded a route chunk");
            var stack = new ItemStack(Blocks.STONE);
            player.setItemInHand(InteractionHand.MAIN_HAND, stack);
            var target = new CraftEditing.Target(new Hull.Pick(planks(BlockPos.ZERO), Direction.UP, 1, null),
                    new Vec3(0, .5, 0), new Vec3(0, -1, 0));
            CraftEditing.use(player, craft, InteractionHand.MAIN_HAND, target);
            test.assertTrue(!craft.cells().containsKey(new BlockPos(0, 1, 0)) && stack.getCount() == 1,
                    "Placing into the walking player's hitbox in an unloaded chunk was accepted");

            test.assertTrue(player.startRiding(craft, true, false), "Player did not remount");
            var output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, player.registryAccess());
            player.saveWithoutId(output);
            players.remove(player);
            test.assertTrue(level.getEntity(craft.getUUID()) == craft, "Logging out removed the independently saved craft");
            pose(craft, origin.add(1200, 0, 0), new Quaternionf());
            returning = test.makeMockServerPlayerInLevel();
            returning.loadAndSpawnParentVehicle(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), output.buildResult()));
            test.assertTrue(returning.getVehicle() == craft && Math.abs(returning.getX() - craft.getX()) < 2,
                    "Returning player did not mount the same craft at its new pose");
            returning.getAttribute(net.minecraft.world.entity.ai.attributes.Attributes.GRAVITY).setBaseValue(0);
            returning.stopRiding();
            returning.setPos(craft.position().add(1.1, 0.5, 0));
            double[] state = craft.nativeState();
            state[0] += 400;
            state[7] = 8000;
            double departureX = returning.getX();
            craft.applyNative(state, 0);
            test.assertTrue(CraftDeck.isCoasting(returning) && Math.abs(returning.getX() - departureX - 400) < 1e-4,
                    "The player lost ship velocity on leaving the deck");
            test.assertFalse(WorldPhysics.chunkLoaded(level, returning.blockPosition()), "EVA loaded a route chunk");
            physics.environment(FlightEnvironment.NORMAL);
            pose(craft, origin.add(2000, 0, -6), new Quaternionf());
            test.assertFalse(craft.fastVacuumDeck(), "Fast flight outside vacuum enabled the deck frame");
            test.assertTrue(CraftDeck.coast(returning).step.equals(new Vec3(400, 0, 0)),
                    "A maneuver changed the already-departed player's velocity");
        } finally {
            if (returning != null) players.remove(returning);
            if (!player.isRemoved()) players.remove(player);
            craft.discard();
            physics.environment(environment);
        }
        test.succeed();
    }

    @SuppressWarnings("removal")
    public static void fastRaftPushesPlayersWithoutTunneling(GameTestHelper test) {
        Vec3 origin = origin(test);
        for (GameType mode : new GameType[]{GameType.SURVIVAL, GameType.CREATIVE}) {
            CraftEntity craft = craft(test, origin, planks(BlockPos.ZERO));
            ServerPlayer player = test.makeMockServerPlayerInLevel();
            try {
                player.setGameMode(mode);
                ackTeleport(player, 1);
                player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());

                Vec3 standing = origin.add(2.0, -0.5, 0.0);
                player.setPos(standing);
                player.connection.resetPosition();

                // Move 3.5 m/tick (70 m/s): swept thickness < single-tick step, and lag sends pre-impact pos.
                pose(craft, origin.add(3.5, 0.0, 0.0), new Quaternionf());
                test.assertTrue(player.getX() >= origin.x + 3.5 + 0.5 + 0.3 - 1.0e-4,
                        mode + " player must be pushed in front of fast raft, got x=" + player.getX());

                // Simulate a stale client packet from before the server pushed the player.
                player.connection.resetPosition();
                packet(player, standing, false);
                test.assertTrue(player.getX() >= origin.x + 3.5 + 0.5 + 0.3 - 1.0e-4,
                        mode + " stale client packet must not teleport player through fast raft, got x=" + player.getX());
            } finally {
                player.discard();
                craft.discard();
            }
        }
        test.succeed();
    }

    @SuppressWarnings("removal")
    public static void fastSpinningRaftBeyondOldStepCapPushesPlayer(GameTestHelper test) {
        Vec3 origin = origin(test);
        CraftEntity craft = craft(test, origin,
                planks(new BlockPos(-1, 0, 0)),
                planks(BlockPos.ZERO),
                planks(new BlockPos(1, 0, 0)),
                planks(new BlockPos(2, 0, 0)));
        ServerPlayer player = test.makeMockServerPlayerInLevel();
        try {
            ackTeleport(player, 1);
            player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
            Vec3 standing = origin.add(3.5, -0.5, 0.0);
            player.setPos(standing);
            player.connection.resetPosition();

            // Travel > 4.0 m/tick (which used to exceed MAX_POSE_STEPS = 16 and abort carry/push).
            pose(craft, origin.add(5.0, 0.0, 0.0), new Quaternionf().rotationY(0.35f));
            test.assertTrue(player.getX() > origin.x + 5.0,
                    "Fast multi-block craft (>4 m/tick) must push player ahead instead of passing through, got x=" + player.getX());
        } finally {
            player.discard();
            craft.discard();
        }
        test.succeed();
    }

    @SuppressWarnings("removal")
    public static void tiltedFastRaftPushesGroundedPlayerForward(GameTestHelper test) {
        BlockPos floorRel = new BlockPos(6, 5, 5);
        for (int dx = -2; dx <= 4; dx++) {
            test.setBlock(floorRel.offset(dx, 0, 0), Blocks.STONE);
        }
        Vec3 origin = Vec3.atCenterOf(test.absolutePos(new BlockPos(5, 6, 5)));
        CraftEntity craft = craft(test, origin, planks(BlockPos.ZERO));
        // Nose pitched slightly forward-down (-20 deg about Z -> front face normal has y < 0).
        Quaternionf pitched = new Quaternionf().rotationZ(-0.35f);
        pose(craft, origin, pitched);

        ServerPlayer player = test.makeMockServerPlayerInLevel();
        try {
            ackTeleport(player, 1);
            player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
            double floorTop = test.absolutePos(floorRel).getY() + 1.0;
            Vec3 standing = new Vec3(origin.x + 1.5, floorTop, origin.z);
            player.setPos(standing);
            player.setOnGround(true);
            player.connection.resetPosition();

            pose(craft, origin.add(2.0, 0.0, 0.0), pitched);
            test.assertTrue(player.getX() >= origin.x + 2.5,
                    "Tilted fast raft must push grounded player horizontally rather than passing through, got x=" + player.getX());
        } finally {
            player.discard();
            craft.discard();
        }
        test.succeed();
    }

    private static Vec3 origin(GameTestHelper test) {
        return Vec3.atCenterOf(test.absolutePos(new BlockPos(5, 6, 5)));
    }

    private static CraftBlock planks(BlockPos offset) {
        return new CraftBlock(offset, Blocks.OAK_PLANKS.defaultBlockState());
    }

    private static CraftEntity craft(GameTestHelper test, Vec3 origin, CraftBlock... blocks) {
        CraftEntity craft = StructureTransfer.create(test.getLevel(), List.of(blocks), origin, UUID.randomUUID());
        test.assertTrue(craft != null, "Could not spawn test hull");
        return craft;
    }

    private static void pose(CraftEntity craft, Vec3 position, Quaternionf rotation) {
        double[] state = craft.nativeState();
        state[0] = position.x;
        state[1] = position.y;
        state[2] = position.z;
        state[3] = rotation.x;
        state[4] = rotation.y;
        state[5] = rotation.z;
        state[6] = rotation.w;
        craft.applyNative(state, 0);
    }

    private static void ackTeleport(ServerPlayer player, int id) {
        player.connection.handleAcceptTeleportPacket(new ServerboundAcceptTeleportationPacket(id,
                player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot()));
    }

    private static void packet(ServerPlayer player, Vec3 pos, boolean onGround) {
        player.connection.handleMovePlayer(new ServerboundMovePlayerPacket.Pos(pos, onGround, false));
        player.connection.handleClientTickEnd(ServerboundClientTickEndPacket.INSTANCE);
    }
}
