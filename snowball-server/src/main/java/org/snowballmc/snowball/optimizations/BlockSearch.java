package org.snowballmc.snowball.optimizations;

import java.util.function.Predicate;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.pattern.BlockPattern;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunkSection;

/** Negative-only prefilter for patterns with a known minimum number of a specific block. */
public final class BlockSearch {
    private BlockSearch() {}

    public static boolean mayMatch(final Level level, final BlockPattern pattern, final BlockPos origin,
                                   final boolean partial, final Block required, int remaining) {
        if (remaining <= 0 || level.captureTreeGeneration || required == Blocks.VOID_AIR) {
            return true;
        }
        // Candidate origins extend by r in positive directions (except Y for a single layer).
        // A rotated pattern can then reach r more blocks in either direction on each axis.
        final int r = Math.max(pattern.getWidth(), Math.max(pattern.getHeight(), pattern.getDepth())) - 1;
        final int minX = origin.getX() - r;
        final int minY = origin.getY() - r;
        final int minZ = origin.getZ() - r;
        final int maxX = origin.getX() + 2 * r;
        final int maxY = origin.getY() + (partial ? r : 2 * r);
        final int maxZ = origin.getZ() + 2 * r;
        if (minX > maxX || minY > maxY || minZ > maxZ) {
            return true; // Coordinate wrap: leave the decision to the original matcher.
        }
        final int bottom = Math.max(minY, level.getMinY());
        final int top = Math.min(maxY, level.getMaxY());
        if (bottom > top) {
            return false;
        }

        final Predicate<BlockState> matches = state -> state.is(required);
        for (int cx = minX >> 4; cx <= maxX >> 4; cx++) {
            for (int cz = minZ >> 4; cz <= maxZ >> 4; cz++) {
                final ChunkAccess chunk = level.getChunkIfLoadedImmediately(cx, cz);
                if (chunk == null) {
                    return true; // Unknown, not absent. Never load a chunk for the prefilter.
                }
                for (int sy = bottom >> 4; sy <= top >> 4; sy++) {
                    final LevelChunkSection section = chunk.getSection(chunk.getSectionIndexFromSectionY(sy));
                    if (!section.maybeHas(matches)) {
                        continue;
                    }
                    final int x0 = Math.max(0, minX - (cx << 4));
                    final int y0 = Math.max(0, bottom - (sy << 4));
                    final int z0 = Math.max(0, minZ - (cz << 4));
                    final int x1 = Math.min(15, maxX - (cx << 4));
                    final int y1 = Math.min(15, top - (sy << 4));
                    final int z1 = Math.min(15, maxZ - (cz << 4));
                    for (int y = y0; y <= y1; y++) {
                        for (int z = z0; z <= z1; z++) {
                            for (int x = x0; x <= x1; x++) {
                                if (section.getBlockState(x, y, z).is(required) && --remaining == 0) {
                                    return true;
                                }
                            }
                        }
                    }
                }
            }
        }
        return false;
    }
}
