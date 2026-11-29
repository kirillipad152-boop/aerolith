package dev.aerolith.api;

import java.util.Optional;

import dev.aerolith.AerolithClient;

/** Client-thread access for visual add-ons. Do not call from common or dedicated-server code. */
public final class AerolithClientApi {
    private AerolithClientApi() {}

    /**
     * Latest fresh exhaust frame sent to this client by {@link AerolithApi#showExhaustOverlay}.
     * Available even if the built-in overlay is hidden. A new frame replaces the previous one.
     */
    public static Optional<ExhaustVisual> latestExhaustVisual() {
        return AerolithClient.latestExhaustVisual();
    }
}
