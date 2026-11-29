package dev.aerolith.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import dev.aerolith.Plots;
import net.minecraft.advancements.triggers.ItemUsedOnLocationTrigger;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ItemUsedOnLocationTrigger.class)
abstract class PlotPlacementCriterionMixin {
    @ModifyExpressionValue(method = "trigger(Lnet/minecraft/server/level/ServerPlayer;Lnet/minecraft/core/BlockPos;Lnet/minecraft/world/item/ItemInstance;)V",
            at = @At(value = "INVOKE", target = "Lnet/minecraft/server/level/ServerPlayer;level()Lnet/minecraft/server/level/ServerLevel;"))
    private ServerLevel aerolith$usePlacementLevel(ServerLevel level) {
        // The trigger's coordinates are in the plot, not the player's dimension.
        return Plots.placementLevel(level);
    }
}
