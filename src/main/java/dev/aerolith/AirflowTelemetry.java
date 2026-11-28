package dev.aerolith;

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
    private static final Map<ServerPlayer, Integer> LAST_REQUEST = new WeakHashMap<>();

    private AirflowTelemetry() {}

    static void register(PayloadRegistrar registrar) {
        registrar.playToServer(Request.TYPE, Request.CODEC, (request, context) -> {
            if (context.player() instanceof ServerPlayer player) sendSample(player, request.craft());
        });
        registrar.playToClient(Sample.TYPE, Sample.CODEC);
    }

    private static void sendSample(ServerPlayer player, int id) {
        var level = player.level();
        int now = level.getServer().getTickCount();
        Integer last = LAST_REQUEST.get(player);
        if (last != null && now - last < SAMPLE_INTERVAL - 1) return;
        LAST_REQUEST.put(player, now);
        if (!(level.getEntity(id) instanceof CraftEntity craft) || craft.isRemoved() || craft.hull() == null
                || craft.getBoundingBox().distanceToSqr(player.getEyePosition()) > RANGE * RANGE
                || !player.connection.hasChannel(Sample.TYPE)) return;

        WorldPhysics physics = WorldPhysics.of(level);
        Vec3 flow = physics.wind().subtract(craft.comVelocity());
        double density = physics.environment().airDensityAt(craft.worldCenterOfMass());
        level.getChunkSource().sendToTrackingPlayersFiltered(craft, new ClientboundCustomPayloadPacket(
                new Sample(id, flow, density)), tracker -> tracker == player);
    }

    record Request(int craft) implements CustomPacketPayload {
        static final Type<Request> TYPE = new Type<>(Identifier.fromNamespaceAndPath(Aerolith.ID, "airflow_request"));
        static final StreamCodec<ByteBuf, Request> CODEC = ByteBufCodecs.VAR_INT.map(Request::new, Request::craft);

        @Override
        public Type<Request> type() {
            return TYPE;
        }
    }

    record Sample(int craft, Vec3 flow, double density) implements CustomPacketPayload {
        static final Type<Sample> TYPE = new Type<>(Identifier.fromNamespaceAndPath(Aerolith.ID, "airflow_sample"));
        static final StreamCodec<ByteBuf, Sample> CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, Sample::craft,
                Vec3.STREAM_CODEC, Sample::flow,
                ByteBufCodecs.DOUBLE, Sample::density,
                Sample::new);

        @Override
        public Type<Sample> type() {
            return TYPE;
        }
    }
}
