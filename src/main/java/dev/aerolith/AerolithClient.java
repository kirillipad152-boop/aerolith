package dev.aerolith;

import java.util.Optional;

import dev.aerolith.api.ExhaustVisual;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.client.event.EntityRenderersEvent;
import net.neoforged.neoforge.client.network.event.RegisterClientPayloadHandlersEvent;

@EventBusSubscriber(modid = Aerolith.ID, value = Dist.CLIENT)
public final class AerolithClient {
    private AerolithClient() {}

    public static Optional<ExhaustVisual> latestExhaustVisual() {
        return Optional.ofNullable(ExhaustOverlay.latest());
    }

    @SubscribeEvent
    public static void registerRenderers(EntityRenderersEvent.RegisterRenderers event) {
        event.registerEntityRenderer(Aerolith.CRAFT.get(), CraftRenderer::new);
    }

    @SubscribeEvent
    public static void registerPayloadHandlers(RegisterClientPayloadHandlersEvent event) {
        event.register(AirflowTelemetry.Sample.TYPE, (sample, context) -> AirflowOverlay.receive(sample));
        event.register(ExhaustTelemetry.Frame.TYPE, (frame, context) -> ExhaustOverlay.receive(frame));
        event.register(GasTelemetry.Frame.TYPE, (frame, context) -> GasOverlay.receive(frame));
    }
}
