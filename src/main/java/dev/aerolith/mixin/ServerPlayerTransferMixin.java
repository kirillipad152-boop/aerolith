package dev.aerolith.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.aerolith.CraftTransfer;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.portal.TeleportTransition;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ServerPlayer.class)
abstract class ServerPlayerTransferMixin {
    @WrapOperation(method = "teleport", at = @At(value = "INVOKE",
            target = "Lnet/neoforged/neoforge/common/CommonHooks;onTravelToDimension(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/resources/ResourceKey;)Z"))
    private boolean aerolith$allowPreparedPassenger(Entity player, ResourceKey<Level> destination, Operation<Boolean> original,
            @Local(argsOnly = true) TeleportTransition transition) {
        return CraftTransfer.preparedPlayer(player, transition) || original.call(player, destination);
    }

    @WrapOperation(method = "teleport", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerPlayer;teleportSpectators(Lnet/minecraft/world/level/portal/TeleportTransition;Lnet/minecraft/server/level/ServerLevel;)V"))
    private void aerolith$keepSpectatorsInSource(ServerPlayer player, TeleportTransition transition, ServerLevel source,
            Operation<Void> original) {
        if (!CraftTransfer.preparedPlayer(player, transition)) original.call(player, transition, source);
    }
}
