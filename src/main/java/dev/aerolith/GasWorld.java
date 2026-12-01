package dev.aerolith;

import dev.aerolith.api.CraftHandle;
import dev.aerolith.api.ExhaustJet;
import dev.aerolith.api.ExhaustSample;
import dev.aerolith.api.GasSample;
import dev.aerolith.gas.GasDomain;
import dev.aerolith.gas.GasLayout;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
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
    /** A solid this close ahead of the nozzle makes it a pad: the gas turns and runs along the surface, so the box goes wide. */
    static final double PAD_NEAR = 12, PAD_FAR = 18;
    private static final int PROBE_EVERY = 20, REGROUP_EVERY = 40, MEMBER_TTL = 20;
    /**
     * A nozzle counts as firing for this many ticks after it last asked. The caller need not ask about every nozzle every
     * tick (Juno shares a per-tick ray budget among its engines by rotation, so with many engines each is asked about
     * every few ticks), and a nozzle that is skipped for a tick is still burning.
     */
    private static final int FIRING_TICKS = 8;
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
    private long nextRegroup;
    private long budgetTick = Long.MIN_VALUE;
    private double spentMillis;
    /** Work asked of the workers this tick, by the estimates of the groups' costs, in milliseconds. */
    private double queuedMillis;
    private int skipped;
    private double lastTickMillis;
    private double mainMillis, lastMainMillis;
    private int lastTickSkipped;

    /** One nozzle that has asked. Fields are server-thread only; {@code trapped} belongs to whoever holds the group's domain. */
    private static final class Member {
        final Object key;
        CraftEntity source;
        ExhaustJet jet;
        Vec3 start = Vec3.ZERO, axis = Vec3.ZERO;
        long tick = Long.MIN_VALUE;
        Group group;
        GasSample last;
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
        long tick = Long.MIN_VALUE;
        final List<Member> members = new ArrayList<>();
        /** The step running on a worker, or null. While it is not done, only the worker may touch the domain. */
        volatile Future<Result> running;
        /** The last step's picture for the overlay; written by the worker only while someone is watching. */
        volatile Snapshot snapshot;
        boolean incomplete;
    }

    /** What a nozzle puts into a step, copied on the server thread. */
    private record Job(Member member, double sx, double sy, double sz, double ax, double ay, double az, double radius,
            double massFlow, double speed, double excess, boolean covered, int mouth, double trapped) {}

    /** What a step gives back, in the order of its jobs. */
    private record Result(List<Job> jobs, double[] outlet, double[] trapped, double peak, int active, double millis,
            List<List<GasSample.WallLoad>> walls) {}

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

    record Stats(int nozzles, int groups, double workerMillisLastTick, double mainMillisLastTick, double budgetMillis, int skippedLastTick) {}

    Stats stats() {
        return new Stats(members.size(), groups.size(), lastTickMillis, lastMainMillis, budgetMillis, lastTickSkipped);
    }

    void forget(Object key) {
        Member m = members.remove(key);
        if (m != null && m.group != null) m.group.members.remove(m);
    }

    /** Notes the nozzle's jet for this tick and returns the latest finished result for it. Server thread only. */
    GasSample simulate(CraftEntity source, Object key, ExhaustJet jet) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Simulate gas on the server thread");
        if (source != null && (source.isRemoved() || source.level() != level || source.hull() == null)) {
            throw new IllegalArgumentException("Gas needs a live source in this level");
        }
        Vec3 start = source == null ? jet.outlet() : source.collisionPose().worldPoint(jet.outlet());
        Vec3 axis = source == null ? jet.axis() : Hull.rotate(source.orientation(1), jet.axis());
        if (Math.abs(start.x) > 30_000_000 || Math.abs(start.y) > 30_000_000 || Math.abs(start.z) > 30_000_000) {
            throw new IllegalArgumentException("Gas outlet is outside world coordinates");
        }
        Member m = members.get(key);
        if (m == null) {
            m = new Member(key);
            members.put(key, m);
        }
        if (m.group == null) dirty = true;
        m.source = source;
        m.jet = jet;
        m.start = start;
        m.axis = axis;
        m.tick = level.getGameTime();
        return m.last != null ? m.last : pending();
    }

    /** What a caller sees before the first step has finished: nothing is known yet, so nothing is claimed. */
    private static GasSample pending() {
        return new GasSample(GasSample.Status.BUDGET_EXHAUSTED, 0, 0, 0, 0, List.of());
    }

    /** Once per tick, at its end: groups the nozzles and starts the steps that are due. Server thread only. */
    void flush() {
        long tick = level.getGameTime();
        rollBudget(tick);
        if (members.isEmpty() && groups.isEmpty()) return;
        long began = System.nanoTime();
        var gone = new ArrayList<Member>();
        for (Member m : members.values()) if (tick - m.tick > MEMBER_TTL) gone.add(m);
        for (Member m : gone) forget(m.key);
        var active = new ArrayList<Member>();
        for (Member m : members.values()) {
            if (!m.active(tick)) continue;
            refresh(m);
            active.add(m);
        }
        if (!gone.isEmpty()) dirty = true;
        if (dirty || tick >= nextRegroup) {
            regroup(active);
            dirty = false;
            nextRegroup = tick + REGROUP_EVERY;
        }
        for (Group g : groups) stepGroup(g, tick);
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
     * Sorts the active nozzles into groups: a nozzle joins the first group that has an outlet within {@link GasLayout#JOIN} and
     * would not stretch it past {@link GasLayout#MAX_EXTENT} along any axis. A group is kept, with its gas, as long as most of its nozzles
     * are still together, so engines that start one after the other, or one that bursts, do not wipe the plume.
     */
    private void regroup(List<Member> active) {
        active.sort(Comparator.<Member>comparingDouble(m -> m.start.x).thenComparingDouble(m -> m.start.z)
                .thenComparingDouble(m -> m.start.y).thenComparing(m -> m.key.hashCode()));
        var points = new ArrayList<double[]>(active.size());
        for (Member m : active) points.add(new double[]{m.start.x, m.start.y, m.start.z});
        var clusters = new ArrayList<List<Member>>();
        for (var indices : GasLayout.cluster(points)) {
            var members = new ArrayList<Member>(indices.size());
            for (int i : indices) members.add(active.get(i));
            clusters.add(members);
        }
        var next = new ArrayList<Group>();
        var claimed = new java.util.IdentityHashMap<Group, Boolean>();
        for (var cluster : clusters) {
            var votes = new java.util.IdentityHashMap<Group, Integer>();
            for (Member m : cluster) if (m.group != null && !claimed.containsKey(m.group)) votes.merge(m.group, 1, Integer::sum);
            Group keep = null;
            int best = 0;
            for (var e : votes.entrySet()) if (e.getValue() > best) { best = e.getValue(); keep = e.getKey(); }
            if (keep == null) keep = new Group();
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
        groups = next;
    }

    private void stepGroup(Group group, long tick) {
        // Collect a finished step.
        Future<Result> running = group.running;
        if (running != null) {
            if (!running.isDone()) return;
            group.running = null;
            try {
                apply(group, running.get());
            } catch (Exception e) {
                LOGGER.warn("Gas step failed", e);
            }
        }
        var active = new ArrayList<Member>();
        for (Member m : group.members) if (m.active(tick)) active.add(m);
        if (active.isEmpty()) return;
        group.tick = tick;
        // Not stepped again within TICKS_PER_STEP ticks of the last one.
        if (group.started && tick - group.steppedTick < TICKS_PER_STEP) return;

        double expected = group.started && group.domain != null ? Math.max(0.3, group.domain.expectedMillis()) : 3.0;
        if (group.domain != null && group.domain.cells() > 0 && !group.started) expected = 0.0006 * group.domain.cells();
        if (queuedMillis + expected > budgetMillis * Math.max(1, TICKS_PER_STEP)) {
            skipped++;
            if (group.domain != null) group.domain.skipped();
            return;
        }

        // The group's reach and direction: centroid and spread of its outlets, mean of their axes.
        double cx = 0, cy = 0, cz = 0, ax = 0, ay = 0, az = 0;
        double minX = Double.MAX_VALUE, minY = Double.MAX_VALUE, minZ = Double.MAX_VALUE, maxX = -Double.MAX_VALUE, maxY = -Double.MAX_VALUE, maxZ = -Double.MAX_VALUE;
        for (Member m : active) {
            cx += m.start.x; cy += m.start.y; cz += m.start.z;
            ax += m.axis.x; ay += m.axis.y; az += m.axis.z;
            minX = Math.min(minX, m.start.x); maxX = Math.max(maxX, m.start.x);
            minY = Math.min(minY, m.start.y); maxY = Math.max(maxY, m.start.y);
            minZ = Math.min(minZ, m.start.z); maxZ = Math.max(maxZ, m.start.z);
        }
        int n = active.size();
        cx /= n; cy /= n; cz /= n;
        Vec3 axis = new Vec3(ax, ay, az);
        axis = axis.lengthSqr() < 1e-6 ? active.getFirst().axis : axis.normalize();
        int[] extent = {(int) Math.ceil(maxX - minX), (int) Math.ceil(maxY - minY), (int) Math.ceil(maxZ - minZ)};
        double bx = Math.abs(axis.x), by = Math.abs(axis.y), bz = Math.abs(axis.z);
        int dominant = bx >= by && bx >= bz ? 0 : by >= bz ? 1 : 2;

        // The shape of the box follows the surroundings: near a solid straight ahead of a nozzle (a pad) the jet turns and
        // runs along the surface, which wants width; in the open it wants length. The change has a gap, so it does not flip
        // on the edge. A new shape starts from still air: it is rare, and the plume rebuilds in a second.
        boolean reshape = group.domain == null;
        if (tick >= group.nextProbe) {
            group.nextProbe = tick + PROBE_EVERY;
            boolean pad = false;
            int stride = Math.max(1, n / 4);
            for (int i = 0; i < n && !pad; i += stride) pad = solidAhead(active.get(i).start, active.get(i).axis, group.pad ? PAD_FAR : PAD_NEAR);
            if (pad != group.pad) {
                group.pad = pad;
                reshape = true;
            }
        }
        int[] want = GasLayout.dimensions(extent, dominant, group.pad);
        if (group.domain != null && (want[0] > group.domain.nx || want[1] > group.domain.ny || want[2] > group.domain.nz)) reshape = true;
        if (reshape) {
            group.domain = new GasDomain(want[0], want[1], want[2]);
            LOGGER.info("Gas domain for {} nozzle(s) is {}x{}x{} ({})", n, want[0], want[1], want[2], group.pad ? "pad" : "open air");
            group.snapshot = null;
            group.started = false;
        }
        GasDomain domain = group.domain;

        // The air the plume runs into: its density here.
        float density = (float) WorldPhysics.of(level).environment().airDensityAt(new Vec3(cx, cy, cz));
        boolean first = !group.started;
        boolean retune = !first && Math.abs(density - domain.grid.ambientDensity()) > 0.02f * Math.max(density, 0.05f);

        boolean moved = domain.follow(cx, cy, cz, axis.x, axis.y, axis.z);
        if (moved || domain.terrainDue(TERRAIN_EVERY)) {
            group.incomplete = sampleTerrain(domain);
            domain.terrainSampled();
        }
        var owners = new ArrayList<CraftEntity>();
        sampleCrafts(domain, owners);
        double seconds = group.steppedTick == Long.MIN_VALUE ? TICKS_PER_STEP * TICK_SECONDS
                : Math.clamp((tick - group.steppedTick) * TICK_SECONDS, TICK_SECONDS, TICKS_PER_STEP * 2 * TICK_SECONDS);

        var jobs = new ArrayList<Job>(n);
        for (Member m : active) jobs.add(job(domain, m));
        final double dt = seconds;
        final boolean snapshotWanted = GasTelemetry.wanted;
        final GasSample.Status status = group.incomplete ? GasSample.Status.TERRAIN_INCOMPLETE : GasSample.Status.COMPLETE;

        // Everything the worker needs is in the domain or in these values; nothing here is the world.
        queuedMillis += expected;
        group.running = POOL.submit(() -> {
            long began = System.nanoTime();
            long cpuBegan = GasDomain.cpuNanos();
            if (first) domain.grid.setAmbient(density);
            else if (retune) domain.grid.setAmbientDensity(density);
            domain.commitSolids(jobs.stream().mapToInt(Job::mouth).filter(c -> c >= 0).toArray());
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
            domain.step((float) dt);
            var walls = collectWalls(domain, owners, jobs);
            double millis = (GasDomain.cpuNanos() - cpuBegan) / 1e6;
            Perf.end("gas", began);
            double[] outlet = new double[jobs.size()];
            double peak = domain.grid.peakGaugePressure();
            for (int i = 0; i < jobs.size(); i++) {
                Job j = jobs.get(i);
                outlet[i] = Math.max(domain.gaugeAt(j.sx, j.sy, j.sz), trapped[i] * c * c);
                peak = Math.max(peak, trapped[i] * c * c);
            }
            if (snapshotWanted) group.snapshot = snapshot(domain, jobs, trapped, c);
            return new Result(jobs, outlet, trapped, peak, domain.grid.cellsLastStep(), millis, walls);
        });
        group.steppedTick = tick;
        group.started = true;
    }

    /** Copies one nozzle's jet and decides whether its mouth is covered. Server thread, after the masks are filled. */
    private Job job(GasDomain domain, Member m) {
        Vec3 start = m.start, axis = m.axis;
        int mouth = domain.contains((int) Math.floor(start.x), (int) Math.floor(start.y), (int) Math.floor(start.z))
                ? domain.cell((int) Math.floor(start.x) - domain.originX(), (int) Math.floor(start.y) - domain.originY(),
                        (int) Math.floor(start.z) - domain.originZ()) : -1;
        // The mouth is covered when the cell just beyond the outlet holds something solid, terrain or a block of a craft.
        // (A ray from the outlet would not do: the outlet is meant to sit just outside the nozzle's own shape, so a block
        // that plugs it can put the starting point a hair inside that block, and a ray starting inside finds nothing.)
        boolean covered = false;
        int beyondX = (int) Math.floor(start.x + axis.x * 0.6), beyondY = (int) Math.floor(start.y + axis.y * 0.6),
                beyondZ = (int) Math.floor(start.z + axis.z * 0.6);
        if (domain.contains(beyondX, beyondY, beyondZ)) {
            int beyond = domain.cell(beyondX - domain.originX(), beyondY - domain.originY(), beyondZ - domain.originZ());
            covered = beyond != mouth && (domain.terrain[beyond] | domain.craft[beyond]) != 0;
        }
        ExhaustJet jet = m.jet;
        double excess = Math.max(0, jet.temperatureKelvin() - ExhaustSample.REFERENCE_TEMPERATURE_KELVIN);
        return new Job(m, start.x, start.y, start.z, axis.x, axis.y, axis.z, jet.radiusMeters(), jet.massFlowKgPerSecond(),
                jet.speedMetersPerSecond(), excess, covered, mouth, m.trapped);
    }

    /** Hands a finished step's numbers to the nozzles that were in it. */
    private void apply(Group group, Result r) {
        spentMillis += r.millis;
        var status = group.incomplete ? GasSample.Status.TERRAIN_INCOMPLETE : GasSample.Status.COMPLETE;
        for (int i = 0; i < r.jobs.size(); i++) {
            Member m = r.jobs.get(i).member;
            m.trapped = r.trapped[i];
            m.last = new GasSample(status, r.outlet[i], r.peak, r.active, r.millis, r.walls.get(i));
        }
    }

    /** A copy of the interesting cells of a domain after a step: the ones with real overpressure or heat. */
    private record Snapshot(int ox, int oy, int oz, int nx, int ny, int nz, float[] outlets, boolean[] covered, double trapped,
            int iterations, float residual, int[] cells, float[] gauge, float[] heat) {}

    private static Snapshot snapshot(GasDomain domain, List<Job> jobs, double[] trapped, double soundSpeed) {
        var grid = domain.grid;
        int cap = GasTelemetry.MAX_CELLS;
        long[] keys = new long[domain.cells()];
        int count = 0;
        for (int z = 0; z < domain.nz; z++) for (int y = 0; y < domain.ny; y++) for (int x = 0; x < domain.nx; x++) {
            if (grid.isSolid(x, y, z)) continue;
            float g = grid.gaugePressure(x, y, z), h = grid.heat(x, y, z);
            if (Math.abs(g) < 150 && h < 40) continue;
            float score = Math.abs(g) / 2000f + h / 500f;
            keys[count++] = ((long) Float.floatToIntBits(score) << 32) | domain.cell(x, y, z);
        }
        java.util.Arrays.sort(keys, 0, count);
        int n = Math.min(count, cap);
        int[] cells = new int[n];
        float[] gauge = new float[n], heat = new float[n];
        for (int i = 0; i < n; i++) {
            int index = (int) keys[count - 1 - i];
            int x = index % domain.nx, y = index / domain.nx % domain.ny, z = index / (domain.nx * domain.ny);
            cells[i] = x | y << 8 | z << 16;
            gauge[i] = grid.gaugePressure(x, y, z);
            heat[i] = grid.heat(x, y, z);
        }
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
                worstTrapped, grid.iterationsLastStep(), grid.residualLastStep(), cells, gauge, heat);
    }

    /** What the overlay shows for the boxes near {@code from}, nearest first. Server thread only. */
    List<GasTelemetry.View> views(Vec3 from, double radius) {
        long now = level.getGameTime();
        var near = new ArrayList<Group>();
        for (Group g : groups) {
            Snapshot s = g.snapshot;
            if (s == null || s.outlets.length == 0 || now - g.tick > 20) continue;
            if (from.distanceToSqr(s.outlets[0], s.outlets[1], s.outlets[2]) <= radius * radius) near.add(g);
        }
        near.sort(Comparator.comparingDouble(g -> from.distanceToSqr(g.snapshot.outlets[0], g.snapshot.outlets[1], g.snapshot.outlets[2])));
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
                    (float) force, (float) heat, walls, s.cells, s.gauge, s.heat));
        }
        return out;
    }

    private void rollBudget(long tick) {
        if (budgetTick == tick) return;
        lastTickMillis = spentMillis;
        lastMainMillis = mainMillis;
        mainMillis = 0;
        lastTickSkipped = skipped;
        budgetTick = tick;
        spentMillis = 0;
        queuedMillis = 0;
        skipped = 0;
    }

    /**
     * Whether there is something solid within {@code reach} metres ahead of the nozzle, measured along its axis. One ray
     * down the axis is not enough: a pad has a trench or a crater right under the nozzle (the jet burns one if there is
     * none), and the ray goes down the hole. So the axis and a ring of eight rays 55 degrees off it are looked along; the
     * slanted ones reach the same depth ahead, further to the side, and find the rim of the pad.
     */
    private boolean solidAhead(Vec3 start, Vec3 axis, double reach) {
        var terrain = new ExhaustFlow.LoadedTerrain(level);
        if (ExhaustFlow.firstContact(terrain, List.of(), start, start.add(axis.scale(reach))) != null) return true;
        Vec3 helper = Math.abs(axis.y) < 0.9 ? new Vec3(0, 1, 0) : new Vec3(1, 0, 0);
        Vec3 u = axis.cross(helper).normalize(), v = axis.cross(u);
        double along = Math.cos(Math.toRadians(55)), across = Math.sin(Math.toRadians(55));
        for (int k = 0; k < 8; k++) {
            double angle = k * Math.PI / 4;
            Vec3 direction = axis.scale(along).add(u.scale(across * Math.cos(angle))).add(v.scale(across * Math.sin(angle)));
            if (ExhaustFlow.firstContact(terrain, List.of(), start, start.add(direction.scale(reach / along))) != null) return true;
        }
        return false;
    }

    /** A cell holds terrain if a block with a real collision shape fills most of it. Returns whether chunks were missing. */
    private boolean sampleTerrain(GasDomain domain) {
        var terrain = new ExhaustFlow.LoadedTerrain(level);
        var pos = new BlockPos.MutableBlockPos();
        for (int z = 0; z < domain.nz; z++) for (int y = 0; y < domain.ny; y++) for (int x = 0; x < domain.nx; x++) {
            pos.set(domain.originX() + x, domain.originY() + y, domain.originZ() + z);
            BlockState state = terrain.getBlockState(pos);
            byte solid = 0;
            if (!state.isAir() && state.getFluidState().isEmpty()) {
                var shape = state.getCollisionShape(terrain, pos);
                if (!shape.isEmpty()) {
                    var box = shape.bounds();
                    solid = (byte) (box.getXsize() * box.getYsize() * box.getZsize() >= 0.4 ? 1 : 0);
                }
            }
            int cell = domain.cell(x, y, z);
            domain.terrain[cell] = solid;
            domain.craft[cell] = 0;
        }
        return terrain.incomplete;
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
        return false;
    }

    private record Key(int owner, long block) {}

    private static final class Load {
        double fx, fy, fz, heat, px, py, pz;
        int faces;
    }

    /**
     * The loads of every wall in the box, each given to the nozzle whose outlet is nearest to it, so that a wall is
     * reported once however many nozzles share the box. One list per job, largest first.
     */
    private List<List<GasSample.WallLoad>> collectWalls(GasDomain domain, List<CraftEntity> owners, List<Job> jobs) {
        var loads = new HashMap<Key, Load>();
        domain.grid.forEachWallFace((sx, sy, sz, nx, ny, nz, gauge, watts, area) -> {
            if (Math.abs(gauge) < 300 && watts < 1000) return;
            int cell = domain.cell(sx, sy, sz);
            int owner = domain.craft[cell] != 0 ? domain.owner[cell] : 0;
            long block = owner == 0 ? BlockPos.asLong(domain.originX() + sx, domain.originY() + sy, domain.originZ() + sz) : domain.block[cell];
            var load = loads.computeIfAbsent(new Key(owner, block), k -> new Load());
            double force = gauge * area;
            // The gas pushes the wall away from itself: against the normal, which points from the wall into the gas.
            load.fx -= nx * force;
            load.fy -= ny * force;
            load.fz -= nz * force;
            load.heat += watts;
            load.px += domain.originX() + sx + 0.5;
            load.py += domain.originY() + sy + 0.5;
            load.pz += domain.originZ() + sz + 0.5;
            load.faces++;
        });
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
            per.get(nearest).add(new GasSample.WallLoad(handle, BlockPos.of(e.getKey().block), new Vec3(l.fx, l.fy, l.fz), l.heat));
        }
        for (var list : per) {
            list.sort((a, b) -> Double.compare(b.forceNewtons().lengthSqr() + b.heatWatts() * b.heatWatts(),
                    a.forceNewtons().lengthSqr() + a.heatWatts() * a.heatWatts()));
            while (list.size() > MAX_WALLS) list.removeLast();
        }
        return per;
    }
}
