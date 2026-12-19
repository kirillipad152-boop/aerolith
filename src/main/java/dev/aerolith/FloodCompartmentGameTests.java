package dev.aerolith;

import java.util.HashMap;
import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.CraftFlooding;
import dev.aerolith.api.CraftMass;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;

final class FloodCompartmentGameTests {
    private FloodCompartmentGameTests() {}

    static void progressiveFlooding(GameTestHelper test) {
        var level = test.getLevel();
        var shell = new HashMap<BlockPos,BlockState>();
        var first = BlockPos.ZERO;
        var second = new BlockPos(2, 0, 0);
        var inlet = first.west();
        for (int x=-1; x<=3; x++) for (int y=-1; y<=1; y++) for (int z=-1; z<=1; z++) {
            var pos = new BlockPos(x,y,z);
            if (!pos.equals(first) && !pos.equals(second)) shell.put(pos, Blocks.IRON_BLOCK.defaultBlockState());
        }
        var anchor = test.absolutePos(new BlockPos(5, 20, 5));
        var craft = AerolithApi.createFromBlocks(level, shell, Vec3.atCenterOf(anchor), null).orElseThrow();
        craft.setAnchored(true);
        var ext = BlockPos.containing(craft.localToWorld(Vec3.atLowerCornerOf(inlet)));
        double[] beforeRepair = {0};
        test.startSequence().thenIdle(3).thenExecute(() -> {
            test.assertTrue(CraftFlooding.sample(craft, first) == null, "Flooding enabled without opting in");
            test.assertTrue(CraftFlooding.track(craft, first, first, inlet, .5), "Sealed room registration failed");
            test.assertTrue(!CraftFlooding.track(craft, first, first, inlet, .5), "Overlapping registration");
            test.assertTrue(CraftFlooding.track(craft, second, second, second.east(), .5), "Second sealed room registration");
            test.assertTrue(!CraftFlooding.track(craft, first, first, first.above(2), .5), "Off-face inlet");
            test.assertTrue(!CraftFlooding.track(craft, first, first, inlet, Double.NaN), "Nonfinite inlet rate");
            test.assertTrue(craft.setBlock(inlet, Blocks.AIR.defaultBlockState()), "Could not breach hull");
        }).thenIdle(4).thenExecute(() -> {
            var open = CraftFlooding.sample(craft, first);
            test.assertTrue(open != null && open.openToExterior() && open.floodedCubicMeters()==0, "Dry opening flooded");
            level.setBlockAndUpdate(ext, Blocks.WATER.defaultBlockState());
        }).thenWaitUntil(() -> {
            var wet = CraftFlooding.sample(craft, first);
            test.assertTrue(wet != null && wet.floodedCubicMeters() >= .075, "Await three genuine wet steps");
        }).thenExecute(() -> {
            var wet = CraftFlooding.sample(craft, first);
            test.assertTrue(wet.floodedCubicMeters() < .2, "Room filled instantaneously");
            beforeRepair[0] = wet.floodedCubicMeters();
            var other = CraftFlooding.sample(craft, second);
            test.assertTrue(other != null && !other.openToExterior() && other.floodedCubicMeters()==0, "Unbreached room flooded");
            test.assertTrue(craft.setBlock(inlet, Blocks.IRON_BLOCK.defaultBlockState()), "Could not repair room");
        }).thenIdle(4).thenExecute(() -> {
            var repaired = CraftFlooding.sample(craft, first);
            test.assertTrue(repaired != null && !repaired.openToExterior()
                    && Math.abs(repaired.floodedCubicMeters() - beforeRepair[0]) < 1.0e-8, "Repair created or erased ingress");
            var tags = new net.minecraft.nbt.CompoundTag();
            craft.entity().floodCompartments.save(tags);
            var decoded = FloodCompartments.load(craft.entity(), tags);
            test.assertTrue(decoded != null && decoded.hasFill(), "Save/load erased fill");
            var reencoded = new net.minecraft.nbt.CompoundTag(); decoded.save(reencoded);
            test.assertTrue(tags.equals(reencoded), "Rooms changed in save/load");
            var output = net.minecraft.world.level.storage.TagValueOutput.createWithContext(
                    net.minecraft.util.ProblemReporter.DISCARDING, craft.entity().registryAccess());
            craft.entity().saveWithoutId(output);
            var loaded = Aerolith.CRAFT.get().create(level, net.minecraft.world.entity.EntitySpawnReason.TRIGGERED);
            loaded.load(net.minecraft.world.level.storage.TagValueInput.create(net.minecraft.util.ProblemReporter.DISCARDING,
                    loaded.registryAccess(), output.buildResult()));
            var restored = CraftFlooding.sample(InternalApi.handle(loaded), first);
            test.assertTrue(restored != null && restored.floodedCubicMeters() == beforeRepair[0], "Entity reload lost flooded volume");
            java.util.List<String> keys = new java.util.ArrayList<>();
            var console = new net.minecraft.commands.CommandSource() {
                @Override public void sendSystemMessage(net.minecraft.network.chat.Component result) {
                    if (result.getContents() instanceof net.minecraft.network.chat.contents.TranslatableContents tr) keys.add(tr.getKey());
                }
                @Override public boolean acceptsSuccess() { return true; }
                @Override public boolean acceptsFailure() { return true; }
                @Override public boolean shouldInformAdmins() { return false; }
            };
            var server = level.getServer();
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withLevel(level).withSource(console),
                    "aerolith mass " + craft.uuid());
            test.assertTrue(keys.contains("message.aerolith.mass_readout"), "Mass command did not report the live body: " + keys);
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack().withLevel(level).withSource(console),
                    "aerolith flood status " + craft.uuid() + " 0 0 0");
            test.assertTrue(keys.contains("message.aerolith.flood_status"), "Flood status command did not report a room: " + keys);
            var mass = CraftMass.read(craft);
            test.assertTrue(mass != null && mass.totalKilograms() == mass.blockKilograms(), "Flood buoyancy counted again as cargo");
            test.assertTrue(CraftFlooding.pump(craft, first, Double.NaN) == 0, "Nonfinite pump accepted");
            test.assertTrue(CraftFlooding.pump(craft, first, 1) == beforeRepair[0], "Pump failed or over-drained");
            test.assertTrue(craft.setBlock(second.south(), Blocks.AIR.defaultBlockState()), "Second wall could not be removed");
        }).thenIdle(4).thenExecute(() -> {
            test.assertTrue(CraftFlooding.sample(craft, second) == null, "Unmodelled shell destruction retained phantom lift");
            test.assertTrue(CraftFlooding.untrack(craft, first), "Could not restore ordinary cavity model");
            craft.entity().discard();
            level.setBlockAndUpdate(ext, Blocks.AIR.defaultBlockState());
        }).thenSucceed();
    }
}
