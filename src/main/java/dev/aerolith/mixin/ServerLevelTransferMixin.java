package dev.aerolith.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.aerolith.CraftTransfer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ServerLevel.class)
abstract class ServerLevelTransferMixin {
    @WrapOperation(method = "addDuringTeleport", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ServerLevel;addPlayer(Lnet/minecraft/server/level/ServerPlayer;)V"))
    private void aerolith$addPreparedPassenger(ServerLevel level, ServerPlayer player, Operation<Void> original) {
        if (!CraftTransfer.addPreparedPlayer(player, level)) original.call(level, player);
    }
}
