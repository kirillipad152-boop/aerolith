package dev.aerolith.mixin;

import java.util.Set;
import java.util.UUID;

import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(PersistentEntitySectionManager.class)
public interface EntityManagerTransferAccess {
    @Accessor("knownUuids")
    Set<UUID> aerolith$knownUuids();
}
