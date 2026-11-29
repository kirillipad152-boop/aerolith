package dev.aerolith;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.FlightEnvironment;
import net.minecraft.commands.CommandSource;
import net.minecraft.core.BlockPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtAccounter;
import net.minecraft.nbt.NbtIo;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.contents.TranslatableContents;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

final class CraftTrackingGameTests {
    static void trackingKeepsCraftResourcesOutsideChunks(GameTestHelper test) {
        var level = test.getLevel();
        BlockPos here = test.absolutePos(new BlockPos(5, 7, 5));
        Vec3 origin = Vec3.atCenterOf(ChunkPos.containing(here).getMiddleBlockPosition(here.getY()));
        CraftEntity craft = StructureTransfer.create(level,
                List.of(new CraftBlock(BlockPos.ZERO, Blocks.OAK_PLANKS.defaultBlockState())), origin, UUID.randomUUID());
        test.assertTrue(craft != null, "Could not create the test craft");
        var physics = WorldPhysics.of(level);
        long key = craft.chunkKeys().iterator().nextLong();
        var manager = craft.plotLevel().getChunkSource().chunkMap.getDistanceManager();
        AABB box = craft.getBoundingBox();
        test.assertTrue(level.getEntity(craft.getId()) == craft && physics.isSimulated(craft)
                && PlotChunks.ticks(manager, key), "Initial tracking and physics binding failed");
        craft.setPos(origin.add(-100_000, 0, 0));
        test.assertTrue(!WorldPhysics.chunkLoaded(level, craft.blockPosition()), "Moving the craft loaded its destination");
        test.assertTrue(level.getEntity(craft.getId()) == craft && craft.isAddedToLevel() && physics.isSimulated(craft),
                "The craft left the physics world outside loaded chunks");
        test.assertTrue(Plots.craftAt(craft.plotOrigin()) == craft && PlotChunks.ticks(manager, key),
                "The plot stopped ticking outside loaded chunks");
        test.assertFalse(physics.sections.anyNear(box, candidate -> candidate == craft),
                "Moving the craft left stale entries in its former collision section");
        craft.setPos(origin);
        test.assertTrue(level.getEntity(craft.getId()) == craft && craft.isAddedToLevel(), "The returning craft disappeared");
        test.assertTrue(Plots.craftAt(craft.plotOrigin()) == craft && PlotChunks.ticks(manager, key),
                "Tracking did not restore the plot owner and ticking chunks");
        test.assertTrue(craft.plotLevel().getBlockState(craft.plotOrigin()).is(Blocks.OAK_PLANKS),
                "The restored plot lost its plank");
        test.assertTrue(physics.sections.anyNear(box, candidate -> candidate == craft), "Tracking did not restore the collision index");
        test.startSequence().thenWaitUntil(() -> test.assertTrue(physics.isSimulated(craft), "Physics did not reattach the craft"))
                .thenExecute(craft::discard).thenSucceed();
    }

    static void fastFlightAndPlotTicksWithoutLoadingChunks(GameTestHelper test) {
        var level = test.getLevel();
        Vec3 origin = new Vec3(120_000.5, 5_000, 120_000.5);
        BlockPos lamp = BlockPos.ZERO;
        test.assertFalse(WorldPhysics.chunkLoaded(level, BlockPos.containing(origin)), "The remote starting chunk is loaded");
        var handle = AerolithApi.createFromBlocks(level, Map.of(lamp,
                Blocks.REDSTONE_LAMP.defaultBlockState().setValue(BlockStateProperties.LIT, true)), origin, null).orElseThrow();
        var craft = handle.entity();
        var plot = craft.plotLevel();
        test.assertFalse(handle.loadsChunks(), "Crafts must not request world chunks by default");
        test.assertTrue(handle.passengerChunkLoading(), "Passengers should load chunks by default");
        test.assertTrue(handle.setPassengerChunkLoading(false) && !handle.passengerChunkLoading() && !handle.loadsChunks(),
                "An add-on could not independently suspend passenger chunk loading");
        test.assertTrue(handle.setLoadsChunks(true) && handle.loadsChunks(), "The add-on could not enable chunk loading");
        test.assertTrue(handle.setLoadsChunks(false) && !handle.loadsChunks(), "The add-on could not disable chunk loading");
        test.assertTrue(handle.setLinearVelocity(new Vec3(24_000, 0, 0)) && handle.flightSpeedLimit() == 24_000,
                "The add-on could not set a velocity beyond the normal speed limit");
        plot.scheduleTick(craft.plotPos(lamp), Blocks.REDSTONE_LAMP, 4);

        test.startSequence().thenWaitUntil(() -> {
            test.assertTrue(craft.getX() > origin.x + 1_000, "The raft has not flown across unloaded chunks");
            test.assertFalse(handle.getBlockState(lamp).getValue(BlockStateProperties.LIT), "The plot's scheduled block tick did not run");
            test.assertTrue(handle.isSimulated() && level.getEntity(craft.getId()) == craft, "The moving craft was lost");
            test.assertFalse(WorldPhysics.chunkLoaded(level, craft.blockPosition())
                    || WorldPhysics.chunkLoaded(level, BlockPos.containing(origin)), "Flight loaded a world chunk");
            test.assertTrue(AerolithApi.getCraftsInBox(level, craft.getBoundingBox()).stream()
                    .anyMatch(candidate -> candidate.uuid().equals(handle.uuid())), "The moving craft left the spatial index");
        }).thenExecute(() -> {
            level.getDataStorage().saveAndJoin();
            CompoundTag data;
            try {
                data = NbtIo.readCompressed(WorldCraftStorage.file(level), NbtAccounter.unlimitedHeap());
            } catch (IOException failure) {
                throw new UncheckedIOException(failure);
            }
            CompoundTag saved = data.getListOrEmpty("data").stream()
                    .filter(CompoundTag.class::isInstance).map(CompoundTag.class::cast)
                    .filter(tag -> tag.read("UUID", UUIDUtil.CODEC).filter(handle.uuid()::equals).isPresent())
                    .findFirst().orElseThrow();
            var restored = WorldCraftStorage.restoreCraft(level, saved);
            test.assertTrue(restored != null && restored != craft && craft.isRemoved()
                    && !WorldPhysics.chunkLoaded(level, restored.blockPosition()), "The save did not restore the unloaded craft");
            test.assertTrue(restored.position().equals(craft.position()) && restored.comVelocity().equals(craft.comVelocity())
                    && restored.flightSpeedLimit() == 24_000 && !restored.loadsChunks() && restored.passengerChunkLoading()
                    && !restored.cells().get(lamp).getValue(BlockStateProperties.LIT), "Flight or plot state was lost in the save");
            restored.discard();
        }).thenSucceed();
    }

    static void commandTestsFlightThroughUnloadedChunks(GameTestHelper test) {
        var level = test.getLevel();
        var server = level.getServer();
        List<String> messages = new ArrayList<>();
        CommandSource output = new CommandSource() {
            @Override public void sendSystemMessage(Component message) {
                if (message.getContents() instanceof TranslatableContents text) messages.add(text.getKey());
                message.getSiblings().forEach(this::sendSystemMessage);
            }
            @Override public boolean acceptsSuccess() { return true; }
            @Override public boolean acceptsFailure() { return true; }
            @Override public boolean shouldInformAdmins() { return false; }
        };
        var source = server.createCommandSourceStack().withSource(output).withLevel(level)
                .withPosition(test.absoluteVec(new Vec3(5, 5, 5)));
        var before = AerolithApi.getCrafts(level);
        server.getCommands().performPrefixedCommand(source, "aerolith testflight");
        var craft = AerolithApi.getCrafts(level).stream().filter(handle -> !before.contains(handle)).findFirst().orElseThrow();
        test.assertTrue(messages.contains("message.aerolith.testflight_started")
                && !WorldPhysics.chunkLoaded(level, craft.entity().blockPosition()), "The command did not start in an unloaded chunk");
        server.getCommands().performPrefixedCommand(source, "aerolith testflight");
        test.assertTrue(messages.contains("message.aerolith.testflight_running"), "A second test was not rejected");
        test.startSequence().thenWaitUntil(() -> {
            test.assertTrue(messages.contains("message.aerolith.testflight_passed"), "The command did not pass: " + messages);
            test.assertFalse(craft.isValid(), "The command left a test craft behind");
        }).thenSucceed();
    }

    static void craftsSurviveASlowEngineAndAServerStall(GameTestHelper test) {
        var level = test.getLevel();
        for (int x = 1; x <= 9; x++) for (int z = 1; z <= 9; z++) test.setBlock(x, 1, z, Blocks.STONE);
        var plank = Blocks.OAK_PLANKS.defaultBlockState();
        List<CraftBlock> blocks = new java.util.ArrayList<>();
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) blocks.add(new CraftBlock(new BlockPos(x, 0, z), plank));
        CraftEntity craft = StructureTransfer.create(level, blocks, test.absoluteVec(new Vec3(5.5, 9, 5.5)), UUID.randomUUID());
        test.assertTrue(craft != null, "Could not create the test craft");
        var physics = WorldPhysics.of(level);
        double floor = test.absolutePos(new BlockPos(5, 1, 5)).getY() + 1.0;
        boolean sync = Boolean.getBoolean("aerolith.syncPhysics");
        Perf.reset("server.late");
        if (!sync) physics.testStepDelayMs = 300;
        test.startSequence().thenExecuteFor(20, () -> {
            test.assertTrue(!craft.isRemoved() && level.getEntity(craft.getId()) == craft, "The craft vanished during a slow step");
            test.assertTrue(craft.getY() > floor + 0.2, "The craft sank into the floor: " + craft.getY());
        }).thenExecute(() -> {
            physics.testStepDelayMs = 0;
            if (!sync) test.assertTrue(Perf.averageMs("server.late") > 0, "No server tick continued while the step was late");
            try {
                Thread.sleep(1500);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }).thenWaitUntil(() -> {
            test.assertTrue(!craft.isRemoved() && level.getEntity(craft.getId()) == craft, "The craft vanished after a server stall");
            test.assertTrue(Math.abs(craft.getY() - (floor + 0.5)) < 0.1 && craft.speed() < 0.25,
                    "The craft did not settle on the floor: y=" + craft.getY() + ", speed=" + craft.speed());
        }).thenExecute(craft::discard).thenSucceed();
    }

    static void flightEnvironmentSupportsVacuumAndPlanetGravity(GameTestHelper test) {
        var level = test.getLevel();
        var previous = AerolithApi.getFlightEnvironment(level);
        var origin = new Vec3(-150_000.5, 3_000, -150_000.5);
        AerolithApi.setFlightEnvironment(level, FlightEnvironment.VACUUM);
        var handle = AerolithApi.createFromBlocks(level, Map.of(BlockPos.ZERO, Blocks.IRON_BLOCK.defaultBlockState()),
                origin, null).orElseThrow();
        handle.setLinearVelocity(new Vec3(60, 0, 0));

        var planet = new FlightEnvironment(
                new FlightEnvironment.PlanetGravity(origin.add(1_000, 0, 0), 500, 20),
                new FlightEnvironment.Atmosphere(1.225, 0, 50), 0);
        test.startSequence().thenIdle(12).thenExecute(() -> {
            double x = handle.position().x;
            test.assertTrue(x > origin.x + 9 && Math.abs(handle.position().y - origin.y) < 0.001
                    && Math.abs(handle.linearVelocity().x - 60) < 0.001, "Vacuum changed the craft's inertial flight");
            test.assertTrue(planet.airDensityAt(origin) < 0.001 && planet.gravityAt(origin).distanceTo(new Vec3(5, 0, 0)) < 1.0e-9,
                    "The planet does not use radial altitude and inverse-square gravity");
            AerolithApi.setFlightEnvironment(level, planet);
        }).thenIdle(14).thenExecute(() -> {
            double horizontalSpeed = handle.linearVelocity().x;
            AerolithApi.setFlightEnvironment(level, previous);
            handle.entity().discard();
            test.assertTrue(horizontalSpeed > 61, "The configured planet did not pull the craft toward its center");
        }).thenSucceed();
    }

    static void interpolatedBoundsFollowRenderedPose(GameTestHelper test) {
        Vec3 from = test.absoluteVec(new Vec3(4.5, 7, 4.5));
        var wood = Blocks.OAK_PLANKS.defaultBlockState();
        CraftEntity craft = StructureTransfer.create(test.getLevel(), List.of(
                new CraftBlock(new BlockPos(4, 0, 0), wood), new CraftBlock(new BlockPos(5, 0, 0), wood)), from, UUID.randomUUID());
        test.assertTrue(craft != null, "Could not create the test craft");
        craft.commonTick();
        Vec3 to = from.add(2, 1, 0);
        Quaternionf rotation = new Quaternionf().rotationY((float) (Math.PI / 2));
        double[] state = craft.nativeState();
        state[0] = to.x;
        state[1] = to.y;
        state[2] = to.z;
        state[3] = rotation.x;
        state[4] = rotation.y;
        state[5] = rotation.z;
        state[6] = rotation.w;
        craft.needsSync = false;
        craft.applyNative(state, 0);
        test.assertTrue(craft.needsSync, "A changed native pose must sync even if its chunk stops ticking");
        craft.updateClientPose();
        double diagonal = Math.sqrt(0.5);
        AABB expected = new AABB(3 * diagonal, -0.5, -6 * diagonal, 6 * diagonal, 0.5, -3 * diagonal)
                .move(from.lerp(to, 0.5));
        AABB bounds = craft.renderBounds(0.5f);
        test.assertTrue(bounds.getMinPosition().distanceTo(expected.getMinPosition()) < 1.0e-5
                && bounds.getMaxPosition().distanceTo(expected.getMaxPosition()) < 1.0e-5,
                    "The culling box did not match the translated, half-rotated craft");
        test.assertTrue(!craft.isLongPhysicsPose(to), "A short step needs no long-physics marker");
        state[0] += 400;
        craft.applyNative(state, 0);
        Vec3 fastPose = craft.position();
        test.assertTrue(craft.isLongPhysicsPose(fastPose), "A 400 m physics step lost its interpolation marker");
        craft.setPos(fastPose.add(400, 0, 0));
        test.assertTrue(!craft.isLongPhysicsPose(craft.position()), "A teleport was marked as a physics step");
        craft.discard();
        test.succeed();
    }
}
