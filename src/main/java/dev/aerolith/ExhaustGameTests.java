package dev.aerolith;

import java.util.HashMap;
import java.util.Map;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.ExhaustJet;
import dev.aerolith.api.ExhaustSample;
import dev.aerolith.api.FlightEnvironment;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.protocol.game.ServerboundPlayerLoadedPacket;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.Vec3;

final class ExhaustGameTests {
    private static final Vec3 EAST = new Vec3(1, 0, 0);

    static void worldExhaust(GameTestHelper test) {
        var blocker = new BlockPos(5, 3, 5);
        test.setBlock(blocker, Blocks.STONE);
        test.setBlock(blocker.east(), Blocks.CHEST);
        Vec3 source = Vec3.atCenterOf(test.absolutePos(blocker.west(2)));
        var jet = new ExhaustJet(source, EAST, 0, 0, 5, 2, 100, 900, 1_000);
        var level = test.getLevel();
        var sample = AerolithApi.sampleWorldExhaust(level, jet);
        var ray = sample.rays().getFirst();
        var hit = ray.impact();
        test.assertTrue(sample.status() == ExhaustSample.Status.COMPLETE && hit != null
                && hit.block().equals(test.absolutePos(blocker)) && hit.craft() == null,
                "The first wall did not shield the chest");
        test.assertTrue(hit.forceNewtons().distanceToSqr(EAST.scale(200)) < 1e-12 && hit.availableHeatingWatts(300) > 1_000_000
                && hit.availableHeatingWatts(300) < 1_200_000
                && hit.availableHeatingWatts(1_000) == 0, "Wrong force or sensible heat in SI units");
        test.assertTrue(level.getBlockState(hit.block()).is(Blocks.STONE), "Sampling mutated the world");
        test.startSequence().thenIdle(1).thenExecute(() -> {
            test.assertFalse(AerolithApi.breakExhaustBlock(level, sample, ray), "A stale sample broke a block");
            var fresh = AerolithApi.sampleWorldExhaust(level, jet);
            test.assertTrue(AerolithApi.breakExhaustBlock(level, fresh, fresh.rays().getFirst()), "Ablation did not clear the wall");
            test.assertTrue(level.getBlockState(test.absolutePos(blocker)).isAir(), "Terrain did not change");
            var chest = AerolithApi.sampleWorldExhaust(level, jet);
            test.assertTrue(chest.rays().getFirst().impact().state().is(Blocks.CHEST)
                    && !AerolithApi.breakExhaustBlock(level, chest, chest.rays().getFirst()), "A chest was not protected");
            test.setBlock(blocker, Blocks.BEDROCK);
            var bedrock = AerolithApi.sampleWorldExhaust(level, jet);
            test.assertTrue(bedrock.rays().getFirst().impact().state().is(Blocks.BEDROCK)
                    && !AerolithApi.breakExhaustBlock(level, bedrock, bedrock.rays().getFirst()), "Bedrock was not protected");
        }).thenSucceed();
    }

    static void remoteCraftExhaust(GameTestHelper test) {
        var level = test.getLevel();
        var position = new Vec3(220_010.5, level.getMinY() + level.getHeight() + 20, 220_010.5);
        var target = AerolithApi.createFromBlocks(level, Map.of(BlockPos.ZERO, Blocks.OAK_PLANKS.defaultBlockState(),
                BlockPos.ZERO.east(), Blocks.OAK_PLANKS.defaultBlockState()), position, null).orElseThrow();
        var source = AerolithApi.createFromBlocks(level, Map.of(BlockPos.ZERO, Blocks.STONE.defaultBlockState()),
                position.add(-4, 0, 0), null).orElseThrow();
        try {
            var jet = new ExhaustJet(new Vec3(.6, 0, 0), EAST, 0, 0, 8, 2, 100, 900, 1_000);
            var sample = AerolithApi.sampleExhaust(level, source, jet);
            var ray = sample.rays().getFirst();
            test.assertTrue(sample.status() == ExhaustSample.Status.COMPLETE && ray.impact() != null
                    && target.equals(ray.impact().craft()) && ray.impact().block().equals(BlockPos.ZERO),
                    "No craft-local contact above unloaded terrain");
            test.assertTrue(AerolithApi.breakExhaustBlock(level, sample, ray) && target.blockCount() == 1,
                    "The remote hull did not update after ablation");

            var ground = new Vec3(position.x, level.getMinY() + 10.5, position.z);
            target.entity().setPos(ground);
            var fixed = new ExhaustJet(ground.add(-4, 0, 0), EAST, 0, 0, 8, 2, 100, 900, 1_000);
            var incomplete = AerolithApi.sampleWorldExhaust(level, fixed);
            var remoteRay = incomplete.rays().getFirst();
            test.assertTrue(incomplete.status() == ExhaustSample.Status.TERRAIN_INCOMPLETE && remoteRay.impact() != null
                    && target.equals(remoteRay.impact().craft()), "Missing terrain hid a known hull contact");
            test.assertFalse(AerolithApi.breakExhaustBlock(level, incomplete, remoteRay), "An incomplete sample broke a block");
            test.assertTrue(!WorldPhysics.chunkLoaded(level, target.entity().blockPosition()) && target.blockCount() == 1,
                    "Exhaust loaded distant terrain or changed the hull");
        } finally {
            source.entity().discard();
            target.entity().discard();
        }
        test.succeed();
    }

    static void deflectedExhaust(GameTestHelper test) {
        var direct = new BlockPos(5, 5, 5);
        var lower = new BlockPos(4, 2, 5);
        var aroundCorner = new BlockPos(4, 3, 7);
        test.setBlock(direct, Blocks.STONE);
        test.setBlock(lower, Blocks.STONE);
        test.setBlock(aroundCorner, Blocks.STONE);
        var origin = Vec3.atCenterOf(test.absolutePos(direct.west(2)));
        var merlin = ExhaustJet.merlinVacuum(origin, EAST);
        test.assertTrue(Math.abs(merlin.massFlowKgPerSecond() * merlin.speedMetersPerSecond() - 981_000) < 1e-6
                && Math.abs(merlin.speedMetersPerSecond() / 9.80665 - 348) < 1e-6, "Wrong nominal Merlin impulse or mass flow");

        var jet = new ExhaustJet(origin, EAST, 0, 0, 9, 2, 100, 900, 1_000);
        var level = test.getLevel();
        var sample = AerolithApi.sampleWorldExhaust(level, jet);
        test.assertTrue(sample.status() == ExhaustSample.Status.COMPLETE, "Wall jets missed loaded terrain");
        var primary = impactOn(sample, test.absolutePos(direct), 0);
        var down = impactOn(sample, test.absolutePos(lower), 1);
        var third = impactOn(sample, test.absolutePos(aroundCorner), 2);
        test.assertTrue(primary != null && down != null && third != null, "Exhaust did not follow both solid contacts after the wall");
        test.assertTrue(down.impact().massFlowKgPerSecond() <= 1 && third.impact().massFlowKgPerSecond() <= down.impact().massFlowKgPerSecond()
                && down.impact().temperatureKelvin() < primary.impact().outgoingTemperatureKelvin()
                && third.impact().temperatureKelvin() < down.impact().outgoingTemperatureKelvin()
                && primary.impact().depositedHeatingWatts() > down.impact().depositedHeatingWatts()
                && down.impact().depositedHeatingWatts() > third.impact().depositedHeatingWatts(),
                "Deflection duplicated flow or gained heat");
        test.assertTrue(AerolithApi.breakExhaustBlock(level, sample, third)
                && level.getBlockState(test.absolutePos(direct)).is(Blocks.STONE),
                "A secondary hit could not be used independently to ablate terrain");
        test.succeed();
    }

    static void exhaustHeatFootprint(GameTestHelper test) {
        var floor = new BlockPos(5, 2, 5);
        for (int x = -4; x <= 4; x++) for (int z = -4; z <= 4; z++) {
            test.setBlock(floor.offset(x, 0, z), Blocks.STONE);
        }
        var center = test.absolutePos(floor);
        Vec3 top = Vec3.atCenterOf(center).add(0, .5, 0);
        Vec3 down = new Vec3(0, -1, 0);
        var near = AerolithApi.sampleWorldExhaust(test.getLevel(), ExhaustJet.merlinVacuum(top.add(0, 8, 0), down));
        test.assertTrue(near.status() == ExhaustSample.Status.COMPLETE, "The near test plume did not finish");
        var heat = directHeat(near);
        test.assertTrue(heat.getOrDefault(center, 0.0) > heat.getOrDefault(center.east(), 0.0), "The center was not hottest");
        for (int x = -1; x <= 1; x++) for (int z = -1; z <= 1; z++) {
            test.assertTrue(heat.getOrDefault(center.offset(x, 0, z), 0.0) > 0, "A hole in the central heated footprint");
        }
        var far = AerolithApi.sampleWorldExhaust(test.getLevel(), ExhaustJet.merlinVacuum(top.add(0, 22, 0), down));
        test.assertTrue(far.status() == ExhaustSample.Status.COMPLETE, "The far test plume did not finish");
        var farCenter = impactOn(far, center, 0);
        test.assertTrue(farCenter != null, "A different block blocked the distant target: " + far.rays().getFirst());
        test.assertTrue(farCenter.impact().depositedHeatingWatts() == 0, "A distant block still absorbed heat");
        test.assertTrue(farCenter.radiusMetersAtEnd() > impactOn(near, center, 0).radiusMetersAtEnd(),
                "The gas did not expand downrange");
        test.succeed();
    }

    static void exhaustPushesExposedPlayers(GameTestHelper test) {
        var level = test.getLevel();
        var target = new BlockPos(6, 5, 5);
        var player = test.makeMockServerPlayerInLevel();
        try {
            Vec3 position = Vec3.atBottomCenterOf(test.absolutePos(target));
            player.setPos(position);
            player.setGameMode(GameType.SURVIVAL);
            player.connection.handleAcceptPlayerLoad(new ServerboundPlayerLoadedPacket());
            player.setDeltaMovement(Vec3.ZERO);
            double before = player.getHealth();
            var jet = new ExhaustJet(position.add(-3, 1, 0), EAST, 0, 0, 5, 200, 500, 1_800, 1_000);
            var open = AerolithApi.sampleWorldExhaust(level, jet);
            test.assertTrue(open.players().size() == 1 && open.players().getFirst().player() == player
                    && player.getDeltaMovement().lengthSqr() == 0, "Exposure missing or read-only sample pushed the player");
            test.assertTrue(AerolithApi.affectPlayersWithExhaust(level, open, false) == 1
                    && player.syncVelocity && player.getDeltaMovement().x > 0 && player.getHealth() == before,
                    "Non-destructive exhaust did not synchronize a safe push");
            AerolithApi.affectPlayersWithExhaust(level, open, true);
            test.assertTrue(player.getHealth() < before, "Opt-in hot exhaust did not damage the player");
            test.setBlock(target.west(2).above(), Blocks.STONE);
            var blocked = AerolithApi.sampleWorldExhaust(level, jet);
            test.assertTrue(blocked.players().isEmpty(), "Exhaust passed through a solid shield to hit the player");
        } finally {
            level.getServer().getPlayerList().remove(player);
        }
        test.succeed();
    }

    static void exhaustActsBetweenLines(GameTestHelper test) {
        var level = test.getLevel();
        var target = new BlockPos(7, 3, 5);
        var player = test.makeMockServerPlayerInLevel();
        try {
            Vec3 position = Vec3.atBottomCenterOf(test.absolutePos(target));
            player.setPos(position);
            player.setDeltaMovement(Vec3.ZERO);
            var jet = new ExhaustJet(position.add(-4, 1, .45), EAST, 5, 0, 8, 200, 500, 1_800, 1_000);
            var open = AerolithApi.sampleWorldExhaust(level, jet);
            test.assertTrue(open.status() == ExhaustSample.Status.COMPLETE && open.rays().stream()
                    .noneMatch(ray -> player.getBoundingBox().clip(ray.start(), ray.end()).isPresent()),
                    "Test setup put an axis through the player");
            test.assertTrue(open.players().size() == 1 && open.players().getFirst().depositedHeatingWatts() > 0
                    && AerolithApi.affectPlayersWithExhaust(level, open, false) == 1 && player.getDeltaMovement().x > 0,
                    "The player slipped between the visible lines");

            for (int y = -1; y <= 2; y++) test.setBlock(target.west(2).above(y), Blocks.STONE);
            var shielded = AerolithApi.sampleWorldExhaust(level, jet);
            test.assertTrue(shielded.status() == ExhaustSample.Status.COMPLETE && shielded.players().isEmpty(),
                    "A neighboring line leaked force through the edge of a shield");
            for (int y = -1; y <= 2; y++) test.setBlock(target.west(2).above(y), Blocks.AIR);

            var wall = target.above(3);
            test.setBlock(wall, Blocks.STONE);
            player.setPos(position.add(-1.1, 0, 0));
            player.setDeltaMovement(Vec3.ZERO);
            var from = Vec3.atCenterOf(test.absolutePos(wall.west(2)));
            var wallJet = AerolithApi.sampleWorldExhaust(level, new ExhaustJet(from, EAST, 0, 0, 8, 200, 500, 1_800, 1_000));
            test.assertTrue(wallJet.status() == ExhaustSample.Status.COMPLETE && wallJet.rays().stream()
                    .noneMatch(ray -> player.getBoundingBox().clip(ray.start(), ray.end()).isPresent()),
                    "Test setup put a deflected axis through the player");
            test.assertTrue(wallJet.players().size() == 1 && wallJet.players().getFirst().forceNewtons().y < 0,
                    "The thick deflected stream did not reach the player");
        } finally {
            level.getServer().getPlayerList().remove(player);
        }
        test.succeed();
    }

    static void exhaustRespondsToAtmosphere(GameTestHelper test) {
        var level = test.getLevel();
        var previous = AerolithApi.getFlightEnvironment(level);
        var previousWind = AerolithApi.getWind(level);
        var target = new BlockPos(7, 4, 5);
        test.setBlock(target, Blocks.STONE);
        Vec3 outlet = Vec3.atCenterOf(test.absolutePos(target.west(5)));
        var gravity = new FlightEnvironment.UniformGravity(new Vec3(0, -4, 0));
        var wind = new Vec3(1, 0, 0);
        try {
            AerolithApi.setFlightEnvironment(level, new FlightEnvironment(gravity, FlightEnvironment.Atmosphere.uniform(2), 850));
            AerolithApi.setWind(level, wind);
            var profile = new FlightEnvironment.Atmosphere(1.225, outlet.y, 20, outlet.y + 120);
            AerolithApi.setAtmosphere(level, profile);
            var env = AerolithApi.getFlightEnvironment(level);
            test.assertTrue(env.atmosphere().equals(profile)
                    && Math.abs(env.airDensityAt(outlet.add(0, 20, 0)) - 1.225 / Math.E) < 1e-12
                    && Math.abs(env.airDensityAt(outlet.add(0, 110, 0)) - 0.5 * 1.225 * Math.exp(-5.5)) < 1e-12
                    && env.airDensityAt(outlet.add(0, 120, 0)) == 0,
                    "The supplied density profile was not used");

            var jet = new ExhaustJet(outlet, EAST, .6, .35, 12, 50, 100, 1_800, 1_000);
            var air = AerolithApi.sampleWorldExhaust(level, jet);
            AerolithApi.setAirDensity(level, 0);
            var vacuumEnv = AerolithApi.getFlightEnvironment(level);
            test.assertTrue(vacuumEnv.airDensityAt(outlet) == 0 && vacuumEnv.atmosphere().referenceAltitude() == outlet.y
                    && vacuumEnv.atmosphere().scaleHeight() == 20 && vacuumEnv.gravity().equals(gravity)
                    && vacuumEnv.atmosphere().vacuumAltitude() == profile.vacuumAltitude()
                    && vacuumEnv.waterDensity() == 850 && AerolithApi.getWind(level).equals(wind),
                    "Changing density changed another part of the flight environment");
            var vacuum = AerolithApi.sampleWorldExhaust(level, jet);
            test.assertTrue(air.status() == ExhaustSample.Status.COMPLETE && vacuum.status() == ExhaustSample.Status.COMPLETE,
                    "Atmosphere comparison did not finish");
            var normal = air.rays().getFirst();
            var free = vacuum.rays().getFirst();
            test.assertTrue(normal.impact() != null && free.impact() != null && free.impact().forceNewtons().x > 0
                    && free.impact().depositedHeatingWatts() > 0, "Vacuum made the nozzle's own gas disappear");
            test.assertTrue(free.radiusMetersAtEnd() > normal.radiusMetersAtEnd()
                    && free.temperatureKelvinAtEnd() > normal.temperatureKelvinAtEnd(),
                    "The same nozzle did not expand more and retain heat farther in vacuum");
        } finally {
            AerolithApi.setFlightEnvironment(level, previous);
            AerolithApi.setWind(level, previousWind);
        }
        test.succeed();
    }

    private static Map<BlockPos, Double> directHeat(ExhaustSample sample) {
        var heat = new HashMap<BlockPos, Double>();
        for (var ray : sample.rays()) {
            if (ray.deflections() == 0 && ray.impact() != null) {
                heat.merge(ray.impact().block(), ray.impact().depositedHeatingWatts(), Double::sum);
            }
        }
        return heat;
    }

    private static ExhaustSample.Ray impactOn(ExhaustSample sample, BlockPos block, int deflections) {
        return sample.rays().stream().filter(ray -> ray.deflections() == deflections && ray.impact() != null
                && ray.impact().block().equals(block)).findFirst().orElse(null);
    }
}
