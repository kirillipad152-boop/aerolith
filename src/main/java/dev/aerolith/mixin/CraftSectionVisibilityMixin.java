package dev.aerolith.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.aerolith.CraftDeck;
import dev.aerolith.CraftEntity;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.client.renderer.LevelRenderer;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.entity.EntityRenderDispatcher;
import net.minecraft.client.renderer.extract.LevelExtractor;
import net.minecraft.core.BlockPos;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LevelExtractor.class)
abstract class CraftSectionVisibilityMixin {
    @WrapOperation(method = "isEntityVisible", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/entity/EntityRenderDispatcher;shouldRender(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDDF)Z"))
    private boolean aerolith$compareInterpolatedAvatar(EntityRenderDispatcher dispatcher, Entity entity,
            Frustum frustum, double x, double y, double z, float partialTick, Operation<Boolean> original) {
        // The third-person camera is drawn between ticks, so its distance must use the same avatar pose.
        Vec3 delta = aerolith$isLocalCraftPlayer(entity) ? entity.position().subtract(entity.getPosition(partialTick)) : Vec3.ZERO;
        return original.call(dispatcher, entity, frustum, x + delta.x, y + delta.y, z + delta.z, partialTick);
    }

    @WrapOperation(method = "isEntityVisible", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/client/renderer/LevelRenderer;isSectionCompiledAndVisible(Lnet/minecraft/core/BlockPos;J)Z"))
    private boolean aerolith$terrainSectionVisible(LevelRenderer renderer, BlockPos pos, long fadeDuration,
            Operation<Boolean> original, @Local(argsOnly = true) Entity entity) {
        // The hull and its local player can be visible before there is any terrain.
        return entity instanceof CraftEntity || aerolith$isLocalCraftPlayer(entity) || original.call(renderer, pos, fadeDuration);
    }

    @Unique
    private static boolean aerolith$isLocalCraftPlayer(Entity entity) {
        return entity instanceof LocalPlayer player
                && (player.getRootVehicle() instanceof CraftEntity || CraftDeck.attached(player) != null);
    }
}
