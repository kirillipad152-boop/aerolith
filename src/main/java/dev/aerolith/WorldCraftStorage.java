package dev.aerolith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import net.minecraft.core.UUIDUtil;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.saveddata.SavedData;
import net.minecraft.world.level.saveddata.SavedDataType;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;

/** Craft entities have their own index because an unloaded world chunk can never own a moving craft. */
final class WorldCraftStorage extends SavedData {
    private static final SavedDataType<WorldCraftStorage> TYPE = new SavedDataType<>(
            Identifier.fromNamespaceAndPath(Aerolith.ID, "crafts"), () -> new WorldCraftStorage(List.of()),
            CompoundTag.CODEC.listOf().xmap(WorldCraftStorage::new, WorldCraftStorage::snapshot), null);

    private List<CompoundTag> pending;
    private Iterable<CraftEntity> live = List.of();

    private WorldCraftStorage(List<CompoundTag> pending) {
        this.pending = pending;
    }

    static WorldCraftStorage open(ServerLevel level) {
        var storage = level.getDataStorage();
        WorldCraftStorage saved = storage.get(TYPE);
        if (saved != null) return saved;
        var file = file(level);
        if (!Files.notExists(file)) throw new IllegalStateException("Unreadable Aerolith craft data: " + file);
        return storage.computeIfAbsent(TYPE);
    }

    static Path file(ServerLevel level) {
        var root = level.getServer().getWorldPath(LevelResource.ROOT);
        return DimensionType.getStorageFolder(level.dimension(), root).resolve("data/aerolith/crafts.dat");
    }

    void restore(ServerLevel level, Iterable<CraftEntity> live) {
        this.live = live;
        List<CompoundTag> unresolved = new ArrayList<>();
        for (CompoundTag tag : pending) {
            if (restoreCraft(level, tag) == null) {
                unresolved.add(tag);
                Aerolith.LOG.warn("Keeping Aerolith craft {} in storage: it could not be restored in {}",
                        tag.read("UUID", UUIDUtil.CODEC).orElse(null), level.dimension().identifier());
            }
        }
        pending = unresolved;
        if (live.iterator().hasNext()) setDirty();
    }

    static CraftEntity restoreCraft(ServerLevel level, CompoundTag tag) {
        var input = TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), tag);
        var loaded = EntityType.loadEntityRecursive(input, level, EntitySpawnReason.LOAD, entity -> entity);
        if (!(loaded instanceof CraftEntity craft)) return null;
        if (level.getEntity(craft.getUUID()) instanceof CraftEntity old) {
            // A region file can still have a copy from before migration. The craft index is newer.
            old.remove(Entity.RemovalReason.UNLOADED_TO_CHUNK);
        }
        return level.tryAddFreshEntityWithPassengers(craft) && level.getEntity(craft.getUUID()) == craft ? craft : null;
    }

    private List<CompoundTag> snapshot() {
        List<CompoundTag> saved = new ArrayList<>(pending);
        for (CraftEntity craft : live) {
            if (craft.isRemoved() || craft.level().getEntity(craft.getId()) != craft) continue;
            var output = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, craft.registryAccess());
            if (craft.saveAsPassenger(output)) saved.add(output.buildResult());
        }
        return saved;
    }
}
