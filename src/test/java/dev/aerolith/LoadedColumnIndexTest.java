package dev.aerolith;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.HashSet;
import java.util.Random;

import net.minecraft.world.level.ChunkPos;
import org.junit.jupiter.api.Test;

class LoadedColumnIndexTest {
    @Test
    void inclusiveEdgesDuplicateEventsAndEmptyRows() {
        var index = new LoadedColumnIndex();
        var corner = new ChunkPos(-8, 3);
        var inside = new ChunkPos(-7, 4);
        index.update(corner, false);
        index.update(corner, true);
        index.update(corner, true);
        index.update(inside, true);
        index.update(new ChunkPos(-9, 3), true);
        index.update(new ChunkPos(-8, 9), true);
        index.update(new ChunkPos(99, 5), true);
        var visited = new HashSet<ChunkPos>();
        index.forEach(-8, 3, -7, 4, p -> {
            if (!visited.add(p)) fail("duplicate visit");
        });
        assertEquals(new HashSet<>(java.util.List.of(corner, inside)), visited);
        index.update(inside, false);
        index.update(inside, false);
        index.forEach(-7, 4, -7, 4, p -> fail("unloaded column"));
        index.forEach(2, 2, 1, 1, p -> fail("inverted range"));
    }

    @Test
    void shrinkingAndRegrowingKeepsOnlyCurrentColumns() {
        var index = new LoadedColumnIndex();
        for (int x = -600; x <= 600; x++) index.update(new ChunkPos(x, -17), true);
        for (int x = -600; x < 590; x++) index.update(new ChunkPos(x, -17), false);
        for (int x = -600; x < 0; x++) index.update(new ChunkPos(x, 121), true);
        var actual = new HashSet<ChunkPos>();
        index.forEach(Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE, actual::add);
        assertEquals(611, actual.size());
        for (var p : actual) {
            if (!(p.x() < 0 && p.z() == 121 || p.x() >= 590 && p.z() == -17)) fail("stale column " + p);
        }
    }

    @Test
    void agreesWithFullScanAfterRandomLoadAndUnloadEvents() {
        var index = new LoadedColumnIndex();
        var reference = new HashSet<ChunkPos>();
        var random = new Random(0x6c6f6164L);
        for (int i = 0; i < 10_000; i++) {
            var p = new ChunkPos(random.nextInt(257) - 128, random.nextInt(257) - 128);
            index.update(p, true);
            reference.add(p);
        }
        for (int step = 0; step < 800; step++) {
            var p = new ChunkPos(random.nextInt(257) - 128, random.nextInt(257) - 128);
            boolean loaded = random.nextBoolean();
            index.update(p, loaded);
            if (loaded) reference.add(p);
            else reference.remove(p);
            final int x = random.nextInt(301) - 150, z = random.nextInt(301) - 150;
            final int x2 = x + random.nextInt(65), z2 = z + random.nextInt(65);
            var expected = new HashSet<ChunkPos>();
            for (var q : reference) {
                if (q.x() >= x && q.x() <= x2 && q.z() >= z && q.z() <= z2) expected.add(q);
            }
            var actual = new HashSet<ChunkPos>();
            index.forEach(x, z, x2, z2, q -> {
                if (!actual.add(q)) fail("duplicate visit");
            });
            assertEquals(expected, actual);
        }
    }
}
