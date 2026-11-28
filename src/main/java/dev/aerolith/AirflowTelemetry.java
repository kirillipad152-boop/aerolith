package dev.aerolith;

import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

/** Optional telemetry: only request a sample while the client is displaying a nearby craft. */
final class AirflowTelemetry {
    static final double RANGE = 64;
    static final int SAMPLE_INTERVAL = 4;
    private static final int MAX_LOADS = 24;
    private static final Map<ServerPlayer, Integer> LAST_REQUEST = new WeakHashMap<>();

    private AirflowTelemetry() {}

    static void register(PayloadRegistrar registrar) {
        registrar.playToServer(Request.TYPE, Request.CODEC, (request, context) -> {
            if (context.player() instanceof ServerPlayer player) sendSample(player, request);
        });
        registrar.playToClient(Sample.TYPE, Sample.CODEC);
    }

    private static void sendSample(ServerPlayer player, Request request) {
        var level = player.level();
        int now = level.getServer().getTickCount();
        Integer last = LAST_REQUEST.get(player);
        if (last != null && now - last < SAMPLE_INTERVAL - 1) return;
        LAST_REQUEST.put(player, now);
        if (!(level.getEntity(request.craft()) instanceof CraftEntity craft) || craft.isRemoved() || craft.hull() == null
                || craft.getBoundingBox().distanceToSqr(player.getEyePosition()) > RANGE * RANGE
                || !player.connection.hasChannel(Sample.TYPE)) return;

        WorldPhysics physics = WorldPhysics.of(level);
        Vec3 flow = physics.wind().subtract(craft.comVelocity());
        double density = physics.environment().airDensityAt(craft.worldCenterOfMass());
        // Ask the native worker for the next sample only after confirming that this player tracks the craft.
        List<Load> loads = request.loads() && density > 0 ? physics.recentAirLoads(craft) : List.of();
        level.getChunkSource().sendToTrackingPlayersFiltered(craft, new ClientboundCustomPayloadPacket(
                new Sample(request.craft(), flow, density, loads)), tracker -> {
            if (tracker != player) return false;
            if (request.loads() && density > 0) physics.watchAirLoads(craft);
            return true;
        });
    }

    record Load(Vec3 point, Vec3 force) {
        static final StreamCodec<ByteBuf, Load> CODEC = StreamCodec.composite(
                Vec3.STREAM_CODEC, Load::point, Vec3.STREAM_CODEC, Load::force, Load::new);
    }

    record Request(int craft, boolean loads) implements CustomPacketPayload {
        static final Type<Request> TYPE = new Type<>(Identifier.fromNamespaceAndPath(Aerolith.ID, "airflow_request"));
        static final StreamCodec<ByteBuf, Request> CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, Request::craft, ByteBufCodecs.BOOL, Request::loads, Request::new);

        @Override
        public Type<Request> type() {
            return TYPE;
        }
    }

    record Sample(int craft, Vec3 flow, double density, List<Load> loads) implements CustomPacketPayload {
        static final Type<Sample> TYPE = new Type<>(Identifier.fromNamespaceAndPath(Aerolith.ID, "airflow_sample"));
        static final StreamCodec<ByteBuf, Sample> CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, Sample::craft,
                Vec3.STREAM_CODEC, Sample::flow,
                ByteBufCodecs.DOUBLE, Sample::density,
                Load.CODEC.apply(ByteBufCodecs.list(MAX_LOADS)), Sample::loads,
                Sample::new);

        @Override
        public Type<Sample> type() {
            return TYPE;
        }
    }
}
