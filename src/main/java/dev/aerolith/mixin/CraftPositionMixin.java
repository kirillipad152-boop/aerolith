package dev.aerolith.mixin;

import dev.aerolith.CraftEntity;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Entity.class)
abstract class CraftPositionMixin {
    @WrapWithCondition(method = "setPosRaw", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getChunk(II)Lnet/minecraft/world/level/chunk/LevelChunk;"))
    private boolean aerolith$useFlightTickets(Level level, int x, int z) {
        // NeoForge normally fetches the destination synchronously on every server-side position update.
        Entity entity = (Entity) (Object) this;
        return !(entity instanceof CraftEntity || CraftEntity.skipsPassengerChunkLoading(entity));
    }

    @WrapOperation(method = {"lambda$isInWall$0", "lambda$checkInsideBlocks$0", "getInBlockState",
            "getBlockStateOnLegacy", "getBlockStateOn", "spawnSprintParticle", "applyEffectsFromBlocks(Ljava/util/List;)V",
            "move", "applyMovementEmissionAndPlaySound", "getOnPos(F)Lnet/minecraft/core/BlockPos;",
            "getBlockJumpFactor", "getBlockSpeedFactor"},
            at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;"))
    private BlockState aerolith$samplePassengerTerrainWithoutLoading(Level level, BlockPos pos, Operation<BlockState> original) {
        // Suffocation and block effects must see loaded terrain, not generate the absent terrain underneath a passenger.
        if (level instanceof ServerLevel server && CraftEntity.skipsPassengerChunkLoading((Entity) (Object) this)
                && server.getChunkSource().getChunkNow(pos.getX() >> 4, pos.getZ() >> 4) == null) {
            return Blocks.AIR.defaultBlockState();
        }
        return original.call(level, pos);
    }
}
