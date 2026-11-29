package dev.aerolith.mixin;

import dev.aerolith.Plots;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.context.BlockPlaceContext;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(BlockItem.class)
abstract class PlotBlockItemMixin {
    @Inject(method = "canPlace", at = @At("RETURN"), cancellable = true)
    private void aerolith$checkWorldPlayers(BlockPlaceContext context, BlockState state, CallbackInfoReturnable<Boolean> callback) {
        if (callback.getReturnValue() && Plots.placementIntersectsPlayer(context, state)) callback.setReturnValue(false);
    }
}
