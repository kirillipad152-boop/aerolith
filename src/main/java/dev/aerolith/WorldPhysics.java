package dev.aerolith;

import static dev.aerolith.api.CraftHandle.DEFAULT_FLIGHT_SPEED;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import com.google.common.util.concurrent.Uninterruptibles;
import dev.aerolith.api.AerolithEvents;
import dev.aerolith.api.Docking;
import dev.aerolith.api.MechanicalJoints;
import dev.aerolith.api.FlightEnvironment;
import dev.aerolith.api.FlightTelemetry;
import dev.aerolith.api.PhysicsSteps;
import dev.aerolith.api.WindSample;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.Mth;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.event.entity.EntityLeaveLevelEvent;
import net.neoforged.neoforge.event.level.ChunkEvent;
import net.neoforged.neoforge.event.level.LevelEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.tick.LevelTickEvent;
import org.joml.Quaternionf;

public final class WorldPhysics {
    static final int MAX_BODIES = 16_384;
    /** With as many crafts moving it pays to find out once who else is about. */
    private static final int MANY = 32;
    /** How often the terrain footprint of a sleeping craft is refreshed. */
    private static final int REST_CHECK_TICKS = 20;
    private static final Map<ServerLevel, WorldPhysics> LEVELS = new IdentityHashMap<>();

    private final ServerLevel level;
    private final FrictionConfig materials;
    private final Terrain terrain;
    private final CraftDocking docking = new CraftDocking(this);
    final CraftSections sections;
    private final Map<CraftEntity, Body> crafts = new LinkedHashMap<>();
    private final Long2ObjectOpenHashMap<Body> bodies = new Long2ObjectOpenHashMap<>();
    private final Map<ChunkPos, Integer> flightTickets = new HashMap<>();
    private final LinkedHashSet<Body> airWatches = new LinkedHashSet<>();
    private WorldCraftStorage storage;
    private long world;
    private static final ExecutorService STEPPER = Executors.newCachedThreadPool(task -> {
        Thread thread = new Thread(task, "aerolith-physics-step");
        thread.setDaemon(true);
        return thread;
    });
    private static final boolean SYNC = Boolean.getBoolean("aerolith.syncPhysics");
    private static final long GRACE_MS = 15;
    /** The worker owns the native world during a step; Java craft state is still owned by the server thread. */
    private Future<StepResult> flight;
    private StepResult landed;
    // Server-owned context of the sole in-flight (or collected, unapplied) result.
    private long stepSequence;
    private final StepHooks stepHooks = new StepHooks();
    private long lastAcceptedSequence, lastAcceptedSubmission, lastAcceptanceTick;
    private PhysicsSteps.Accepted lastAcceptedSnapshot;
    private long submittedGameTick;
    private Vec3 submittedWind;
    private FlightEnvironment submittedEnvironment;
    /** Test-only delay for this dimension's next few steps. */
    long testStepDelayMs;
    private int awake;
    private boolean failed;
    private Vec3 fixedWind = Vec3.ZERO;
    private boolean weatherWindEnabled;
    private boolean localWindEnabled, supportedWindSleep, localWindApplied, supportedWindSleepApplied;
    private static final double[] NO_LOCAL_WINDS = {};
    private Vec3 cachedWeatherWind;
    private long cachedWeatherWindTick;
    private FlightEnvironment environment = FlightEnvironment.NORMAL;
    private FlightEnvironment appliedEnvironment = FlightEnvironment.NORMAL;
    private long exhaustTick = Long.MIN_VALUE;
    private int exhaustSamples;
    private int exhaustRays;

    boolean claimExhaustSample(int rays) {
        long now = level.getGameTime();
        if (exhaustTick != now) {
            exhaustTick = now;
            exhaustSamples = 0;
            exhaustRays = 0;
        }
        if (exhaustSamples >= 16 || exhaustRays + rays > 600) return false;
        exhaustSamples++;
        exhaustRays += rays;
        return true;
    }

    private record StepResult(double[] moved, double[] samples) {}

    private record PoseStamp(long step, long sampled, long accepted, Vec3 wind, FlightEnvironment environment) {}

    private static final int TELEMETRY_INTEREST_STEPS = 20;
    private static final class TelemetryHistory {
        long watchThrough;
        Vec3 previousVelocity;
        Vec3 previousCenterOfMass; // Needed only for a spatially varying field.
        FlightTelemetry cached;

        void invalidate() {
            cached = null;
            previousVelocity = null;
            previousCenterOfMass = null;
        }

        void beforeApply(Body body, PoseStamp next) {
            invalidate();
            if (body.poseStamp == null || body.poseStamp.step + 1 != next.step || body.poseAsleep) return;
            previousVelocity = body.craft.comVelocity();
            if (next.environment.gravity() instanceof FlightEnvironment.PlanetGravity) {
                previousCenterOfMass = body.craft.worldCenterOfMass();
            }
        }
    }

    private static final class Body {
        final CraftEntity craft;
        Vec3 stepLocalWind;
        long id;
        boolean active = true;
        /** At rest in the engine: nothing about it can change until something outside touches it. */
        boolean asleep;
        boolean controlsDirty;
        long inputSequence;
        int inputCount;
        long checkAt;
        Terrain.Range ground;
        Map<ChunkPos, Terrain.Range> distantGround = Map.of();
        ChunkPos ticket;
        Grab grab;
        List<AirflowTelemetry.Load> airLoads = List.of();
        long airSampleAt = Long.MIN_VALUE;
        PoseStamp poseStamp;
        long invalidPoseThrough = Long.MIN_VALUE;
        boolean poseAsleep;
        TelemetryHistory telemetry;

        Body(CraftEntity craft) {
            this.craft = craft;
        }
    }

    private static final class Grab {
        final ServerPlayer player;
        final ItemStack staff;
        final Vec3 localPoint;
        final Quaternionf rotation;
        double distance;

        Grab(ServerPlayer player, ItemStack staff, CraftEditing.Target target, Quaternionf rotation) {
            this.player = player;
            this.staff = staff;
            this.localPoint = target.localHit();
            this.rotation = rotation;
            this.distance = Math.max(TowStaffItem.MIN_DISTANCE, target.pick().distance());
        }
    }

    private WorldPhysics(ServerLevel level) {
        this.level = level;
        this.sections = HullCollisions.sections(level);
        this.materials = new FrictionConfig();
        this.terrain = new Terrain(level, materials);
    }

    static WorldPhysics of(ServerLevel level) {
        return LEVELS.computeIfAbsent(level, WorldPhysics::new);
    }

    static void onLoad(LevelEvent.Load event) {
        if (event.getLevel() instanceof ServerLevel level) of(level);
    }

    static void onServerStarted(ServerStartedEvent event) {
        for (ServerLevel level : event.getServer().getAllLevels()) of(level).openStorage();
    }

    private void openStorage() {
        if (storage != null) return;
        storage = WorldCraftStorage.open(level);
        storage.restore(level, crafts.keySet());
    }

    private void markSavedStateChanged() {
        if (storage != null) storage.setDirty();
    }

    static void onChunkLoad(ChunkEvent.Load event) {
        setChunkAvailable(event, true);
    }

    static void onChunkUnload(ChunkEvent.Unload event) {
        setChunkAvailable(event, false);
    }

    private static void setChunkAvailable(ChunkEvent event, boolean loaded) {
        if (!(event.getLevel() instanceof ServerLevel level) || !(event.getChunk() instanceof LevelChunk chunk)) return;
        var server = level.getServer();
        if (server.isStopped()) return;
        try {
            server.executeIfPossible(() -> {
                if (server.isStopped()) return;
                WorldPhysics physics = LEVELS.get(level);
                if (physics != null) physics.terrain.chunkChanged(chunk.getPos(), loaded);
            });
        } catch (RejectedExecutionException stopping) {
            if (!server.isStopped()) throw stopping;
        }
    }

    static boolean chunkLoaded(ServerLevel level, BlockPos p) {
        return level.getChunkSource().getChunkNow(p.getX() >> 4, p.getZ() >> 4) != null;
    }

    void track(CraftEntity craft) {
        if (!crafts.containsKey(craft)) {
            crafts.put(craft, new Body(craft));
            markSavedStateChanged();
        }
    }

    static void onLeave(EntityLeaveLevelEvent event) {
        if (event.getLevel() instanceof ServerLevel level && event.getEntity() instanceof CraftEntity craft) {
            WorldPhysics physics = LEVELS.get(level);
            if (physics != null) {
                try {
                    physics.remove(physics.crafts.remove(craft));
                } catch (RuntimeException | LinkageError failure) {
                    physics.fail(failure);
                }
            }
        }
    }

    static void onTick(LevelTickEvent.Post event) {
        if (event.getLevel() instanceof ServerLevel level && level.tickRateManager().runsNormally()) {
            WorldPhysics physics = LEVELS.get(level);
            if (physics != null && physics.recovered()) {
                long start = Perf.begin();
                try {
                    HullCollisions.step(level, physics.awake >= MANY, physics::tick);
                } catch (RuntimeException | LinkageError failure) {
                    physics.fail(failure);
                }
                if (!physics.crafts.isEmpty()) Perf.end("server.physics", start);
            }
            for (ServerPlayer player : level.players()) CraftDeck.tickCoast(player);
        }
    }

    static void onUnload(LevelEvent.Unload event) {
        if (event.getLevel() instanceof ServerLevel level) {
            WorldPhysics physics = LEVELS.remove(level);
            if (physics != null) {
                physics.stepHooks.clear();
                physics.close();
            }
        }
    }

    boolean hasSpace() {
        return space() > 0;
    }

    int space() {
        return MAX_BODIES - crafts.size();
    }

    int craftCount() {
        return crafts.size();
    }

    java.util.List<dev.aerolith.api.CraftHandle> handles() {
        java.util.List<dev.aerolith.api.CraftHandle> out = new java.util.ArrayList<>(crafts.size());
        for (CraftEntity craft : crafts.keySet()) {
            if (!craft.isRemoved()) out.add(InternalApi.handle(craft));
        }
        return out;
    }

    FrictionConfig.Contact contact(BlockState state) {
        return materials.contact(state);
    }

    boolean isSimulated(CraftEntity craft) {
        Body body = crafts.get(craft);
        return !failed && body != null && body.id != 0 && body.active;
    }

    dev.aerolith.api.CraftMass massSnapshot(CraftEntity craft) {
        Body body = crafts.get(craft);
        PoseStamp stamp = !failed && body != null && body.id != 0 && body.active && !craft.anchored() ? body.poseStamp : null;
        var clock = stamp == null ? null : new dev.aerolith.api.CraftMass.PoseClock(stamp.step, stamp.sampled, stamp.accepted);
        return new dev.aerolith.api.CraftMass(craft.hull().mass, craft.extraMass(), craft.mass(),
                craft.localCom(), craft.worldCenterOfMass(), level.getGameTime(), clock);
    }

    FlightTelemetry flightTelemetry(CraftEntity craft) {
        Body body = crafts.get(craft);
        if (failed || body == null || body.id == 0 || !body.active || craft.anchored() || craft.isRemoved()) return null;
        if (body.telemetry == null) body.telemetry = new TelemetryHistory();
        TelemetryHistory history = body.telemetry;
        history.watchThrough = stepSequence + TELEMETRY_INTEREST_STEPS;
        PoseStamp stamp = body.poseStamp;
        if (stamp == null) return null;
        if (history.cached != null) return history.cached;
        Vec3 centerOfMass = craft.worldCenterOfMass();
        Vec3 velocity = craft.comVelocity();
        Vec3 properAcceleration = null;
        if (!body.poseAsleep && history.previousVelocity != null) {
            Vec3 gravity = stamp.environment.gravityAt(centerOfMass);
            if (history.previousCenterOfMass != null) {
                gravity = gravity.add(stamp.environment.gravityAt(history.previousCenterOfMass)).scale(0.5);
            }
            properAcceleration = velocity.subtract(history.previousVelocity).scale(1.0 / STEP_SECONDS).subtract(gravity);
        }
        double density = stamp.environment.airDensityAt(centerOfMass);
        WindSample wind = density == 0 ? WindSample.VACUUM : new WindSample(stamp.wind, density);
        Quaternionf rotation = craft.orientation(1f);
        history.cached = new FlightTelemetry(stamp.step, stamp.sampled, stamp.accepted, centerOfMass,
                new FlightTelemetry.Rotation(rotation.x, rotation.y, rotation.z, rotation.w),
                velocity, craft.angularVelocity(), properAcceleration, wind, body.poseAsleep);
        return history.cached;
    }

    private void invalidateTelemetry(Body body) {
        body.poseStamp = null;
        if (body.telemetry != null) body.telemetry.invalidate();
        // A step may be collected but not applied yet; its COM/velocity preceded this change.
        body.invalidPoseThrough = stepSequence;
    }

    static PhysicsSteps.Accepted latestAcceptedStep(ServerLevel level) {
        StepHooks.requireThread(level);
        var physics = LEVELS.get(level);
        if (physics == null || physics.lastAcceptedSequence == 0) return null;
        if (physics.lastAcceptedSnapshot == null) {
            physics.lastAcceptedSnapshot = new PhysicsSteps.Accepted(physics.lastAcceptedSequence,
                    physics.lastAcceptedSubmission, physics.lastAcceptanceTick);
        }
        return physics.lastAcceptedSnapshot;
    }

    static PhysicsSteps.Subscription listenBeforeStep(ServerLevel level, PhysicsSteps.Listener listener) {
        StepHooks.requireThread(level);
        var physics = LEVELS.get(level);
        if (physics == null) throw new IllegalStateException("Aerolith level is not loaded");
        return physics.stepHooks.listen(level, listener);
    }

    PhysicsSteps.Result acceptStepForce(CraftEntity craft, Vec3 force, Vec3 point, long sequence) {
        if (failed || world == 0) return PhysicsSteps.Result.ENGINE_UNAVAILABLE;
        Body body = crafts.get(craft);
        if (body == null || body.id == 0 || !body.active || craft.anchored() || craft.isRemoved()
                || craft.level() != level) return PhysicsSteps.Result.INACTIVE_BODY;
        if (body.inputSequence != sequence) {
            body.inputSequence = sequence;
            body.inputCount = 0;
        }
        if (body.inputCount >= PhysicsSteps.MAX_FORCES_PER_CRAFT) return PhysicsSteps.Result.BODY_LIMIT;
        try {
            // The worker is idle and the prior step was applied. Do not collect or wait on any future.
            if (force.x != 0 || force.y != 0 || force.z != 0) {
                double ix = force.x * STEP_SECONDS, iy = force.y * STEP_SECONDS, iz = force.z * STEP_SECONDS;
                if (point == null) NativePhysics.loadAtCenter(world, body.id, ix, iy, iz);
                else NativePhysics.loadAt(world, body.id, ix, iy, iz, point.x, point.y, point.z, false);
                body.asleep = false;
            }
            body.inputCount++;
            return PhysicsSteps.Result.APPLIED;
        } catch (RuntimeException | LinkageError error) {
            fail(error);
            return PhysicsSteps.Result.ENGINE_UNAVAILABLE;
        }
    }

    boolean betweenSteps() {
        return flight == null && landed == null;
    }

    /** Native pose and velocity with impulses issued since the last visible pose included. */
    double[] stagingState(CraftEntity craft) {
        Body body = crafts.get(craft);
        if (failed || world == 0 || body == null || body.id == 0 || !body.active) return null;
        // The layout is the same as the two-body port query; here only the first pose is consumed.
        collectStep();
        return NativePhysics.dockingState(world, body.id, body.id);
    }

    static boolean isDocked(ServerLevel level, CraftEntity craft) {
        WorldPhysics physics = LEVELS.get(level);
        return physics != null && physics.docking.hasDock(craft);
    }

    static boolean isLinked(ServerLevel level, CraftEntity craft) {
        WorldPhysics physics = LEVELS.get(level);
        return physics != null && physics.docking.contains(craft);
    }

    void requireDockingThread() {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Docking requires the level's server thread");
    }

    private Docking.Status dockingPreflight(CraftEntity first, Docking.Port firstPort,
            CraftEntity second, Docking.Port secondPort) {
        if (!CraftDocking.validPair(level, first, second)) return Docking.Status.INVALID_CRAFT;
        if (!CraftDocking.portInReach(first, firstPort) || !CraftDocking.portInReach(second, secondPort)) {
            return Docking.Status.PORT_OUTSIDE_HULL;
        }
        if (first.anchored() || second.anchored()) return Docking.Status.INACTIVE;
        if (docking.connected(first, second)) return Docking.Status.ALREADY_CONNECTED;
        return null;
    }

    Docking.Result tryDock(CraftEntity first, Docking.Port firstPort, CraftEntity second, Docking.Port secondPort,
            Docking.Limits limits) {
        requireDockingThread();
        var blocked = dockingPreflight(first, firstPort, second, secondPort);
        if (blocked != null) return CraftDocking.result(blocked, null, null);
        try {
            // Decisions may not use the published entity pose: the worker or a queued impulse could already have moved it.
            finishPoseBeforeHullEdit();
            // The post-step event can call add-ons that anchor, edit, dock or remove these craft.
            blocked = dockingPreflight(first, firstPort, second, secondPort);
            if (blocked != null) return CraftDocking.result(blocked, null, null);
            Body a = crafts.get(first), b = crafts.get(second);
            if (failed || world == 0) return CraftDocking.result(Docking.Status.ENGINE_UNAVAILABLE, null, null);
            if (a == null || b == null || a.id == 0 || b.id == 0 || !a.active || !b.active) {
                return CraftDocking.result(Docking.Status.INACTIVE, null, null);
            }
            double[] state = NativePhysics.dockingState(world, a.id, b.id);
            var sample = CraftDocking.measure(CraftDocking.Pose.nativeState(state, 0), firstPort,
                    CraftDocking.Pose.nativeState(state, 16), secondPort);
            Docking.Status status = CraftDocking.gate(sample, limits);
            if (status != Docking.Status.CAPTURED) return CraftDocking.result(status, sample, null);
            Vec3 midpoint = sample.firstPoint().lerp(sample.secondPoint(), 0.5);
            long id = NativePhysics.addDock(world, a.id, b.id, midpoint.x, midpoint.y, midpoint.z);
            wakeForDocking(first);
            wakeForDocking(second);
            return CraftDocking.result(status, sample, docking.add(first, second, id));
        } catch (RuntimeException | LinkageError failure) {
            fail(failure);
            return CraftDocking.result(Docking.Status.ENGINE_UNAVAILABLE, null, null);
        }
    }

    private MechanicalJoints.Status jointPreflight(CraftEntity a, Vec3 pa, CraftEntity b, Vec3 pb) {
        if (!CraftDocking.validPair(level, a, b)) return MechanicalJoints.Status.INVALID_CRAFT;
        if (!a.hull().localBounds.inflate(0.75).contains(pa) || !b.hull().localBounds.inflate(0.75).contains(pb)) {
            return MechanicalJoints.Status.ANCHOR_OUTSIDE_HULL;
        }
        if (a.anchored() || b.anchored()) return MechanicalJoints.Status.INACTIVE;
        return docking.connected(a, b) ? MechanicalJoints.Status.ALREADY_CONNECTED : null;
    }

    private static MechanicalJoints.Result refused(MechanicalJoints.Status status) {
        return new MechanicalJoints.Result(status, java.util.Optional.empty());
    }

    MechanicalJoints.Result tryAttachJoint(CraftEntity first, Vec3 pa, CraftEntity second, Vec3 pb,
            Vec3 localAxis, MechanicalJoints.Spec spec) {
        requireDockingThread();
        var blocked = jointPreflight(first, pa, second, pb);
        if (blocked != null) return refused(blocked);
        try {
            finishPoseBeforeHullEdit();
            blocked = jointPreflight(first, pa, second, pb); // callbacks can invalidate craft
            if (blocked != null) return refused(blocked);
            if (failed || world == 0) return refused(MechanicalJoints.Status.ENGINE_UNAVAILABLE);
            Body a = crafts.get(first), b = crafts.get(second);
            if (a == null || b == null || a.id == 0 || b.id == 0 || !a.active || !b.active) {
                return refused(MechanicalJoints.Status.INACTIVE);
            }
            double[] states = NativePhysics.dockingState(world, a.id, b.id);
            var poseA = CraftDocking.Pose.nativeState(states, 0);
            var poseB = CraftDocking.Pose.nativeState(states, 16);
            Vec3 worldA = poseA.origin().add(poseA.rotate(pa)), worldB = poseB.origin().add(poseB.rotate(pb));
            if (worldA.distanceToSqr(worldB) > 0.25*0.25) return refused(MechanicalJoints.Status.GAP_TOO_LARGE);
            if (poseA.pointVelocity(worldA).distanceToSqr(poseB.pointVelocity(worldB)) > 1.5*1.5
                    || poseA.spin().distanceToSqr(poseB.spin()) > 0.5*0.5) {
                return refused(MechanicalJoints.Status.MOVING_TOO_FAST);
            }
            Vec3 point = worldA.lerp(worldB, 0.5), axis = poseA.rotate(localAxis);
            int kind;
            double min, max, k = 0, c = 0;
            if (spec instanceof MechanicalJoints.Hinge h) {
                kind = h.limited() ? 1 : 0; min = h.lowerRadians(); max = h.upperRadians();
            } else {
                var suspension = (MechanicalJoints.Suspension) spec;
                kind = 2; min = suspension.lowerMeters(); max = suspension.upperMeters();
                k = suspension.stiffness(); c = suspension.damping();
            }
            long id = NativePhysics.addMechanicalJoint(world, a.id, b.id, kind, point.x, point.y, point.z,
                    axis.x, axis.y, axis.z, min, max, k, c);
            wakeForDocking(first);
            wakeForDocking(second);
            return new MechanicalJoints.Result(MechanicalJoints.Status.ATTACHED,
                    java.util.Optional.of(docking.addMechanical(first, second, id)));
        } catch (RuntimeException | LinkageError failure) {
            fail(failure);
            return refused(MechanicalJoints.Status.ENGINE_UNAVAILABLE);
        }
    }

    void releaseDock(long id, CraftEntity first, CraftEntity second) {
        if (world == 0) return;
        try {
            collectStep();
            NativePhysics.removeDock(world, id);
            wakeForDocking(first);
            wakeForDocking(second);
        } catch (RuntimeException | LinkageError failure) {
            fail(failure);
        }
    }

    private void wakeForDocking(CraftEntity craft) {
        Body body = crafts.get(craft);
        if (body != null) {
            body.asleep = false;
            body.checkAt = 0;
        }
    }

    boolean ready() {
        if (failed) return false;
        try {
            if (world == 0) world = NativePhysics.createWorld();
            return true;
        } catch (RuntimeException | LinkageError failure) {
            fail(failure);
            return false;
        }
    }

    boolean bind(CraftEntity craft) {
        if (!ready()) return false;
        try {
            attach(craft, crafts.computeIfAbsent(craft, Body::new));
            return true;
        } catch (RuntimeException | LinkageError failure) {
            fail(failure);
            return false;
        }
    }

    private void attach(CraftEntity craft, Body body) {
        if (body.id == 0) {
            collectStep();
            Hull hull = craft.hull();
            Hull.Colliders geometry = hull.colliders(materials);
            body.id = NativePhysics.addBodyWithCavities(world, craft.nativeState(), geometry.boxes(),
                    geometry.frictionCells(), hull.masses(), craft.extraParts(), hull.surfaces, hull.cavities);
            bodies.put(body.id, body);
            if (craft.flightSpeedLimit() != DEFAULT_FLIGHT_SPEED) {
                NativePhysics.setSpeedLimit(world, body.id, craft.flightSpeedLimit());
                Vec3 velocity = craft.comVelocity();
                double speed = velocity.length();
                if (speed > craft.flightSpeedLimit()) velocity = velocity.scale(craft.flightSpeedLimit() / speed);
                NativePhysics.setLinearVelocity(world, body.id, velocity.x, velocity.y, velocity.z);
            }
            body.asleep = false;
            body.active = !craft.anchored();
            if (!body.active) NativePhysics.setActive(world, body.id, false);
            body.controlsDirty = craft.throttle() != 0.0 || craft.flaps() != 0.0
                    || craft.controlPitch() != 0.0 || craft.controlYaw() != 0.0 || craft.controlRoll() != 0.0;
        }
    }

    boolean setLoadsChunks(CraftEntity craft, boolean enabled) {
        if (craft.loadsChunks() == enabled) return true;
        craft.recordLoadsChunks(enabled);
        Body body = crafts.get(craft);
        if (body != null) {
            body.checkAt = 0;
            setTicket(body, enabled && !craft.anchored() ? craft.chunkPosition() : null);
        }
        markSavedStateChanged();
        return true;
    }

    boolean setSpeedLimit(CraftEntity craft, double limit) {
        if (!Double.isFinite(limit) || limit < 0.0) {
            throw new IllegalArgumentException("flight speed limit must be finite and nonnegative");
        }
        if (craft.flightSpeedLimit() == limit) return true;
        Body body = crafts.get(craft);
        if (body != null && body.id != 0) {
            collectStep();
            NativePhysics.setSpeedLimit(world, body.id, limit);
            body.checkAt = 0;
        }
        craft.recordFlightSpeedLimit(limit);
        markSavedStateChanged();
        return true;
    }

    boolean setLinearVelocity(CraftEntity craft, Vec3 velocity) {
        if (!Double.isFinite(velocity.x) || !Double.isFinite(velocity.y) || !Double.isFinite(velocity.z)) {
            throw new IllegalArgumentException("flight velocity must be finite");
        }
        Body body = crafts.get(craft);
        if (craft.anchored() || craft.hull() == null || body == null
                || (body.id == 0 && (bodies.size() >= MAX_BODIES || !bind(craft)))) return false;
        double speed = Math.hypot(Math.hypot(velocity.x, velocity.y), velocity.z);
        if (speed > craft.flightSpeedLimit()) setSpeedLimit(craft, Math.min(speed, Double.MAX_VALUE));
        collectStep();
        NativePhysics.setLinearVelocity(world, body.id, velocity.x, velocity.y, velocity.z);
        invalidateTelemetry(body);
        body.asleep = false;
        return true;
    }

    void anchorChanged(CraftEntity craft, boolean anchored) {
        Body body = crafts.get(craft);
        if (body != null) {
            body.checkAt = 0;
            if (anchored) {
                setTicket(body, null);
                rebuild(craft);
            }
        }
        markSavedStateChanged();
    }

    /** Land the old body's pending pose before a high-speed edit replaces its native id. */
    void finishPoseBeforeHullEdit() {
        collectStep();
        applyLanded();
    }

    /** Re-registers a craft whose blocks changed; its pose and momentum are carried over from the craft entity. */
    void rebuild(CraftEntity craft) {
        Body body = crafts.get(craft);
        if (body == null || body.id == 0 || world == 0) return;
        try {
            detach(body);
            attach(craft, body);
        } catch (RuntimeException | LinkageError failure) {
            fail(failure);
        }
    }

    /**
     * Tells the engine that the mass added to a craft changed (see {@link CraftEntity#extraParts}). The colliders stay as they
     * are, the body keeps its pose and the velocity of each of its points, and a sleeping body is not woken. False when
     * the craft has no body yet: it will be built with the new mass.
     */
    boolean updateMass(CraftEntity craft) {
        Body body = crafts.get(craft);
        if (failed || world == 0 || body == null || body.id == 0) return false;
        try {
            collectStep();
            NativePhysics.setExtraMass(world, body.id, craft.extraParts());
            invalidateTelemetry(body);
            return true;
        } catch (RuntimeException | LinkageError failure) {
            fail(failure);
            return false;
        }
    }

    /** Applies a world-space impulse at a world-space point of an active craft; false when it cannot be applied. */
    boolean impulseAt(CraftEntity craft, Vec3 impulse, Vec3 point) {
        Body body = crafts.get(craft);
        if (failed || world == 0 || body == null || body.id == 0 || !body.active) return false;
        collectStep();
        NativePhysics.impulseAt(world, body.id, impulse.x, impulse.y, impulse.z, point.x, point.y, point.z);
        return true;
    }

    boolean impulse(CraftEntity craft, Vec3 impulse) {
        Body body = crafts.get(craft);
        if (failed || world == 0 || body == null || body.id == 0 || !body.active) return false;
        collectStep();
        NativePhysics.impulse(world, body.id, impulse.x, impulse.y, impulse.z);
        return true;
    }

    boolean centerLoad(CraftEntity craft, Vec3 impulse) {
        Body body = crafts.get(craft);
        if (failed || world == 0 || body == null || body.id == 0 || !body.active) return false;
        collectStep();
        NativePhysics.loadAtCenter(world, body.id, impulse.x, impulse.y, impulse.z);
        body.asleep = false;
        return true;
    }

    boolean wake(CraftEntity craft) {
        Body body = crafts.get(craft);
        if (failed || world == 0 || body == null || body.id == 0 || !body.active) return false;
        collectStep();
        NativePhysics.wake(world, body.id);
        body.asleep = false;
        body.checkAt = 0;
        return true;
    }

    boolean setThrottle(CraftEntity craft, double throttle) {
        if (!Double.isFinite(throttle) || throttle < 0.0 || throttle > 1.0) {
            throw new IllegalArgumentException("throttle must be in [0, 1]");
        }
        boolean changed = craft.throttle() != throttle;
        craft.recordThrottle(throttle);
        return controlsChanged(craft, changed);
    }

    boolean setControls(CraftEntity craft, double pitch, double yaw, double roll) {
        if (!Double.isFinite(pitch + yaw + roll)
                || pitch < -1.0 || pitch > 1.0 || yaw < -1.0 || yaw > 1.0 || roll < -1.0 || roll > 1.0) {
            throw new IllegalArgumentException("controls must be in [-1, 1]");
        }
        boolean changed = craft.controlPitch() != pitch || craft.controlYaw() != yaw || craft.controlRoll() != roll;
        craft.recordControls(pitch, yaw, roll);
        return controlsChanged(craft, changed);
    }

    boolean setFlaps(CraftEntity craft, double flaps) {
        if (!Double.isFinite(flaps) || flaps < 0.0 || flaps > 1.0) {
            throw new IllegalArgumentException("flaps must be in [0, 1]");
        }
        boolean changed = craft.flaps() != flaps;
        craft.recordFlaps(flaps);
        return controlsChanged(craft, changed);
    }

    /** Flight controls can be updated every tick by a mod without making it wait for the worker. */
    private boolean controlsChanged(CraftEntity craft, boolean changed) {
        Body body = crafts.get(craft);
        if (failed || world == 0 || body == null || body.id == 0) return false;
        body.controlsDirty |= changed;
        return true;
    }

    private void applyControls(Body body) {
        if (!body.controlsDirty) return;
        CraftEntity craft = body.craft;
        NativePhysics.setThrottle(world, body.id, craft.throttle());
        NativePhysics.setControls(world, body.id, craft.controlPitch(), craft.controlYaw(), craft.controlRoll());
        NativePhysics.setFlaps(world, body.id, craft.flaps());
        if (craft.throttle() > 0.0 && body.active && body.asleep) {
            NativePhysics.wake(world, body.id);
            body.asleep = false;
        }
        body.controlsDirty = false;
    }

    void staffInput(ServerPlayer player, TowStaffInput input) {
        ItemStack staff = TowStaffItem.held(player);
        if (!input.valid() || staff.isEmpty() || !player.isAlive() || player.level() != level || player.isPassenger()) return;
        if (!player.isCreative()) {
            if (input.action() != TowStaffInput.ADJUST) AssemblerItem.message(player, "staff_creative");
            return;
        }

        Body held = null;
        for (Body body : crafts.values()) {
            if (body.grab != null && body.grab.player == player) {
                if (body.grab.staff == staff && gripInRange(body)) held = body;
                else release(body);
                break;
            }
        }
        if (input.action() == TowStaffInput.ADJUST) {
            if (held != null) adjustGrip(held.grab, input);
            return;
        }
        if (held != null && input.action() == TowStaffInput.TOGGLE.action()) {
            release(held);
            AssemblerItem.message(player, "staff_released");
            return;
        }

        // The server picks the first reachable hull and its grip point, not a target sent by the client.
        var aimed = held == null ? TowStaffItem.aimed(player, 1f) : null;
        if (held == null && aimed == null) return;
        CraftEntity craft = held == null ? aimed.craft() : held.craft;
        if (craft.isRemoved() || craft.hull() == null) return;
        if (!craft.canEdit(player)) {
            AssemblerItem.message(player, "owner");
            return;
        }
        Body body = crafts.get(craft);
        if (input.action() == TowStaffInput.PIN.action()) {
            if (body != null) release(body);
            craft.setAnchored(!craft.anchored());
            AssemblerItem.message(player, craft.anchored() ? "staff_anchored" : "staff_unanchored");
            return;
        }
        if (failed || body == null || body.grab != null || body.id == 0
                || (!body.active && !craft.anchored()) || !level.isPositionEntityTicking(craft.blockPosition())
                || craft.isVehicle() || HullCollisions.standsOn(craft, player)) {
            AssemblerItem.message(player, "staff_unavailable");
            return;
        }
        craft.setAnchored(false);
        body.grab = new Grab(player, staff, aimed.target(), craft.orientation(1f));
        craft.setStaffGrip(player.getId(), body.grab.localPoint);
        AssemblerItem.message(player, "staff_hold");
    }

    private static void adjustGrip(Grab grab, TowStaffInput input) {
        grab.distance = Mth.clamp(grab.distance + input.distance(), TowStaffItem.MIN_DISTANCE, TowStaffItem.RANGE);
        float yaw = Mth.clamp(input.yaw(), -0.75f, 0.75f);
        float pitch = Mth.clamp(input.pitch(), -0.75f, 0.75f);
        if (yaw == 0 && pitch == 0) return;
        Vec3 right = Vec3.directionFromRotation(0f, grab.player.getYRot() + 90);
        Vec3 up = right.cross(grab.player.getViewVector(1)).normalize();
        grab.rotation.premul(new Quaternionf().rotateAxis(yaw, (float) up.x, (float) up.y, (float) up.z)
                .rotateAxis(pitch, (float) right.x, (float) right.y, (float) right.z)).normalize();
    }

    private static Vec3 gripPoint(Body body) {
        return body.craft.position().add(Hull.rotate(body.craft.orientation(1f), body.grab.localPoint));
    }

    private static boolean gripInRange(Body body) {
        double range = TowStaffItem.RANGE + 8;
        return body.grab.player.getEyePosition().distanceToSqr(gripPoint(body)) <= range * range;
    }

    private static void release(Body body) {
        if (body.grab == null) return;
        body.grab = null;
        body.craft.setStaffGrip(-1, Vec3.ZERO);
    }

    private void pull(CraftEntity craft, Body body, boolean simulated) {
        Grab grab = body.grab;
        ServerPlayer player = grab.player;
        if (!simulated || player.isRemoved() || !player.isAlive() || player.level() != level || !player.isCreative()
                || TowStaffItem.held(player) != grab.staff
                || !craft.canEdit(player) || player.isPassenger() || craft.isVehicle() || HullCollisions.standsOn(craft, player)) {
            release(body);
            return;
        }
        Vec3 point = gripPoint(body);
        Vec3 eye = player.getEyePosition();
        double range = TowStaffItem.RANGE + 8;
        if (eye.distanceToSqr(point) > range * range) {
            release(body);
            return;
        }
        // The grip closes on the cursor in about two ticks and follows it at up to 60 m/s.
        Vec3 velocity = eye.add(player.getViewVector(1).scale(grab.distance)).subtract(point).scale(10);
        if (velocity.lengthSqr() > 3600) velocity = velocity.normalize().scale(60);
        Vec3 gravity = environment.gravityAt(craft.worldCenterOfMass());
        Vec3 impulse = velocity.subtract(craft.comVelocity()).scale(0.9)
                .subtract(gravity.scale(STEP_SECONDS)).scale(craft.mass());
        Quaternionf rotation = grab.rotation;
        NativePhysics.staffPull(world, body.id, impulse.x, impulse.y, impulse.z, rotation.x, rotation.y, rotation.z, rotation.w);
    }

    private void remove(Body body) {
        if (body == null) return;
        markSavedStateChanged();
        setTicket(body, null);
        detach(body);
        claim(body, null);
        claimDistant(body, Map.of());
    }

    private void detach(Body body) {
        release(body);
        airWatches.remove(body);
        body.airLoads = List.of();
        body.airSampleAt = Long.MIN_VALUE;
        invalidateTelemetry(body);
        if (body.id != 0) {
            collectStep();
            docking.removeFor(body.craft);
            // A native failure during unlink can have already closed the world.
            bodies.remove(body.id);
            if (world != 0 && body.id != 0) NativePhysics.removeBody(world, body.id);
            body.id = 0;
        }
        body.checkAt = 0;
    }

    void watchAirLoads(CraftEntity craft) {
        Body body = crafts.get(craft);
        if (body != null && body.id != 0 && body.active && !failed && !craft.anchored() && airWatches.size() < 32) {
            airWatches.add(body);
        }
    }

    List<AirflowTelemetry.Load> recentAirLoads(CraftEntity craft) {
        Body body = crafts.get(craft);
        return body != null && body.id != 0 && body.active && !failed && !craft.anchored()
                && body.airSampleAt >= level.getGameTime() - 12 ? body.airLoads : List.of();
    }

    private void claim(Body body, Terrain.Range range) {
        if (Objects.equals(range, body.ground)) return;
        terrain.claim(body.ground, range);
        body.ground = range;
    }

    private void claimDistant(Body body, Map<ChunkPos, Terrain.Range> ranges) {
        for (var entry : ranges.entrySet()) {
            var prior = body.distantGround.get(entry.getKey());
            if (!entry.getValue().equals(prior)) terrain.claim(prior, entry.getValue());
        }
        for (var entry : body.distantGround.entrySet()) {
            if (!ranges.containsKey(entry.getKey())) terrain.claim(entry.getValue(), null);
        }
        body.distantGround = ranges;
    }

    /** A block of the world changed, on the server thread. */
    public static void blockChanged(ServerLevel level, BlockPos pos, BlockState old, BlockState now) {
        if (old == now || !level.getServer().isSameThread()) return;
        WorldPhysics physics = LEVELS.get(level);
        if (physics != null) physics.terrain.changed(pos);
    }

    /** A synchronous mutation may need this step's result later, without moving entities or invoking callbacks here. */
    private void collectStep() {
        if (flight == null) return;
        long start = Perf.begin();
        try {
            landed = Uninterruptibles.getUninterruptibly(flight);
        } catch (ExecutionException failure) {
            throw new CompletionException(failure.getCause());
        } finally {
            flight = null;
            Perf.end("server.wait", start);
        }
    }

    private boolean stepReady() {
        if (flight == null || flight.isDone()) return true;
        long start = Perf.begin();
        try {
            // Let a slightly late step finish to avoid a one-tick hitch, but never wait out an overloaded step here.
            flight.get(GRACE_MS, TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException late) {
            return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        } catch (ExecutionException failed) {
            return true; // collectStep propagates it.
        } finally {
            Perf.end("server.grace", start);
        }
    }

    private void tick() {
        openStorage();
        if (!crafts.isEmpty()) markSavedStateChanged();
        if (!stepReady()) {
            Perf.end("server.late", Perf.begin());
            return;
        }
        collectStep();
        applyLanded();
        for (var it = crafts.values().iterator(); it.hasNext();) {
            Body body = it.next();
            if (body.craft.isRemoved() || level.getEntity(body.craft.getId()) != body.craft) {
                remove(body);
                it.remove();
            }
        }
        if (crafts.isEmpty() && world == 0) return;
        if (!ready()) return;
        long now = level.getGameTime();
        // Plot changes can split or remove a craft. Don't settle them while iterating the craft registry.
        ArrayList<CraftEntity> pendingPlots = null;
        for (CraftEntity craft : crafts.keySet()) {
            if (craft.needsSettling() && !level.isPositionEntityTicking(craft.blockPosition())) {
                if (pendingPlots == null) pendingPlots = new ArrayList<>();
                pendingPlots.add(craft);
            }
        }
        if (pendingPlots != null) for (CraftEntity craft : pendingPlots) {
            if (!craft.isRemoved() && craft.hull() != null) craft.settle();
        }
        applyEnvironment();
        for (Body body : crafts.values()) {
            CraftEntity craft = body.craft;
            if (craft.isRemoved() || craft.hull() == null) {
                release(body);
                continue;
            }
            if (!body.asleep || !body.active || now >= body.checkAt || body.grab != null) {
                boolean awake = !craft.anchored();
                setTicket(body, awake && craft.loadsChunks() ? craft.chunkPosition() : null);
                if (awake) claimTerrain(body);
                else {
                    claim(body, null);
                    claimDistant(body, Map.of());
                }
                body.checkAt = now + REST_CHECK_TICKS;
                if (body.id == 0 && (awake || craft.anchored()) && bodies.size() < MAX_BODIES) attach(craft, body);
                if (body.id != 0 && body.active != awake) {
                    NativePhysics.setActive(world, body.id, awake);
                    body.active = awake;
                    body.asleep = false;
                }
            }
            if (body.id != 0 && craft.floodCompartments != null) {
                craft.floodCompartments.advance(level, craft, world, body.id, STEP_SECONDS, appliedEnvironment.waterDensity() > 0);
            }
            if (body.id != 0) applyControls(body);
            if (body.id != 0 && body.active) {
                craft.loads.apply(craft, world, body.id, body.asleep, environment);
                craft.applyPushes(world, body.id);
            }
            if (body.grab != null) pull(craft, body, body.id != 0 && body.active);
        }
        long terrainStart = Perf.begin();
        terrain.sync(world);
        Perf.end("server.terrain", terrainStart);
        if (bodies.isEmpty()) {
            awake = 0;
            return;
        }
        var border = level.getWorldBorder();
        // These bounds match Minecraft's saved entity coordinates; build height is not a flight boundary.
        NativePhysics.setFlightBounds(world, border.getMinX(), -20_000_000, border.getMinZ(),
                border.getMaxX(), 20_000_000, border.getMaxZ());
        long steppingWorld = world, delay = testStepDelayMs;
        Vec3 steppingWind = wind();
        stageLocalWind(steppingWind);
        long[] watches = airWatches.isEmpty() ? NativePhysics.NO_WATCHES : airWatches.stream().mapToLong(body -> body.id).toArray();
        airWatches.clear();
        stepHooks.beforeSubmit(level, this, stepSequence + 1, now);
        if (failed || world != steppingWorld) return; // A native load failure closed the world.
        stepSequence++;
        submittedGameTick = now;
        submittedWind = steppingWind;
        submittedEnvironment = appliedEnvironment;
        // Juno 0.1.0 hooks this exact submit(Callable) in tick() to apply pulls before the worker starts.
        flight = STEPPER.submit(() -> step(steppingWorld, steppingWind, delay, watches));
        if (SYNC) {
            collectStep();
            applyLanded();
        }
    }

    private static StepResult step(long world, Vec3 wind, long delay, long[] watches) {
        long start = Perf.begin();
        try {
            if (delay > 0) Thread.sleep(delay);
            if (watches.length == 0) return new StepResult(NativePhysics.step(world, wind.x, wind.y, wind.z), null);
            double[] data = NativePhysics.stepWithAirLoads(world, wind.x, wind.y, wind.z, watches);
            int split = 1 + (int) data[0];
            return new StepResult(Arrays.copyOfRange(data, 1, split), Arrays.copyOfRange(data, split, data.length));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrupted during the physics step", interrupted);
        } finally {
            Perf.end("server.native-step", start);
        }
    }

    private void applyLanded() {
        if (landed == null) return;
        double[] moved = landed.moved();
        double[] samples = landed.samples();
        landed = null;
        long now = level.getGameTime();
        if (samples != null) for (int i = 0; i < samples.length;) {
            Body body = bodies.get((long) samples[i++]);
            int count = (int) samples[i++];
            if (body == null) {
                i += count * 6;
                continue;
            }
            List<AirflowTelemetry.Load> loads = new ArrayList<>(count);
            for (int j = 0; j < count; j++, i += 6) {
                loads.add(new AirflowTelemetry.Load(new Vec3(samples[i], samples[i + 1], samples[i + 2]),
                        new Vec3(samples[i + 3], samples[i + 4], samples[i + 5])));
            }
            body.airLoads = loads;
            body.airSampleAt = now;
        }
        awake = moved.length / NativePhysics.RECORD;
        long applyStart = Perf.begin();
        PoseStamp sharedStamp = moved.length == 0 ? null
                : new PoseStamp(stepSequence, submittedGameTick, now, submittedWind, submittedEnvironment);
        for (int i = 0; i < moved.length; i += NativePhysics.RECORD) {
            Body body = bodies.get((long) moved[i]);
            if (body == null || body.craft.isRemoved()) continue;
            PoseStamp stamp = localWindApplied && body.stepLocalWind != null
                    ? new PoseStamp(stepSequence, submittedGameTick, now, body.stepLocalWind, submittedEnvironment)
                    : sharedStamp;
            body.asleep = moved[i + NativePhysics.RECORD - 1] != 0;
            body.checkAt = now + REST_CHECK_TICKS;
            // Non-watched bodies pay only for one shared stamp and a few primitive writes.
            boolean record = stamp.step > body.invalidPoseThrough;
            if (record && body.telemetry != null) {
                if (body.telemetry.watchThrough >= stamp.step) body.telemetry.beforeApply(body, stamp);
                else body.telemetry = null;
            }
            body.craft.applyNative(moved, i + 1);
            if (record && stamp.step > body.invalidPoseThrough) {
                body.poseAsleep = body.asleep;
                body.poseStamp = stamp;
            }
        }
        Perf.end("server.apply", applyStart);
        lastAcceptedSequence = stepSequence;
        lastAcceptedSubmission = submittedGameTick;
        lastAcceptanceTick = now;
        lastAcceptedSnapshot = null;
        AerolithEvents.dispatchPostStep(level);
    }

    private static final double STEP_SECONDS = PhysicsSteps.STEP_SECONDS;
    /** Clearance for terrain shapes extending outside their block. */
    private static final double TERRAIN_CLEARANCE = 1.25;
    private static final double SPIN_TRAVEL = DEFAULT_FLIGHT_SPEED * STEP_SECONDS;

    // Radius 3 means the current and neighbouring chunks become entity-ticking.
    private static final int FLIGHT_TICKET_RADIUS = 3;

    private void setTicket(Body body, ChunkPos next) {
        ChunkPos prior = body.ticket;
        if (Objects.equals(prior, next)) return;
        var chunks = level.getChunkSource();
        if (next != null && flightTickets.merge(next, 1, Integer::sum) == 1) {
            chunks.addTicketWithRadius(Aerolith.FLIGHT_TICKET.get(), next, FLIGHT_TICKET_RADIUS);
        }
        body.ticket = next;
        if (prior != null && flightTickets.merge(prior, -1, Integer::sum) == 0) {
            flightTickets.remove(prior);
            chunks.removeTicketWithRadius(Aerolith.FLIGHT_TICKET.get(), prior, FLIGHT_TICKET_RADIUS);
        }
    }

    /** Claims the terrain reachable this step without asking Minecraft to load any world chunks. */
    private void claimTerrain(Body body) {
        CraftEntity craft = body.craft;
        // An impulse or impact can start a stationary body turning this tick. Last tick's spin is not a bound, nor its speed:
        // a margin scaled by speed lets the first impulse carry a resting craft through a wall it never claimed.
        Vec3 c = craft.worldCenterOfMass();
        double sweep = Math.min(craft.flightSpeedLimit() * STEP_SECONDS, 100_000_000) + TERRAIN_CLEARANCE;
        double r = craft.hull().radius + sweep;
        AABB box = craft.getBoundingBox().inflate(sweep + SPIN_TRAVEL);
        double minX = Math.max(box.minX, c.x - r), maxX = Math.min(box.maxX, c.x + r);
        double minY = Math.max(box.minY, c.y - r), maxY = Math.min(box.maxY, c.y + r);
        double minZ = Math.max(box.minZ, c.z - r), maxZ = Math.min(box.maxZ, c.z + r);
        int x1 = tile(Mth.floor(minX)), x2 = tile(Mth.floor(maxX));
        int z1 = tile(Mth.floor(minZ)), z2 = tile(Mth.floor(maxZ));
        int y1 = Math.max(level.getMinY(), Mth.floor(minY));
        int y2 = Math.min(level.getMaxY(), Mth.floor(maxY));
        if (y1 <= y2 && ((long) x2 - x1 + 1) * ((long) z2 - z1 + 1) > 64) {
            claim(body, null);
            claimDistant(body, terrain.loadedColumns(x1, tile(y1), z1, x2, tile(y2), z2));
        } else {
            claimDistant(body, Map.of());
            claim(body, y1 > y2 ? null : new Terrain.Range(x1, tile(y1), z1, x2, tile(y2), z2));
        }
    }

    private static int tile(int block) {
        return Math.floorDiv(block, Terrain.TILE);
    }

    void wind(Vec3 value) {
        if (!(Math.abs(value.x) <= 1_000 && Math.abs(value.y) <= 1_000 && Math.abs(value.z) <= 1_000)) {
            throw new IllegalArgumentException("wind components must be in [-1000, 1000] m/s");
        }
        fixedWind = value;
        weatherWindEnabled(false);
    }

    void weatherWindEnabled(boolean enabled) {
        weatherWindEnabled = enabled;
        cachedWeatherWind = null;
    }

    boolean weatherWindEnabled() {
        return weatherWindEnabled;
    }

    Vec3 wind() {
        if (!weatherWindEnabled) return fixedWind;
        long tick = level.getGameTime();
        if (cachedWeatherWind == null || cachedWeatherWindTick != tick) {
            cachedWeatherWind = WeatherWind.velocity(level.getSeed(), level.dimension().identifier().hashCode(),
                    tick, level.getRainLevel(1.0F), level.getThunderLevel(1.0F));
            cachedWeatherWindTick = tick;
        }
        return cachedWeatherWind;
    }

    void localWindEnabled(boolean enabled) { localWindEnabled = enabled; }
    boolean localWindEnabled() { return localWindEnabled; }
    void supportedWindSleep(boolean enabled) { supportedWindSleep = enabled; }
    boolean supportedWindSleep() { return supportedWindSleep; }

    /** Called only between native steps. The worker sees a snapshot, never Minecraft world objects. */
    private void stageLocalWind(Vec3 ambient) {
        if (!localWindEnabled && !localWindApplied && supportedWindSleep == supportedWindSleepApplied) return;
        double[] rows = NO_LOCAL_WINDS;
        if (localWindEnabled) {
            var terrainView = new ExhaustFlow.LoadedTerrain(level);
            int n = 0;
            for (Body body : bodies.values()) {
                body.stepLocalWind = null;
                if (!body.active || body.craft.isRemoved()) continue;
                Vec3 local = LocalWind.sample(terrainView, appliedEnvironment, weatherWindEnabled,
                        body.craft.worldCenterOfMass(), ambient);
                if (local.equals(ambient)) continue;
                body.stepLocalWind = local;
                if (rows == NO_LOCAL_WINDS) rows = new double[4 * bodies.size()];
                rows[n++] = body.id; rows[n++] = local.x; rows[n++] = local.y; rows[n++] = local.z;
            }
            if (n != rows.length) rows = Arrays.copyOf(rows, n);
        }
        NativePhysics.setLocalWinds(world, supportedWindSleep, rows);
        localWindApplied = localWindEnabled;
        supportedWindSleepApplied = supportedWindSleep;
    }

    WindSample sampleWind(Vec3 position) {
        double density = environment.airDensityAt(position);
        return density == 0 ? WindSample.VACUUM : new WindSample(localWindEnabled
                ? LocalWind.sample(new ExhaustFlow.LoadedTerrain(level), environment, weatherWindEnabled, position, wind())
                : wind(), density);
    }

    void environment(FlightEnvironment value) {
        environment = value;
    }

    FlightEnvironment environment() {
        return environment;
    }

    private void applyEnvironment() {
        if (environment.equals(appliedEnvironment)) return;
        var atmosphere = environment.atmosphere();
        double[] config = {0, 0, 0, 0, 0, 0,
                atmosphere.density(), atmosphere.referenceAltitude(), atmosphere.scaleHeight(), environment.waterDensity(),
                atmosphere.vacuumAltitude()};
        switch (environment.gravity()) {
            case FlightEnvironment.UniformGravity uniform -> {
                config[1] = uniform.acceleration().x;
                config[2] = uniform.acceleration().y;
                config[3] = uniform.acceleration().z;
            }
            case FlightEnvironment.PlanetGravity planet -> {
                config[0] = 1;
                config[1] = planet.center().x;
                config[2] = planet.center().y;
                config[3] = planet.center().z;
                config[4] = planet.radius();
                config[5] = planet.surfaceAcceleration();
            }
        }
        NativePhysics.setEnvironment(world, config);
        appliedEnvironment = environment;
    }

    private static final int RETRY_TICKS = 100;
    private static final int MAX_RESTARTS = 5;
    private int restarts;
    private long failedAt;

    private void fail(Throwable failure) {
        failed = true;
        failedAt = level.getGameTime();
        Aerolith.LOG.error("Aerolith physics stopped in {}; craft entities and saved blocks are kept{}", level.dimension().identifier(),
                restarts < MAX_RESTARTS ? ", restarting in 5 seconds" : ", giving up after repeated failures", failure);
        close();
        // The native world is gone, so every craft must be registered again when it comes back.
        for (Body body : crafts.values()) {
            body.id = 0;
            invalidateTelemetry(body);
            body.active = true;
            body.asleep = false;
            body.checkAt = 0;
        }
        bodies.clear();
        terrain.reset();
        for (var player : level.players()) {
            if (player.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER)) {
                player.sendSystemMessage(net.minecraft.network.chat.Component.translatable("message.aerolith.physics_failed"));
            }
        }
    }

    /** True while the engine runs; after a failure it is restarted a few times, then left stopped. */
    private boolean recovered() {
        if (!failed) return true;
        if (restarts < MAX_RESTARTS && level.getGameTime() - failedAt >= RETRY_TICKS) {
            restarts++;
            failed = false;
            return true;
        }
        return false;
    }

    private void close() {
        lastAcceptedSequence = 0;
        lastAcceptedSnapshot = null;
        try {
            collectStep();
        } catch (CompletionException ignored) {
            // The world is being discarded; a failed step has no pose to keep.
        }
        landed = null;
        docking.clear();
        airWatches.clear();
        for (Body body : crafts.values()) {
            release(body);
            setTicket(body, null);
        }
        if (world != 0) {
            try {
                NativePhysics.destroyWorld(world);
            } catch (RuntimeException | LinkageError failure) {
                Aerolith.LOG.error("Cannot close Aerolith native world", failure);
            } finally {
                world = 0;
                appliedEnvironment = FlightEnvironment.NORMAL;
            }
        }
    }
}
