package dev.aerolith;

import dev.aerolith.api.CraftHandle;
import dev.aerolith.api.ExhaustJet;
import dev.aerolith.api.ExhaustSample;
import dev.aerolith.api.GasSample;
import dev.aerolith.gas.GasDomain;
import dev.aerolith.gas.GasLayout;
import net.minecraft.core.BlockPos;
import net.minecraft.gametest.framework.GameTestServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The gas of one level. Every nozzle that asks (a <i>member</i>, identified by the caller's key) belongs to a <i>group</i>:
 * nozzles whose outlets are close share one {@link GasDomain}, because their plumes meet and the gas of one is the
 * surroundings of the next; an engine cluster on a pad is one box, not nine overlapping ones. Far apart nozzles have
 * boxes of their own.
 *
 * <p>The work is split so that the server thread does as little as possible. {@link #simulate} only notes the nozzle's
 * jet and returns the latest result for it. At the end of each tick {@link #flush} does what only the server thread may:
 * groups the nozzles, fills the walls of each group's box from the terrain and from the blocks of nearby crafts, decides
 * which nozzle mouths are covered. The gas itself, the expensive part, is stepped on a small pool of background threads
 * and read back a tick or two later. A domain is touched by one side at a time: the server thread when no step is
 * running, the worker while one is.
 *
 * <p>How much the workers may be asked for is limited ({@link #budgetMillis}, milliseconds of work per tick summed over
 * all groups). A group that does not fit is skipped for a step, and its nozzles keep the last result, or
 * {@link GasSample.Status#BUDGET_EXHAUSTED} if there is none, so the caller can fall back to the ray model.
 *
 * <p>A group's walls are shared out among its nozzles by distance, so that a caller that applies the walls of each nozzle
 * it asks about (push on the hull, heat on the engine) applies each wall once.
 */
final class GasWorld {
    static final double TICK_SECONDS = 0.05;
    /** The gas is stepped every this many ticks, with a step that long: the scheme is stable at that size, and it halves the cost. */
    static final int TICKS_PER_STEP = 2;
    /** The terrain is looked at again this often; it changes only when something breaks or is placed. */
    private static final int TERRAIN_EVERY = 10;
    private static final int MAX_CRAFT_BLOCKS = 60_000;
    private static final int PROBE_EVERY = 20, REGROUP_EVERY = 40, MEMBER_TTL = 20;
    /**
     * A nozzle counts as firing for this many ticks after it last asked. The caller need not ask about every nozzle every
     * tick (Juno shares a per-tick ray budget among its engines by rotation, so with many engines each is asked about
     * every few ticks), and a nozzle that is skipped for a tick is still burning.
     */
    private static final int FIRING_TICKS = 8;
    /** Residual fields are world-local and temporary, not persistent gas storage. */
    private static final int COOLING_TICKS = 60, MAX_COOLING_GROUPS = 8;
    private static final int RESULT_TTL = 2 * TICKS_PER_STEP;
    private static final double[] NO_NUMBERS = {};
    private static final GasSample STOPPED = new GasSample(GasSample.Status.COMPLETE, 0, 0, 0, 0, List.of());
    private static final org.slf4j.Logger LOGGER = org.slf4j.LoggerFactory.getLogger("Aerolith");
    private static final int MAX_WALLS = 256;
    private static final Map<ServerLevel, GasWorld> LEVELS = new WeakHashMap<>();
    /** Milliseconds of gas work asked of the workers per tick, for the whole level (summed over its groups). */
    static volatile double budgetMillis = 8.0;
    private static final int WORKERS = Math.max(1, Math.min(3, Runtime.getRuntime().availableProcessors() / 2));
    private static final AtomicLong WORKER_ID = new AtomicLong();
    private static final ExecutorService POOL = Executors.newFixedThreadPool(WORKERS, r -> {
        var t = new Thread(r, "aerolith-gas-" + WORKER_ID.incrementAndGet());
        t.setDaemon(true);
        t.setPriority(Thread.NORM_PRIORITY - 1);
        return t;
    });

    private final ServerLevel level;
    private final Map<Object, Member> members = new HashMap<>();
    private List<Group> groups = new ArrayList<>();
    private boolean dirty;
    private final Map<UUID, Long> rayPlayerPushes = new HashMap<>();

    void noteRayPlayerPush(UUID player) {
        if (!groups.isEmpty() || !members.isEmpty()) rayPlayerPushes.put(player, level.getGameTime());
    }

    private boolean rayAlreadyPushed(UUID player) {
        return rayPlayerPushes.containsKey(player);
    }
    private long nextRegroup;
    private long budgetTick = Long.MIN_VALUE;
    private double spentMillis;
    /** Work asked of the workers this tick, by the estimates of the groups' costs, in milliseconds. */
    private double queuedMillis;
    private int skipped;
    private double lastTickMillis;
    private double mainMillis, lastMainMillis;
    private int lastTickSkipped;
    /** Water sprays that have asked, by the caller's key; each is kept while it keeps asking. */
    private final Map<Object, Spray> sprays = new HashMap<>();
    private double steamNow, latentNow, waterNow, lastSteam, lastLatent, lastWater;

    /** A deluge nozzle: where, which way, how much water, how wide and how far. */
    private record Spray(Vec3 position, Vec3 axis, double kgPerSecond, double halfAngle, double range, long tick) {}

    /** One nozzle that has asked. Fields are server-thread only; {@code trapped} belongs to whoever holds the group's domain. */
    private static final class Member {
        final Object key;
        CraftEntity source;
        ExhaustJet jet;
        Vec3 start = Vec3.ZERO, axis = Vec3.ZERO;
        long tick = Long.MIN_VALUE;
        Group group;
        GasSample last;
        long lastStep = Long.MIN_VALUE;
        long generation;
        /** Kilograms of gas held back by a covered mouth: the pressure a sealed chamber that size would have. */
        double trapped;

        Member(Object key) { this.key = key; }

        boolean active(long now) { return now - tick <= FIRING_TICKS; }
    }

    private static final class Group {
        GasDomain domain;
        /** Whether a nozzle of the group is near something solid ahead of it: the box is then the wide, flat pad shape. */
        boolean pad;
        long nextProbe = Long.MIN_VALUE;
        boolean started;
        long steppedTick = Long.MIN_VALUE;
        long completedTick = Long.MIN_VALUE;
        long coolingSince = Long.MIN_VALUE;
        Vec3 center = Vec3.ZERO;
        final List<Member> members = new ArrayList<>();
        /** The step running on a worker, or null. While it is not done, only the worker may touch the domain. */
        volatile Future<Result> running;
        /** Last completed step's picture, installed on the server thread. */
        Snapshot snapshot;
        boolean incomplete, terrainIncomplete, coolingComplete;
    }

    /** What a nozzle puts into a step, copied on the server thread. */
    private record Job(Member member, double sx, double sy, double sz, double ax, double ay, double az, double radius,
            double massFlow, double speed, double excess, boolean covered, int mouth, double trapped, long generation) {}

    /** What a step gives back, in the order of its jobs. */
    private record Result(List<Job> jobs, double[] outlet, double[] trapped, double peak, int active, double millis,
            double steamKgPerSecond, double latentWatts, double waterKgPerSecond,
            List<List<GasSample.WallLoad>> walls, long tick, Snapshot snapshot) {}

    private GasWorld(ServerLevel level) { this.level = level; }

    static GasWorld of(ServerLevel level) {
        synchronized (LEVELS) {
            return LEVELS.computeIfAbsent(level, GasWorld::new);
        }
    }

    /** The world's gas, if any nozzle has asked for it; unlike {@link #of} it does not make one. */
    static GasWorld peek(ServerLevel level) {
        synchronized (LEVELS) {
            return LEVELS.get(level);
        }
    }

    record Stats(int nozzles, int groups, double workerMillisLastTick, double mainMillisLastTick, double budgetMillis, int skippedLastTick,
            double steamKgPerSecond, double latentWatts, double waterKgPerSecond) {}

    Stats stats() {
        return new Stats(members.size(), groups.size(), lastTickMillis, lastMainMillis, budgetMillis, lastTickSkipped, lastSteam, lastLatent, lastWater);
    }

    void forget(Object key) {
        Member m = members.remove(key);
        if (m == null) return;
        if (m.group != null) m.group.members.remove(m);
        m.group = null;
        dirty = true;
    }

    /**
     * Notes a water spray for this tick: a deluge nozzle at {@code position} aiming along {@code direction}. It acts on the
     * gas of the box it points into, while that box has firing nozzles; it is kept for a few ticks after the last call.
     */
    void spray(Object key, Vec3 position, Vec3 direction, double kgPerSecond, double halfAngleRadians, double rangeMeters) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Spray water on the server thread");
        double len = direction.length();
        if (!(len > 1e-9) || !Double.isFinite(len) || !Double.isFinite(kgPerSecond) || !Double.isFinite(halfAngleRadians)
                || !Double.isFinite(rangeMeters) || Math.abs(position.x) > 30_000_000 || Math.abs(position.y) > 30_000_000
                || Math.abs(position.z) > 30_000_000) {
            throw new IllegalArgumentException("A water spray needs a finite position, a direction, a flow, an angle and a range");
        }
        if (kgPerSecond <= 0) {
            sprays.remove(key);
            return;
        }
        sprays.put(key, new Spray(position, direction.scale(1 / len), Math.min(kgPerSecond, 100_000), halfAngleRadians,
                Math.clamp(rangeMeters, 1, 64), level.getGameTime()));
    }

    void stopSpray(Object key) { sprays.remove(key); }

    /** Notes the nozzle's jet for this tick and returns the latest finished result for it. Server thread only. */
    GasSample simulate(CraftEntity source, Object key, ExhaustJet jet) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Simulate gas on the server thread");
        if (jet.massFlowKgPerSecond() == 0) {
            forget(key);
            return STOPPED;
        }
        if (source != null && (source.isRemoved() || source.level() != level || source.hull() == null)) {
            throw new IllegalArgumentException("Gas needs a live source in this level");
        }
        Vec3 start = source == null ? jet.outlet() : source.collisionPose().worldPoint(jet.outlet());
        Vec3 axis = source == null ? jet.axis() : Hull.rotate(source.orientation(1), jet.axis());
        if (Math.abs(start.x) > 30_000_000 || Math.abs(start.y) > 30_000_000 || Math.abs(start.z) > 30_000_000) {
            throw new IllegalArgumentException("Gas outlet is outside world coordinates");
        }
        long tick = level.getGameTime();
        Member m = members.get(key);
        if (m == null) {
            m = new Member(key);
            members.put(key, m);
        } else if (!m.active(tick)) {
            m.last = null;
            m.trapped = 0;
            m.generation++;
            dirty = true;
        }
        if (m.group == null) dirty = true;
        m.source = source;
        m.jet = jet;
        m.start = start;
        m.axis = axis;
        m.tick = tick;
        return m.last != null && tick - m.lastStep <= RESULT_TTL ? m.last : pending();
    }

    /** What a caller sees before the first step has finished: nothing is known yet, so nothing is claimed. */
    private static GasSample pending() {
        return new GasSample(GasSample.Status.BUDGET_EXHAUSTED, 0, 0, 0, 0, List.of());
    }

    /** Once per tick, at its end: groups the nozzles and starts the steps that are due. Server thread only. */
    void flush() {
        long tick = level.getGameTime();
        rollBudget(tick);
        if (members.isEmpty() && groups.isEmpty()) {
            rayPlayerPushes.clear();
            if (!sprays.isEmpty()) sprays.values().removeIf(s -> tick - s.tick > MEMBER_TTL);
            return;
        }
        long began = System.nanoTime();
        if (!rayPlayerPushes.isEmpty()) rayPlayerPushes.values().removeIf(t -> tick - t >= TICKS_PER_STEP);
        sprays.values().removeIf(s -> tick - s.tick > MEMBER_TTL);
        var gone = new ArrayList<Member>();
        for (Member m : members.values()) {
            if (tick - m.tick > MEMBER_TTL || m.source != null
                    && (m.source.isRemoved() || m.source.level() != level || m.source.hull() == null)) gone.add(m);
        }
        for (Member m : gone) forget(m.key);
        var active = new ArrayList<Member>();
        for (Member m : members.values()) {
            if (!m.active(tick)) continue;
            refresh(m);
            active.add(m);
        }
        for (Group group : groups) {
            boolean firing = false;
            for (Member member : group.members) if (member.active(tick)) {
                firing = true;
                break;
            }
            if (firing) group.coolingSince = Long.MIN_VALUE;
            else if (group.coolingSince == Long.MIN_VALUE) {
                group.coolingSince = tick;
                group.snapshot = null; // No more firing markers or stale heat overlay.
                group.coolingComplete = false;
            }
        }
        if (dirty || tick >= nextRegroup) {
            regroup(active);
            dirty = false;
            nextRegroup = tick + REGROUP_EVERY;
        }
        // Residual gas must not use the budget ahead of a firing domain.
        for (Group g : groups) if (g.coolingSince == Long.MIN_VALUE) stepGroup(g, tick, false);
        int cooling = 0;
        for (var it = groups.iterator(); it.hasNext();) {
            Group g = it.next();
            if (g.coolingSince == Long.MIN_VALUE) continue;
            if (g.domain != null && g.started && !g.coolingComplete && tick - g.coolingSince < COOLING_TICKS
                    && cooling++ < MAX_COOLING_GROUPS) {
                stepGroup(g, tick, true);
            } else if (g.running == null || g.running.isDone()) {
                release(g);
                it.remove();
            }
        }
        mainMillis += (System.nanoTime() - began) / 1e6;
    }

    /** Where the nozzle is now: a nozzle on a moving craft was last asked about some ticks ago, and the craft has moved since. */
    private static void refresh(Member m) {
        CraftEntity source = m.source;
        if (source == null || source.isRemoved() || source.hull() == null) return;
        m.start = source.collisionPose().worldPoint(m.jet.outlet());
        m.axis = Hull.rotate(source.orientation(1), m.jet.axis());
    }

    /**
     * Sorts the active nozzles into groups. Ground-facing sources can join a wider pad field than
     * free-air sources. A group is kept, with its gas, as long as most of its nozzles
     * are still together, so engines that start one after the other, or one that bursts, do not wipe the plume.
     */
    private void regroup(List<Member> active) {
        active.sort(Comparator.<Member>comparingDouble(m -> m.start.x).thenComparingDouble(m -> m.start.z)
                .thenComparingDouble(m -> m.start.y).thenComparing(m -> m.key.hashCode()));
        var points = new ArrayList<double[]>(active.size());
        for (Member m : active) points.add(new double[]{m.start.x, m.start.y, m.start.z});
        var clusters = new ArrayList<List<Member>>();
        var terrain = terrainProbe(level);
        for (var indices : GasLayout.clusterPads(points, i -> padSource(active.get(i), terrain))) {
            var members = new ArrayList<Member>(indices.size());
            for (int i : indices) members.add(active.get(i));
            clusters.add(members);
        }
        var next = new ArrayList<Group>();
        var claimed = new java.util.IdentityHashMap<Group, Boolean>();
        var recent = new ArrayList<Group>(MAX_COOLING_GROUPS);
        for (Group old : groups) if (old.coolingSince != Long.MIN_VALUE && old.domain != null && old.started) {
            recent.add(old);
            if (recent.size() == MAX_COOLING_GROUPS) break;
        }
        for (var cluster : clusters) {
            var votes = new java.util.IdentityHashMap<Group, Integer>();
            for (Member m : cluster) if (m.group != null && !claimed.containsKey(m.group)) votes.merge(m.group, 1, Integer::sum);
            Group keep = null;
            int best = 0;
            for (var e : votes.entrySet()) if (e.getValue() > best) { best = e.getValue(); keep = e.getKey(); }
            if (keep == null) {
                // A restart can pick up the gas it just left in the world. Check
                // only the bounded tail of groups without a firing source.
                var start = cluster.getFirst().start;
                for (Group old : recent) {
                    if (claimed.containsKey(old)
                            || old.center.distanceToSqr(start) > GasLayout.JOIN * GasLayout.JOIN) continue;
                    boolean fits = true;
                    for (Member m : cluster) {
                        if (!old.domain.contains((int) Math.floor(m.start.x), (int) Math.floor(m.start.y), (int) Math.floor(m.start.z))) {
                            fits = false;
                            break;
                        }
                    }
                    if (fits) {
                        keep = old;
                        break;
                    }
                }
            }
            if (keep == null) keep = new Group();
            keep.coolingSince = Long.MIN_VALUE;
            claimed.put(keep, true);
            keep.members.clear();
            for (Member m : cluster) {
                m.group = keep;
                keep.members.add(m);
            }
            next.add(keep);
        }
        // Silent members (past their step but not yet forgotten) stay with the group they were in.
        for (Member m : members.values()) {
            if (m.active(level.getGameTime())) continue;
            if (m.group != null && claimed.containsKey(m.group)) { if (!m.group.members.contains(m)) m.group.members.add(m); }
            else m.group = null;
        }
        for (Group old : groups) {
            if (claimed.containsKey(old)) continue;
            if (old.coolingSince != Long.MIN_VALUE && old.started && old.domain != null) next.add(old);
            else if (old.running == null || old.running.isDone()) release(old);
            // If regrouping merged away an in-flight group, its worker still
            // owns the domain. The JNI cleaner will release it after completion.
        }
        groups = next;
    }

    private static boolean padSource(Member m, GasLayout.BlockProbe terrain) {
        // Do not change how independent, free-air jets cluster. Use the same
        // world-mask approximation used by the pad layout, without loading chunks.
        if (m.axis.y > -0.85) return false;
        for (int d = 1; d <= 20; d++) {
            int x = (int) Math.floor(m.start.x + d * m.axis.x);
            int y = (int) Math.floor(m.start.y + d * m.axis.y);
            int z = (int) Math.floor(m.start.z + d * m.axis.z);
            if (terrain.isSolid(x, y, z)) return true;
        }
        return false;
    }

    private static void release(Group group) {
        if (group.domain != null) group.domain.grid.close();
        group.domain = null;
        group.snapshot = null;
        for (Member member : group.members) if (member.group == group) member.group = null;
        group.members.clear();
    }

    private void stepGroup(Group group, long tick, boolean cooling) {
        // Collect a finished step.
        Future<Result> running = group.running;
        if (running != null) {
            // GameTestServer skips the normal tick wait and can expire a sample before its worker runs.
            if (!running.isDone() && !(level.getServer() instanceof GameTestServer)) return;
            group.running = null;
            try {
                Result result = running.get();
                apply(group, result);
                // Never reapply a cached step, the last pre-stop frame, or a stale result after a worker stall.
                if (budgetMillis > 0 && !group.incomplete && tick - result.tick <= TICKS_PER_STEP + 1
                        && (!cooling || result.jobs.isEmpty())) {
                    GasPlayerFlow.apply(level, group.domain, TICKS_PER_STEP * TICK_SECONDS, this::rayAlreadyPushed);
                }
            } catch (Exception e) {
                LOGGER.warn("Gas step failed", e);
            }
        }
        if (cooling) {
            if (!group.coolingComplete) stepCooling(group, tick);
            return;
        }
        var active = new ArrayList<Member>();
        for (Member m : group.members) if (m.active(tick)) active.add(m);
        if (active.isEmpty()) return;
        // Not stepped again within TICKS_PER_STEP ticks of the last one.
        if (group.started && tick - group.steppedTick < TICKS_PER_STEP) return;

        double expected = group.started && group.domain != null ? Math.max(0.3, group.domain.expectedMillis()) : 3.0;
        if (queuedMillis + expected > budgetMillis * Math.max(1, TICKS_PER_STEP)) {
            skipped++;
            if (group.domain != null) group.domain.skipped();
            return;
        }

        // The shape and combined boxes follow the actual terrain geometry around the group's nozzles: shafts and open
        // trenches/pad arms get tight fitted sub-boxes with open-pressure exits instead of one oversized cube.
        double cx = 0, cy = 0, cz = 0, ax = 0, ay = 0, az = 0;
        var outlets = new ArrayList<double[]>(active.size());
        for (Member m : active) {
            cx += m.start.x; cy += m.start.y; cz += m.start.z;
            ax += m.axis.x; ay += m.axis.y; az += m.axis.z;
            outlets.add(new double[]{m.start.x, m.start.y, m.start.z});
        }
        int n = active.size();
        cx /= n; cy /= n; cz /= n;
        group.center = new Vec3(cx, cy, cz);
        Vec3 axis = new Vec3(ax, ay, az);
        axis = axis.lengthSqr() < 1e-6 ? active.getFirst().axis : axis.normalize();

        boolean nearEdge = group.domain == null || nozzleNearEdge(group.domain, active);
        boolean boxesChanged = false;
        boolean moved = false;
        if (group.domain == null || tick >= group.nextProbe || nearEdge) {
            group.nextProbe = tick + PROBE_EVERY;
            GasLayout.VolumePlan plan = GasLayout.planVolume(outlets, axis.x, axis.y, axis.z, terrainProbe(level));
            GasLayout.Box bounds = plan.bounds();
            GasDomain existing = group.domain;
            boolean reshape = existing == null
                    || plan.pad() != group.pad
                    || bounds.sizeX() > existing.nx
                    || bounds.sizeY() > existing.ny
                    || bounds.sizeZ() > existing.nz
                    || (long) existing.cells() > (long) bounds.cells() * 2L;
            if (reshape) {
                group.pad = plan.pad();
                if (existing != null) existing.grid.close();
                group.domain = new GasDomain(bounds.sizeX(), bounds.sizeY(), bounds.sizeZ());
                moved = group.domain.place(bounds.minX(), bounds.minY(), bounds.minZ());
                group.domain.setWorldBoxes(plan.boxes());
                boxesChanged = true;
                LOGGER.info("Gas domain for {} nozzle(s) is {}x{}x{} ({} boxes, {})",
                        n, group.domain.nx, group.domain.ny, group.domain.nz,
                        group.domain.localBoxes().size(), group.pad ? "pad" : "open air");
                group.snapshot = null;
                group.started = false;
            } else {
                boolean fitsCurrent = fitsInDomain(existing, bounds);
                if (nearEdge || !fitsCurrent) {
                    moved = existing.place(bounds.minX(), bounds.minY(), bounds.minZ());
                }
                int prevCount = existing.localBoxes().size();
                var prevBoxes = existing.localBoxes();
                existing.setWorldBoxes(plan.boxes());
                boxesChanged = prevCount != existing.localBoxes().size() || !prevBoxes.equals(existing.localBoxes());
            }
        }
        GasDomain domain = group.domain;

        // The air the plume runs into: its density here.
        float density = (float) WorldPhysics.of(level).environment().airDensityAt(new Vec3(cx, cy, cz));
        boolean first = !group.started;
        boolean retune = !first && Math.abs(density - domain.grid.ambientDensity()) > 0.02f * Math.max(density, 0.05f);

        var owners = sampleWalls(group, moved || boxesChanged);
        double seconds = group.steppedTick == Long.MIN_VALUE ? TICKS_PER_STEP * TICK_SECONDS
                : Math.clamp((tick - group.steppedTick) * TICK_SECONDS, TICK_SECONDS, TICKS_PER_STEP * 2 * TICK_SECONDS);

        var jobs = new ArrayList<Job>(n);
        for (Member m : active) jobs.add(job(domain, m, owners));
        var waters = activeSprays(domain, tick);
        final double dt = seconds;
        final boolean snapshotWanted = GasTelemetry.wanted;

        // Everything the worker needs is in the domain or in these values; nothing here is the world.
        queuedMillis += expected;
        group.running = POOL.submit(() -> {
            long began = System.nanoTime();
            long cpuBegan = GasDomain.cpuNanos();
            if (first) domain.grid.setAmbient(density);
            else if (retune) domain.grid.setAmbientDensity(density);
            int[] mouths = new int[jobs.size()];
            int mouthCount = 0;
            for (int i = 0; i < jobs.size(); i++) {
                int m = jobs.get(i).mouth;
                if (m >= 0) mouths[mouthCount++] = m;
            }
            domain.commitSolids(mouthCount == mouths.length ? mouths : java.util.Arrays.copyOf(mouths, mouthCount));
            double c = domain.grid.soundSpeed();
            double[] trapped = new double[jobs.size()];
            for (int i = 0; i < jobs.size(); i++) {
                Job j = jobs.get(i);
                if (j.covered) {
                    trapped[i] = j.trapped + j.massFlow * dt;
                } else {
                    trapped[i] = j.trapped <= 1e-6 ? 0 : j.trapped * Math.exp(-dt / 0.25);
                    domain.inject(j.sx, j.sy, j.sz, j.ax, j.ay, j.az, j.radius, j.massFlow, j.speed, j.excess, dt);
                }
            }
            double waterFlow = applySprays(domain, waters);
            domain.step((float) dt);
            double steam = domain.grid.steamKgPerSecond(), latent = domain.grid.latentWatts();
            var walls = collectWalls(domain, owners, jobs);
            double millis = (GasDomain.cpuNanos() - cpuBegan) / 1e6;
            Perf.end("gas", began);
            double[] outlet = new double[jobs.size()];
            double peak = domain.grid.peakGaugePressureLastStep();
            for (int i = 0; i < jobs.size(); i++) {
                Job j = jobs.get(i);
                outlet[i] = Math.max(domain.gaugeAt(j.sx, j.sy, j.sz), trapped[i] * c * c);
                peak = Math.max(peak, trapped[i] * c * c);
            }
            Snapshot picture = snapshotWanted ? snapshot(domain, jobs, trapped, c) : null;
            return new Result(jobs, outlet, trapped, peak, domain.grid.cellsLastStep(), millis, steam, latent, waterFlow, walls,
                    tick, picture);
        });
        group.steppedTick = tick;
        group.started = true;
    }

    private List<CraftEntity> sampleWalls(Group group, boolean changed) {
        GasDomain domain = group.domain;
        if (changed || domain.terrainDue(TERRAIN_EVERY)) {
            group.terrainIncomplete = sampleTerrain(domain);
            domain.terrainSampled();
        }
        var owners = new ArrayList<CraftEntity>();
        group.incomplete = sampleCrafts(domain, owners) || group.terrainIncomplete;
        return owners;
    }

    private List<Spray> activeSprays(GasDomain domain, long tick) {
        if (sprays.isEmpty()) return List.of();
        var waters = new ArrayList<Spray>();
        for (Spray sp : sprays.values()) {
            if (tick - sp.tick > TICKS_PER_STEP) continue;
            double cx2 = Math.clamp(sp.position.x, domain.originX(), domain.originX() + domain.nx);
            double cy2 = Math.clamp(sp.position.y, domain.originY(), domain.originY() + domain.ny);
            double cz2 = Math.clamp(sp.position.z, domain.originZ(), domain.originZ() + domain.nz);
            if (sp.position.distanceToSqr(cx2, cy2, cz2) <= sp.range * sp.range) waters.add(sp);
        }
        return waters;
    }

    private static double applySprays(GasDomain domain, List<Spray> waters) {
        double waterFlow = 0;
        for (Spray sp : waters) {
            if (domain.sprayWater(sp.position.x, sp.position.y, sp.position.z, sp.axis.x, sp.axis.y, sp.axis.z,
                    sp.kgPerSecond, sp.halfAngle, sp.range) > 0) waterFlow += sp.kgPerSecond;
        }
        return waterFlow;
    }

    /** Step the old world-space field without reopening mouths or injecting from stopped nozzles. */
    private void stepCooling(Group group, long tick) {
        if (tick - group.steppedTick < TICKS_PER_STEP) return;
        GasDomain domain = group.domain;
        double expected = Math.max(0.3, domain.expectedMillis());
        if (queuedMillis + expected > budgetMillis * Math.max(1, TICKS_PER_STEP)) return;
        sampleWalls(group, false);
        var waters = activeSprays(domain, tick);
        double dt = Math.clamp((tick - group.steppedTick) * TICK_SECONDS, TICK_SECONDS, TICKS_PER_STEP * 2 * TICK_SECONDS);
        boolean snapshotWanted = GasTelemetry.wanted;
        queuedMillis += expected;
        group.running = POOL.submit(() -> {
            long began = System.nanoTime();
            long cpuBegan = GasDomain.cpuNanos();
            domain.commitSolids();
            double waterFlow = applySprays(domain, waters);
            domain.step((float) dt);
            double millis = (GasDomain.cpuNanos() - cpuBegan) / 1e6;
            Perf.end("gas.cooling", began);
            Snapshot picture = snapshotWanted ? snapshot(domain, List.of(), NO_NUMBERS, domain.grid.soundSpeed()) : null;
            return new Result(List.of(), NO_NUMBERS, NO_NUMBERS, domain.grid.peakGaugePressureLastStep(),
                    domain.grid.cellsLastStep(), millis, domain.grid.steamKgPerSecond(), domain.grid.latentWatts(), waterFlow,
                    List.of(), tick, picture);
        });
        group.steppedTick = tick;
    }

    /** Copies one nozzle's jet and decides whether its mouth is covered. Server thread, after the masks are filled. */
    private Job job(GasDomain domain, Member m, List<CraftEntity> owners) {
        Vec3 start = m.start, axis = m.axis;
        int mouth = domain.contains((int) Math.floor(start.x), (int) Math.floor(start.y), (int) Math.floor(start.z))
                ? domain.cell((int) Math.floor(start.x) - domain.originX(), (int) Math.floor(start.y) - domain.originY(),
                        (int) Math.floor(start.z) - domain.originZ()) : -1;
        // A terrain block may occupy the outlet cell itself. Only a source's rasterized hull can be
        // locally opened for a mouth that is actually outside its collision shape.
        int beyondX = (int) Math.floor(start.x + axis.x * 0.6), beyondY = (int) Math.floor(start.y + axis.y * 0.6),
                beyondZ = (int) Math.floor(start.z + axis.z * 0.6);
        boolean covered = mouth >= 0 && domain.terrain[mouth] != 0;
        if (!covered && domain.contains(beyondX, beyondY, beyondZ)) {
            int beyond = domain.cell(beyondX - domain.originX(), beyondY - domain.originY(), beyondZ - domain.originZ());
            covered = beyond != mouth && (domain.terrain[beyond] | domain.craft[beyond]) != 0;
        }
        // A rotating plug can miss the raster entirely. Check the source's actual collision boxes;
        // for a separate craft in the outlet cell, check the craft owning that voxel as well.
        if (!covered && m.source != null) covered = blockedByHull(m.source, start, axis);
        if (!covered && mouth >= 0 && domain.craft[mouth] != 0 && domain.owner[mouth] > 0) {
            CraftEntity occupant = owners.get(domain.owner[mouth] - 1);
            if (occupant != m.source) covered = blockedByHull(occupant, start, axis);
        }
        if (covered) mouth = -1;
        ExhaustJet jet = m.jet;
        double excess = Math.max(0, jet.temperatureKelvin() - ExhaustSample.REFERENCE_TEMPERATURE_KELVIN);
        return new Job(m, start.x, start.y, start.z, axis.x, axis.y, axis.z, jet.radiusMeters(), jet.massFlowKgPerSecond(),
                jet.speedMetersPerSecond(), excess, covered, mouth, m.trapped, m.generation);
    }

    private static boolean blockedByHull(CraftEntity craft, Vec3 start, Vec3 axis) {
        var hull = craft.hull();
        if (hull == null) return false;
        var pose = craft.collisionPose();
        Vec3 begin = pose.localPoint(start);
        return hull.solidAt(begin) || hull.pickSolid(begin, pose.localPoint(start.add(axis.scale(0.6)))) != null;
    }

    /** Hands a finished step's numbers to the nozzles that were in it. */
    private void apply(Group group, Result r) {
        spentMillis += r.millis;
        steamNow += r.steamKgPerSecond;
        latentNow += r.latentWatts;
        waterNow += r.waterKgPerSecond;
        var status = group.incomplete ? GasSample.Status.TERRAIN_INCOMPLETE : GasSample.Status.COMPLETE;
        long now = level.getGameTime();
        group.completedTick = r.tick;
        if (group.coolingSince == Long.MIN_VALUE || r.jobs.isEmpty()) group.snapshot = r.snapshot;
        if (group.coolingSince != Long.MIN_VALUE && r.jobs.isEmpty() && r.active == 0) group.coolingComplete = true;
        for (int i = 0; i < r.jobs.size(); i++) {
            Job job = r.jobs.get(i);
            Member m = job.member;
            if (m.group != group || !m.active(now) || m.generation != job.generation) continue;
            m.trapped = r.trapped[i];
            if (now - r.tick > RESULT_TTL) continue;
            m.lastStep = r.tick;
            m.last = new GasSample(status, r.outlet[i], r.peak, r.active, r.millis, r.walls.get(i));
        }
    }

    /** A copy of the interesting cells of a domain after a step: the ones with real overpressure or heat. */
    private record Snapshot(int ox, int oy, int oz, int nx, int ny, int nz, float[] outlets, boolean[] covered, double trapped,
            int iterations, float residual, int[] cells, float[] gauge, float[] heat, int[] boxes) {}

    private static Snapshot snapshot(GasDomain domain, List<Job> jobs, double[] trapped, double soundSpeed) {
        var grid = domain.grid;
        int cap = GasTelemetry.MAX_CELLS;
        int[] rawCells = new int[cap];
        float[] rawGauge = new float[cap], rawHeat = new float[cap];
        int n = grid.collectTelemetry(cap, 150f, 40f, rawCells, rawGauge, rawHeat);
        int[] cells = n == cap ? rawCells : java.util.Arrays.copyOf(rawCells, n);
        float[] gauge = n == cap ? rawGauge : java.util.Arrays.copyOf(rawGauge, n);
        float[] heat = n == cap ? rawHeat : java.util.Arrays.copyOf(rawHeat, n);
        int shown = Math.min(jobs.size(), GasTelemetry.MAX_OUTLETS);
        float[] outlets = new float[shown * 3];
        boolean[] covered = new boolean[shown];
        double worstTrapped = 0;
        for (int i = 0; i < jobs.size(); i++) worstTrapped = Math.max(worstTrapped, trapped[i] * soundSpeed * soundSpeed);
        for (int i = 0; i < shown; i++) {
            outlets[i * 3] = (float) jobs.get(i).sx;
            outlets[i * 3 + 1] = (float) jobs.get(i).sy;
            outlets[i * 3 + 2] = (float) jobs.get(i).sz;
            covered[i] = jobs.get(i).covered;
        }
        return new Snapshot(domain.originX(), domain.originY(), domain.originZ(), domain.nx, domain.ny, domain.nz, outlets, covered,
                worstTrapped, grid.iterationsLastStep(), grid.residualLastStep(), cells, gauge, heat, domain.packedLocalBoxes());
    }

    /** What the overlay shows for the boxes near {@code from}, nearest first. Server thread only. */
    List<GasTelemetry.View> views(Vec3 from, double radius) {
        long now = level.getGameTime();
        var near = new ArrayList<Group>();
        for (Group g : groups) {
            Snapshot s = g.snapshot;
            if (s == null || now - g.completedTick > RESULT_TTL || s.outlets.length == 0 && s.cells.length == 0) continue;
            if (from.distanceToSqr(g.center) <= radius * radius) near.add(g);
        }
        near.sort(Comparator.comparingDouble(g -> from.distanceToSqr(g.center)));
        var out = new ArrayList<GasTelemetry.View>();
        for (Group g : near) {
            if (out.size() >= GasTelemetry.MAX_DOMAINS) break;
            Snapshot s = g.snapshot;
            double force = 0, heat = 0, outlet = 0, peak = 0;
            int walls = 0, active = 0, nozzles = 0, status = 0;
            double millis = 0;
            for (Member m : g.members) {
                GasSample last = m.last;
                if (last == null || !m.active(now)) continue;
                nozzles++;
                outlet = Math.max(outlet, last.outletGaugePascals());
                peak = Math.max(peak, last.peakGaugePascals());
                active = last.activeCells();
                millis = last.millis();
                status = Math.max(status, last.status().ordinal());
                walls += last.walls().size();
                for (var w : last.walls()) {
                    force += w.forceNewtons().length();
                    heat += w.heatWatts();
                }
            }
            out.add(new GasTelemetry.View(status, nozzles, s.ox, s.oy, s.oz, s.nx, s.ny, s.nz, s.outlets, s.covered,
                    (float) outlet, (float) peak, (float) s.trapped, active, (float) millis, s.iterations, s.residual,
                    (float) force, (float) heat, walls, s.cells, s.gauge, s.heat, s.boxes));
        }
        return out;
    }

    private void rollBudget(long tick) {
        if (budgetTick == tick) return;
        lastTickMillis = spentMillis;
        lastMainMillis = mainMillis;
        mainMillis = 0;
        lastTickSkipped = skipped;
        lastSteam = steamNow;
        lastLatent = latentNow;
        lastWater = waterNow;
        steamNow = 0;
        latentNow = 0;
        waterNow = 0;
        budgetTick = tick;
        spentMillis = 0;
        queuedMillis = 0;
        skipped = 0;
    }

    private static boolean nozzleNearEdge(GasDomain domain, List<Member> active) {
        if (!domain.isPlaced()) return true;
        int ox = domain.originX(), oy = domain.originY(), oz = domain.originZ();
        for (Member m : active) {
            int ix = (int) Math.floor(m.start.x) - ox;
            int iy = (int) Math.floor(m.start.y) - oy;
            int iz = (int) Math.floor(m.start.z) - oz;
            if (ix < 4 || iy < 4 || iz < 4 || ix >= domain.nx - 4 || iy >= domain.ny - 4 || iz >= domain.nz - 4) {
                return true;
            }
        }
        return false;
    }

    private static boolean fitsInDomain(GasDomain domain, GasLayout.Box bounds) {
        return bounds.minX() >= domain.originX() && bounds.maxX() <= domain.originX() + domain.nx
                && bounds.minY() >= domain.originY() && bounds.maxY() <= domain.originY() + domain.ny
                && bounds.minZ() >= domain.originZ() && bounds.maxZ() <= domain.originZ() + domain.nz;
    }

    private static GasLayout.BlockProbe terrainProbe(ServerLevel level) {
        var terrain = new ExhaustFlow.LoadedTerrain(level);
        var pos = new BlockPos.MutableBlockPos();
        return (wx, wy, wz) -> {
            pos.set(wx, wy, wz);
            BlockState state = terrain.getBlockState(pos);
            if (state.isAir() || !state.getFluidState().isEmpty()) return false;
            if (state.isCollisionShapeFullBlock(terrain, pos)) return true;
            var shape = state.getCollisionShape(terrain, pos);
            if (shape.isEmpty()) return false;
            var box = shape.bounds();
            return box.getXsize() * box.getYsize() * box.getZsize() >= 0.4;
        };
    }

    /** A cell holds terrain if a block with a real collision shape fills most of it. Scans only cells inside combined boxes. */
    private boolean sampleTerrain(GasDomain domain) {
        java.util.Arrays.fill(domain.terrain, (byte) 0);
        java.util.Arrays.fill(domain.craft, (byte) 0);
        var terrain = new ExhaustFlow.LoadedTerrain(level);
        var pos = new BlockPos.MutableBlockPos();
        int ox = domain.originX(), oy = domain.originY(), oz = domain.originZ();
        int nx = domain.nx, ny = domain.ny, nz = domain.nz;
        var boxes = domain.localBoxes();
        int uMinX = nx, uMinY = ny, uMinZ = nz, uMaxX = 0, uMaxY = 0, uMaxZ = 0;
        for (var b : boxes) {
            uMinX = Math.min(uMinX, b.minX());
            uMinY = Math.min(uMinY, b.minY());
            uMinZ = Math.min(uMinZ, b.minZ());
            uMaxX = Math.max(uMaxX, b.maxX());
            uMaxY = Math.max(uMaxY, b.maxY());
            uMaxZ = Math.max(uMaxZ, b.maxZ());
        }
        if (uMinX >= uMaxX || uMinY >= uMaxY || uMinZ >= uMaxZ) return false;
        int minY = Math.max(oy + uMinY, level.getMinY());
        int maxY = Math.min(oy + uMaxY, level.getMinY() + level.getHeight());
        boolean incomplete = false;
        if (minY >= maxY) return false;

        int cx0 = (ox + uMinX) >> 4, cx1 = (ox + uMaxX - 1) >> 4;
        int cz0 = (oz + uMinZ) >> 4, cz1 = (oz + uMaxZ - 1) >> 4;
        int sy0 = minY >> 4, sy1 = (maxY - 1) >> 4;
        var source = level.getChunkSource();

        for (int cz = cz0; cz <= cz1; cz++) {
            int zStart = Math.max(oz + uMinZ, cz << 4);
            int zEnd = Math.min(oz + uMaxZ, (cz << 4) + 16);
            for (int cx = cx0; cx <= cx1; cx++) {
                int xStart = Math.max(ox + uMinX, cx << 4);
                int xEnd = Math.min(ox + uMaxX, (cx << 4) + 16);
                if (!chunkOverlapsAnyBox(boxes, xStart - ox, zStart - oz, xEnd - ox, zEnd - oz)) continue;
                LevelChunk chunk = source.getChunkNow(cx, cz);
                if (chunk == null) {
                    incomplete = true;
                    continue;
                }
                LevelChunkSection[] sections = chunk.getSections();
                for (int sy = sy0; sy <= sy1; sy++) {
                    int sIdx = level.getSectionIndex(sy << 4);
                    if (sIdx < 0 || sIdx >= sections.length) continue;
                    LevelChunkSection section = sections[sIdx];
                    if (section.hasOnlyAir()) continue;
                    int yStart = Math.max(minY, sy << 4);
                    int yEnd = Math.min(maxY, (sy << 4) + 16);
                    for (int wz = zStart; wz < zEnd; wz++) {
                        int lz = wz - oz;
                        int sz = wz & 15;
                        for (int wy = yStart; wy < yEnd; wy++) {
                            int ly = wy - oy;
                            int s_y = wy & 15;
                            int row = (lz * ny + ly) * nx;
                            for (int wx = xStart; wx < xEnd; wx++) {
                                int lx = wx - ox;
                                int cell = row + lx;
                                if (domain.region[cell] == 0) continue;
                                BlockState state = section.getBlockState(wx & 15, s_y, sz);
                                if (state.isAir() || !state.getFluidState().isEmpty()) continue;
                                pos.set(wx, wy, wz);
                                byte solid = 0;
                                if (state.isCollisionShapeFullBlock(terrain, pos)) {
                                    solid = 1;
                                } else {
                                    var shape = state.getCollisionShape(terrain, pos);
                                    if (!shape.isEmpty()) {
                                        var box = shape.bounds();
                                        if (box.getXsize() * box.getYsize() * box.getZsize() >= 0.4) solid = 1;
                                    }
                                }
                                if (solid != 0) domain.terrain[cell] = 1;
                            }
                        }
                    }
                }
            }
        }
        return incomplete || terrain.incomplete;
    }

    private static boolean chunkOverlapsAnyBox(List<GasLayout.Box> boxes, int lx0, int lz0, int lx1, int lz1) {
        for (var b : boxes) {
            if (b.maxX() > lx0 && b.minX() < lx1 && b.maxZ() > lz0 && b.minZ() < lz1) return true;
        }
        return false;
    }

    /** Fills the craft mask from the blocks of every craft in the window. Returns true if a limit was hit. */
    private boolean sampleCrafts(GasDomain domain, List<CraftEntity> owners) {
        domain.clearCraft();
        var sections = HullCollisions.sectionsIfPresent(level);
        if (sections == null) return false;
        var box = new AABB(domain.originX(), domain.originY(), domain.originZ(),
                domain.originX() + domain.nx, domain.originY() + domain.ny, domain.originZ() + domain.nz);
        var near = new ArrayList<CraftEntity>();
        sections.anyNear(box, craft -> {
            if (!craft.isRemoved() && craft.hull() != null && craft.getBoundingBox().intersects(box)) near.add(craft);
            return near.size() > 32;
        });
        int budget = MAX_CRAFT_BLOCKS;
        for (CraftEntity craft : near) {
            var blocks = craft.hull().blocks;
            if (blocks.size() > budget) return true;
            budget -= blocks.size();
            owners.add(craft);
            short id = (short) owners.size();
            var pose = craft.collisionPose();
            for (CraftBlock b : blocks) {
                if (b.state().isAir() || !b.state().getFluidState().isEmpty() && !b.state().canOcclude()) continue;
                BlockPos offset = b.offset();
                Vec3 world = pose.worldPoint(new Vec3(offset.getX(), offset.getY(), offset.getZ()));
                int x = (int) Math.floor(world.x) - domain.originX(), y = (int) Math.floor(world.y) - domain.originY(),
                        z = (int) Math.floor(world.z) - domain.originZ();
                if (x < 0 || y < 0 || z < 0 || x >= domain.nx || y >= domain.ny || z >= domain.nz) continue;
                int cell = domain.cell(x, y, z);
                domain.craft[cell] = 1;
                domain.owner[cell] = id;
                domain.block[cell] = offset.asLong();
            }
        }
        return near.size() > 32;
    }

    private record Key(int owner, long block) {}

    private static final class Load {
        double fx, fy, fz, heat, px, py, pz, shear;
        int faces;
    }

    /**
     * The loads of every wall in the box, each given to the nozzle whose outlet is nearest to it, so that a wall is
     * reported once however many nozzles share the box. One list per job, largest first.
     */
    private List<List<GasSample.WallLoad>> collectWalls(GasDomain domain, List<CraftEntity> owners, List<Job> jobs) {
        var loads = new HashMap<Key, Load>();
        double[] faces = domain.grid.collectWallFaces(300f, 1000f);
        double area = (double) domain.grid.h * domain.grid.h;
        int nx = domain.nx, ny = domain.ny;
        int ox = domain.originX(), oy = domain.originY(), oz = domain.originZ();
        for (int i = 0; i < faces.length; i += 7) {
            int cell = (int) faces[i];
            int sx = cell % nx;
            int sy = (cell / nx) % ny;
            int sz = cell / (nx * ny);
            double fnx = faces[i + 1], fny = faces[i + 2], fnz = faces[i + 3];
            double gauge = faces[i + 4], watts = faces[i + 5], shear = faces[i + 6];
            int owner = domain.craft[cell] != 0 ? domain.owner[cell] : 0;
            long block = owner == 0 ? BlockPos.asLong(ox + sx, oy + sy, oz + sz) : domain.block[cell];
            var load = loads.computeIfAbsent(new Key(owner, block), k -> new Load());
            double force = gauge * area;
            // The gas pushes the wall away from itself: against the normal, which points from the wall into the gas.
            load.fx -= fnx * force;
            load.fy -= fny * force;
            load.fz -= fnz * force;
            load.heat += watts;
            load.shear = Math.max(load.shear, shear);
            load.px += ox + sx + 0.5;
            load.py += oy + sy + 0.5;
            load.pz += oz + sz + 0.5;
            load.faces++;
        }
        var per = new ArrayList<List<GasSample.WallLoad>>(jobs.size());
        for (int i = 0; i < jobs.size(); i++) per.add(new ArrayList<>());
        var handles = new CraftHandle[owners.size() + 1];
        for (var e : loads.entrySet()) {
            int owner = e.getKey().owner;
            CraftHandle handle = null;
            if (owner != 0) {
                if (handles[owner] == null) handles[owner] = InternalApi.handle(owners.get(owner - 1));
                handle = handles[owner];
            }
            var l = e.getValue();
            double wx = l.px / l.faces, wy = l.py / l.faces, wz = l.pz / l.faces;
            int nearest = 0;
            double best = Double.MAX_VALUE;
            for (int i = 0; i < jobs.size(); i++) {
                Job j = jobs.get(i);
                double d = (j.sx - wx) * (j.sx - wx) + (j.sy - wy) * (j.sy - wy) + (j.sz - wz) * (j.sz - wz);
                if (d < best) { best = d; nearest = i; }
            }
            // A craft's force is in world space: it acts on the craft wherever it is pointing.
            per.get(nearest).add(new GasSample.WallLoad(handle, BlockPos.of(e.getKey().block), new Vec3(l.fx, l.fy, l.fz), l.heat, l.shear));
        }
        for (var list : per) {
            list.sort((a, b) -> Double.compare(b.forceNewtons().lengthSqr() + b.heatWatts() * b.heatWatts(),
                    a.forceNewtons().lengthSqr() + a.heatWatts() * a.heatWatts()));
            while (list.size() > MAX_WALLS) list.removeLast();
        }
        return per;
    }
}
