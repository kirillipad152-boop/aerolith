package dev.aerolith;

import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.BiFunction;

import dev.aerolith.api.AerolithApi;
import dev.aerolith.api.CraftHandle;
import dev.aerolith.api.ExhaustJet;
import dev.aerolith.api.ExhaustSample;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.core.BlockPos;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.EmptyBlockGetter;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.level.block.BreakBlockEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** Fixed test nozzle placed in front of the operator; thermal damage is explicitly opt-in. */
@EventBusSubscriber(modid = Aerolith.ID)
final class ExhaustTest {
    private static final double TICK_SECONDS = 0.05;
    private static final double HEAT_RETENTION = Math.exp(-TICK_SECONDS / 2);
    private static final int MAX_HEAT_TARGETS = 384;
    private static final Map<ServerPlayer, Demo> ACTIVE = new WeakHashMap<>();
    private record Demo(ServerLevel level, ExhaustJet jet, long until, Map<Target, Double> heat) {}
    private record Target(CraftHandle craft, BlockPos block, BlockState state) {}
    private record Load(Vec3 force, Vec3 weightedPoint, double weight) {
        Load merge(Load other) {
            return new Load(force.add(other.force), weightedPoint.add(other.weightedPoint), weight + other.weight);
        }
    }

    private ExhaustTest() {}

    static int start(CommandSourceStack source, double massFlow, double speed, double temperature, boolean destructive) {
        return start(source, (outlet, direction) ->
                new ExhaustJet(outlet, direction, .12, Math.toRadians(10), 24, massFlow, speed, temperature, 1_005), destructive);
    }

    static int startMerlin(CommandSourceStack source, boolean destructive) {
        return start(source, ExhaustJet::merlinVacuum, destructive);
    }

    private static int start(CommandSourceStack source, BiFunction<Vec3, Vec3, ExhaustJet> nozzle, boolean destructive) {
        if (!(source.getEntity() instanceof ServerPlayer player) || !player.connection.hasChannel(ExhaustTelemetry.Frame.TYPE)) {
            source.sendFailure(Component.translatable("message.aerolith.exhaust_requires_client"));
            return 0;
        }
        Vec3 direction = player.getViewVector(1);
        Vec3 outlet = player.getEyePosition().add(direction.scale(0.4));
        var level = player.level();
        var jet = nozzle.apply(outlet, direction);
        ACTIVE.put(player, new Demo(level, jet, level.getGameTime() + 1_200, destructive ? new HashMap<>() : null));
        source.sendSuccess(() -> Component.translatable("message.aerolith.exhaust_started" + (destructive ? "_break" : "")), false);
        return 1;
    }

    static int stop(CommandSourceStack source) {
        boolean stopped = source.getEntity() instanceof ServerPlayer player && ACTIVE.remove(player) != null;
        if (stopped) source.sendSuccess(() -> Component.translatable("message.aerolith.exhaust_stopped"), false);
        return stopped ? 1 : 0;
    }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        ACTIVE.entrySet().removeIf(entry -> {
            ServerPlayer player = entry.getKey();
            var demo = entry.getValue();
            var level = demo.level();
            long tick = level.getGameTime();
            if (player.isRemoved() || player.level() != level || tick >= demo.until()
                    || !Commands.LEVEL_GAMEMASTERS.check(player.permissions())
                    || player.position().distanceToSqr(demo.jet().outlet()) > 128 * 128) return true;
            if (demo.heat() != null) {
                demo.heat().replaceAll((target, joules) -> joules * HEAT_RETENTION);
                demo.heat().values().removeIf(joules -> joules < 100);
            }
            var sample = ExhaustFlow.sample(level, null, demo.jet(), player);
            if (sample.status() == ExhaustSample.Status.COMPLETE) {
                pushCrafts(sample);
                AerolithApi.affectPlayersWithExhaust(level, sample, demo.heat() != null);
                if (demo.heat() != null) ablate(player, demo, sample);
            }
            if ((tick & 3) == 0) AerolithApi.showExhaustOverlay(player, sample);
            return false;
        });
    }

    private static void pushCrafts(ExhaustSample sample) {
        var loads = new HashMap<Target, Load>();
        for (var ray : sample.rays()) {
            var hit = ray.impact();
            if (hit == null || hit.craft() == null) continue;
            double weight = hit.forceNewtons().length();
            if (!(weight > 0)) continue;
            loads.merge(new Target(hit.craft(), hit.block(), hit.state()),
                    new Load(hit.forceNewtons(), ray.end().scale(weight), weight), Load::merge);
        }
        // shortcut: collapse nearly parallel loads per block rather than filling the per-craft impulse queue.
        loads.forEach((target, load) -> target.craft().queueLoad(load.force().scale(TICK_SECONDS),
                load.weightedPoint().scale(1 / load.weight())));
    }

    private static void ablate(ServerPlayer player, Demo demo, ExhaustSample sample) {
        var touched = new HashMap<Target, ExhaustSample.Ray>();
        for (var ray : sample.rays()) {
            var hit = ray.impact();
            if (hit == null || hit.state().hasBlockEntity()) continue;
            double hardness = hit.state().getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            double energy = TICK_SECONDS * hit.depositedHeatingWatts();
            if (hardness < 0 || energy == 0) continue;
            var key = new Target(hit.craft(), hit.block(), hit.state());
            if (demo.heat().size() >= MAX_HEAT_TARGETS && !demo.heat().containsKey(key)) continue;
            touched.put(key, ray);
            demo.heat().merge(key, energy, Double::sum);
        }
        // shortcut: example hardness-to-energy mapping, not material thermochemistry; add-ons provide their own.
        demo.heat().entrySet().removeIf(entry -> {
            var target = entry.getKey();
            var ray = touched.get(target);
            if (ray == null) return false;
            double hardness = target.state().getDestroySpeed(EmptyBlockGetter.INSTANCE, BlockPos.ZERO);
            if (entry.getValue() < 1_000_000 * Math.max(.25, hardness)) return false;
            BlockPos worldPos = target.craft() == null ? target.block()
                    : BlockPos.containing(target.craft().localToWorld(Vec3.atLowerCornerOf(target.block())));
            if (demo.level().mayInteract(player, worldPos) && (target.craft() == null || target.craft().entity().canEdit(player))
                    && !NeoForge.EVENT_BUS.post(new BreakBlockEvent(demo.level(), worldPos, target.state(), player)).isCanceled()) {
                AerolithApi.breakExhaustBlock(demo.level(), sample, ray);
            }
            return true;
        });
    }

    @SubscribeEvent
    public static void stopping(ServerStoppingEvent event) { ACTIVE.clear(); }
}
