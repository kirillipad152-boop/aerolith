package dev.aerolith.api;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

import javax.annotation.Nullable;
import dev.aerolith.CraftEntity;
import dev.aerolith.InternalApi;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

/**
 * Primary public entry point for external mods integrating with Aerolith physics crafts.
 * Call level operations (including queries) on the thread that owns the level.
 */
public final class AerolithApi {
    private AerolithApi() {}

    /** Wraps an existing {@link CraftEntity} into its public {@link CraftHandle}, if valid. */
    public static Optional<CraftHandle> asCraft(@Nullable CraftEntity entity) {
        return entity == null ? Optional.empty() : Optional.of(InternalApi.handle(entity));
    }

    /** Looks up a craft entity by entity ID in {@code level}. */
    public static Optional<CraftHandle> getCraft(Level level, int entityId) {
        Objects.requireNonNull(level, "level");
        return level.getEntity(entityId) instanceof CraftEntity craft
                ? Optional.of(InternalApi.handle(craft))
                : Optional.empty();
    }

    /** Returns all tracked crafts in {@code level}. */
    public static List<CraftHandle> getCrafts(ServerLevel level) {
        Objects.requireNonNull(level, "level");
        return InternalApi.crafts(level);
    }

    /** Queries all active crafts intersecting {@code worldBox} using the 16x16x16 section spatial index. */
    public static List<CraftHandle> getCraftsInBox(Level level, AABB worldBox) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(worldBox, "worldBox");
        return InternalApi.craftsInBox(level, worldBox);
    }

    /** Casts an exact shape ray against all crafts along the path using the spatial section index. */
    public static Optional<CraftHit> raycast(
            Level level, Vec3 origin, Vec3 direction, double maxDistance, boolean includeFluids
    ) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(origin, "origin");
        Objects.requireNonNull(direction, "direction");
        if (direction.lengthSqr() < 1.0e-12 || maxDistance <= 0.0) return Optional.empty();
        return Optional.ofNullable(InternalApi.raycast(level, origin, direction.normalize(), maxDistance, includeFluids));
    }

    /** Assembles all connected or boxed blocks inside {@code [from, to]} into a physical craft. */
    public static Optional<CraftHandle> assemble(
            ServerLevel level, BlockPos from, BlockPos to, @Nullable ServerPlayer actor
    ) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(from, "from");
        Objects.requireNonNull(to, "to");
        return Optional.ofNullable(InternalApi.assemble(level, from, to, actor));
    }

    /** Flood-assembles face-connected solid blocks around {@code seed} within {@code range} blocks per axis. */
    public static Optional<CraftHandle> assembleConnected(
            ServerLevel level, BlockPos seed, int range, @Nullable ServerPlayer actor
    ) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(seed, "seed");
        if (range < 0) throw new IllegalArgumentException("range must be >= 0");
        return Optional.ofNullable(InternalApi.assembleConnected(level, seed, range, actor));
    }

    /** Programmatically creates a craft directly from local offset -> {@link BlockState} entries at {@code worldOrigin}. */
    public static Optional<CraftHandle> createFromBlocks(
            ServerLevel level, Map<BlockPos, BlockState> blocks, Vec3 worldOrigin, @Nullable UUID owner
    ) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(blocks, "blocks");
        Objects.requireNonNull(worldOrigin, "worldOrigin");
        if (blocks.isEmpty()) return Optional.empty();
        return Optional.ofNullable(InternalApi.createFromBlocks(level, blocks, worldOrigin, owner));
    }

    /**
     * Separates the specified craft-local cells into a second dynamic craft without changing their pose or
     * instantaneous world point velocities. Both pieces need a solid connected hull. Include any free liquid cells
     * that should move; neither piece may leave its liquid outside its hull bounds. Block data and added mass follow
     * the selected cells. Does not apply a separation impulse; a caller can apply paired impulses after the event.
     * The original keeps its handle and local coordinate frame. Empty means refused (invalid partition, busy or
     * occupied craft, a live docking link, protection veto, or insufficient capacity). Available only on the owning
     * Minecraft server thread.
     * Pass the player for player actions; null denotes a trusted server-side automation, not an anonymous player.
     */
    public static Optional<CraftHandle> stage(CraftHandle craft, java.util.Set<BlockPos> fragmentOffsets,
            @Nullable ServerPlayer actor) {
        return Optional.ofNullable(InternalApi.stage(Objects.requireNonNull(craft, "craft"),
                Objects.requireNonNull(fragmentOffsets, "fragmentOffsets"), actor));
    }

    /** Docks a near-stationary craft back into world blocks. */
    public static boolean disassemble(ServerLevel level, CraftHandle craft, @Nullable ServerPlayer actor) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(craft, "craft");
        return InternalApi.disassemble(level, craft, actor);
    }

    /**
     * Restores a parked craft to normal world blocks without the legacy assembler's position/orientation snapping.
     * Call on the server thread. The craft must be anchored, have no rider, be released from the tow staff,
     * and be upright within two degrees of a quarter-turn about Y. Each restored block center must be within
     * 0.125 blocks of its exact destination. Target cells and their neighbors must be loaded. Existing world cells,
     * including water, are never replaced. Supported block states are rotated, and block entity NBT/inventories are
     * kept. A craft with loose plot fluid or engine-only added mass is refused instead of discarding it.
     *
     * <p>As with {@link #disassemble}, the actor must have ownership or operator authority and pass world protection checks.
     * A null actor uses NeoForge's Minecraft fake player. Denials never consume the craft; the result can include the
     * offending world position. Vanilla placement and support rules still apply after conversion.
     */
    public static DephysicalizeResult tryDephysicalize(ServerLevel level, CraftHandle craft,
            @Nullable ServerPlayer actor) {
        return InternalApi.tryDephysicalize(Objects.requireNonNull(level, "level"),
                Objects.requireNonNull(craft, "craft"), actor);
    }

    /**
     * Preview two craft ports from the last published poses (server thread). Does not wait for physics or load chunks.
     * An empty result means the pair or a port is invalid, not that capture was refused by the speed/angle limits.
     */
    public static Optional<Docking.Sample> sampleDocking(ServerLevel level, CraftHandle first, Docking.Port firstPort,
            CraftHandle second, Docking.Port secondPort) {
        return Optional.ofNullable(InternalApi.sampleDocking(Objects.requireNonNull(level, "level"),
                Objects.requireNonNull(first, "first craft"), Objects.requireNonNull(firstPort, "first port"),
                Objects.requireNonNull(second, "second craft"), Objects.requireNonNull(secondPort, "second port")));
    }

    /**
     * Experimental capture on the server thread. Rechecks authoritative physics, so it can wait for an in-flight
     * physics step; use this for a capture request, not per-tick telemetry. Both craft must be active in the same level.
     * Neither pose is snapped or merged, and ordinary collisions stay enabled. The solver transfers momentum as it
     * constrains the pair after capture. An add-on owns port definitions, permissions, and any saved re-docking logic.
     */
    public static Docking.Result tryDockCrafts(ServerLevel level, CraftHandle first, Docking.Port firstPort,
            CraftHandle second, Docking.Port secondPort, Docking.Limits limits) {
        return InternalApi.tryDockCrafts(Objects.requireNonNull(level, "level"),
                Objects.requireNonNull(first, "first craft"), Objects.requireNonNull(firstPort, "first port"),
                Objects.requireNonNull(second, "second craft"), Objects.requireNonNull(secondPort, "second port"),
                Objects.requireNonNull(limits, "limits"));
    }

    /** True when the craft has at least one live fixed dock (a hinge or suspension alone is not a dock) (server thread). */
    public static boolean isDocked(CraftHandle craft) {
        return InternalApi.isDocked(Objects.requireNonNull(craft, "craft"));
    }

    /**
     * Moves a live, unanchored craft to a different dimension on the same server. Call on the server thread.
     * Release all joints before moving one craft to another level.
     * The destination pose is given by the world-space center of mass and orientation, with world-space velocities
     * in m/s and rad/s. The saved speed limit is raised if needed for the requested linear velocity;
     * normal physics limits otherwise apply. The caller chooses a clear arrival site.
     *
     * <p>The craft, its plot, and its supported riding tree keep their identities. Connected server players may ride
     * directly or through {@link CraftTransferPassenger} entities. Unmounted deck occupants are not moved.
     * Returns empty for unsupported passengers, an invalid craft or destination, or a destination veto; in those cases
     * the craft and its riders stay in the source dimension. Travel and join vetoes run before any entity moves, so
     * join listeners should use the event's destination level. Listeners must not otherwise relocate the riding tree.
     */
    public static Optional<CraftHandle> transferCraft(CraftHandle craft, ServerLevel destination, Vec3 centerOfMass,
            Vec3 linearVelocity, Quaternionf orientation, Vec3 angularVelocity) {
        return Optional.ofNullable(InternalApi.transferCraft(Objects.requireNonNull(craft, "craft"),
                Objects.requireNonNull(destination, "destination"), Objects.requireNonNull(centerOfMass, "centerOfMass"),
                Objects.requireNonNull(linearVelocity, "linearVelocity"),
                Objects.requireNonNull(orientation, "orientation"), Objects.requireNonNull(angularVelocity, "angularVelocity")));
    }

    /**
     * Moves a free, simulated craft and its mount tree within the same level. Call from a post-step listener,
     * before another step is in flight. The new origin corresponds to {@link CraftHandle#position()}; the
     * world-space rotation delta turns the hull and both velocities. Requires a clear, loaded arrival site.
     * The old tow grip is released on success only. Returns false without moving if the craft or destination is unavailable.
     */
    public static boolean relocateCraft(CraftHandle craft, Vec3 origin, Quaternionf turn) {
        return dev.aerolith.CraftTransfer.relocate(craft.entity(), origin, turn);
    }

    /** Sets fixed dimension wind in m/s and switches off automatic weather wind. */
    public static void setWind(ServerLevel level, Vec3 windMetersPerSecond) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(windMetersPerSecond, "windMetersPerSecond");
        InternalApi.setWind(level, windMetersPerSecond);
    }

    /** Returns the current dimension-wide wind in m/s, without applying the local atmosphere. */
    public static Vec3 getWind(ServerLevel level) {
        Objects.requireNonNull(level, "level");
        return InternalApi.getWind(level);
    }

    /**
     * Enables dimension-wide wind driven by Minecraft rain and thunder, with smooth gusts.
     * Disabling it restores the last fixed wind (zero by default). This setting is off by default
     * and not persisted; reapply it on level load if desired.
     */
    public static void setWeatherWindEnabled(ServerLevel level, boolean enabled) {
        InternalApi.setWeatherWindEnabled(Objects.requireNonNull(level, "level"), enabled);
    }

    /** Returns whether automatic weather wind is enabled in this dimension. */
    public static boolean isWeatherWindEnabled(ServerLevel level) {
        return InternalApi.isWeatherWindEnabled(Objects.requireNonNull(level, "level"));
    }

    /** Opt-in loaded-terrain shelter for craft and API samples, once per accepted step at craft COM.
     * Weather is projected onto the local gravity tangent; fixed wind retains its direction. Not persisted. */
    public static void setLocalWindEnabled(ServerLevel level, boolean enabled) {
        InternalApi.setLocalWindEnabled(Objects.requireNonNull(level,"level"), enabled);
    }
    public static boolean isLocalWindEnabled(ServerLevel level) {
        return InternalApi.isLocalWindEnabled(Objects.requireNonNull(level,"level"));
    }
    /** Opt-in: keep a sleeping dry hull resting only when its four static contacts can balance
     * the wind force and torque. Unsupported and marginal cases use the normal wake path. Not persisted. */
    public static void setSupportedWindSleep(ServerLevel level, boolean enabled) {
        InternalApi.setSupportedWindSleep(Objects.requireNonNull(level,"level"), enabled);
    }
    public static boolean isSupportedWindSleep(ServerLevel level) {
        return InternalApi.isSupportedWindSleep(Objects.requireNonNull(level,"level"));
    }

    /**
     * Samples ambient wind and density at a finite world position. In vacuum the sampled wind is zero.
     * Does not load chunks. Use this on the server thread before an add-on starts an in-game launch.
     */
    public static WindSample sampleWind(ServerLevel level, Vec3 worldPosition) {
        Objects.requireNonNull(level, "level");
        Objects.requireNonNull(worldPosition, "worldPosition");
        if (!Double.isFinite(worldPosition.x) || !Double.isFinite(worldPosition.y) || !Double.isFinite(worldPosition.z)) {
            throw new IllegalArgumentException("Wind sample position must be finite");
        }
        return InternalApi.sampleWind(level, worldPosition);
    }

    /** Sets the dimension's craft environment for the next physics step. Reapply it when the level is loaded. */
    public static void setFlightEnvironment(ServerLevel level, FlightEnvironment environment) {
        InternalApi.setFlightEnvironment(Objects.requireNonNull(level, "level"), Objects.requireNonNull(environment, "environment"));
    }

    /** Returns the dimension's current craft environment. The default is {@link FlightEnvironment#NORMAL}. */
    public static FlightEnvironment getFlightEnvironment(ServerLevel level) {
        return InternalApi.getFlightEnvironment(Objects.requireNonNull(level, "level"));
    }

    /** Replaces only the atmosphere profile, without changing gravity, water density or wind. Call on the level thread. */
    public static void setAtmosphere(ServerLevel level, FlightEnvironment.Atmosphere atmosphere) {
        var current = getFlightEnvironment(level);
        setFlightEnvironment(level, new FlightEnvironment(current.gravity(), atmosphere, current.waterDensity()));
    }

    /**
     * Sets the air density in kg/m³ at the atmosphere's reference altitude, preserving its altitude and scale height.
     * Zero is a vacuum and does not change gravity. Use {@link #setAtmosphere} to replace the entire profile.
     */
    public static void setAirDensity(ServerLevel level, double kilogramsPerCubicMeter) {
        var current = getFlightEnvironment(level);
        var profile = current.atmosphere();
        setFlightEnvironment(level, new FlightEnvironment(current.gravity(),
                new FlightEnvironment.Atmosphere(kilogramsPerCubicMeter, profile.referenceAltitude(),
                        profile.scaleHeight(), profile.vacuumAltitude()),
                current.waterDensity()));
    }

    /**
     * Experimental near-field nozzle sampling. Call on the server thread, at most once per nozzle per tick.
     * Returns geometric rays and incident loads in SI units. Does not apply force, transfer heat or load terrain.
     */
    public static ExhaustSample sampleExhaust(ServerLevel level, CraftHandle source, ExhaustJet jet) {
        return InternalApi.sampleExhaust(Objects.requireNonNull(level, "level"),
                Objects.requireNonNull(source, "source"), Objects.requireNonNull(jet, "jet"));
    }

    /**
     * Advances the gas simulation around a nozzle by one tick and returns what it found. Call once per game tick, on the
     * server thread, for every nozzle that is firing, with the same {@code key} each time (any object that identifies the
     * nozzle). A zero-mass-flow jet stops that key immediately, as does {@link #forgetGas}. Calls may be staggered:
     * after eight game ticks without a call there is no further injection. The jet is given as
     * for {@link #sampleExhaust}; for a nozzle on a craft, pass the craft as {@code source}.
     *
     * <p>The local grid follows firing nozzles, sees loaded terrain and nearby craft as walls, and has a time budget per
     * level ({@link #setGasBudgetMillis}). When a fresh sample is unavailable the result has status
     * {@link GasSample.Status#BUDGET_EXHAUSTED}. Simulation does not break or apply loads to blocks.
     */
    public static GasSample simulateGas(ServerLevel level, @Nullable CraftHandle source, Object key, ExhaustJet jet) {
        return InternalApi.simulateGas(Objects.requireNonNull(level, "level"), source, Objects.requireNonNull(key, "key"),
                Objects.requireNonNull(jet, "jet"));
    }

    /**
     * Stops injection for this key immediately without deleting a shared gas field. Residual gas can move, vent and
     * cool briefly under the same budget, without returning old nozzle loads. Call on the server thread.
     */
    public static void forgetGas(ServerLevel level, Object key) {
        InternalApi.forgetGas(Objects.requireNonNull(level, "level"), Objects.requireNonNull(key, "key"));
    }

    /** Sets how many milliseconds of gas simulation one level may spend in a tick; default 8. Zero turns it off. */
    public static void setGasBudgetMillis(double milliseconds) {
        InternalApi.setGasBudgetMillis(milliseconds);
    }

    /** What the gas simulation of a level is costing: the number of nozzles, last tick's time and the limit. */
    /**
     * Sprays water from a deluge nozzle for this tick: at {@code position}, along {@code direction}, {@code kgPerSecond} of
     * it, in a cone of {@code halfAngleRadians} up to {@code rangeMeters} (at most 64) or the first solid. Call it every tick
     * the valve is open. The water acts on the gas simulation of the box it points into, while that box has firing nozzles:
     * in hot gas it evaporates, takes its latent heat (about 2.6 MJ per kilogram) from the gas, and leaves steam; the heat
     * the gas then carries to walls is smaller by that much. It is not drawn from anywhere: the caller decides what a
     * kilogram costs. A flow of zero or less stops the spray.
     */
    public static void sprayWater(ServerLevel level, Object key, Vec3 position, Vec3 direction, double kgPerSecond,
                                  double halfAngleRadians, double rangeMeters) {
        InternalApi.sprayWater(Objects.requireNonNull(level, "level"), Objects.requireNonNull(key, "key"),
                Objects.requireNonNull(position, "position"), Objects.requireNonNull(direction, "direction"),
                kgPerSecond, halfAngleRadians, rangeMeters);
    }

    /** Stops a spray started with {@link #sprayWater}; harmless if there is none. */
    public static void stopWater(ServerLevel level, Object key) {
        InternalApi.stopWater(Objects.requireNonNull(level, "level"), Objects.requireNonNull(key, "key"));
    }

    public static GasStats gasStats(ServerLevel level) {
        return InternalApi.gasStats(Objects.requireNonNull(level, "level"));
    }

    /** Samples a fixed world-space nozzle using the same rules as {@link #sampleExhaust(ServerLevel, CraftHandle, ExhaustJet)}. */
    public static ExhaustSample sampleWorldExhaust(ServerLevel level, ExhaustJet jet) {
        return InternalApi.sampleExhaust(Objects.requireNonNull(level, "level"), null, Objects.requireNonNull(jet, "jet"));
    }

    /**
     * Publishes a current sample to one nearby client, for its optional debug overlay or visual add-ons.
     * A newer frame replaces it. This does not require the player's built-in overlay to be enabled.
     */
    public static boolean showExhaustOverlay(ServerPlayer observer, ExhaustSample sample) {
        return InternalApi.showExhaustOverlay(Objects.requireNonNull(observer, "observer"), Objects.requireNonNull(sample, "sample"));
    }

    /**
     * Ablates a still-matching hit block without drops. The add-on decides what thermal dose warrants removal.
     * Only a complete sample from this dimension and tick is accepted. Unbreakable blocks, block entities and
     * unloaded terrain are never removed by this helper. Call on the server thread.
     */
    public static boolean breakExhaustBlock(ServerLevel level, ExhaustSample sample, ExhaustSample.Ray ray) {
        return InternalApi.breakExhaustBlock(Objects.requireNonNull(level, "level"), Objects.requireNonNull(sample, "sample"),
                Objects.requireNonNull(ray, "ray"));
    }

    /**
     * Applies capped knockback and, if enabled, Minecraft fire damage to exposed players in a complete current sample.
     * Call once for each firing nozzle per tick on the server thread. Add-ons control when damage is permitted.
     * Returns the number of eligible players in the sample.
     */
    public static int affectPlayersWithExhaust(ServerLevel level, ExhaustSample sample, boolean heatDamage) {
        return InternalApi.affectPlayersWithExhaust(Objects.requireNonNull(level, "level"),
                Objects.requireNonNull(sample, "sample"), heatDamage);
    }

    /** Number of loaded crafts tracked in {@code level}'s physics world. */
    public static int getCraftCount(ServerLevel level) {
        Objects.requireNonNull(level, "level");
        return InternalApi.craftCount(level);
    }

    /** Remaining body slots available before reaching the dimension body cap. */
    public static int getRemainingCapacity(ServerLevel level) {
        Objects.requireNonNull(level, "level");
        return InternalApi.remainingCapacity(level);
    }
}
