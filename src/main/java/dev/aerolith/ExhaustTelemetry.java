package dev.aerolith;

import java.util.LinkedHashMap;
import java.util.List;

import dev.aerolith.api.CraftHandle;
import dev.aerolith.api.ExhaustSample;
import dev.aerolith.api.ExhaustVisual;
import io.netty.buffer.ByteBuf;
import net.minecraft.core.BlockPos;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

final class ExhaustTelemetry {
    private ExhaustTelemetry() {}

    static void register(PayloadRegistrar registrar) {
        registrar.playToClient(Frame.TYPE, Frame.CODEC);
    }

    static boolean send(ServerPlayer observer, ExhaustSample sample) {
        if (!observer.level().getServer().isSameThread()) throw new IllegalStateException("Show exhaust on the server thread");
        if (observer.connection == null || !observer.connection.hasChannel(Frame.TYPE)
                || sample.rays().size() > ExhaustFlow.MAX_RAYS
                || !sample.dimension().equals(observer.level().dimension())
                || sample.gameTick() != observer.level().getGameTime()) return false;
        Vec3 force = Vec3.ZERO;
        double watts = 0;
        var hotspots = new LinkedHashMap<Target, ExhaustVisual.Hotspot>();
        for (var ray : sample.rays()) {
            if (!(observer.position().distanceToSqr(ray.start()) <= 128 * 128
                    && ray.start().distanceToSqr(ray.end()) <= 65 * 65)) return false;
            var hit = ray.impact();
            if (hit != null) {
                force = force.add(hit.forceNewtons());
                double power = hit.depositedHeatingWatts();
                watts += power;
                if (power > 0) hotspots.merge(new Target(hit.craft(), hit.block()),
                        new ExhaustVisual.Hotspot(ray.end(), hit.surfaceNormal(), power),
                        (a, b) -> new ExhaustVisual.Hotspot(a.at(), a.normal(), a.watts() + b.watts()));
            }
        }
        if (!Double.isFinite(force.lengthSqr()) || !Double.isFinite(watts)) return false;
        PacketDistributor.sendToPlayer(observer, new Frame(sample.status().ordinal(), force.length(), watts,
                sample.rays().stream().map(ray -> new ExhaustVisual.Line(ray.start(), ray.end(), ray.impact() != null, ray.deflections(),
                        ray.radiusMetersAtEnd(), ray.temperatureKelvinAtEnd())).toList(),
                List.copyOf(hotspots.values())));
        return true;
    }

    private record Target(CraftHandle craft, BlockPos pos) {}

    private static final StreamCodec<ByteBuf, ExhaustVisual.Line> LINE = StreamCodec.composite(
            Vec3.STREAM_CODEC, ExhaustVisual.Line::start, Vec3.STREAM_CODEC, ExhaustVisual.Line::end,
            ByteBufCodecs.BOOL, ExhaustVisual.Line::hit, ByteBufCodecs.VAR_INT, ExhaustVisual.Line::deflections,
            ByteBufCodecs.DOUBLE, ExhaustVisual.Line::radiusMetersAtEnd, ByteBufCodecs.DOUBLE,
            ExhaustVisual.Line::temperatureKelvinAtEnd, ExhaustVisual.Line::new);
    private static final StreamCodec<ByteBuf, ExhaustVisual.Hotspot> HEAT = StreamCodec.composite(
            Vec3.STREAM_CODEC, ExhaustVisual.Hotspot::at, Vec3.STREAM_CODEC, ExhaustVisual.Hotspot::normal,
            ByteBufCodecs.DOUBLE, ExhaustVisual.Hotspot::watts, ExhaustVisual.Hotspot::new);

    record Frame(int status, double force, double watts, List<ExhaustVisual.Line> lines,
            List<ExhaustVisual.Hotspot> hotspots) implements CustomPacketPayload {
        static final Type<Frame> TYPE = new Type<>(Identifier.fromNamespaceAndPath(Aerolith.ID, "exhaust_frame"));
        static final StreamCodec<ByteBuf, Frame> CODEC = StreamCodec.composite(
                ByteBufCodecs.VAR_INT, Frame::status, ByteBufCodecs.DOUBLE, Frame::force, ByteBufCodecs.DOUBLE, Frame::watts,
                LINE.apply(ByteBufCodecs.list(ExhaustFlow.MAX_RAYS)), Frame::lines,
                HEAT.apply(ByteBufCodecs.list(ExhaustFlow.MAX_RAYS)), Frame::hotspots, Frame::new);
        @Override public Type<Frame> type() { return TYPE; }

        ExhaustVisual visual() {
            var values = ExhaustSample.Status.values();
            var result = status >= 0 && status < values.length ? values[status] : ExhaustSample.Status.BUDGET_EXHAUSTED;
            return new ExhaustVisual(result, force, watts, lines, hotspots);
        }
    }
}
