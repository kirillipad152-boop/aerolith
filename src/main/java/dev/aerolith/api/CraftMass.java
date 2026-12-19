package dev.aerolith.api;

import javax.annotation.Nullable;
import dev.aerolith.InternalApi;
import net.minecraft.world.phys.Vec3;

/** The server's instantaneous mass model, independently of whether the native worker has published a pose yet. */
public record CraftMass(double blockKilograms, double additionalKilograms, double totalKilograms,
        Vec3 localCenterOfMass, Vec3 worldCenterOfMass, long readGameTick, @Nullable PoseClock pose) {
    /** Clocks of the most recent valid native pose. Its age can be nonzero even if the mass just changed. */
    public record PoseClock(long step, long sampledGameTick, long acceptedGameTick) {}

    /**
     * No chunk loads, inventory scans, physics waits or telemetry watches. Blocks plus explicitly registered
     * ballast/cargo; not a scale for riders, loose fluid or unregistered inventory. Empty for a client,
     * removed/unbuilt craft. Call only on the server thread. Local positions use block centers at integers.
     */
    @Nullable
    public static CraftMass read(CraftHandle craft) {
        return craft == null ? null : InternalApi.massSnapshot(craft.entity());
    }
}
