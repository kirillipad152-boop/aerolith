package dev.aerolith;

import java.util.Locale;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import dev.aerolith.api.CraftFlooding;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.network.chat.Component;

/** Operator controls for a world builder. Positions supplied here are craft-local block offsets, not terrain. */
final class FloodCommands {
    private FloodCommands() {}

    static LiteralArgumentBuilder<CommandSourceStack> command() {
        var root = Commands.literal("flood").requires(s -> Commands.LEVEL_GAMEMASTERS.check(s.permissions()));
        var add = Commands.argument("craft", EntityArgument.entity()).then(Commands.argument("min", BlockPosArgument.blockPos())
                .then(Commands.argument("max", BlockPosArgument.blockPos()).then(Commands.argument("inlet", BlockPosArgument.blockPos())
                        .then(Commands.argument("rate", DoubleArgumentType.doubleArg(0.000001, 100)).executes(c -> act(c, "track"))))));
        root.then(Commands.literal("track").then(add));
        for (String name : new String[]{"status", "untrack", "pump"}) {
            var min = Commands.argument("min", BlockPosArgument.blockPos());
            if (name.equals("pump")) min.then(Commands.argument("volume", DoubleArgumentType.doubleArg(0.0, 256))
                    .executes(c -> act(c, name)));
            else min.executes(c -> act(c, name));
            root.then(Commands.literal(name).then(Commands.argument("craft", EntityArgument.entity()).then(min)));
        }
        return root;
    }

    private static int act(CommandContext<CommandSourceStack> c, String op) throws CommandSyntaxException {
        var src = c.getSource();
        if (!(EntityArgument.getEntity(c, "craft") instanceof CraftEntity craft)) {
            src.sendFailure(Component.translatable("message.aerolith.not_craft")); return 0;
        }
        var h = InternalApi.handle(craft);
        var min = BlockPosArgument.getBlockPos(c, "min");
        if (op.equals("track")) {
            boolean ok = CraftFlooding.track(h, min, BlockPosArgument.getBlockPos(c,"max"), BlockPosArgument.getBlockPos(c,"inlet"),
                    DoubleArgumentType.getDouble(c,"rate"));
            if (!ok) {
                src.sendFailure(Component.translatable("message.aerolith.flood_invalid")); return 0;
            }
        }
        var state = CraftFlooding.sample(h, min);
        if (state == null) {
            src.sendFailure(Component.translatable("message.aerolith.flood_missing")); return 0;
        }
        if (op.equals("pump")) {
            double volume = CraftFlooding.pump(h, min, DoubleArgumentType.getDouble(c,"volume"));
            src.sendSuccess(() -> Component.translatable("message.aerolith.flood_pumped", fmt(volume)), false);
        } else if (op.equals("untrack")) {
            CraftFlooding.untrack(h, min);
            src.sendSuccess(() -> Component.translatable("message.aerolith.flood_off"), false);
        } else {
            src.sendSuccess(() -> Component.translatable("message.aerolith.flood_status", fmt(state.floodedCubicMeters()),
                    fmt(state.capacityCubicMeters()), Component.translatable(state.openToExterior()
                            ? "message.aerolith.flood_open" : "message.aerolith.flood_sealed")), false);
        }
        return 1;
    }

    private static String fmt(double v) { return String.format(Locale.ROOT, "%.3f", v); }
}
