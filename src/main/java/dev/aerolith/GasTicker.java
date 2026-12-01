package dev.aerolith;

import net.minecraft.server.level.ServerLevel;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

/** Ends each tick for the gas: groups the nozzles that asked during it and starts the steps that are due. */
@EventBusSubscriber(modid = Aerolith.ID)
final class GasTicker {
    private GasTicker() {}

    @SubscribeEvent
    public static void post(ServerTickEvent.Post event) {
        for (ServerLevel level : event.getServer().getAllLevels()) {
            var world = GasWorld.peek(level);
            if (world != null) world.flush();
        }
    }
}
