package dev.stowling.client.automation;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import java.util.function.BiPredicate;
import net.minecraft.world.phys.AABB;

/** Inclusive block cells and the exact volume used to select entity positions. */
record ScanBounds(AreaBounds cells, AABB entities) {
    static final int MAX_CELLS = 262_144;
    private static final int MAX_CHUNKS_FOR_LARGE_ENTITY_SCAN = 81;

    static ScanBounds region(AreaBounds area) {
        if (area == null) {
            throw new IllegalArgumentException("缺少扫描区域");
        }
        return new ScanBounds(area, new AABB(area.minX(), area.minY(), area.minZ(),
                area.maxX() + 1.0, area.maxY() + 1.0, area.maxZ() + 1.0));
    }

    static ScanBounds around(BlockPosition center, int radius) {
        if (center == null || radius < 0) {
            throw new IllegalArgumentException("需要中心坐标和非负半径");
        }
        AreaBounds cells;
        try {
            cells = new AreaBounds(Math.subtractExact(center.x(), radius),
                    Math.subtractExact(center.y(), radius), Math.subtractExact(center.z(), radius),
                    Math.addExact(center.x(), radius), Math.addExact(center.y(), radius),
                    Math.addExact(center.z(), radius));
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException("扫描范围坐标溢出", overflow);
        }
        if (radius == 0) {
            return region(cells);
        }
        return new ScanBounds(cells, new AABB(cells.minX() + 0.5, cells.minY() + 0.5,
                cells.minZ() + 0.5, cells.maxX() + 0.5, cells.maxY() + 0.5, cells.maxZ() + 0.5));
    }

    void check(int minY, int maxY, boolean scansBlocks, BiPredicate<Integer, Integer> loadedChunk) {
        if (cells.minY() < minY || cells.maxY() > maxY) {
            throw new IllegalArgumentException("扫描范围超出当前世界高度");
        }
        if (cells.minX() < -30_000_000 || cells.maxX() >= 30_000_000
                || cells.minZ() < -30_000_000 || cells.maxZ() >= 30_000_000) {
            throw new IllegalArgumentException("扫描范围超出世界坐标边界");
        }
        long width = (long) cells.maxX() - cells.minX() + 1;
        long height = (long) cells.maxY() - cells.minY() + 1;
        long depth = (long) cells.maxZ() - cells.minZ() + 1;
        int minChunkX = cells.minX() >> 4;
        int maxChunkX = cells.maxX() >> 4;
        int minChunkZ = cells.minZ() >> 4;
        int maxChunkZ = cells.maxZ() >> 4;
        if (width > MAX_CELLS / height / depth) {
            if (scansBlocks) {
                throw new IllegalArgumentException("扫描区域超过 " + MAX_CELLS + " 格上限");
            }
            long chunks = (maxChunkX - minChunkX + 1L) * (maxChunkZ - minChunkZ + 1L);
            if (chunks > MAX_CHUNKS_FOR_LARGE_ENTITY_SCAN) {
                throw new IllegalArgumentException("超过 " + MAX_CELLS + " 格的实体扫描最多覆盖 "
                        + MAX_CHUNKS_FOR_LARGE_ENTITY_SCAN + " 个区块，本次覆盖 " + chunks + " 个");
            }
        }
        for (int x = minChunkX; x <= maxChunkX; x++) {
            for (int z = minChunkZ; z <= maxChunkZ; z++) {
                if (!loadedChunk.test(x, z)) {
                    throw new IllegalArgumentException("扫描区块尚未加载（" + x + ", " + z + "）");
                }
            }
        }
    }
}
