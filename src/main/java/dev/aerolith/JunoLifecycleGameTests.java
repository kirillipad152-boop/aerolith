package dev.aerolith;

import java.util.Map;
import java.util.Set;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.DephysicalizeResult;
import dev.aerolith.api.Docking;
import dev.aerolith.api.FlightEnvironment;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.util.FakePlayerFactory;

/** One Minecraft lifecycle across the four add-on API operations (no dependency on Juno itself). */
final class JunoLifecycleGameTests {
    private JunoLifecycleGameTests() {}

    static void stagedDockedMeasuredAndRestored(GameTestHelper test) {
        var level = test.getLevel();
        var actor = FakePlayerFactory.getMinecraft(level);
        var originalEnvironment = AerolithApi.getFlightEnvironment(level);
        AerolithApi.setFlightEnvironment(level, FlightEnvironment.VACUUM);
        var anchor = test.absolutePos(new BlockPos(4, 5, 5));
        var cargo = new BlockPos(2, 0, 0);
        var parent = AerolithApi.createFromBlocks(level, Map.of(
                BlockPos.ZERO, Blocks.IRON_BLOCK.defaultBlockState(),
                BlockPos.ZERO.east(), Blocks.IRON_BLOCK.defaultBlockState(),
                cargo, Blocks.CHEST.defaultBlockState()), Vec3.atCenterOf(anchor), actor.getUUID()).orElseThrow();
        var plot = parent.entity().plotLevel();
        ((ChestBlockEntity) plot.getBlockEntity(parent.entity().plotPos(cargo)))
                .setItem(2, new ItemStack(Items.REDSTONE, 6));
        var stage = AerolithApi.stage(parent, Set.of(BlockPos.ZERO.east(), cargo), actor).orElseThrow();

        Vec3 contact = new Vec3(0.5, 0, 0);
        Vec3 up = new Vec3(0, 1, 0);
        var firstPort = new Docking.Port(contact, new Vec3(1, 0, 0), up);
        var secondPort = new Docking.Port(contact, new Vec3(-1, 0, 0), up);
        var preview = AerolithApi.sampleDocking(level, parent, firstPort, stage, secondPort).orElseThrow();
        test.assertTrue(preview.gapMeters() < 1e-8 && preview.frameErrorRadians() < 1e-8, "Staging did not preserve port poses");
        var dock = AerolithApi.tryDockCrafts(level, parent, firstPort, stage, secondPort, Docking.Limits.DEFAULT);
        var link = dock.link().orElseThrow(() -> new IllegalStateException("Stage capture refused: " + dock.status()));
        test.assertTrue(link.isEngaged(), "Stage is not docked");
        test.assertTrue(AerolithApi.stage(stage, Set.of(cargo), actor).isEmpty(), "Engine allowed staging while docked");
        test.assertTrue(AerolithApi.tryDephysicalize(level, stage, actor).status() == DephysicalizeResult.Status.NOT_PARKED,
                "Live craft could be restored into blocks");
        test.assertTrue(parent.applyImpulse(new Vec3(parent.mass() * 0.16, 0, 0)), "Could not load combined hull");

        test.startSequence().thenIdle(5).thenExecute(() -> {
            var stageSample = stage.flightTelemetry();
            test.assertTrue(stageSample != null && stageSample.speedMetersPerSecond() > 0.025
                    && stageSample.ageTicks(level.getGameTime()) <= 3,
                    "Docked stage did not report inherited motion");
            test.assertTrue(AerolithApi.isDocked(parent) && link.release(), "Undock failed");
            // Fly clear of the parent before parking; strict restoration is supposed to refuse overlapping hulls.
            test.assertTrue(stage.setLinearVelocity(new Vec3(4, 0, 0)), "Could not move clear after undocking");
        }).thenWaitUntil(() -> {
            test.assertTrue(stage.position().x >= anchor.getX() + 2.4, "Stage has not flown two blocks clear yet");
        }).thenExecute(() -> {
            try {
                stage.setAnchored(true);
                var result = AerolithApi.tryDephysicalize(level, stage, actor);
                test.assertTrue(result.succeeded(), "Parked stage could not be restored: " + result);
                var restored = (ChestBlockEntity) level.getBlockEntity(anchor.east(2).offset(cargo));
                test.assertTrue(restored != null && restored.getItem(2).is(Items.REDSTONE)
                        && restored.getItem(2).getCount() == 6, "Cargo failed the four-operation lifecycle");
                test.assertTrue(parent.isValid() && !stage.isValid() && !link.isEngaged(), "Wrong lifecycle state");
            } finally {
                link.release();
                parent.entity().discard();
                if (stage.isValid()) stage.entity().discard();
                AerolithApi.setFlightEnvironment(level, originalEnvironment);
            }
        }).thenSucceed();
    }
}
