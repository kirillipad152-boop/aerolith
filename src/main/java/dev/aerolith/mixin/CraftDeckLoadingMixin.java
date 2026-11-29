package dev.aerolith.mixin;

import dev.aerolith.CraftEntity;
import net.minecraft.client.player.LocalPlayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets = "net.minecraft.client.multiplayer.LevelLoadTracker$WaitingForPlayerChunk")
abstract class CraftDeckLoadingMixin {
    @Shadow @Final private LocalPlayer player;

    @Inject(method = "isReady", at = @At("HEAD"), cancellable = true)
    private void aerolith$enterOnBoardWithoutTerrain(CallbackInfoReturnable<Boolean> callback) {
        if (player.getRootVehicle() instanceof CraftEntity craft && craft.fastVacuumDeck()) callback.setReturnValue(true);
    }
}
