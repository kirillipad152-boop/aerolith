package dev.aerolith;

import java.util.HashMap;
import java.util.Map;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.CraftHandle;
import dev.aerolith.api.FlightEnvironment;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

/** Mass that add-ons put into blocks of a flying craft: {@code CraftHandle.setAdditionalMass}. */
final class MassGameTests {
    /** Each test has a batch of its own, because it changes the flight environment of the whole level; the places differ anyway. */
    private static Vec3 origin(int test) {
        return new Vec3(-150_000.5 + 400.0 * test, 3_000, -150_000.5);
    }
    private static final BlockState IRON = Blocks.IRON_BLOCK.defaultBlockState();
    private static final double IRON_KG = Materials.massDensity(IRON);

    private MassGameTests() {}

    private static CraftHandle line(net.minecraft.server.level.ServerLevel level, int blocks, Vec3 origin) {
        Map<BlockPos, BlockState> cells = new HashMap<>();
        for (int i = 0; i < blocks; i++) cells.put(new BlockPos(i, 0, 0), IRON);
        return AerolithApi.createFromBlocks(level, cells, origin, null).orElseThrow();
    }

    private static Vec3 localCom(CraftHandle craft) {
        return craft.worldToLocal(craft.centerOfMass());
    }

    private static Vec3 pointVelocity(CraftHandle craft, Vec3 world) {
        return craft.linearVelocity().add(craft.angularVelocity().cross(world.subtract(craft.centerOfMass())));
    }

    private static void near(GameTestHelper test, double actual, double expected, double tolerance, String what) {
        test.assertTrue(Math.abs(actual - expected) <= tolerance, what + ": " + actual + " instead of " + expected);
    }

    static void addedMassMovesTheCenterOfMassWithoutRebuildingTheHull(GameTestHelper test) {
        var level = test.getLevel();
        var previous = AerolithApi.getFlightEnvironment(level);
        AerolithApi.setFlightEnvironment(level, FlightEnvironment.VACUUM);
        var craft = line(level, 3, origin(0));
        Hull hull = craft.entity().hull();
        near(test, craft.mass(), 3 * IRON_KG, 1.0e-6, "dry mass");
        near(test, craft.blockMass(), 3 * IRON_KG, 1.0e-6, "block mass");
        near(test, craft.additionalMass(), 0, 0, "no added mass at first");

        BlockPos end = new BlockPos(2, 0, 0);
        test.assertTrue(!craft.setAdditionalMass(new BlockPos(5, 0, 0), 10), "A block that is not there took mass");
        test.assertTrue(!craft.setAdditionalMass(end, -1), "Negative mass was accepted");
        test.assertTrue(!craft.setAdditionalMass(end, Double.NaN), "NaN mass was accepted");
        test.assertTrue(!craft.setAdditionalMass(end, Double.POSITIVE_INFINITY), "Infinite mass was accepted");
        test.assertTrue(!craft.setAdditionalMass(end, 100_000.5), "More than a cell can hold was accepted");
        near(test, craft.mass(), 3 * IRON_KG, 0, "refused calls changed the mass");

        test.assertTrue(craft.setAdditionalMass(end, 10_000), "A valid amount was refused");
        near(test, craft.mass(), 3 * IRON_KG + 10_000, 1.0e-9, "total mass");
        near(test, craft.blockMass(), 3 * IRON_KG, 1.0e-9, "block mass stays");
        near(test, craft.additionalMass(), 10_000, 0, "added mass");
        near(test, craft.additionalMass(end), 10_000, 0, "added mass of the block");
        near(test, localCom(craft).x, (IRON_KG * 3 + 10_000 * 2) / (3 * IRON_KG + 10_000), 1.0e-9, "center of mass along the craft");
        var snapshot = dev.aerolith.api.CraftMass.read(craft);
        test.assertTrue(snapshot != null && snapshot.readGameTick() == level.getGameTime(), "No current mass readout");
        near(test, snapshot.totalKilograms(), craft.mass(), 0, "readout total");
        near(test, snapshot.blockKilograms(), craft.blockMass(), 0, "readout structure");
        near(test, snapshot.additionalKilograms(), 10_000, 0, "readout payload");
        near(test, snapshot.localCenterOfMass().x, localCom(craft).x, 1.0e-8, "readout local CoM");
        near(test, snapshot.worldCenterOfMass().distanceTo(craft.centerOfMass()), 0.0, 1.0e-9, "readout world CoM");
        test.assertTrue(craft.entity().hull() == hull, "The hull was rebuilt for a change of mass");

        test.assertTrue(craft.setAdditionalMass(end, 0), "Removing the added mass failed");
        near(test, craft.mass(), 3 * IRON_KG, 1.0e-9, "mass after removing it");
        near(test, localCom(craft).x, 1.0, 1.0e-9, "center of mass after removing it");
        AerolithApi.setFlightEnvironment(level, previous);
        craft.entity().discard();
        test.succeed();
    }

    static void theEngineWeighsWhatTheApiSays(GameTestHelper test) {
        var level = test.getLevel();
        var previous = AerolithApi.getFlightEnvironment(level);
        AerolithApi.setFlightEnvironment(level, FlightEnvironment.VACUUM);
        var craft = line(level, 3, origin(1));
        test.assertTrue(craft.setAdditionalMass(new BlockPos(0, 0, 0), 40_000), "Could not add mass");
        double mass = craft.mass();
        test.startSequence().thenIdle(3).thenExecute(() -> {
            test.assertTrue(craft.applyImpulse(new Vec3(mass * 2, 0, 0)), "Could not push the craft");
        }).thenIdle(3).thenExecute(() -> {
            double dry = 3 * IRON_KG;
            near(test, craft.linearVelocity().x, 2.0, 0.01, "an impulse of 2 m/s per kilogram of the new mass gave "
                    + craft.linearVelocity().x + " (it would be " + (mass * 2 / dry) + " with the old mass)");
            AerolithApi.setFlightEnvironment(level, previous);
            craft.entity().discard();
        }).thenSucceed();
    }

    static void everyPointOfAMovingCraftKeepsItsVelocityWhenTheMassChanges(GameTestHelper test) {
        var level = test.getLevel();
        var previous = AerolithApi.getFlightEnvironment(level);
        AerolithApi.setFlightEnvironment(level, FlightEnvironment.VACUUM);
        var craft = line(level, 4, origin(2));
        Vec3[] before = new Vec3[3];
        test.startSequence().thenIdle(2).thenExecute(() -> {
            craft.applyImpulseAt(new Vec3(0, 30_000, 5_000), craft.localToWorld(new Vec3(-0.5, 0, 0.4)));
        }).thenIdle(4).thenExecute(() -> {
            test.assertTrue(craft.spin() > 0.05, "The craft is not spinning for this test: " + craft.spin());
            Vec3[] probes = probes(craft);
            for (int i = 0; i < 3; i++) before[i] = pointVelocity(craft, probes[i]);
            Vec3 spin = craft.angularVelocity();
            test.assertTrue(craft.setAdditionalMass(new BlockPos(3, 0, 0), 25_000), "Could not add mass");
            test.assertTrue(craft.angularVelocity().equals(spin), "The spin changed");
            for (int i = 0; i < 3; i++) {
                Vec3 now = pointVelocity(craft, probes[i]);
                near(test, now.distanceTo(before[i]), 0, 1.0e-9, "velocity of point " + i + " right after the change");
            }
        }).thenIdle(6).thenExecute(() -> {
            Vec3[] probes = probes(craft);
            Vec3 spin = craft.angularVelocity();
            near(test, spin.length(), craft.spin(), 1.0e-9, "spin");
            // No force acts in vacuum, so the points still move as a rigid body whose center is the new one.
            Vec3 a = pointVelocity(craft, probes[0]), b = pointVelocity(craft, probes[1]);
            near(test, b.subtract(a).distanceTo(spin.cross(probes[1].subtract(probes[0]))), 0, 1.0e-6, "rigid motion");
            AerolithApi.setFlightEnvironment(level, previous);
            craft.entity().discard();
        }).thenSucceed();
    }

    /** Fixed points of the craft, found from its local frame so that they follow it as it turns. */
    private static Vec3[] probes(CraftHandle craft) {
        return new Vec3[] {craft.localToWorld(Vec3.ZERO), craft.localToWorld(new Vec3(3, 0, 0)), craft.localToWorld(new Vec3(1, 2, -1))};
    }

    static void replacingAllTheAddedMassIsAllOrNothing(GameTestHelper test) {
        var level = test.getLevel();
        var craft = line(level, 4, origin(3));
        BlockPos a = new BlockPos(0, 0, 0), b = new BlockPos(3, 0, 0);
        Map<BlockPos, Double> good = new HashMap<>();
        good.put(a, 1_000.0);
        good.put(b, 2_000.0);
        test.assertTrue(craft.setAdditionalMasses(good), "A valid set was refused");
        near(test, craft.additionalMass(), 3_000, 0, "added mass");
        Map<BlockPos, Double> bad = new HashMap<>();
        bad.put(a, 500.0);
        bad.put(new BlockPos(9, 9, 9), 10.0);
        test.assertTrue(!craft.setAdditionalMasses(bad), "A set with a block that is not there was accepted");
        near(test, craft.additionalMass(a), 1_000, 0, "a refused set changed the first block");
        near(test, craft.additionalMass(b), 2_000, 0, "a refused set changed the second block");
        bad.clear();
        bad.put(b, null);
        test.assertTrue(!craft.setAdditionalMasses(bad), "A null amount was accepted");
        Map<BlockPos, Double> next = new HashMap<>();
        next.put(b, 500.0);
        next.put(new BlockPos(1, 0, 0), 0.0);
        test.assertTrue(craft.setAdditionalMasses(next), "A valid replacement was refused");
        near(test, craft.additionalMass(a), 0, 0, "the block left out was cleared");
        near(test, craft.additionalMass(b), 500, 0, "the block named holds its new amount");
        test.assertTrue(craft.setAdditionalMasses(Map.of()) && craft.additionalMass() == 0, "An empty set did not clear everything");
        near(test, craft.mass(), 4 * IRON_KG, 1.0e-9, "mass back to the blocks'");
        craft.entity().discard();
        test.succeed();
    }

    static void addedMassGoesWithItsBlockWhenAPieceBreaksOff(GameTestHelper test) {
        var level = test.getLevel();
        var previous = AerolithApi.getFlightEnvironment(level);
        AerolithApi.setFlightEnvironment(level, FlightEnvironment.VACUUM);
        var craft = line(level, 5, origin(4));
        Map<BlockPos, Double> masses = Map.of(
                new BlockPos(0, 0, 0), 3_000.0, new BlockPos(2, 0, 0), 5_000.0, new BlockPos(4, 0, 0), 4_000.0);
        test.assertTrue(craft.setAdditionalMasses(masses), "Could not add mass");
        test.startSequence().thenIdle(3).thenExecute(() -> {
            test.assertTrue(craft.setBlock(new BlockPos(2, 0, 0), Blocks.AIR.defaultBlockState()), "Could not break the middle block");
        }).thenIdle(12).thenExecute(() -> {
            var found = AerolithApi.getCraftsInBox(level, new AABB(origin(4), origin(4)).inflate(12));
            test.assertTrue(found.size() == 2, "The craft should have split in two, found " + found.size());
            double total = 0, added = 0;
            for (CraftHandle piece : found) {
                total += piece.mass();
                added += piece.additionalMass();
                test.assertTrue(piece.blockCount() == 2, "Each piece should have two blocks");
                near(test, piece.mass(), piece.blockMass() + piece.additionalMass(), 1.0e-9, "mass of a piece");
            }
            near(test, added, 7_000, 0, "the mass of the broken block went with it, the rest stayed");
            near(test, total, 4 * IRON_KG + 7_000, 1.0e-6, "total mass");
            boolean threeOnOne = false, fourOnOther = false;
            for (CraftHandle piece : found) {
                threeOnOne |= piece.additionalMass() == 3_000;
                fourOnOther |= piece.additionalMass() == 4_000;
            }
            test.assertTrue(threeOnOne && fourOnOther, "Each piece should hold the mass of its own blocks");
            AerolithApi.setFlightEnvironment(level, previous);
            for (CraftHandle piece : found) piece.entity().discard();
        }).thenSucceed();
    }

    static void addedMassIsSavedWithTheCraft(GameTestHelper test) {
        var level = test.getLevel();
        var craft = line(level, 3, origin(5));
        test.assertTrue(craft.setAdditionalMasses(Map.of(new BlockPos(1, 0, 0), 6_000.0, new BlockPos(2, 0, 0), 2_500.0)), "Could not add mass");
        var output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, craft.entity().registryAccess());
        craft.entity().saveWithoutId(output);
        CompoundTag saved = output.buildResult();

        CraftEntity again = Aerolith.CRAFT.get().create(level, net.minecraft.world.entity.EntitySpawnReason.TRIGGERED);
        again.load(TagValueInput.create(ProblemReporter.DISCARDING, again.registryAccess(), saved));
        near(test, again.mass(), craft.mass(), 1.0e-9, "mass of the loaded craft");
        near(test, again.extraMass(new BlockPos(1, 0, 0)), 6_000, 0, "first block");
        near(test, again.extraMass(new BlockPos(2, 0, 0)), 2_500, 0, "second block");
        near(test, again.localCom().x, localCom(craft).x, 1.0e-9, "center of mass");

        // A damaged record is ignored as a whole: the craft loads with its blocks' mass only.
        test.assertTrue(saved.contains("ExtraMassBlocks") && saved.contains("ExtraMass"), "The added mass was not written");
        CompoundTag tag = saved.copy();
        tag.remove("ExtraMass");
        CraftEntity damaged = Aerolith.CRAFT.get().create(level, net.minecraft.world.entity.EntitySpawnReason.TRIGGERED);
        damaged.load(TagValueInput.create(ProblemReporter.DISCARDING, damaged.registryAccess(), tag));
        near(test, damaged.mass(), 3 * IRON_KG, 1.0e-9, "mass when the record of the masses is missing");
        again.discard();
        damaged.discard();
        craft.entity().discard();
        test.succeed();
    }

    static void changingTheMassCostsMicroseconds(GameTestHelper test) {
        var world = test.getLevel();
        var previous = AerolithApi.getFlightEnvironment(world);
        AerolithApi.setFlightEnvironment(world, FlightEnvironment.VACUUM);
        // A small craft and a big one: the cost should hardly depend on the hull.
        int[] sides = {6, 24};
        var crafts = new CraftHandle[sides.length];
        for (int k = 0; k < sides.length; k++) {
            Map<BlockPos, BlockState> cells = new HashMap<>();
            for (int x = 0; x < sides[k]; x++) for (int y = 0; y < sides[k]; y++) for (int z = 0; z < sides[k]; z++) cells.put(new BlockPos(x, y, z), IRON);
            crafts[k] = AerolithApi.createFromBlocks(world, cells, origin(6).add(0, 200.0 * k, 0), null).orElseThrow();
        }
        Map<BlockPos, Double> tanks = new HashMap<>();
        for (int i = 0; i < 40; i++) tanks.put(new BlockPos(i % 6, 3, i / 6), 5_000.0);
        test.startSequence().thenIdle(3).thenExecute(() -> {
            for (int k = 0; k < sides.length; k++) {
                long single = 0, bulk = 0;
                int rounds = 400;
                for (int i = 0; i < rounds; i++) {
                    long t = System.nanoTime();
                    crafts[k].setAdditionalMass(new BlockPos(i % 6, 3, 0), 1_000.0 + i);
                    single += System.nanoTime() - t;
                    double each = 5_000.0 - i * 5.0;
                    tanks.replaceAll((p, kg) -> each);
                    t = System.nanoTime();
                    crafts[k].setAdditionalMasses(tanks);
                    bulk += System.nanoTime() - t;
                }
                Aerolith.LOG.info("Added mass on a {}-block craft: {} us per block, {} us for 40 blocks at once",
                        crafts[k].blockCount(), String.format("%.1f", single / 1e3 / rounds), String.format("%.1f", bulk / 1e3 / rounds));
                test.assertTrue(single / rounds < 5_000_000L && bulk / rounds < 5_000_000L, "Changing the mass takes milliseconds");
            }
            AerolithApi.setFlightEnvironment(world, previous);
            for (var craft : crafts) craft.entity().discard();
        }).thenSucceed();
    }
}
