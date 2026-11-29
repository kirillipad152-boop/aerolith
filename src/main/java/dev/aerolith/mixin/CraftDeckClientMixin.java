package dev.aerolith.mixin;

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import dev.aerolith.CraftDeck;
import dev.aerolith.CraftDeckMove;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ServerboundMovePlayerPacket;
import net.neoforged.neoforge.client.network.ClientPacketDistributor;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LocalPlayer.class)
abstract class CraftDeckClientMixin {
    @WrapMethod(method = "removeVehicle")
    private void aerolith$stepOntoClientDeck(Operation<Void> original) {
        LocalPlayer player = (LocalPlayer) (Object) this;
        var seat = player.getVehicle();
        original.call();
        if (seat != null && !player.isPassenger()) CraftDeck.stepOffSeat(player, seat);
    }

    @WrapWithCondition(method = "sendPosition", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/multiplayer/ClientPacketListener;send(Lnet/minecraft/network/protocol/Packet;)V"))
    private boolean aerolith$sendDeckPosition(ClientPacketListener connection, Packet<?> packet) {
        LocalPlayer player = (LocalPlayer) (Object) this;
        if (!(packet instanceof ServerboundMovePlayerPacket movement) || !movement.hasPosition()) return true;
        var craft = CraftDeck.attached(player);
        if (craft == null) return true;
        ClientPacketDistributor.sendToServer(CraftDeckMove.from(player, craft));
        return false;
    }
}
