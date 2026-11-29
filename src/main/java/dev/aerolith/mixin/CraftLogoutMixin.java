package dev.aerolith.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.aerolith.CraftEntity;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(PlayerList.class)
abstract class CraftLogoutMixin {
    @WrapOperation(method = "remove", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/Entity;hasExactlyOnePlayerPassenger()Z"))
    private boolean aerolith$leaveCraftInWorld(Entity vehicle, Operation<Boolean> original) {
        return !(vehicle instanceof CraftEntity) && original.call(vehicle);
    }

    @WrapOperation(method = "remove", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;unRide()V"))
    private void aerolith$detachWithoutDismountTeleport(ServerPlayer player, Operation<Void> original) {
        if (player.getRootVehicle() instanceof CraftEntity) player.removeVehicle();
        original.call(player);
    }
}
