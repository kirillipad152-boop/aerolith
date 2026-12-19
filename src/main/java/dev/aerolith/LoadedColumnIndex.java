package dev.aerolith;

import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import net.minecraft.world.level.ChunkPos;

/** Sparse per-level index, owned by the server thread. Chunk events register candidates, not readiness. */
final class LoadedColumnIndex {
    private static final int SHIFT = 3; // groups of 8 by 8 nearby columns
    private static final int INDEX_AT = 512;
    private static final int SCAN_AT = 256;
    private Set<ChunkPos> flat = new HashSet<>();
    private final Long2ObjectOpenHashMap<Set<ChunkPos>> regions = new Long2ObjectOpenHashMap<>();
    private int count;

    void update(ChunkPos pos, boolean loaded) {
        if (flat != null) {
            if (loaded) flat.add(pos);
            else flat.remove(pos);
            if (flat.size() >= INDEX_AT) {
                for (var p : flat) insert(p);
                flat = null;
            }
            return;
        }
        if (loaded) {
            insert(pos);
        } else {
            long key = key(pos);
            var region = regions.get(key);
            if (region != null && region.remove(pos)) {
                if (region.isEmpty()) regions.remove(key);
                if (--count <= SCAN_AT) {
                    flat = new HashSet<>();
                    for (var bucket : regions.values()) flat.addAll(bucket);
                    regions.clear();
                    count = 0;
                }
            }
        }
    }

    private static long key(ChunkPos pos) {
        return ChunkPos.pack(pos.x() >> SHIFT, pos.z() >> SHIFT);
    }

    private void insert(ChunkPos pos) {
        if (regions.computeIfAbsent(key(pos), ignored -> new HashSet<>()).add(pos)) count++;
    }

    /** Visits only known columns within the inclusive rectangle; never checks or loads an out-of-range chunk. */
    void forEach(int x1, int z1, int x2, int z2, Consumer<ChunkPos> visitor) {
        if (x1 > x2 || z1 > z2) return;
        if (flat != null) {
            visit(flat, x1, z1, x2, z2, visitor);
            return;
        }
        int rx1 = x1 >> SHIFT, rx2 = x2 >> SHIFT, rz1 = z1 >> SHIFT, rz2 = z2 >> SHIFT;
        long area = ((long) rx2 - rx1 + 1) * ((long) rz2 - rz1 + 1);
        if (area <= regions.size()) {
            for (int x = rx1; x <= rx2; x++) for (int z = rz1; z <= rz2; z++) {
                var region = regions.get(ChunkPos.pack(x, z));
                if (region != null) visit(region, x1, z1, x2, z2, visitor);
            }
        } else {
            // For a huge sparse rectangle, scan only the existing buckets, not the full coordinate space.
            for (var entry : regions.long2ObjectEntrySet()) {
                long key = entry.getLongKey();
                int x = ChunkPos.getX(key), z = ChunkPos.getZ(key);
                if (x >= rx1 && x <= rx2 && z >= rz1 && z <= rz2) {
                    visit(entry.getValue(), x1, z1, x2, z2, visitor);
                }
            }
        }
    }

    private static void visit(Set<ChunkPos> region, int x1, int z1, int x2, int z2, Consumer<ChunkPos> visitor) {
        for (var pos : region) {
            if (pos.x() >= x1 && pos.x() <= x2 && pos.z() >= z1 && pos.z() <= z2) visitor.accept(pos);
        }
    }
}
