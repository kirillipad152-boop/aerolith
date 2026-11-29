package dev.aerolith.mixin;

import dev.aerolith.CraftDeck;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ClientLevel.class)
abstract class CraftCoastClientMixin {
    @Inject(method = "tickEntities", at = @At("TAIL"))
    private void aerolith$advanceLocalCoast(CallbackInfo callback) {
        var player = Minecraft.getInstance().player;
        if (player != null && player.level() == (Object) this) CraftDeck.tickCoast(player);
    }
}
