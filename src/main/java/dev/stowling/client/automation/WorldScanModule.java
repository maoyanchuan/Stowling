package dev.stowling.client.automation;

import dev.stowling.client.interaction.MinecraftClientActionScheduler;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiPredicate;
import java.util.function.Supplier;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.BlockGetter;
import net.minecraft.world.level.CommonLevelAccessor;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.ShelfBlock;
import net.minecraft.world.level.block.entity.ShelfBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.ChestType;
import net.minecraft.world.level.entity.EntityTypeTest;

/** Shared, read-only block and entity scanner. Each request observes one client world tick. */
public final class WorldScanModule {
    public record Targets(Set<String> blockTypes, Set<String> entityTypes, boolean allNonAir) {
        public Targets {
            blockTypes = Set.copyOf(blockTypes);
            entityTypes = Set.copyOf(entityTypes);
        }
    }

    private final Minecraft minecraft;
    private final MinecraftClientActionScheduler scheduler;

    public WorldScanModule(Minecraft minecraft) {
        this.minecraft = minecraft;
        this.scheduler = new MinecraftClientActionScheduler(minecraft);
    }

    public CompletableFuture<WorldScanResult> scan(String dimension, AreaBounds area,
            Targets targets) {
        return submit(dimension, () -> ScanBounds.region(area), targets);
    }

    public CompletableFuture<WorldScanResult> scan(String dimension, BlockPosition center,
            int radius, Targets targets) {
        return submit(dimension, () -> ScanBounds.around(center, radius), targets);
    }

    private CompletableFuture<WorldScanResult> submit(String dimension, Supplier<ScanBounds> scope,
            Targets targets) {
        return scheduler.submit(() -> {
            ScanBounds bounds = null;
            WorldScanResult result;
            try {
                bounds = scope.get();
                result = read(dimension, bounds, targets);
            } catch (RuntimeException failure) {
                String detail = failure.getMessage();
                result = WorldScanResult.failure(detail == null || detail.isBlank()
                        ? "扫描失败：" + failure.getClass().getSimpleName() : detail);
            }
            recordScan(dimension, bounds, targets, result);
            return result;
        });
    }

    static void recordScan(String dimension, ScanBounds bounds, Targets targets, WorldScanResult result) {
        if (!dev.stowling.v2.runtime.TaskTrace.active()) return;
        String outcome = result.succeeded() ? "匹配方块=" + result.blocks().size() + "，实体=" + result.entities().size()
                : "失败原因=" + result.error();
        dev.stowling.v2.runtime.TaskTrace.event(result.succeeded() ? "SCAN" : "CAUSE", "world.scan",
                outcome + "，维度=" + dimension + "，范围=" + (bounds == null ? "无效" : bounds.cells())
                        + "，目标=" + targets);
    }

    private WorldScanResult read(String dimension, ScanBounds bounds, Targets targets) {
        var level = minecraft.level;
        if (level == null || minecraft.player == null) {
            return WorldScanResult.failure("当前没有可扫描的游戏世界");
        }
        if (dimension == null || dimension.isBlank()) {
            return WorldScanResult.failure("缺少目标维度");
        }
        if (!level.dimension().identifier().equals(Identifier.tryParse(dimension))) {
            return WorldScanResult.failure("当前维度与目标维度 " + dimension + " 不符");
        }
        if (targets == null || !targets.allNonAir()
                && targets.blockTypes().isEmpty() && targets.entityTypes().isEmpty()) {
            return WorldScanResult.failure("请指定要扫描的方块或实体类型");
        }
        // ClientLevel.hasChunk always returns true. Query its actual client chunk cache.
        return observe(level, bounds, targets, level.getChunkSource()::hasChunk);
    }

    static WorldScanResult observe(CommonLevelAccessor level, ScanBounds bounds, Targets targets,
            BiPredicate<Integer, Integer> loadedChunk) {
        var blocks = resolveTypes(targets.blockTypes(), BuiltInRegistries.BLOCK, "方块");
        var entityTypes = resolveTypes(targets.entityTypes(), BuiltInRegistries.ENTITY_TYPE, "实体");
        bounds.check(level.getMinY(), level.getMaxY(), targets.allNonAir() || !blocks.isEmpty(), loadedChunk);
        var blockHits = scanBlocks(level, bounds.cells(), blocks, targets.allNonAir());
        var entities = new ArrayList<WorldScanResult.EntityHit>();
        if (!entityTypes.isEmpty()) {
            var nearby = level.getEntities(EntityTypeTest.forClass(Entity.class),
                    bounds.entities().inflate(1), e -> e.isAlive() && !e.isRemoved()
                            && entityTypes.contains(e.getType()));
            for (var entity : nearby) {
                boolean inside = entity instanceof ItemFrame frame
                        ? bounds.cells().contains(position(frame.getPos()))
                        : bounds.entities().contains(entity.position());
                if (inside) {
                    entities.add(entityHit(entity));
                }
            }
        }
        return new WorldScanResult("", blockHits, entities);
    }

    private static <T> Set<T> resolveTypes(Set<String> names, Registry<T> registry, String kind) {
        var result = new HashSet<T>();
        for (String name : names) {
            var id = Identifier.tryParse(name);
            if (id == null || !registry.containsKey(id)) {
                throw new IllegalArgumentException("未知的" + kind + "类型：" + name);
            }
            result.add(registry.getOptional(id).orElseThrow());
        }
        return result;
    }

    static List<WorldScanResult.BlockHit> scanBlocks(BlockGetter world, AreaBounds area,
            Set<Block> types, boolean allNonAir) {
        if (!allNonAir && types.isEmpty()) {
            return List.of();
        }
        var hits = new ArrayList<WorldScanResult.BlockHit>();
        var positions = BlockPos.betweenClosed(area.minX(), area.minY(), area.minZ(),
                area.maxX(), area.maxY(), area.maxZ());
        for (var cursor : positions) {
            var state = world.getBlockState(cursor);
            if (!(allNonAir && !state.isAir()) && !types.contains(state.getBlock())) {
                continue;
            }
            var partner = chestPartner(cursor, state);
            if (partner != null && area.contains(position(partner))) {
                var other = world.getBlockState(partner);
                if (!other.is(state.getBlock()) || !cursor.equals(chestPartner(partner, other))) {
                    throw new IllegalArgumentException("双箱状态尚未同步：" + cursor.toShortString());
                }
                if (cursor.compareTo(partner) > 0) {
                    continue;
                }
            }
            Map<Integer, WorldScanResult.Item> slots = Map.of();
            if (state.getBlock() instanceof ShelfBlock
                    && world.getBlockEntity(cursor) instanceof ShelfBlockEntity shelf) {
                slots = new HashMap<>();
                var items = shelf.getItems();
                for (int i = 0; i < items.size(); i++) {
                    if (!items.get(i).isEmpty()) {
                        slots.put(i, item(items.get(i)));
                    }
                }
            }
            hits.add(new WorldScanResult.BlockHit(
                    BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString(),
                    cursor.immutable(), state, partner, slots));
        }
        return hits;
    }

    private static BlockPos chestPartner(BlockPos pos, BlockState state) {
        if (state.getBlock() instanceof ChestBlock
                && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
            return ChestBlock.getConnectedBlockPos(pos, state);
        }
        return null;
    }

    static WorldScanResult.EntityHit entityHit(Entity entity) {
        String type = BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString();
        if (entity instanceof ItemFrame frame) {
            var cell = frame.getPos().immutable();
            var facing = frame.getDirection();
            return new WorldScanResult.EntityHit(type, frame.getUUID(), frame.position(), cell,
                    facing, cell.relative(facing.getOpposite()), item(frame.getItem()));
        }
        var stack = entity instanceof ItemEntity drop ? item(drop.getItem()) : null;
        return new WorldScanResult.EntityHit(type, entity.getUUID(), entity.position(),
                entity.blockPosition().immutable(), null, null, stack);
    }

    private static WorldScanResult.Item item(ItemStack stack) {
        return stack.isEmpty() ? null : new WorldScanResult.Item(
                BuiltInRegistries.ITEM.getKey(stack.getItem()).toString(), stack.getCount());
    }

    private static BlockPosition position(BlockPos pos) {
        return new BlockPosition(pos.getX(), pos.getY(), pos.getZ());
    }
}
