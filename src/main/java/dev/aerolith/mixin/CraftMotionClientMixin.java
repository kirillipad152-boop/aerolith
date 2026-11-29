package dev.aerolith.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import dev.aerolith.CraftEntity;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.network.protocol.game.ClientboundEntityPositionSyncPacket;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.PositionPath;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(ClientPacketListener.class)
abstract class CraftMotionClientMixin {
    @WrapOperation(method = "handleEntityPositionSync", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/phys/Vec3;distanceToSqr(Lnet/minecraft/world/phys/Vec3;)D"))
    private double aerolith$keepLongPhysicsStepInterpolated(Vec3 current, Vec3 target, Operation<Double> original,
            @Local Entity entity, @Local(argsOnly = true) ClientboundEntityPositionSyncPacket packet) {
        if (entity instanceof CraftEntity && packet.position() instanceof PositionPath.Stepped path
                && path.steps().size() == 1 && path.steps().getFirst().tickOffset() == 1) {
            return 0;
        }
        return original.call(current, target);
    }
}
