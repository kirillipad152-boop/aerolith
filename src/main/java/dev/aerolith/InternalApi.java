package dev.aerolith;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.annotation.Nullable;
import dev.aerolith.api.BlockPhysicsProperties;
import dev.aerolith.api.CraftHandle;
import dev.aerolith.api.CraftHit;
import dev.aerolith.api.DephysicalizeResult;
import dev.aerolith.api.Docking;
import dev.aerolith.api.MechanicalJoints;
import dev.aerolith.api.ExhaustJet;
import dev.aerolith.api.ExhaustSample;
import dev.aerolith.api.GasSample;
import dev.aerolith.api.GasStats;
import dev.aerolith.api.PhysicsSteps;
import dev.aerolith.api.FlightEnvironment;
import dev.aerolith.api.FlightTelemetry;
import dev.aerolith.api.WindSample;
import dev.aerolith.api.SurfacePreset;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.common.util.FakePlayerFactory;
import org.joml.Quaternionf;

/**
 * Internal bridge backing {@code dev.aerolith.api}. External mods should use classes under {@code dev.aerolith.api}.
 */
public final class InternalApi {
    private InternalApi() {}

    public static CraftHandle handle(CraftEntity craft) {
        return new Handle(craft);
    }

    @Nullable
    public static dev.aerolith.api.CraftMass massSnapshot(CraftEntity craft) {
        if (craft == null || !(craft.level() instanceof ServerLevel level)) return null;
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Mass readout requires the server thread");
        if (craft.isRemoved() || craft.hull() == null) return null;
        return WorldPhysics.of(level).massSnapshot(craft);
    }

    @Nullable public static PhysicsSteps.Accepted latestAcceptedStep(ServerLevel level) {
        return WorldPhysics.latestAcceptedStep(level);
    }

    public static PhysicsSteps.Subscription listenBeforeStep(ServerLevel level,
            PhysicsSteps.Listener listener) {
        return WorldPhysics.listenBeforeStep(level, listener);
    }

    public static List<CraftHandle> crafts(ServerLevel level) {
        return WorldPhysics.of(level).handles();
    }

    public static List<CraftHandle> craftsInBox(Level level, AABB box) {
        CraftSections sections = HullCollisions.sectionsIfPresent(level);
        if (sections == null) return List.of();
        List<CraftHandle> out = new ArrayList<>();
        sections.forEachNear(box, craft -> {
            if (!craft.isRemoved() && craft.getBoundingBox().intersects(box)) {
                out.add(handle(craft));
            }
        });
        return out;
    }

    @Nullable
    public static CraftHit raycast(Level level, Vec3 origin, Vec3 direction, double maxDistance, boolean includeFluids) {
        CraftEditing.Located hit = CraftEditing.nearest(level, origin, direction, maxDistance, 1.0f, includeFluids);
        if (hit == null) return null;
        CraftEntity craft = hit.craft();
        CraftEditing.Target target = hit.target();
        Hull.Pick pick = target.pick();
        Vec3 worldHit = craft.position().add(Hull.rotate(craft.orientation(1.0f), target.localHit()));
        return new CraftHit(handle(craft), pick.block().offset(), pick.block().state(),
                pick.face(), target.localHit(), worldHit, pick.distance());
    }

    @Nullable
    public static CraftHandle assemble(ServerLevel level, BlockPos from, BlockPos to, @Nullable ServerPlayer actor) {
        ServerPlayer resolved = actor != null ? actor : FakePlayerFactory.getMinecraft(level);
        CraftEntity craft = StructureTransfer.assemble(level, resolved, from, to);
        return craft == null ? null : handle(craft);
    }

    @Nullable
    public static CraftHandle assembleConnected(ServerLevel level, BlockPos seed, int range, @Nullable ServerPlayer actor) {
        ServerPlayer resolved = actor != null ? actor : FakePlayerFactory.getMinecraft(level);
        CraftEntity craft = StructureTransfer.assembleConnected(level, resolved, seed, range);
        return craft == null ? null : handle(craft);
    }

    @Nullable
    public static CraftHandle createFromBlocks(
            ServerLevel level, Map<BlockPos, BlockState> blocks, Vec3 worldOrigin, @Nullable UUID owner
    ) {
        List<CraftBlock> list = new ArrayList<>(blocks.size());
        for (var entry : blocks.entrySet()) {
            BlockPos offset = entry.getKey().immutable();
            BlockState state = entry.getValue();
            if (!PlotGrid.validOffset(offset) || state == null || state.isAir() || CraftEntity.isFluid(state)) continue;
            list.add(new CraftBlock(offset, state));
        }
        if (list.isEmpty()) return null;
        CraftEntity craft = StructureTransfer.create(level, list, worldOrigin, owner != null ? owner : new UUID(0L, 0L));
        return craft == null ? null : handle(craft);
    }

    @Nullable
    public static CraftHandle stage(CraftHandle craft, java.util.Set<BlockPos> offsets, @Nullable ServerPlayer actor) {
        CraftEntity child = CraftStaging.split(craft.entity(), offsets, actor);
        return child == null ? null : handle(child);
    }

    public static boolean disassemble(ServerLevel level, CraftHandle craft, @Nullable ServerPlayer actor) {
        if (!(craft.entity().level() == level)) return false;
        ServerPlayer resolved = actor != null ? actor : FakePlayerFactory.getMinecraft(level);
        return StructureTransfer.dock(level, resolved, craft.entity());
    }

    public static DephysicalizeResult tryDephysicalize(ServerLevel level, CraftHandle craft,
            @Nullable ServerPlayer actor) {
        if (!level.getServer().isSameThread()) {
            throw new IllegalStateException("Dephysicalize a craft on its server thread");
        }
        ServerPlayer resolved = actor != null ? actor : FakePlayerFactory.getMinecraft(level);
        return StructureTransfer.dephysicalize(level, resolved, craft.entity());
    }

    @Nullable
    public static Docking.Sample sampleDocking(ServerLevel level, CraftHandle first, Docking.Port firstPort,
            CraftHandle second, Docking.Port secondPort) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Docking requires the level's server thread");
        CraftEntity a = first.entity(), b = second.entity();
        if (!CraftDocking.validPair(level, a, b) || !CraftDocking.portInReach(a, firstPort)
                || !CraftDocking.portInReach(b, secondPort)) return null;
        return CraftDocking.measure(CraftDocking.Pose.cached(a), firstPort, CraftDocking.Pose.cached(b), secondPort);
    }

    public static Docking.Result tryDockCrafts(ServerLevel level, CraftHandle first, Docking.Port firstPort,
            CraftHandle second, Docking.Port secondPort, Docking.Limits limits) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Docking requires the level's server thread");
        return WorldPhysics.of(level).tryDock(first.entity(), firstPort, second.entity(), secondPort, limits);
    }

    public static MechanicalJoints.Result tryAttachJoint(ServerLevel level, CraftHandle first, Vec3 firstAnchor,
            CraftHandle second, Vec3 secondAnchor, Vec3 unitAxis, MechanicalJoints.Spec spec) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Mechanical joints require the server thread");
        return WorldPhysics.of(level).tryAttachJoint(first.entity(), firstAnchor, second.entity(), secondAnchor, unitAxis, spec);
    }

    public static boolean isMechanicallyLinked(CraftHandle craft) {
        var entity = craft.entity();
        if (!(entity.level() instanceof ServerLevel level)) return false;
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Mechanical joints require the server thread");
        return CraftDocking.isLinked(entity);
    }

    public static boolean isDocked(CraftHandle craft) {
        CraftEntity entity = craft.entity();
        if (!(entity.level() instanceof ServerLevel level)) return false;
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Docking requires the level's server thread");
        return CraftDocking.isDocked(entity);
    }

    @Nullable
    public static CraftHandle transferCraft(CraftHandle craft, ServerLevel destination, Vec3 centerOfMass,
            Vec3 linearVelocity, Quaternionf orientation, Vec3 angularVelocity) {
        CraftEntity entity = craft.entity();
        return CraftTransfer.move(entity, destination, centerOfMass, linearVelocity, orientation, angularVelocity)
                ? handle(entity) : null;
    }

    public static void setWind(ServerLevel level, Vec3 wind) {
        WorldPhysics.of(level).wind(wind);
    }

    public static Vec3 getWind(ServerLevel level) {
        return WorldPhysics.of(level).wind();
    }

    public static void setWeatherWindEnabled(ServerLevel level, boolean enabled) {
        WorldPhysics.of(level).weatherWindEnabled(enabled);
    }

    public static boolean isWeatherWindEnabled(ServerLevel level) {
        return WorldPhysics.of(level).weatherWindEnabled();
    }

    public static void setLocalWindEnabled(ServerLevel level, boolean enabled) { WorldPhysics.of(level).localWindEnabled(enabled); }
    public static boolean isLocalWindEnabled(ServerLevel level) { return WorldPhysics.of(level).localWindEnabled(); }
    public static void setSupportedWindSleep(ServerLevel level, boolean enabled) { WorldPhysics.of(level).supportedWindSleep(enabled); }
    public static boolean isSupportedWindSleep(ServerLevel level) { return WorldPhysics.of(level).supportedWindSleep(); }

    public static WindSample sampleWind(ServerLevel level, Vec3 worldPosition) {
        return WorldPhysics.of(level).sampleWind(worldPosition);
    }

    public static void setFlightEnvironment(ServerLevel level, FlightEnvironment environment) {
        WorldPhysics.of(level).environment(environment);
    }

    public static FlightEnvironment getFlightEnvironment(ServerLevel level) {
        return WorldPhysics.of(level).environment();
    }

    public static ExhaustSample sampleExhaust(ServerLevel level, @Nullable CraftHandle source, ExhaustJet jet) {
        return ExhaustFlow.sample(level, source == null ? null : source.entity(), jet);
    }

    public static GasSample simulateGas(ServerLevel level, @Nullable CraftHandle source, Object key, ExhaustJet jet) {
        return GasWorld.of(level).simulate(source == null ? null : source.entity(), key, jet);
    }

    public static void forgetGas(ServerLevel level, Object key) {
        var world = GasWorld.peek(level);
        if (world != null) world.forget(key);
    }

    public static void setGasBudgetMillis(double milliseconds) {
        GasWorld.budgetMillis = Math.max(0, milliseconds);
    }

    public static void sprayWater(ServerLevel level, Object key, Vec3 position, Vec3 direction, double kgPerSecond,
                                  double halfAngleRadians, double rangeMeters) {
        GasWorld.of(level).spray(key, position, direction, kgPerSecond, halfAngleRadians, rangeMeters);
    }

    public static void stopWater(ServerLevel level, Object key) {
        var world = GasWorld.peek(level);
        if (world != null) world.stopSpray(key);
    }

    public static GasStats gasStats(ServerLevel level) {
        var s = GasWorld.of(level).stats();
        return new GasStats(s.nozzles(), s.groups(), s.workerMillisLastTick(), s.mainMillisLastTick(), s.budgetMillis(), s.skippedLastTick(),
                s.steamKgPerSecond(), s.latentWatts(), s.waterKgPerSecond());
    }

    public static boolean showExhaustOverlay(ServerPlayer observer, ExhaustSample sample) {
        return ExhaustTelemetry.send(observer, sample);
    }

    public static boolean breakExhaustBlock(ServerLevel level, ExhaustSample sample, ExhaustSample.Ray ray) {
        return ExhaustFlow.breakBlock(level, sample, ray);
    }

    public static int affectPlayersWithExhaust(ServerLevel level, ExhaustSample sample, boolean heatDamage) {
        return ExhaustFlow.affectPlayers(level, sample, heatDamage);
    }

    public static int craftCount(ServerLevel level) {
        return WorldPhysics.of(level).craftCount();
    }

    public static int remainingCapacity(ServerLevel level) {
        return WorldPhysics.of(level).space();
    }

    public static void registerMaterial(Block block, BlockPhysicsProperties props) {
        Materials.Surface surface = props.preset() == null ? null : switch (props.preset()) {
            case DEFAULT -> Materials.Surface.DEFAULT;
            case WOOD -> Materials.Surface.WOOD;
            case STONE -> Materials.Surface.STONE;
            case METAL -> Materials.Surface.METAL;
            case GLASS -> Materials.Surface.GLASS;
            case ICE -> Materials.Surface.ICE;
            case WOOL -> Materials.Surface.WOOL;
            case SLIME -> Materials.Surface.SLIME;
        };
        Materials.AeroProperty aero = props.aerodynamicBehavior() == null ? null : new Materials.AeroProperty(
                props.aerodynamicBehavior().nativeKind(),
                props.aerodynamicDirection(),
                props.aerodynamicMagnitude(),
                props.scaleAerodynamicByArea()
        );
        Materials.registerCustom(block, new Materials.CustomProperties(
                props.density(), surface, props.friction(), props.restitution(), props.sealsCavity(), aero));
    }

    public static double density(BlockState state) {
        return Materials.massDensity(state);
    }

    public static double friction(ServerLevel level, BlockState state) {
        return WorldPhysics.of(level).contact(state).mu();
    }

    public static double restitution(ServerLevel level, BlockState state) {
        return WorldPhysics.of(level).contact(state).restitution();
    }

    public static boolean sealsCavity(BlockState state) {
        return Materials.sealsCavity(state);
    }

    private record Handle(CraftEntity entity) implements CraftHandle {
        @Override public int id() { return entity.getId(); }
        @Override public UUID uuid() { return entity.getUUID(); }
        @Override @Nullable public UUID owner() { return entity.ownerId(); }
        @Override public Level level() { return entity.level(); }
        @Override public boolean isValid() { return !entity.isRemoved(); }

        @Override public boolean isSimulated() {
            return entity.level() instanceof ServerLevel server && WorldPhysics.of(server).isSimulated(entity);
        }

        @Override public Vec3 position() { return entity.position(); }
        @Override public Vec3 centerOfMass() {
            return entity.hull() != null ? entity.worldCenterOfMass() : entity.position();
        }
        @Override public Quaternionf orientation() { return entity.orientation(1.0f); }
        @Override public Vec3 linearVelocity() { return entity.comVelocity(); }
        @Override public Vec3 angularVelocity() { return entity.angularVelocity(); }
        @Override public double speed() { return entity.speed(); }
        @Override public double spin() { return entity.spin(); }
        @Override @Nullable public FlightTelemetry flightTelemetry() {
            return entity.level() instanceof ServerLevel server ? WorldPhysics.of(server).flightTelemetry(entity) : null;
        }
        @Override public double mass() { return entity.mass(); }
        @Override public double blockMass() { Hull h = entity.hull(); return h != null ? h.mass : 0.0; }
        @Override public double additionalMass() { return entity.extraMass(); }
        @Override public double additionalMass(BlockPos localOffset) { return entity.extraMass(localOffset); }

        @Override public boolean setAdditionalMass(BlockPos localOffset, double kilograms) {
            return entity.setExtraMass(localOffset, kilograms);
        }

        @Override public boolean setAdditionalMasses(Map<BlockPos, Double> kilogramsByBlock) {
            return entity.replaceExtraMass(kilogramsByBlock);
        }
        @Override public double boundingRadius() { Hull h = entity.hull(); return h != null ? h.radius : 0.0; }
        @Override public double sealedCavityVolume() { Hull h = entity.hull(); return h != null ? h.cavityVolume : 0.0; }
        @Override public AABB localBounds() { Hull h = entity.hull(); return h != null ? h.localBounds : new AABB(0, 0, 0, 0, 0, 0); }
        @Override public int blockCount() { Hull h = entity.hull(); return h != null ? h.blocks.size() : 0; }

        @Override @Nullable public BlockState getBlockState(BlockPos localOffset) {
            return entity.cells().get(localOffset);
        }

        @Override public Vec3 localToWorld(Vec3 localPoint) {
            return entity.position().add(Hull.rotate(entity.orientation(1.0f), localPoint));
        }

        @Override public Vec3 worldToLocal(Vec3 worldPoint) {
            return Hull.rotate(entity.orientation(1.0f).conjugate(), worldPoint.subtract(entity.position()));
        }

        @Override public boolean isAnchored() { return entity.anchored(); }
        @Override public void setAnchored(boolean anchored) { entity.setAnchored(anchored); }

        @Override public boolean loadsChunks() { return entity.loadsChunks(); }

        @Override public boolean setLoadsChunks(boolean enabled) {
            return entity.level() instanceof ServerLevel server && !entity.isRemoved()
                    && WorldPhysics.of(server).setLoadsChunks(entity, enabled);
        }

        @Override public boolean passengerChunkLoading() { return entity.passengerChunkLoading(); }

        @Override public boolean setPassengerChunkLoading(boolean enabled) {
            if (!(entity.level() instanceof ServerLevel) || entity.isRemoved()) return false;
            entity.setPassengerChunkLoading(enabled);
            return true;
        }

        @Override public double flightSpeedLimit() { return entity.flightSpeedLimit(); }

        @Override public boolean setFlightSpeedLimit(double metersPerSecond) {
            return entity.level() instanceof ServerLevel server && !entity.isRemoved()
                    && WorldPhysics.of(server).setSpeedLimit(entity, metersPerSecond);
        }

        @Override public boolean setLinearVelocity(Vec3 metersPerSecond) {
            return entity.level() instanceof ServerLevel server && !entity.isRemoved()
                    && WorldPhysics.of(server).setLinearVelocity(entity, metersPerSecond);
        }

        @Override public boolean wake() {
            return entity.level() instanceof ServerLevel server && WorldPhysics.of(server).wake(entity);
        }

        @Override public boolean applyImpulse(Vec3 impulse) {
            return entity.level() instanceof ServerLevel server && WorldPhysics.of(server).impulse(entity, impulse);
        }

        @Override public boolean applyCenterLoad(Vec3 impulse) {
            return entity.level() instanceof ServerLevel server && WorldPhysics.of(server).centerLoad(entity, impulse);
        }

        @Override public boolean applyImpulseAt(Vec3 impulse, Vec3 worldPoint) {
            return entity.level() instanceof ServerLevel server && WorldPhysics.of(server).impulseAt(entity, impulse, worldPoint);
        }

        @Override public boolean queueLoad(Vec3 impulse, Vec3 worldPoint) {
            return entity.level() instanceof ServerLevel server && server.getServer().isSameThread()
                    && entity.tryQueuePush(worldPoint, impulse);
        }

        @Override public boolean setThrottle(double throttle) {
            return entity.level() instanceof ServerLevel server && WorldPhysics.of(server).setThrottle(entity, throttle);
        }

        @Override public boolean setControls(double pitch, double yaw, double roll) {
            return entity.level() instanceof ServerLevel server && WorldPhysics.of(server).setControls(entity, pitch, yaw, roll);
        }

        @Override public boolean setFlaps(double flaps) {
            return entity.level() instanceof ServerLevel server && WorldPhysics.of(server).setFlaps(entity, flaps);
        }

        @Override public boolean setBlock(BlockPos localOffset, BlockState state) {
            return entity.setBlockAtOffset(localOffset, state);
        }

        @Override public void dissolveWithDrops() {
            if (entity.level() instanceof ServerLevel) entity.dissolve();
        }
    }
}
