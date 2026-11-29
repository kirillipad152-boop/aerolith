package dev.aerolith.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import dev.aerolith.CraftDeck;
import dev.aerolith.CraftEntity;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.FluidState;
import net.minecraft.world.level.material.Fluids;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(LivingEntity.class)
abstract class CraftDeckDismountMixin {
    @WrapOperation(method = "stopRiding", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/entity/LivingEntity;dismountVehicle(Lnet/minecraft/world/entity/Entity;)V"))
    private void aerolith$stepOntoMovingDeck(LivingEntity entity, Entity seat, Operation<Void> original) {
        if (!(entity instanceof Player player) || !CraftDeck.stepOffSeat(player, seat)) original.call(entity, seat);
    }

    @WrapOperation(method = "travel", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getFluidState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/material/FluidState;"))
    private FluidState aerolith$readLoadedFluid(Level level, BlockPos pos, Operation<FluidState> original) {
        if (aerolith$missingTerrain(level, pos)) return Fluids.EMPTY.defaultFluidState();
        return original.call(level, pos);
    }

    @WrapOperation(method = "travelInAir", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState aerolith$readLoadedFloor(Level level, BlockPos pos, Operation<BlockState> original) {
        if (aerolith$missingTerrain(level, pos)) return Blocks.AIR.defaultBlockState();
        return original.call(level, pos);
    }

    @WrapOperation(method = "travelInAir", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;hasChunkAt(Lnet/minecraft/core/BlockPos;)Z"))
    private boolean aerolith$usePlayerGravityOnDeck(Level level, BlockPos pos, Operation<Boolean> original) {
        // Vanilla falls at a fixed speed in missing client terrain; the deck is already simulated there.
        return CraftDeck.attached((Entity) (Object) this) != null || original.call(level, pos);
    }

    private boolean aerolith$missingTerrain(Level level, BlockPos pos) {
        return level instanceof ServerLevel server && CraftEntity.skipsPassengerChunkLoading((Entity) (Object) this)
                && server.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null;
    }
}
