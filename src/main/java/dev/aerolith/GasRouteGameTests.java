package dev.aerolith;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.ExhaustJet;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.DoubleBlockHalf;
import net.minecraft.world.phys.Vec3;

/** Real server, actual blocks and actual grid/player coupling, not just a check of the enclosing box. */
final class GasRouteGameTests {
    @SuppressWarnings("removal")
    static void opensWithDoor(GameTestHelper test) {
        var level = test.getLevel();
        var origin = test.absolutePos(new BlockPos(3, 2, 3));
        // World coordinates chosen relative to origin. A covered two-high L runs 12 east, then south;
        // its end vents to the outdoors, outside the width of the original straight-arm mask.
        for (int x=-2; x<=14; x++) for (int z=-2; z<=15; z++) for (int y=0; y<=3; y++) {
            boolean air = y > 0 && (x == 0 && z == 0 || y <= 2 && (z == 0 && x >= 0 && x <= 12 || x == 12 && z >= 0));
            level.setBlock(origin.offset(x,y,z), (air ? Blocks.AIR : Blocks.STONE).defaultBlockState(), 2);
        }
        var door = origin.offset(12,1,3);
        var panel = Blocks.IRON_DOOR.defaultBlockState();
        var upper = panel.setValue(BlockStateProperties.DOUBLE_BLOCK_HALF, DoubleBlockHalf.UPPER);
        level.setBlock(door, panel, 2);
        level.setBlock(door.above(), upper, 2);
        var player = test.makeMockServerPlayerInLevel();
        player.setGameMode(GameType.SURVIVAL);
        player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
        player.setNoGravity(true);
        var target = Vec3.atBottomCenterOf(origin.offset(12,1,10));
        var key = new Object();
        var jet = new ExhaustJet(Vec3.atCenterOf(origin.above(6)), new Vec3(0,-1,0), .7,.15,32,90,60,900,1_000);
        var peaks = new double[2];
        test.onEachTick(() -> {
            long tick = test.getTick();
            if (tick > 245) return;
            int phase = tick <= 75 ? 0 : 1;
            if (tick > 5) peaks[phase] = Math.max(peaks[phase], Math.abs(player.getDeltaMovement().z));
            player.setPos(target);
            player.setDeltaMovement(Vec3.ZERO);
            if (tick == 75) {
                level.setBlock(door, panel.setValue(BlockStateProperties.OPEN, true), 2);
                level.setBlock(door.above(), upper.setValue(BlockStateProperties.OPEN, true), 2);
            }
            AerolithApi.simulateGas(level,null,key,jet);
        });
        test.runAtTickTime(246, () -> {
            AerolithApi.forgetGas(level,key);
            level.getServer().getPlayerList().remove(player);
            Aerolith.LOG.info("Gas route 12+10: closed door peak z impulse {}, open {}", peaks[0], peaks[1]);
            test.assertTrue(peaks[0] < .0001, "The closed door leaked a player impulse: " + peaks[0]);
            test.assertTrue(peaks[1] > .0001, "No player impulse in the far leg after the door opened: " + peaks[1]);
            test.assertTrue(level.getBlockState(origin.offset(12,0,10)).is(Blocks.STONE), "Trench floor was damaged");
            test.succeed();
        });
    }
    private GasRouteGameTests() {}
}
