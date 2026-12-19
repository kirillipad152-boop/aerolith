package dev.aerolith;

import java.util.Locale;

import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.blocks.BlockStateArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.core.Vec3i;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.event.RegisterCommandsEvent;

final class PhysicsCommands {
    private PhysicsCommands() {}

    static void register(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("aerolith")
                .then(Commands.literal("inspect").then(Commands.argument("craft", EntityArgument.entity()).executes(context -> {
                    if (!(EntityArgument.getEntity(context, "craft") instanceof CraftEntity craft) || craft.hull() == null) return unsuitable(context);
                    context.getSource().sendSuccess(() -> Component.translatable("message.aerolith.inspect",
                            craft.blocks().size(), format(craft.mass()), format(craft.speed()), format(craft.spin())), false);
                    return 1;
                })))
                .then(FloodCommands.command())
                .then(Commands.literal("mass").then(Commands.argument("craft", EntityArgument.entity()).executes(context -> {
                    if (!(EntityArgument.getEntity(context, "craft") instanceof CraftEntity craft)) return unsuitable(context);
                    var m = InternalApi.massSnapshot(craft);
                    if (m == null) return unsuitable(context);
                    var age = m.pose() == null ? Component.translatable("message.aerolith.pose_unknown") :
                            Component.translatable("message.aerolith.pose_age", Math.max(0, m.readGameTick() - m.pose().sampledGameTick()));
                    context.getSource().sendSuccess(() -> Component.translatable("message.aerolith.mass_readout",
                            format(m.totalKilograms()), format(m.blockKilograms()), format(m.additionalKilograms()),
                            coordinates(m.localCenterOfMass()), coordinates(m.worldCenterOfMass()), age), false);
                    return 1;
                }).then(Commands.literal("mark").executes(context -> {
                    var source = context.getSource();
                    if (!(EntityArgument.getEntity(context, "craft") instanceof CraftEntity craft)) return unsuitable(context);
                    var player = source.getPlayerOrException();
                    var m = InternalApi.massSnapshot(craft);
                    if (m == null || player.level() != craft.level()) return unsuitable(context);
                    var at = m.worldCenterOfMass();
                    // Private marker; do not broadcast coordinates/particles or claim to render through opaque hulls.
                    boolean sent = player.level().sendParticles(player, net.minecraft.core.particles.ParticleTypes.END_ROD,
                            false, false, at.x, at.y, at.z, 8, .015, .015, .015, .005);
                    if (!sent) { source.sendFailure(Component.translatable("message.aerolith.mass_marker_far")); return 0; }
                    source.sendSuccess(() -> Component.translatable("message.aerolith.mass_marker", coordinates(at)), false);
                    return 1;
                }))))
                .then(Commands.literal("assemble").requires(s -> net.minecraft.commands.Commands.LEVEL_GAMEMASTERS.check(s.permissions()))
                        .then(Commands.argument("from", BlockPosArgument.blockPos())
                                .then(Commands.argument("to", BlockPosArgument.blockPos()).executes(context -> {
                                    var source = context.getSource();
                                    // The console, command blocks and functions have no player of their own.
                                    net.minecraft.server.level.ServerPlayer player = source.getEntity() instanceof net.minecraft.server.level.ServerPlayer own
                                            ? own : net.neoforged.neoforge.common.util.FakePlayerFactory.getMinecraft(source.getLevel());
                                    return StructureTransfer.assemble(source.getLevel(), player,
                                            BlockPosArgument.getLoadedBlockPos(context, "from"),
                                            BlockPosArgument.getLoadedBlockPos(context, "to")) != null ? 1 : 0;
                                }))))
                .then(Commands.literal("dephysicalize").requires(s -> Commands.LEVEL_GAMEMASTERS.check(s.permissions()))
                        .then(Commands.argument("craft", EntityArgument.entity()).executes(PhysicsCommands::dephysicalize)))
                .then(Commands.literal("spawn").requires(s -> net.minecraft.commands.Commands.LEVEL_GAMEMASTERS.check(s.permissions()))
                        .then(Commands.argument("count", IntegerArgumentType.integer(1, WorldPhysics.MAX_BODIES))
                        .then(side("x").then(side("y").then(side("z").executes(context -> spawn(context, Blocks.OAK_PLANKS.defaultBlockState()))
                        .then(Commands.argument("block", BlockStateArgument.block(event.getBuildContext()))
                                .executes(context -> spawn(context, BlockStateArgument.getBlock(context, "block").getState()))))))))
                .then(Commands.literal("testflight").requires(s -> Commands.LEVEL_GAMEMASTERS.check(s.permissions()))
                        .executes(context -> FlightTest.start(context.getSource())))
                .then(Commands.literal("testexhaust").requires(s -> Commands.LEVEL_GAMEMASTERS.check(s.permissions()))
                        .executes(context -> ExhaustTest.start(context.getSource(), 20, 500, 1_000, false))
                        .then(Commands.literal("merlin").executes(context -> ExhaustTest.startMerlin(context.getSource(), false))
                                .then(Commands.literal("break").executes(context -> ExhaustTest.startMerlin(context.getSource(), true))))
                        .then(Commands.literal("break").executes(context -> ExhaustTest.start(context.getSource(), 20, 500, 1_000, true))
                                .then(exhaustParameters(true)))
                        .then(Commands.literal("stop").executes(context -> ExhaustTest.stop(context.getSource())))
                        .then(exhaustParameters(false)))
                .then(Commands.literal("perf").requires(s -> net.minecraft.commands.Commands.LEVEL_GAMEMASTERS.check(s.permissions()))
                        .executes(context -> {
                            context.getSource().sendSuccess(() -> Component.literal(Perf.report("server.")), false);
                            return 1;
                        })
                        .then(Commands.literal("reset").executes(context -> {
                            if (Bench.running()) {
                                context.getSource().sendFailure(Component.literal("Cannot reset server timers during a benchmark"));
                                return 0;
                            }
                            Perf.reset("server.");
                            return 1;
                        })))
                .then(Commands.literal("bench").requires(s -> net.minecraft.commands.Commands.LEVEL_GAMEMASTERS.check(s.permissions()))
                        .then(Commands.argument("crafts", com.mojang.brigadier.arguments.IntegerArgumentType.integer(1, WorldPhysics.MAX_BODIES))
                         .then(Commands.argument("side", com.mojang.brigadier.arguments.IntegerArgumentType.integer(2, Bench.MAX_SIDE))
                        .then(Commands.argument("ticks", com.mojang.brigadier.arguments.IntegerArgumentType.integer(20, 6000)).executes(context -> bench(context, false))
                        .then(Commands.literal("water").executes(context -> bench(context, true)))))))
                .then(windCommand()));
    }

    private static int dephysicalize(CommandContext<CommandSourceStack> context) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        if (!(EntityArgument.getEntity(context, "craft") instanceof CraftEntity craft)) return unsuitable(context);
        var source = context.getSource();
        var actor = source.getEntity() instanceof net.minecraft.server.level.ServerPlayer player ? player : null;
        var result = dev.aerolith.api.AerolithApi.tryDephysicalize(source.getLevel(), InternalApi.handle(craft), actor);
        if (result.succeeded()) {
            source.sendSuccess(() -> Component.translatable("message.aerolith.recovered"), false);
            return 1;
        }
        var message = Component.translatable("message.aerolith.dephysicalize." + result.status().name().toLowerCase(Locale.ROOT));
        if (result.position() != null) {
            var pos = result.position();
            message.append(Component.literal(" (" + pos.getX() + ", " + pos.getY() + ", " + pos.getZ() + ")"));
        }
        source.sendFailure(message);
        return 0;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> windCommand() {
        var command = Commands.literal("wind")
                .requires(s -> net.minecraft.commands.Commands.LEVEL_GAMEMASTERS.check(s.permissions()))
                .executes(context -> showWind(context, false))
                .then(windOption("local", true)).then(windOption("support", false))
                .then(Commands.literal("weather")
                        .then(Commands.literal("on").executes(context -> setWeatherWind(context, true)))
                        .then(Commands.literal("off").executes(context -> setWeatherWind(context, false))));
        return vector(command, 40.0, (context, value) -> {
            WorldPhysics.of(context.getSource().getLevel()).wind(value);
            return showWind(context, true);
        });
    }

    private static LiteralArgumentBuilder<CommandSourceStack> windOption(String name, boolean local) {
        var option = Commands.literal(name);
        for (boolean enabled : new boolean[]{true, false}) {
            option.then(Commands.literal(enabled ? "on" : "off").executes(c -> {
                var physics = WorldPhysics.of(c.getSource().getLevel());
                if (local) physics.localWindEnabled(enabled); else physics.supportedWindSleep(enabled);
                c.getSource().sendSuccess(() -> Component.translatable("message.aerolith.wind." + name
                        + (enabled ? "_on" : "_off")), true);
                return 1;
            }));
        }
        return option;
    }

    private static int setWeatherWind(CommandContext<CommandSourceStack> context, boolean enabled) {
        WorldPhysics.of(context.getSource().getLevel()).weatherWindEnabled(enabled);
        context.getSource().sendSuccess(() -> Component.translatable(
                enabled ? "message.aerolith.wind.weather_on" : "message.aerolith.wind.weather_off"), true);
        return showWind(context, false);
    }

    private static int showWind(CommandContext<CommandSourceStack> context, boolean broadcast) {
        var source = context.getSource();
        Vec3 value = WorldPhysics.of(source.getLevel()).wind();
        source.sendSuccess(() -> Component.translatable("message.aerolith.wind",
                format(value.x), format(value.y), format(value.z)), broadcast);
        return 1;
    }

    private static LiteralArgumentBuilder<CommandSourceStack> vector(LiteralArgumentBuilder<CommandSourceStack> branch, double limit,
            java.util.function.ToIntBiFunction<CommandContext<CommandSourceStack>, Vec3> apply) {
        return branch.then(Commands.argument("x", DoubleArgumentType.doubleArg(-limit, limit))
                .then(Commands.argument("y", DoubleArgumentType.doubleArg(-limit, limit))
                .then(Commands.argument("z", DoubleArgumentType.doubleArg(-limit, limit)).executes(context ->
                        apply.applyAsInt(context, new Vec3(DoubleArgumentType.getDouble(context, "x"),
                                DoubleArgumentType.getDouble(context, "y"), DoubleArgumentType.getDouble(context, "z")))))));
    }

    private static RequiredArgumentBuilder<CommandSourceStack, Double> exhaustParameters(boolean destructive) {
        return Commands.argument("massFlow", DoubleArgumentType.doubleArg(0.01, 1_000))
                .then(Commands.argument("speed", DoubleArgumentType.doubleArg(0.01, 5_000))
                .then(Commands.argument("temperature", DoubleArgumentType.doubleArg(0, 5_000))
                        .executes(context -> ExhaustTest.start(context.getSource(),
                                DoubleArgumentType.getDouble(context, "massFlow"), DoubleArgumentType.getDouble(context, "speed"),
                                DoubleArgumentType.getDouble(context, "temperature"), destructive))));
    }

    private static RequiredArgumentBuilder<CommandSourceStack, Integer> side(String name) {
        return Commands.argument(name, IntegerArgumentType.integer(1, CraftSpawner.MAX_SIDE));
    }

    private static int spawn(CommandContext<CommandSourceStack> context, BlockState state) {
        return CraftSpawner.start(context.getSource(), IntegerArgumentType.getInteger(context, "count"),
                new Vec3i(IntegerArgumentType.getInteger(context, "x"), IntegerArgumentType.getInteger(context, "y"),
                        IntegerArgumentType.getInteger(context, "z")), state);
    }

    private static int bench(CommandContext<CommandSourceStack> context, boolean water) {
        var source = context.getSource();
        int crafts = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(context, "crafts");
        int side = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(context, "side");
        int ticks = com.mojang.brigadier.arguments.IntegerArgumentType.getInteger(context, "ticks");
        if (!Bench.start(source.getLevel(), source.getPosition(), crafts, side, ticks, water, (ok, report) -> {
            Aerolith.LOG.info("\n{}", report);
            if (ok) source.sendSuccess(() -> Component.literal(report), false);
            else source.sendFailure(Component.literal(report));
        })) return 0;
        source.sendSuccess(() -> Component.literal("Benchmark started: " + ticks + " measured ticks"), false);
        return 1;
    }

    private static int unsuitable(CommandContext<CommandSourceStack> context) {
        context.getSource().sendFailure(Component.translatable("message.aerolith.not_craft"));
        return 0;
    }

    private static String coordinates(Vec3 v) {
        return String.format(Locale.ROOT, "(%.3f, %.3f, %.3f)", v.x, v.y, v.z);
    }

    private static String format(double n) {
        return String.format(Locale.ROOT, "%.1f", n);
    }
}
