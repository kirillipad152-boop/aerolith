package dev.aerolith;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.common.EventBusSubscriber;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.handling.IPayloadContext;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

/**
 * What the gas overlay shows, and who gets it. A player asks for it with {@link Request}; while at least one player does,
 * the gas workers keep a small snapshot of each domain after every step, and every few ticks the server sends the
 * snapshots near a subscriber to that subscriber. When nobody has asked, none of this costs anything.
 */
@EventBusSubscriber(modid = Aerolith.ID)
final class GasTelemetry {
    static final int MAX_CELLS = 1200;
    static final int MAX_DOMAINS = 6;
    /** Outlets drawn per box. */
    static final int MAX_OUTLETS = 16;
    private static final int EVERY_TICKS = 4;
    private static final double RANGE = 96;
    private static final Set<UUID> SUBSCRIBERS = ConcurrentHashMap.newKeySet();
    /** Read by the workers: whether to take snapshots at all. */
    static volatile boolean wanted;

    private GasTelemetry() {}

    static void register(PayloadRegistrar registrar) {
        registrar.playToServer(Request.TYPE, Request.CODEC, GasTelemetry::receive);
        registrar.playToClient(Frame.TYPE, Frame.CODEC);
    }

    private static void receive(Request request, IPayloadContext context) {
        if (!(context.player() instanceof ServerPlayer player)) return;
        if (request.on) SUBSCRIBERS.add(player.getUUID());
        else SUBSCRIBERS.remove(player.getUUID());
        wanted = !SUBSCRIBERS.isEmpty();
    }

    @SubscribeEvent
    public static void loggedOut(PlayerEvent.PlayerLoggedOutEvent event) {
        SUBSCRIBERS.remove(event.getEntity().getUUID());
        wanted = !SUBSCRIBERS.isEmpty();
    }

    @SubscribeEvent
    public static void tick(ServerTickEvent.Post event) {
        if (!wanted) return;
        var server = event.getServer();
        if (server.getTickCount() % EVERY_TICKS != 0) return;
        for (UUID id : SUBSCRIBERS) {
            ServerPlayer player = server.getPlayerList().getPlayer(id);
            if (player == null || player.connection == null || !player.connection.hasChannel(Frame.TYPE)) continue;
            var world = GasWorld.peek(player.level());
            var stats = world == null ? new GasWorld.Stats(0, 0, 0, 0, GasWorld.budgetMillis, 0, 0, 0, 0) : world.stats();
            List<View> views = world == null ? List.of() : world.views(player.position(), RANGE);
            PacketDistributor.sendToPlayer(player, new Frame(stats.nozzles(), stats.groups(), (float) stats.workerMillisLastTick(),
                    (float) stats.mainMillisLastTick(), (float) stats.budgetMillis(), stats.skippedLastTick(), (float) stats.waterKgPerSecond(),
                    (float) stats.steamKgPerSecond(), (float) stats.latentWatts(), views));
        }
    }

    /** One nozzle's gas as the overlay shows it. Pressures are gauge, in pascals; heat is kelvin above the air. */
    record View(int status, int nozzles, int ox, int oy, int oz, int nx, int ny, int nz,
            float[] outlets, boolean[] covered, float outletGauge, float peakGauge, float trappedGauge, int activeCells, float millis,
            int iterations, float residual, float wallForceNewtons, float wallHeatWatts, int wallCount,
            int[] cells, float[] gauge, float[] heat, int[] boxes) {
        void write(ByteBuf b) {
            b.writeByte(status).writeShort(nozzles);
            b.writeInt(ox).writeInt(oy).writeInt(oz).writeByte(nx).writeByte(ny).writeByte(nz);
            b.writeByte(covered.length);
            for (int i = 0; i < covered.length; i++) b.writeFloat(outlets[i * 3]).writeFloat(outlets[i * 3 + 1]).writeFloat(outlets[i * 3 + 2]).writeBoolean(covered[i]);
            b.writeFloat(outletGauge).writeFloat(peakGauge).writeFloat(trappedGauge).writeInt(activeCells).writeFloat(millis);
            b.writeShort(iterations).writeFloat(residual).writeFloat(wallForceNewtons).writeFloat(wallHeatWatts).writeShort(wallCount);
            b.writeShort(cells.length);
            for (int i = 0; i < cells.length; i++) b.writeInt(cells[i]).writeFloat(gauge[i]).writeFloat(heat[i]);
            int boxCount = Math.min(boxes.length / 6, 16);
            b.writeByte(boxCount);
            for (int i = 0; i < boxCount * 6; i++) b.writeShort(boxes[i]);
        }

        static View read(ByteBuf b) {
            int status = b.readUnsignedByte(), nozzles = b.readUnsignedShort();
            int ox = b.readInt(), oy = b.readInt(), oz = b.readInt(), nx = b.readUnsignedByte(), ny = b.readUnsignedByte(), nz = b.readUnsignedByte();
            int shown = Math.min(b.readUnsignedByte(), MAX_OUTLETS);
            float[] outlets = new float[shown * 3];
            boolean[] covered = new boolean[shown];
            for (int i = 0; i < shown; i++) {
                outlets[i * 3] = b.readFloat();
                outlets[i * 3 + 1] = b.readFloat();
                outlets[i * 3 + 2] = b.readFloat();
                covered[i] = b.readBoolean();
            }
            float outlet = b.readFloat(), peak = b.readFloat(), trapped = b.readFloat();
            int active = b.readInt();
            float millis = b.readFloat();
            int iterations = b.readUnsignedShort();
            float residual = b.readFloat(), force = b.readFloat(), watts = b.readFloat();
            int walls = b.readUnsignedShort();
            int n = Math.min(b.readUnsignedShort(), MAX_CELLS);
            int[] cells = new int[n];
            float[] gauge = new float[n], heat = new float[n];
            for (int i = 0; i < n; i++) {
                cells[i] = b.readInt();
                gauge[i] = b.readFloat();
                heat[i] = b.readFloat();
            }
            int boxCount = Math.min(b.readUnsignedByte(), 16);
            int[] boxes = new int[boxCount * 6];
            for (int i = 0; i < boxes.length; i++) boxes[i] = b.readShort();
            return new View(status, nozzles, ox, oy, oz, nx, ny, nz, outlets, covered, outlet, peak, trapped, active, millis, iterations,
                    residual, force, watts, walls, cells, gauge, heat, boxes);
        }
    }

    record Request(boolean on) implements CustomPacketPayload {
        static final Type<Request> TYPE = new Type<>(Identifier.fromNamespaceAndPath(Aerolith.ID, "gas_request"));
        static final StreamCodec<ByteBuf, Request> CODEC = StreamCodec.ofMember(
                (r, b) -> b.writeBoolean(r.on), b -> new Request(b.readBoolean()));
        @Override public Type<Request> type() { return TYPE; }
    }

    record Frame(int nozzles, int groups, float workerMillis, float mainMillis, float budgetMillis, int skipped, float waterKgPerSecond,
            float steamKgPerSecond, float latentWatts, List<View> views)
            implements CustomPacketPayload {
        static final Type<Frame> TYPE = new Type<>(Identifier.fromNamespaceAndPath(Aerolith.ID, "gas_frame"));
        static final StreamCodec<ByteBuf, Frame> CODEC = StreamCodec.ofMember(Frame::write, Frame::read);

        private void write(ByteBuf b) {
            b.writeShort(nozzles).writeShort(groups).writeFloat(workerMillis).writeFloat(mainMillis).writeFloat(budgetMillis).writeShort(skipped);
            b.writeFloat(waterKgPerSecond).writeFloat(steamKgPerSecond).writeFloat(latentWatts);
            b.writeByte(views.size());
            for (var v : views) v.write(b);
        }

        private static Frame read(ByteBuf b) {
            int nozzles = b.readUnsignedShort(), groups = b.readUnsignedShort();
            float worker = b.readFloat(), main = b.readFloat(), budget = b.readFloat();
            int skipped = b.readUnsignedShort();
            float water = b.readFloat(), steam = b.readFloat(), latent = b.readFloat();
            int n = Math.min(b.readUnsignedByte(), MAX_DOMAINS);
            var views = new ArrayList<View>(n);
            for (int i = 0; i < n; i++) views.add(View.read(b));
            return new Frame(nozzles, groups, worker, main, budget, skipped, water, steam, latent, views);
        }

        @Override public Type<Frame> type() { return TYPE; }
    }
}
