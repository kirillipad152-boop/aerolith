package dev.aerolith.mixin;

import dev.aerolith.CraftEntity;
import com.llamalad7.mixinextras.injector.v2.WrapWithCondition;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(Entity.class)
abstract class CraftPositionMixin {
    @WrapWithCondition(method = "setPosRaw", at = @At(value = "INVOKE",
            target = "Lnet/minecraft/world/level/Level;getChunk(II)Lnet/minecraft/world/level/chunk/LevelChunk;"))
    private boolean aerolith$useFlightTickets(Level level, int x, int z) {
        // NeoForge normally fetches the destination synchronously on every server-side position update.
        return !((Entity) (Object) this instanceof CraftEntity);
    }
}
