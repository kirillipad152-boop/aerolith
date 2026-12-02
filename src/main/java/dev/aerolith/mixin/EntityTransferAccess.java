package dev.aerolith.mixin;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Entity.class)
public interface EntityTransferAccess {
    @Accessor("levelCallback")
    EntityInLevelCallback aerolith$levelCallback();

    @Invoker("setLevel")
    void aerolith$setLevel(Level level);
}
