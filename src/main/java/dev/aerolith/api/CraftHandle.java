package dev.aerolith.api;

import java.util.UUID;

import javax.annotation.Nullable;
import dev.aerolith.CraftEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Quaternionf;

/**
 * Public handle for inspecting, editing, and controlling an assembled Aerolith {@link CraftEntity}.
 * Use on the thread that owns the level. Flight controls take effect on the next physics step.
 */
public interface CraftHandle {
    double DEFAULT_FLIGHT_SPEED = 80.0;

    int id();

    UUID uuid();

    @Nullable UUID owner();

    CraftEntity entity();

    Level level();

    boolean isValid();

    boolean isSimulated();

    Vec3 position();

    Vec3 centerOfMass();

    Quaternionf orientation();

    Vec3 linearVelocity();

    Vec3 angularVelocity();

    double speed();

    double spin();

    /**
     * Most recently accepted physics telemetry, or null on the client, before the next
     * valid pose is available, or for an inactive, removed, or unregistered craft. Does
     * not block the server thread. Sleeping bodies may not send new poses: check age
     * rather than assuming this call returns fresh data. Reading periodically (at least
     * once per second) enables the consecutive-frame load estimate without collecting
     * extra kinematics for crafts no add-on is watching.
     */
    @Nullable
    default FlightTelemetry flightTelemetry() { return null; }

    /** Total mass in kg: the blocks and everything put into them with {@link #setAdditionalMass}. */
    double mass();

    /** Mass of the blocks alone, in kg. */
    double blockMass();

    /** Mass that has been put into blocks with {@link #setAdditionalMass}, in kg. */
    double additionalMass();

    /** Mass put into the block at {@code localOffset}, in kg; zero if none. */
    double additionalMass(BlockPos localOffset);

    /**
     * Puts {@code kilograms} of extra mass into the solid block at {@code localOffset}, spread over its cell (server-only):
     * for fuel, cargo or ballast that comes and goes while the craft flies. Zero removes it. The center of mass, mass and
     * inertia follow at once without rebuilding the hull, the craft does not jump, and every point of it keeps its velocity.
     * Returns false and changes nothing if the block is not a solid block of this craft or the amount is not between 0 and
     * 100,000 kg. The added mass is saved with the craft, goes with the block when it is removed, and stays with the
     * blocks of a piece that breaks off. Each call takes tens of microseconds (measured: 22 us on a 216-block
     * craft, 37 us on a 13,824-block one), so change it a few times a second, not per block per tick; to change many blocks
     * at once use {@link #setAdditionalMasses}.
     */
    boolean setAdditionalMass(BlockPos localOffset, double kilograms);

    /** Replaces all the added mass in one step: blocks named get their amount, all others none (server-only). Same limits. */
    boolean setAdditionalMasses(java.util.Map<BlockPos, Double> kilogramsByBlock);

    double boundingRadius();

    /** Total volume (m³) of sealed interior air pockets inside the hull. */
    double sealedCavityVolume();

    AABB localBounds();

    int blockCount();

    @Nullable BlockState getBlockState(BlockPos localOffset);

    Vec3 localToWorld(Vec3 localPoint);

    Vec3 worldToLocal(Vec3 worldPoint);

    boolean isAnchored();

    void setAnchored(boolean anchored);

    /** Whether an unanchored craft requests nearby world chunks (server-side setting, off by default). */
    boolean loadsChunks();

    /** Enables or disables flight chunk loading for this craft; saved with the craft (server-only). */
    boolean setLoadsChunks(boolean enabled);

    /** Whether players riding this craft or on its fast vacuum deck request terrain normally (on by default). */
    boolean passengerChunkLoading();

    /**
     * Enables or suspends world chunk requests and terrain streaming for mounted players (server-only).
     * It also applies to players walking on the deck during fast vacuum flight and is independent of
     * {@link #setLoadsChunks(boolean)}. Call with {@code true} to resume terrain before landing.
     * Leaving the craft restores normal player loading. The setting is not saved.
     */
    boolean setPassengerChunkLoading(boolean enabled);

    /** The configured linear speed limit in m/s (server-side setting, defaults to 80). */
    double flightSpeedLimit();

    /** Sets the saved linear speed limit to any finite nonnegative value in m/s (server-only). */
    boolean setFlightSpeedLimit(double metersPerSecond);

    /**
     * Sets the world-space center-of-mass velocity in m/s for the next physics step (server-only).
     * Requires an unanchored craft. A faster request raises its limit automatically.
     * Actual motion is subject to drag, collisions, and the world's coordinate bounds.
     */
    boolean setLinearVelocity(Vec3 metersPerSecond);

    /** Wakes a sleeping body in the native physics engine (server-only). */
    boolean wake();

    /** Applies a world-space linear impulse (N·s) at the center of mass (server-only). */
    boolean applyImpulse(Vec3 impulse);

    /** Spreads a world-space impulse (N·s) across the next physics step at the moving center of mass (server-only). */
    boolean applyCenterLoad(Vec3 impulse);

    /** Applies a world-space impulse (N·s) at a world-space point (server-only). */
    boolean applyImpulseAt(Vec3 impulse, Vec3 worldPoint);

    /** Queues an impulse (N·s) at a world-space point, or returns false for an anchored/removed craft, invalid
     * arguments, full 64-entry queue, or wrong thread. True means enqueued, not applied: subsequent anchoring
     * or removal can discard a pending load. To target a specific native step, use {@link PhysicsSteps#listen(net.minecraft.server.level.ServerLevel, PhysicsSteps.Listener)}. */
    boolean queueLoad(Vec3 impulse, Vec3 worldPoint);

    /** Sets engine throttle in {@code [0.0, 1.0]} (server-only). */
    boolean setThrottle(double throttle);

    /** Sets flight control surfaces pitch/yaw/roll targets in {@code [-1.0, 1.0]} (server-only). */
    boolean setControls(double pitch, double yaw, double roll);

    /** Sets flap extension in {@code [0.0, 1.0]} (server-only). */
    boolean setFlaps(double flaps);

    /** Replaces or removes a block at {@code localOffset} in the craft plot and rebuilds if needed (server-only). */
    boolean setBlock(BlockPos localOffset, BlockState state);

    /** Breaks all remaining blocks with drops and removes this craft (server-only). */
    void dissolveWithDrops();
}
