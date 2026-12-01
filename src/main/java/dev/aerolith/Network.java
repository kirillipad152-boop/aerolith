package dev.aerolith;

import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;

/** Registers the packets between client and server. */
public final class Network {
    private Network() {}

    public static void register(RegisterPayloadHandlersEvent event) {
        var registrar = event.registrar("12");
        CraftClick.register(registrar);
        CraftDeckMove.register(registrar);
        TowStaffInput.register(registrar);
        CraftCrack.register(registrar);
        PlotSync.register(registrar);
        AirflowTelemetry.register(registrar.versioned("2").optional());
        ExhaustTelemetry.register(registrar.versioned("3").optional());
        GasTelemetry.register(registrar.versioned("4").optional());
    }
}
