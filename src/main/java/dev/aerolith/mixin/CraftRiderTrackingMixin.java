package dev.aerolith.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import dev.aerolith.CraftDeck;
import dev.aerolith.CraftEntity;
import net.minecraft.server.level.ChunkMap;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(targets = "net.minecraft.server.level.ChunkMap$TrackedEntity")
abstract class CraftRiderTrackingMixin {
    @Shadow @Final private Entity entity;

    @ModifyExpressionValue(method = "updatePlayer", at = @At(value = "INVOKE", target = "Ljava/lang/Math;min(II)I"))
    private int aerolith$keepDepartedCraftInSight(int normal, @Local(argsOnly = true) ServerPlayer player) {
        return CraftDeck.isCoasting(player) && CraftDeck.attached(player) == entity
                ? Math.max(normal, CraftDeck.COAST_TRACKING_RANGE) : normal;
    }

    @WrapOperation(method = "updatePlayer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/phys/Vec3;subtract(Lnet/minecraft/world/phys/Vec3;)Lnet/minecraft/world/phys/Vec3;"))
    private Vec3 aerolith$compareCoastingPoses(Vec3 playerPos, Vec3 entityPos, Operation<Vec3> original,
            @Local(argsOnly = true) ServerPlayer player) {
        // Tracking can run between the ship's physics step and the nearby player's independent step.
        Vec3 coherent = entity instanceof CraftEntity ? CraftDeck.trackingOffset(player, entity) : null;
        return coherent == null ? original.call(playerPos, entityPos) : coherent;
    }

    @WrapOperation(method = "updatePlayer", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/server/level/ChunkMap;isChunkTracked(Lnet/minecraft/server/level/ServerPlayer;II)Z"))
    private boolean aerolith$keepVehicleTracked(ChunkMap chunks, ServerPlayer player, int x, int z, Operation<Boolean> original) {
        return (entity instanceof CraftEntity && (player.getRootVehicle() == entity || CraftDeck.attached(player) == entity))
                || original.call(chunks, player, x, z);
    }
}
