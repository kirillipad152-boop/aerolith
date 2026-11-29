package dev.aerolith;

import io.netty.buffer.ByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

public record CraftDeckMove(int craft, boolean coasting, Vec3 feet, float yaw, float pitch, boolean ground, boolean wall)
        implements CustomPacketPayload {
    private static final Type<CraftDeckMove> TYPE = new Type<>(Identifier.fromNamespaceAndPath(Aerolith.ID, "deck_move"));
    private static final StreamCodec<ByteBuf, CraftDeckMove> CODEC = StreamCodec.ofMember(
            (move, buf) -> {
                buf.writeInt(move.craft).writeBoolean(move.coasting);
                Vec3.STREAM_CODEC.encode(buf, move.feet);
                buf.writeFloat(move.yaw).writeFloat(move.pitch).writeBoolean(move.ground).writeBoolean(move.wall);
            }, buf -> new CraftDeckMove(buf.readInt(), buf.readBoolean(), Vec3.STREAM_CODEC.decode(buf),
                    buf.readFloat(), buf.readFloat(), buf.readBoolean(), buf.readBoolean()));

    static void register(PayloadRegistrar registrar) {
        registrar.playToServer(TYPE, CODEC, (move, context) -> {
            if (context.player() instanceof ServerPlayer player) move.apply(player);
        });
        registrar.playToClient(CoastEnd.TYPE, CoastEnd.CODEC, (end, context) -> CraftDeck.attach(context.player(), null));
    }

    static void endCoast(ServerPlayer player) {
        PacketDistributor.sendToPlayer(player, CoastEnd.INSTANCE);
    }

    private enum CoastEnd implements CustomPacketPayload {
        INSTANCE;
        private static final Type<CoastEnd> TYPE = new Type<>(Identifier.fromNamespaceAndPath(Aerolith.ID, "coast_end"));
        private static final StreamCodec<ByteBuf, CoastEnd> CODEC = StreamCodec.unit(INSTANCE);
        @Override public Type<CoastEnd> type() { return TYPE; }
    }

    public static CraftDeckMove from(Player player, CraftEntity craft) {
        var coast = CraftDeck.coast(player);
        Vec3 feet = coast == null ? craft.collisionPose().localPoint(player.position()) : player.position().subtract(coast.origin);
        return new CraftDeckMove(craft.getId(), coast != null, feet,
                player.getYRot(), player.getXRot(), player.onGround(), player.horizontalCollision);
    }

    void apply(ServerPlayer player) {
        CraftEntity deck = CraftDeck.attached(player);
        if (deck == null || deck.getId() != craft
                || !Double.isFinite(feet.x + feet.y + feet.z) || !Float.isFinite(yaw) || !Float.isFinite(pitch)) return;
        var coast = CraftDeck.coast(player);
        // The client may cross the edge one tick before the server. Its input never starts the server's coast.
        Vec3 target = coasting ? (coast == null ? deck.position() : coast.origin).add(feet)
                : deck.collisionPose().worldPoint(feet);
        // Validate relative movement against the server's deck; vanilla still checks collision and packet cadence.
        if (!(target.distanceToSqr(player.position()) <= 2.5 * 2.5)) return;
        player.connection.handleMovePlayer(new ServerboundMovePlayerPacket.PosRot(target, yaw, pitch, ground, wall));
    }

    @Override
    public Type<CraftDeckMove> type() {
        return TYPE;
    }
}
