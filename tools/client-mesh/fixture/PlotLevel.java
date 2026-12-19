package dev.aerolith;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.chunk.LevelChunk;
/** Test-runtime shadow for an empty plot. No rendering, networking or FML client boot. */
final class PlotLevel {
    LevelChunk chunkAt(BlockPos pos) { return null; }
    LevelChunk chunkAt(long key) { return null; }
    void view(CraftEntity craft) {}
    int light(long pos) { return 0; }
}
