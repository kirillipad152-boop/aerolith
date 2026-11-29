package dev.aerolith.mixin;

import dev.aerolith.CraftEntity;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ChunkTrackingView;
import net.minecraft.server.level.PlayerMap;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ChunkMap.class)
abstract class CraftPassengerChunksMixin {
    @Shadow @Final private PlayerMap playerMap;
    @Shadow public abstract void move(ServerPlayer player);
    @Shadow private boolean skipPlayer(ServerPlayer player) { throw new AssertionError(); }
    @Shadow private void applyChunkTrackingView(ServerPlayer player, ChunkTrackingView view) { throw new AssertionError(); }

    @Inject(method = "skipPlayer", at = @At("RETURN"), cancellable = true)
    private void aerolith$ignoreFastPassengers(ServerPlayer player, CallbackInfoReturnable<Boolean> callback) {
        if (CraftEntity.skipsPassengerChunkLoading(player)) callback.setReturnValue(true);
    }

    @Inject(method = "updateChunkTracking", at = @At("HEAD"), cancellable = true)
    private void aerolith$stopSendingTerrain(ServerPlayer player, CallbackInfo callback) {
        if (!CraftEntity.skipsPassengerChunkLoading(player)) return;
        if (player.getChunkTrackingView() != ChunkTrackingView.EMPTY) {
            applyChunkTrackingView(player, ChunkTrackingView.EMPTY);
        }
        callback.cancel();
    }

    @Inject(method = "tick()V", at = @At("HEAD"))
    private void aerolith$refreshPassengerTickets(CallbackInfo callback) {
        // A server-side slowdown or dismount can happen without a player movement packet.
        for (ServerPlayer player : playerMap.getAllPlayers()) {
            if (playerMap.ignored(player) != skipPlayer(player)) move(player);
        }
    }
}
