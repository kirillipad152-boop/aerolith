package dev.aerolith;

import java.util.UUID;
import java.util.function.Consumer;

import com.mojang.authlib.GameProfile;
import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.CraftHandle;
import dev.aerolith.api.DephysicalizeResult.Status;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.common.util.FakePlayer;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import net.neoforged.neoforge.event.level.BlockEvent;
import org.joml.Quaternionf;

final class DephysicalizeGameTests {
    private record Parked(ServerLevel level, ServerPlayer player, CraftHandle craft, BlockPos destination) {
        BlockPos rotatedChest() { return destination.north(); }
        BlockPos plotChest() { return craft.entity().plotPos(BlockPos.ZERO.east()); }
    }

    private DephysicalizeGameTests() {}

    static void rotatedBlocksKeepTheirInventory(GameTestHelper test) {
        var scene = makeCraft(test);
        try {
            var result = AerolithApi.tryDephysicalize(scene.level, scene.craft, scene.player);
            test.assertTrue(result.succeeded(), "restore refused: " + result);
            test.assertTrue(!scene.craft.isValid(), "old physics body survived successful restoration");
            test.assertTrue(scene.level.getBlockState(scene.destination).is(Blocks.STONE), "stone not restored at anchor");
            var chestState = scene.level.getBlockState(scene.rotatedChest());
            test.assertTrue(chestState.is(Blocks.CHEST) && chestState.getValue(ChestBlock.FACING) == Direction.WEST,
                    "restored chest did not rotate with the hull: " + chestState);
            assertInventory(test, scene.level, scene.rotatedChest());
            test.assertTrue(scene.craft.entity().plotLevel() == null
                            || scene.craft.entity().plotLevel().getBlockState(scene.plotChest()).isAir(),
                    "old plot still contains the original chest");
        } finally {
            if (scene.craft.isValid()) scene.craft.entity().discard();
        }
        test.succeed();
    }

    static void unsafeRestorationLeavesCraftAndWorldIntact(GameTestHelper test) {
        var scene = makeCraft(test);
        try {
            setPose(scene.craft.entity(), Vec3.atCenterOf(scene.destination).add(0.35, 0, 0),
                    new Quaternionf().rotateY((float) (Math.PI / 2)));
            assertStatus(test, scene, Status.MISALIGNED);
            setPose(scene.craft.entity(), Vec3.atCenterOf(scene.destination),
                    new Quaternionf().rotateX((float) Math.toRadians(15)));
            assertStatus(test, scene, Status.MISALIGNED);
            correctPose(scene);
            scene.craft.setAnchored(false);
            assertStatus(test, scene, Status.NOT_PARKED);
            scene.craft.setAnchored(true);

            test.assertTrue(scene.craft.setAdditionalMass(BlockPos.ZERO, 12.0), "test mass was not applied");
            assertStatus(test, scene, Status.EXTRA_MASS);
            test.assertTrue(scene.craft.setAdditionalMass(BlockPos.ZERO, 0.0), "test mass was not cleared");

            scene.level.setBlockAndUpdate(scene.rotatedChest(), Blocks.GOLD_BLOCK.defaultBlockState());
            var failure = AerolithApi.tryDephysicalize(scene.level, scene.craft, scene.player);
            test.assertTrue(failure.status() == Status.OBSTRUCTED && scene.rotatedChest().equals(failure.position()),
                    "obstruction should be identified: " + failure);
            test.assertTrue(scene.level.getBlockState(scene.rotatedChest()).is(Blocks.GOLD_BLOCK)
                            && scene.level.getBlockState(scene.destination).isAir(),
                    "obstruction was overwritten or a partial craft was restored");
            test.assertTrue(scene.craft.isValid(), "failed restore consumed the craft");
            assertInventory(test, scene.craft.entity().plotLevel(), scene.plotChest());
        } finally {
            scene.craft.entity().discard();
        }
        test.succeed();
    }

    static void protectionVetoRollsBackStagedBlocksAndInventory(GameTestHelper test) {
        var scene = makeCraft(test);
        int[] called = {0};
        Consumer<BlockEvent.EntityPlaceEvent> protect = event -> {
            if (event.getLevel() == scene.level && event.getPos().equals(scene.rotatedChest())) {
                called[0]++;
                event.setCanceled(true);
            }
        };
        NeoForge.EVENT_BUS.addListener(protect);
        try {
            assertStatus(test, scene, Status.VETOED);
            test.assertTrue(called[0] == 1, "destination did not receive the NeoForge placement event");
            test.assertTrue(scene.level.getBlockState(scene.destination).isAir()
                            && scene.level.getBlockState(scene.rotatedChest()).isAir()
                            && scene.level.getBlockEntity(scene.rotatedChest()) == null,
                    "placement veto did not roll back blocks or block entity");
            assertInventory(test, scene.craft.entity().plotLevel(), scene.plotChest());
            test.assertTrue(scene.craft.isValid(), "veto consumed the craft");
        } finally {
            NeoForge.EVENT_BUS.unregister(protect);
            scene.craft.entity().discard();
        }
        test.succeed();
    }

    static void operatorCommandRestoresParkedCraft(GameTestHelper test) {
        var level = test.getLevel();
        var scene = makeCraft(test, FakePlayerFactory.getMinecraft(level));
        try {
            var source = level.getServer().createCommandSourceStack().withLevel(level)
                    .withPosition(Vec3.atCenterOf(scene.destination)).withSuppressedOutput();
            level.getServer().getCommands().performPrefixedCommand(source, "aerolith dephysicalize " + scene.craft.uuid());
            test.assertTrue(!scene.craft.isValid(), "operator command did not restore the craft");
            test.assertTrue(level.getBlockState(scene.rotatedChest()).is(Blocks.CHEST), "command did not restore the chest");
            assertInventory(test, level, scene.rotatedChest());
        } finally {
            if (scene.craft.isValid()) scene.craft.entity().discard();
        }
        test.succeed();
    }

    private static Parked makeCraft(GameTestHelper test) {
        return makeCraft(test, new FakePlayer(test.getLevel(), new GameProfile(UUID.randomUUID(), "ParkCraftTest")));
    }

    private static Parked makeCraft(GameTestHelper test, ServerPlayer player) {
        var level = test.getLevel();
        var stone = test.absolutePos(new BlockPos(3, 3, 3));
        level.setBlockAndUpdate(stone, Blocks.STONE.defaultBlockState());
        level.setBlockAndUpdate(stone.east(), Blocks.CHEST.defaultBlockState().setValue(ChestBlock.FACING, Direction.NORTH));
        ((ChestBlockEntity) level.getBlockEntity(stone.east())).setItem(7, new ItemStack(Items.DIAMOND, 18));
        CraftHandle craft = AerolithApi.assemble(level, stone, stone.east(), player).orElseThrow();
        var scene = new Parked(level, player, craft, test.absolutePos(new BlockPos(7, 3, 7)));
        correctPose(scene);
        craft.setAnchored(true);
        return scene;
    }

    private static void correctPose(Parked scene) {
        setPose(scene.craft.entity(), Vec3.atCenterOf(scene.destination), new Quaternionf().rotateY((float) (Math.PI / 2)));
    }

    private static void setPose(CraftEntity craft, Vec3 origin, Quaternionf q) {
        craft.setTransferPose(new double[] {origin.x, origin.y, origin.z, q.x, q.y, q.z, q.w, 0, 0, 0, 0, 0, 0},
                craft.flightSpeedLimit());
    }

    private static void assertStatus(GameTestHelper test, Parked scene, Status status) {
        var result = AerolithApi.tryDephysicalize(scene.level, scene.craft, scene.player);
        test.assertTrue(result.status() == status, "expected " + status + ", got " + result);
    }

    private static void assertInventory(GameTestHelper test, ServerLevel level, BlockPos pos) {
        test.assertTrue(level.getBlockEntity(pos) instanceof ChestBlockEntity, "chest block entity is missing");
        var chest = (ChestBlockEntity) level.getBlockEntity(pos);
        ItemStack diamonds = chest.getItem(7);
        test.assertTrue(diamonds.is(Items.DIAMOND) && diamonds.getCount() == 18, "chest inventory contents changed");
    }
}
