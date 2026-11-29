package dev.aerolith.mixin;

import dev.aerolith.CraftEntity;
import java.util.List;
import net.minecraft.server.level.ServerEntity;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.entity.PositionStep;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(ServerEntity.class)
abstract class CraftMotionSyncMixin {
    @Shadow @Final private Entity entity;

    @ModifyVariable(method = "createMovePacket", at = @At("HEAD"), argsOnly = true)
    private PositionPath aerolith$markLongPhysicsStep(PositionPath position) {
        if (entity instanceof CraftEntity craft && craft.isLongPhysicsPose(position.endPosition())) {
            // Reuse the vanilla path format; a single step identifies a real physics advance.
            return PositionPath.stepped(List.of(new PositionStep(position.endPosition(), 1)));
        }
        return position;
    }
}
