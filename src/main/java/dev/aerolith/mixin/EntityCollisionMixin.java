package dev.aerolith.mixin;

import dev.aerolith.CraftDeck;
import dev.aerolith.HullCollisions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.MoverType;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Entity.class)
abstract class EntityCollisionMixin {
    @Inject(method = "move", at = @At("RETURN"))
    private void aerolith$recognizeFloorWithoutGravity(MoverType mover, Vec3 movement, CallbackInfo callback) {
        Entity entity = (Entity) (Object) this;
        if (movement.y == 0 && entity.getDeltaMovement().y <= 0 && CraftDeck.attached(entity) != null
                && HullCollisions.hasSupport(entity, entity.getBoundingBox(), 1.0 / 32)) entity.setOnGround(true);
    }

    @Inject(method = "collide", at = @At("RETURN"), cancellable = true)
    private void aerolith$collideWithHull(Vec3 requested, CallbackInfoReturnable<Vec3> callback) {
        Vec3 vanilla = callback.getReturnValue();
        Vec3 clipped = HullCollisions.clipMovement((Entity) (Object) this, requested, vanilla);
        if (clipped != vanilla) callback.setReturnValue(clipped);
    }
}
