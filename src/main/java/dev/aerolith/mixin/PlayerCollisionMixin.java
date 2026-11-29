package dev.aerolith.mixin;

import dev.aerolith.CraftDeck;
import dev.aerolith.CraftEntity;
import dev.aerolith.HullCollisions;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Player.class)
abstract class PlayerCollisionMixin implements CraftDeck.PlayerFrame {
    @Unique private CraftEntity aerolith$deck;
    @Unique private CraftDeck.Coast aerolith$coast;

    @Override public CraftEntity aerolith$deck() { return aerolith$deck; }
    @Override public void aerolith$deck(CraftEntity craft) { aerolith$deck = craft; }
    @Override public CraftDeck.Coast aerolith$coast() { return aerolith$coast; }
    @Override public void aerolith$coast(CraftDeck.Coast coast) { aerolith$coast = coast; }

    @Inject(method = "travel", at = @At("HEAD"), cancellable = true)
    private void aerolith$skipPassengerTravelWithoutTerrain(Vec3 input, CallbackInfo callback) {
        Player player = (Player) (Object) this;
        if (player.isPassenger() && player.level() instanceof ServerLevel level && CraftEntity.skipsPassengerChunkLoading(player)
                && level.getChunkSource().getChunkNow(player.chunkPosition().x(), player.chunkPosition().z()) == null) {
            // The raft positions this passenger; vanilla travel would synchronously read fluid and ground here.
            callback.cancel();
        }
    }

    @Inject(method = "canFallAtLeast", at = @At("RETURN"), cancellable = true)
    private void aerolith$sneakOnDeck(double dx, double dz, double distance, CallbackInfoReturnable<Boolean> callback) {
        Player player = (Player) (Object) this;
        if (callback.getReturnValue() && HullCollisions.hasSupport(player, player.getBoundingBox().move(dx, 0, dz), distance)) {
            callback.setReturnValue(false);
        }
    }
}
