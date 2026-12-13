package dev.aerolith;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.CraftHandle;
import dev.aerolith.api.CraftTransferPassenger;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.entity.EntityJoinLevelEvent;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import org.joml.Quaternionf;

final class CraftTransferGameTests {
    private static final class TestSeat extends ArmorStand implements CraftTransferPassenger {
        TestSeat(Level level) {
            super(EntityTypes.ARMOR_STAND, level);
        }

        @Override public boolean isAlwaysTicking() { return true; }
    }

    @SuppressWarnings("removal")
    static void relocatesWithRedstoneAndRider(GameTestHelper test) {
        var level = test.getLevel();
        Vec3 start = test.absoluteVec(new Vec3(3.5, 6.5, 3.5));
        Vec3 exit = start.add(5, 0, 0);
        var handle = AerolithApi.createFromBlocks(level, Map.of(
                BlockPos.ZERO, Blocks.REDSTONE_LAMP.defaultBlockState().setValue(BlockStateProperties.LIT, true)),
                start, null).orElseThrow();
        var craft = handle.entity();
        var plot = craft.plotOrigin();
        craft.plotLevel().scheduleTick(plot, Blocks.REDSTONE_LAMP, 4);
        var seat = new TestSeat(level);
        seat.setPos(start);
        var player = test.makeMockServerPlayerInLevel();
        test.assertTrue(level.addFreshEntity(seat) && seat.startRiding(craft, true, false)
                && player.startRiding(seat, true, false), "Could not seat the player");
        WorldPhysics.of(level).finishPoseBeforeHullEdit();
        handle.setLinearVelocity(new Vec3(4, 0, 0));
        var turn = new Quaternionf().rotateY((float) (-Math.PI / 2));
        test.setBlock(8, 6, 3, Blocks.STONE);
        test.assertTrue(!AerolithApi.relocateCraft(handle, exit, turn) && craft.position().equals(start),
                "Moved into an obstructed exit");
        test.setBlock(8, 6, 3, Blocks.AIR);
        test.assertTrue(AerolithApi.relocateCraft(handle, exit, turn) && handle.isSimulated()
                && handle.orientation().equals(turn, 1e-5f) && handle.linearVelocity().distanceTo(new Vec3(0, 0, 4)) < 1e-5,
                "Relocation lost the native velocity or orientation");
        test.assertTrue(player.getRootVehicle() == craft && player.position().distanceTo(exit) < 4
                && Plots.craftAt(plot) == craft, "Relocation lost the seat or plot");
        test.startSequence().thenIdle(6).thenExecute(() -> {
            test.assertTrue(craft.getZ() > exit.z && Math.abs(craft.getX() - exit.x) < 0.1
                    && !handle.getBlockState(BlockPos.ZERO).getValue(BlockStateProperties.LIT),
                    "The native body snapped back or the scheduled redstone tick was lost");
            player.stopRiding();
            level.getServer().getPlayerList().remove(player);
            seat.discard();
            craft.discard();
        }).thenSucceed();
    }

    @SuppressWarnings("removal")
    static void transfersWithCargoAndSeatedPlayer(GameTestHelper test) {
        var source = test.getLevel();
        var destination = source.getServer().getLevel(Level.NETHER);
        test.assertTrue(destination != null, "Game test requires a second dimension");
        Vec3 origin = test.absoluteVec(new Vec3(5, 6, 5));
        BlockPos chestOffset = new BlockPos(1, 0, 0);
        UUID owner = UUID.randomUUID();
        var handle = AerolithApi.createFromBlocks(source,
                Map.of(BlockPos.ZERO, Blocks.IRON_BLOCK.defaultBlockState(), chestOffset, Blocks.CHEST.defaultBlockState()),
                origin, owner).orElseThrow();
        var craft = handle.entity();
        UUID craftId = craft.getUUID();
        BlockPos plot = craft.plotOrigin();
        var cargo = (ChestBlockEntity) craft.plotLevel().getBlockEntity(craft.plotPos(chestOffset));
        cargo.setItem(3, new ItemStack(Items.DIAMOND, 7));
        handle.setPassengerChunkLoading(false);
        handle.setThrottle(0.35);

        var seat = new TestSeat(source);
        seat.setPos(origin.add(0, 1, 0));
        var player = test.makeMockServerPlayerInLevel();
        Vec3 target = new Vec3(25.5, 6000, 25.5);
        Vec3 linear = new Vec3(30, 2, -10);
        Vec3 angular = new Vec3(0, 0.4, 0.2);
        Quaternionf rotation = new Quaternionf().rotateZ(0.7f);
        try {
            test.assertTrue(source.addFreshEntity(seat) && seat.startRiding(craft, true, false)
                    && player.startRiding(seat, true, false), "Could not mount the seated passenger");
            seat.positionRider(player);
            Consumer<EntityJoinLevelEvent> veto = event -> {
                if (event.getEntity() == player && event.getLevel() == destination) event.setCanceled(true);
            };
            NeoForge.EVENT_BUS.addListener(veto);
            try {
                test.assertTrue(AerolithApi.transferCraft(handle, destination, target, linear, rotation, angular).isEmpty(),
                        "A vetoed passenger join was allowed");
                test.assertTrue(source.getEntity(craftId) == craft && player.level() == source && seat.level() == source
                        && player.getVehicle() == seat && seat.getVehicle() == craft, "Rejected transfer changed the source riding tree");
                test.assertTrue(Plots.craftAt(plot) == craft && WorldPhysics.of(source).isSimulated(craft)
                        && cargo.getItem(3).getCount() == 7, "Rejected transfer changed the plot, physics, or cargo");
            } finally {
                NeoForge.EVENT_BUS.unregister(veto);
            }

            var conflict = new TestSeat(destination);
            conflict.setUUID(seat.getUUID());
            conflict.setPos(target);
            Consumer<EntityLeaveLevelEvent> blockSeat = event -> {
                if (event.getEntity() == seat && event.getLevel() == source) destination.addFreshEntity(conflict);
            };
            NeoForge.EVENT_BUS.addListener(blockSeat);
            try {
                test.assertTrue(AerolithApi.transferCraft(handle, destination, target, linear, rotation, angular).isEmpty(),
                        "A destination UUID conflict during staging was allowed");
                test.assertTrue(source.getEntity(craftId) == craft && destination.getEntity(craftId) == null
                        && source.getEntity(seat.getId()) == seat && player.getVehicle() == seat && seat.getVehicle() == craft
                        && Plots.craftAt(plot) == craft && handle.isSimulated() && craft.position().equals(origin),
                        "A failed destination add did not restore the source");
            } finally {
                NeoForge.EVENT_BUS.unregister(blockSeat);
                conflict.discard();
            }

            var riderConflict = new TestSeat(destination);
            riderConflict.setUUID(player.getUUID());
            riderConflict.setPos(target);
            AtomicBoolean rejectedRiderConflict = new AtomicBoolean();
            Consumer<EntityLeaveLevelEvent> blockRider = event -> {
                if (event.getEntity() == player && event.getLevel() == source) {
                    rejectedRiderConflict.set(!destination.addFreshEntity(riderConflict));
                }
            };
            NeoForge.EVENT_BUS.addListener(blockRider);
            CraftHandle arrived;
            try {
                arrived = AerolithApi.transferCraft(handle, destination, target, linear, rotation, angular).orElseThrow();
            } finally {
                NeoForge.EVENT_BUS.unregister(blockRider);
                riderConflict.discard();
            }
            test.assertTrue(rejectedRiderConflict.get(), "The destination did not reserve the rider UUID during teleport");
            test.assertTrue(source.getEntity(craftId) == null && destination.getEntity(craftId) == craft
                    && arrived.entity() == craft && Plots.craftAt(plot) == craft && owner.equals(arrived.owner()),
                    "The craft or its plot ownership was not moved");
            test.assertTrue(arrived.centerOfMass().distanceTo(target) < 1e-6 && arrived.linearVelocity().equals(linear)
                    && arrived.orientation().equals(rotation, 1e-6f) && arrived.angularVelocity().equals(angular),
                    "The arrival pose or velocity was incorrect");
            test.assertTrue(!arrived.passengerChunkLoading() && arrived.isSimulated() && craft.throttle() == 0.35,
                    "Flight settings or destination physics were lost");
            test.assertTrue(destination.getEntity(seat.getId()) == seat && destination.getEntity(player.getId()) == player
                    && player.getVehicle() == seat && seat.getVehicle() == craft && player.position().distanceTo(target) < 5,
                    "The seated passenger did not arrive mounted");
            test.assertTrue(craft.plotLevel().getBlockEntity(craft.plotPos(chestOffset)) == cargo
                    && cargo.getItem(3).is(Items.DIAMOND) && cargo.getItem(3).getCount() == 7, "The chest lost cargo");
        } finally {
            player.stopRiding();
            source.getServer().getPlayerList().remove(player);
            seat.discard();
            craft.discard();
        }
        test.succeed();
    }
}
