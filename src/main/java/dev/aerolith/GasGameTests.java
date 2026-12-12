package dev.aerolith;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.ExhaustJet;
import dev.aerolith.api.GasSample;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

final class GasGameTests {
    private GasGameTests() {}

    @SuppressWarnings("removal")
    static void resolvedTrenchPushesOnlyExposedPlayer(GameTestHelper test) {
        var level = test.getLevel();
        var key = new Object();
        // One block floor and a three-block-high tunnel roofed except at the source and far eastern edge.
        var inlet = new BlockPos(3, 3, 5);
        for (int x = 1; x <= 10; x++) for (int z = 2; z <= 8; z++) {
            test.setBlock(new BlockPos(x, 2, z), Blocks.STONE);
            for (int y = 3; y <= 6; y++) {
                boolean chamber = (z >= 4 && z <= 6 && x >= 2 && y <= 5);
                boolean inletColumn = x == 3 && z == 5;
                test.setBlock(new BlockPos(x, y, z), chamber || inletColumn || z >= 8 ? Blocks.AIR : Blocks.STONE);
            }
        }
        var open = test.makeMockServerPlayerInLevel();
        var behind = test.makeMockServerPlayerInLevel();
        var openPosition = Vec3.atBottomCenterOf(test.absolutePos(new BlockPos(6, 3, 5)));
        var shieldedPosition = Vec3.atBottomCenterOf(test.absolutePos(new BlockPos(6, 3, 8)));
        for (var player : new net.minecraft.server.level.ServerPlayer[]{open, behind}) {
            player.setGameMode(GameType.SURVIVAL);
            player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
            player.setNoGravity(true);
        }
        var jet = new ExhaustJet(Vec3.atCenterOf(test.absolutePos(inlet.above(3))), new Vec3(0, -1, 0),
                .7, .15, 32, 90, 60, 900, 1_000);
        var floor = test.absolutePos(inlet.below());
        var chest = inlet.offset(4, 0, 3);
        test.setBlock(chest, Blocks.CHEST);
        var touched = new boolean[1];
        var strongest = new double[2];
        test.onEachTick(() -> {
            if (test.getTick() > 85) return;
            strongest[0] = Math.max(strongest[0], open.getDeltaMovement().x);
            strongest[1] = Math.max(strongest[1], Math.abs(behind.getDeltaMovement().x));
            open.setPos(openPosition);
            behind.setPos(shieldedPosition);
            open.setDeltaMovement(Vec3.ZERO);
            behind.setDeltaMovement(Vec3.ZERO);
            var sample = AerolithApi.simulateGas(level, null, key, jet);
            if (sample.status() == GasSample.Status.COMPLETE) {
                touched[0] |= sample.walls().stream().anyMatch(w -> w.craft() == null && w.block().equals(floor) && w.heatWatts() > 0);
            }
        });
        test.runAtTickTime(86, () -> {
            AerolithApi.forgetGas(level, key);
            level.getServer().getPlayerList().remove(open);
            level.getServer().getPlayerList().remove(behind);
            test.assertTrue(strongest[0] > 0.002, "No downstream player impulse: " + strongest[0]);
            test.assertTrue(strongest[1] < strongest[0] * 0.12, "Unexpected flow through wall: " + strongest[1]);
            test.assertTrue(touched[0], "No local hot floor load");
            test.assertTrue(level.getBlockState(floor).is(Blocks.STONE), "Gas destroyed the floor without authorization");
            test.assertBlockPresent(Blocks.CHEST, chest);
            test.assertTrue(open.getHealth() == 20 && behind.getHealth() == 20, "Ordinary gas unexpectedly dealt damage");
            test.succeed();
        });
    }
    static void solidTerrainAtMouthStaysSolid(GameTestHelper test) {
        var level = test.getLevel();
        var key = new Object();
        var plug = new BlockPos(5, 3, 5);
        var place = test.absolutePos(plug);
        for (int dx = -2; dx <= 2; dx++) for (int dz = -2; dz <= 2; dz++) {
            test.setBlock(plug.offset(dx, 0, dz), Blocks.STONE);
        }
        // Both the outlet and its forward probe are in exactly the same solid cell.
        var jet = new ExhaustJet(Vec3.atLowerCornerOf(place).add(0.15, 0.5, 0.5), new Vec3(1, 0, 0),
                0, 0, 10, 4, 60, 950, 1_000);
        var measured = new boolean[1];
        test.onEachTick(() -> {
            var sample = AerolithApi.simulateGas(level, null, key, jet);
            if (sample.status() == GasSample.Status.COMPLETE && sample.outletGaugePascals() > 5_000) {
                measured[0] = sample.walls().isEmpty();
            }
        });
        test.runAtTickTime(54, () -> {
            AerolithApi.forgetGas(level, key);
            test.assertTrue(measured[0], "A blocked outlet leaked into the grid");
            test.assertBlockPresent(Blocks.STONE, plug);
            test.succeed();
        });
    }

}
