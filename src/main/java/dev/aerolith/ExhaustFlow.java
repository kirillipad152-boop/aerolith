package dev.aerolith;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static dev.aerolith.api.ExhaustSample.REFERENCE_TEMPERATURE_KELVIN;
import dev.aerolith.api.ExhaustJet;
import dev.aerolith.api.ExhaustSample;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

final class ExhaustFlow {
    private static final int MAX_GRID = 5;
    private static final int MAX_DEFLECTIONS = 2;
    private static final double WALL_RANGE = 12;
    private static final double REFERENCE_AIR_DENSITY = 1.225;
    private static final List<List<PlumeCell>> GRIDS = java.util.stream.IntStream.rangeClosed(0, MAX_GRID)
            .mapToObj(ExhaustFlow::grid).toList();
    static final int MAX_RAYS = rayBudget(GRIDS.getLast().size());
    private static final int MAX_HULLS = 32;

    private ExhaustFlow() {}

    static ExhaustSample sample(ServerLevel level, CraftEntity source, ExhaustJet jet) {
        return sample(level, source, jet, null);
    }

    static ExhaustSample sample(ServerLevel level, CraftEntity source, ExhaustJet jet, ServerPlayer operator) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Sample exhaust on the server thread");
        if (source != null && (source.isRemoved() || source.level() != level || source.hull() == null
                || level.getEntity(source.getId()) != source || !source.hull().localBounds.inflate(8).contains(jet.outlet()))) {
            throw new IllegalArgumentException("Exhaust needs a live source in this level and an outlet near its hull");
        }
        Vec3 start = source == null ? jet.outlet() : source.collisionPose().worldPoint(jet.outlet());
        if (Math.abs(start.x) > 30_000_000 || Math.abs(start.y) > 30_000_000 || Math.abs(start.z) > 30_000_000) {
            throw new IllegalArgumentException("Exhaust outlet is outside world coordinates");
        }
        long tick = level.getGameTime();
        if (jet.massFlowKgPerSecond() == 0) return new ExhaustSample(level.dimension(), tick, ExhaustSample.Status.COMPLETE, List.of());
        Vec3 axis = source == null ? jet.axis() : Hull.rotate(source.orientation(1), jet.axis());
        var physics = WorldPhysics.of(level);
        double density = physics.environment().airDensityAt(start);
        // shortcut: local density is a confinement/entrainment proxy; no nozzle pressure or variable-density flow solver.
        double lowerConfinement = 0.5 - density / (density + REFERENCE_AIR_DENSITY);
        double spread = Math.min(1, Math.tan(jet.halfAngleRadians()) * (1 + lowerConfinement));
        double radius = jet.radiusMeters();
        double range = jet.rangeMeters();
        double thermalRange = Math.min(32, Math.min(24, 8 + 12 * radius) * (1 + 0.7 * lowerConfinement));
        int grid = radius == 0 && spread == 0 ? 0
                : Math.clamp((int) Math.ceil((radius + Math.min(thermalRange, range) * spread) / 0.7), 2, MAX_GRID);
        List<PlumeCell> cells = GRIDS.get(grid);
        if (!physics.claimExhaustSample(rayBudget(cells.size()))) return exhausted(level, tick);
        double directSpread = range * spread / Math.sqrt(1 + spread * spread);
        AABB bounds = new AABB(start, start.add(axis.scale(range))).inflate(radius + directSpread
                + Math.min(range, WALL_RANGE * MAX_DEFLECTIONS) + 1);
        var nearby = new ArrayList<CraftEntity>();
        var sections = HullCollisions.sectionsIfPresent(level);
        // shortcut: refuse unusually dense plume regions rather than silently omitting obstacles; revisit with profiling.
        if (sections != null && sections.anyNear(bounds, craft -> {
            if (craft.isRemoved() || craft.hull() == null || !craft.getBoundingBox().intersects(bounds)) return false;
            nearby.add(craft);
            return nearby.size() > MAX_HULLS;
        })) return exhausted(level, tick);

        var terrain = new LoadedTerrain(level);
        Vec3 perpendicular = axis.cross(Math.abs(axis.y) < 0.9 ? new Vec3(0, 1, 0) : new Vec3(1, 0, 0)).normalize();
        Vec3 tangent = axis.cross(perpendicular);
        var rays = new ArrayList<ExhaustSample.Ray>(cells.size());
        var players = new LinkedHashMap<ServerPlayer, ExhaustSample.PlayerExposure>();
        var exposed = level.players().stream().filter(player -> player.isAlive() && !player.isSpectator()
                && player.getBoundingBox().intersects(bounds)).toList();
        var trace = new Trace(terrain, nearby, exposed, rays, players, operator, jet, spread, thermalRange, cells.size());
        for (var cell : cells) {
            Vec3 radial = cell.u == 0 && cell.v == 0 ? Vec3.ZERO : perpendicular.scale(cell.u).add(tangent.scale(cell.v));
            Vec3 from = start.add(radial.scale(radius));
            Vec3 heading = axis.add(radial.scale(spread)).normalize();
            trace.ray(from, heading.scale(jet.speedMetersPerSecond()), source == null ? Vec3.ZERO : source.velocityAt(from),
                    radial, 0, range, jet.massFlowKgPerSecond() * cell.weight, jet.temperatureKelvin());
        }
        return new ExhaustSample(level.dimension(), tick,
                terrain.incomplete ? ExhaustSample.Status.TERRAIN_INCOMPLETE : ExhaustSample.Status.COMPLETE,
                rays, List.copyOf(players.values()));
    }

    private record PlumeCell(double u, double v, double weight) {}

    private static List<PlumeCell> grid(int n) {
        var cells = new ArrayList<PlumeCell>();
        cells.add(new PlumeCell(0, 0, 1));
        double sum = 1;
        // shortcut: bounded Gaussian disk quadrature; very wide or grazing footprints can still undersample.
        for (int u = -n; u <= n; u++) for (int v = -n; v <= n; v++) {
            int r2 = u * u + v * v;
            if (r2 == 0 || r2 > n * n) continue;
            double weight = Math.exp(-3.0 * r2 / (n * n));
            cells.add(new PlumeCell((double) u / n, (double) v / n, weight));
            sum += weight;
        }
        double total = sum;
        return cells.stream().map(cell -> new PlumeCell(cell.u, cell.v, cell.weight / total)).toList();
    }

    private static int rayBudget(int direct) {
        return (direct + 1) * (MAX_DEFLECTIONS + 1) - 1;
    }

    private record PlayerContact(ServerPlayer player, Vec3 along, Vec3 offAxis, double travelled, double coverage) {}

    private record Trace(LoadedTerrain terrain, List<CraftEntity> nearby, List<ServerPlayer> exposed,
            List<ExhaustSample.Ray> rays, Map<ServerPlayer, ExhaustSample.PlayerExposure> players,
            ServerPlayer operator, ExhaustJet jet, double spread, double thermalRange, int cells) {
        void ray(Vec3 from, Vec3 velocity, Vec3 carrier, Vec3 bias, int deflections,
                double remaining, double flow, double temperature) {
            double range = deflections == 0 ? remaining : Math.min(remaining, WALL_RANGE);
            Vec3 end = from.add(velocity.scale(range / velocity.length()));
            Contact hit = firstContact(terrain, nearby, from, end);
            if (hit != null) end = hit.point;
            double path = jet.rangeMeters() - remaining;
            double travelled = from.distanceTo(end);
            var body = playerContact(from, end, path, travelled, deflections);
            if (body != null) {
                var player = body.player;
                double bodyRadius = cellRadius(path, body.travelled, deflections);
                double interceptedFlow = flow * body.coverage * Math.min(1, 0.45 / Math.max(1e-9, Math.PI * bodyRadius * bodyRadius));
                double bodyTemperature = cool(temperature, path, body.travelled, deflections);
                Vec3 relative = velocity.add(carrier).subtract(player.getDeltaMovement().scale(20));
                double watts = 0.05 * interceptedFlow * jet.specificHeatJoulesPerKgKelvin()
                        * Math.max(0, bodyTemperature - REFERENCE_TEMPERATURE_KELVIN);
                var force = relative.scale(interceptedFlow);
                players.merge(player, new ExhaustSample.PlayerExposure(player, force, watts),
                        (a, b) -> new ExhaustSample.PlayerExposure(player, a.forceNewtons().add(b.forceNewtons()),
                                a.depositedHeatingWatts() + b.depositedHeatingWatts()));
                flow -= interceptedFlow;
                if (flow == 0) {
                    rays.add(new ExhaustSample.Ray(from, body.along, null, deflections, bodyRadius, bodyTemperature));
                    return;
                }
            }
            double cellRadius = cellRadius(path, travelled, deflections);
            double area = Math.PI * cellRadius * cellRadius;
            double localTemperature = cool(temperature, path, travelled, deflections);
            if (hit == null) {
                rays.add(new ExhaustSample.Ray(from, end, null, deflections, cellRadius, localTemperature));
                return;
            }
            Vec3 surfaceVelocity = hit.craft == null ? Vec3.ZERO : hit.craft.velocityAt(hit.point);
            Vec3 gas = velocity.add(carrier).subtract(surfaceVelocity);
            double incidence = -gas.dot(hit.normal);
            if (!(incidence > 0)) {
                rays.add(new ExhaustSample.Ray(from, hit.point, null, deflections, cellRadius, localTemperature));
                return;
            }

            Vec3 tangent = gas.add(hit.normal.scale(incidence));
            boolean headOn = tangent.lengthSqr() < incidence * incidence * 0.01;
            boolean split = headOn && deflections == 0 && bias == Vec3.ZERO;
            // shortcut: dissipative straight wall jets, not resolved shocks, mixing or recirculation.
            Vec3 outgoing = headOn
                    ? wallDirection(hit.normal, tangent, bias).scale(0.4 * incidence)
                    : tangent.scale(0.65);
            // A single block cannot intercept an arbitrarily wide representative stream tube.
            flow *= Math.min(1, (incidence / gas.length()) / Math.max(1e-9, area));
            var impact = new ExhaustSample.Impact(hit.craft == null ? null : InternalApi.handle(hit.craft),
                    hit.block, hit.state, hit.normal, gas.subtract(split ? Vec3.ZERO : outgoing).scale(flow),
                    flow, localTemperature, jet.specificHeatJoulesPerKgKelvin());
            rays.add(new ExhaustSample.Ray(from, hit.point, impact, deflections, cellRadius, localTemperature));
            double left = remaining - travelled - 0.001;
            if (deflections == MAX_DEFLECTIONS || left <= 0.01 || outgoing.lengthSqr() < 0.01) return;

            Vec3 next = hit.point.add(hit.normal.scale(0.001));
            double nextFlow = split ? flow * 0.5 : flow;
            double nextTemperature = impact.outgoingTemperatureKelvin();
            ray(next, outgoing, surfaceVelocity, outgoing, deflections + 1, left, nextFlow, nextTemperature);
            if (split) {
                Vec3 other = outgoing.scale(-1);
                ray(next, other, surfaceVelocity, other, deflections + 1, left, nextFlow, nextTemperature);
            }
        }

        private PlayerContact playerContact(Vec3 from, Vec3 end, double path, double length, int deflections) {
            if (exposed.isEmpty() || length < 1e-6) return null;
            Vec3 direction = end.subtract(from).scale(1 / length);
            PlayerContact nearest = null;
            for (var player : exposed) {
                var box = player.getBoundingBox();
                double axial = box.getCenter().subtract(from).dot(direction);
                if (player == operator && deflections == 0 && (axial <= 0 || box.contains(from))) continue;
                Vec3 direct = box.contains(from) ? from : box.clip(from, end).orElse(null);
                if (direct != null) {
                    double distance = from.distanceTo(direct);
                    if (nearest == null || distance < nearest.travelled) {
                        nearest = new PlayerContact(player, direct, null, distance, 1);
                    }
                    continue;
                }
                // Adjacent stream tubes overlap at the corners of the disk grid; the drawn line is only their axis.
                double width = 1.5 * cellRadius(path, Math.clamp(axial, 0, length), deflections);
                if (width <= 0) continue;
                var envelope = box.inflate(width);
                Vec3 enter = envelope.contains(from) ? from : envelope.clip(from, end).orElse(null);
                if (enter == null) continue;
                Vec3 exit = envelope.contains(end) ? end : envelope.clip(end, from).orElse(null);
                if (exit == null) continue;
                Vec3 axisPoint = enter.lerp(exit, 0.5);
                Vec3 bodyPoint = new Vec3(Math.clamp(axisPoint.x, box.minX, box.maxX),
                        Math.clamp(axisPoint.y, box.minY, box.maxY), Math.clamp(axisPoint.z, box.minZ, box.maxZ));
                double distance = from.distanceTo(axisPoint);
                width = 1.5 * cellRadius(path, distance, deflections);
                double coverage = 1 - axisPoint.distanceToSqr(bodyPoint) / (width * width);
                if (coverage > 0 && (nearest == null || distance < nearest.travelled)) {
                    nearest = new PlayerContact(player, axisPoint, bodyPoint, distance, coverage);
                }
            }
            // A ray beside a corner does not imply that gas has an unobstructed path to the player.
            return nearest != null && nearest.offAxis != null && firstContact(terrain, nearby, from, nearest.offAxis) != null
                    ? null : nearest;
        }

        private double cellRadius(double path, double travelled, int deflections) {
            return (jet.radiusMeters() + (path + travelled) * spread
                    + (deflections == 0 ? 0 : 0.35 * travelled)) / Math.sqrt(cells);
        }

        private double cool(double temperature, double path, double travelled, int deflections) {
            if (temperature <= REFERENCE_TEMPERATURE_KELVIN) return temperature;
            // shortcut: finite game heat envelope plus wall-flow dilution, not a gas-temperature solver.
            double start = Math.max(0, 1 - Math.pow(path / thermalRange, 2));
            double end = Math.max(0, 1 - Math.pow((path + travelled) / thermalRange, 2));
            double retention = start == 0 ? 0 : Math.pow(end / start, 2);
            if (deflections > 0) retention /= 1 + travelled * travelled / 16;
            return REFERENCE_TEMPERATURE_KELVIN + (temperature - REFERENCE_TEMPERATURE_KELVIN) * retention;
        }
    }

    private static Vec3 wallDirection(Vec3 normal, Vec3 tangent, Vec3 bias) {
        Vec3 along = bias.subtract(normal.scale(bias.dot(normal)));
        if (along.lengthSqr() > 1e-10) return along.scale(1 / along.length());
        if (tangent.lengthSqr() > 1e-10) return tangent.scale(1 / tangent.length());
        Vec3 axis = Math.abs(normal.y) < 0.9 ? new Vec3(0, 1, 0) : new Vec3(0, 0, 1);
        return axis.subtract(normal.scale(axis.dot(normal))).normalize();
    }

    private static ExhaustSample exhausted(ServerLevel level, long tick) {
        return new ExhaustSample(level.dimension(), tick, ExhaustSample.Status.BUDGET_EXHAUSTED, List.of());
    }

    static int affectPlayers(ServerLevel level, ExhaustSample sample, boolean heatDamage) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Apply exhaust on the server thread");
        if (!current(level, sample)) return 0;
        int affected = 0;
        GasWorld gas = GasWorld.peek(level);
        for (var exposure : sample.players()) {
            ServerPlayer player = exposure.player();
            if (player.level() != level || !player.isAlive() || player.isSpectator()) continue;
            Vec3 force = exposure.forceNewtons();
            double length = force.length();
            if (length > 0 && Double.isFinite(length) && !player.isPassenger()) {
                Vec3 direction = force.scale(1 / length);
                // 80 kg reference mass, converted from N to blocks/tick at a 20 Hz step.
                double resistance = player.getAttributeValue(net.minecraft.world.entity.ai.attributes.Attributes.KNOCKBACK_RESISTANCE);
                double kick = Math.min(0.32, length * (0.05 * 0.05 / 80)) * (1 - resistance);
                double speed = player.getDeltaMovement().dot(direction);
                if (kick > 0 && speed < 1.2) {
                    player.push(direction.scale(Math.min(kick, 1.2 - speed)));
                    player.syncVelocity = true;
                    if (gas != null) gas.noteRayPlayerPush(player.getUUID());
                }
            }
            double watts = exposure.depositedHeatingWatts();
            if (heatDamage && watts >= 30_000 && Double.isFinite(watts)) {
                player.hurtServer(level, level.damageSources().inFire(), (float) Math.min(4, watts / 30_000));
            }
            affected++;
        }
        return affected;
    }

    private static boolean current(ServerLevel level, ExhaustSample sample) {
        return sample.status() == ExhaustSample.Status.COMPLETE && sample.dimension().equals(level.dimension())
                && sample.gameTick() == level.getGameTime();
    }

    static boolean breakBlock(ServerLevel level, ExhaustSample sample, ExhaustSample.Ray ray) {
        if (!level.getServer().isSameThread()) throw new IllegalStateException("Break exhaust targets on the server thread");
        var hit = ray.impact();
        if (hit == null || !current(level, sample) || !sample.rays().contains(ray)) return false;
        CraftEntity craft = hit.craft() == null ? null : hit.craft().entity();
        var pos = hit.block();
        ServerLevel storage = level;
        if (craft != null) {
            if (craft.isRemoved() || craft.level() != level || level.getEntity(craft.getId()) != craft
                    || (storage = craft.plotLevel()) == null || !PlotGrid.validOffset(pos)) return false;
            pos = craft.plotPos(pos);
        }
        var reader = new LoadedTerrain(storage);
        var state = reader.getBlockState(pos);
        if (state != hit.state() || state.isAir() || state.hasBlockEntity() || state.getDestroySpeed(reader, pos) < 0) return false;
        // Quiet world writes keep vanilla's neighbour updates from fetching missing columns. Keep any waterlogging.
        var replacement = state.getFluidState().createLegacyBlock();
        if (craft != null) return craft.setBlockAtOffset(hit.block(), replacement);
        if (!level.setBlock(pos, replacement, Block.UPDATE_CLIENTS | Block.UPDATE_KNOWN_SHAPE | Block.UPDATE_SUPPRESS_DROPS)) return false;
        level.levelEvent(2001, pos, Block.getId(state));
        return true;
    }

    record Contact(CraftEntity craft, BlockPos block, BlockState state, Vec3 point, Vec3 normal) {}

    static Contact firstContact(LoadedTerrain terrain, List<CraftEntity> nearby, Vec3 from, Vec3 end) {
        Contact closest = null;
        double distance = from.distanceTo(end);
        for (CraftEntity craft : nearby) {
            AABB bounds = craft.getBoundingBox().inflate(1e-6);
            if (!bounds.contains(from) && bounds.clip(from, end).isEmpty()) continue;
            var pose = craft.collisionPose();
            var pick = craft.hull().pickSolid(pose.localPoint(from), pose.localPoint(end));
            if (pick == null || pick.distance() > distance || (pick.distance() == distance && closest != null
                    && closest.craft.getId() <= craft.getId())) continue;
            distance = pick.distance();
            Vec3 point = from.lerp(end, distance / from.distanceTo(end));
            Vec3 normal = Hull.rotate(craft.orientation(1), normal(pick.face()));
            closest = new Contact(craft, pick.block().offset(), pick.block().state(), point, normal);
        }
        Vec3 stop = closest == null ? end : closest.point;
        Contact ground = BlockGetter.traverseBlocks(from, stop, terrain, (view, pos) -> {
            BlockState state = view.getBlockState(pos);
            if (state.isAir()) return null;
            var hit = state.getCollisionShape(view, pos).clip(from, stop, pos);
            return hit == null ? null : new Contact(null, pos.immutable(), state, hit.getLocation(), normal(hit.getDirection()));
        }, view -> null);
        return ground == null ? closest : ground;
    }

    private static Vec3 normal(Direction face) {
        return new Vec3(face.getStepX(), face.getStepY(), face.getStepZ());
    }

    /** A block shape may inspect neighbours; it must not receive the chunk-loading ServerLevel itself. */
    static final class LoadedTerrain implements BlockGetter {
        private final ServerLevel level;
        private int lastX = Integer.MIN_VALUE, lastZ;
        private LevelChunk lastChunk;
        boolean incomplete;

        LoadedTerrain(ServerLevel level) { this.level = level; }

        private LevelChunk loaded(BlockPos pos) {
            if (isOutsideBuildHeight(pos)) return null;
            int x = pos.getX() >> 4, z = pos.getZ() >> 4;
            if (x != lastX || z != lastZ) {
                lastX = x;
                lastZ = z;
                lastChunk = level.getChunkSource().getChunkNow(x, z);
            }
            incomplete |= lastChunk == null;
            return lastChunk;
        }

        @Override public BlockState getBlockState(BlockPos pos) {
            var chunk = loaded(pos);
            return chunk == null ? Blocks.AIR.defaultBlockState() : chunk.getBlockState(pos);
        }

        @Override public FluidState getFluidState(BlockPos pos) { return getBlockState(pos).getFluidState(); }
        @Override public BlockEntity getBlockEntity(BlockPos pos) {
            var chunk = loaded(pos);
            return chunk == null ? null : chunk.getBlockEntity(pos, LevelChunk.EntityCreationType.CHECK);
        }
        @Override public int getMinY() { return level.getMinY(); }
        @Override public int getHeight() { return level.getHeight(); }
    }
}
