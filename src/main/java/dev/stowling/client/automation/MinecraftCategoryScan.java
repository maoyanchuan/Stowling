package dev.stowling.client.automation;

import dev.stowling.client.interaction.ClientActionScheduler;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.scan.CategoryScanBlock;
import dev.stowling.v2.scan.CategoryScanDefinition;
import dev.stowling.v2.scan.CategoryScanSnapshot;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.concurrent.TimeUnit;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.RedstoneTorchBlock;
import net.minecraft.world.level.block.TorchBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.ChestType;

/** Read-only world acquisition. Incomplete chunks fail the whole observation, never become air. */
public final class MinecraftCategoryScan {
    private final Minecraft minecraft;
    private final ClientActionScheduler scheduler;

    public MinecraftCategoryScan(Minecraft minecraft, ClientActionScheduler scheduler) {
        this.minecraft = minecraft;
        this.scheduler = scheduler;
    }

    public CategoryScanSnapshot read(AreaBounds area) {
        return read(area, false);
    }

    public CategoryScanSnapshot read(AreaBounds area, boolean roleSlots) {
        CategoryScanDefinition.validateArea(area);
        if (scheduler.isClientThread()) return readOnClient(area, roleSlots);
        try {
            return scheduler.submit(() -> readOnClient(area, roleSlots)).get(15, TimeUnit.SECONDS);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new IllegalArgumentException("扫描已中断，请重试", exception);
        } catch (java.util.concurrent.ExecutionException exception) {
            if (exception.getCause() instanceof IllegalArgumentException invalid) throw invalid;
            throw new IllegalArgumentException("无法读取游戏选区", exception.getCause());
        } catch (java.util.concurrent.TimeoutException exception) {
            throw new IllegalArgumentException("客户端未及时响应扫描，请返回游戏后重试", exception);
        }
    }

    private CategoryScanSnapshot readOnClient(AreaBounds area, boolean roleSlots) {
        if (!scheduler.isClientThread()) throw new IllegalStateException("扫描必须在客户端线程");
        var level = minecraft.level;
        if (level == null || minecraft.player == null) {
            throw new IllegalArgumentException("当前没有可扫描的游戏世界");
        }
        return observe(level, area, roleSlots);
    }

    static CategoryScanSnapshot observe(net.minecraft.client.multiplayer.ClientLevel level,
            AreaBounds area, boolean roleSlots) {
        if (area.minY() < level.getMinY() || area.maxY() > level.getMaxY()) {
            throw new IllegalArgumentException("总选区超出当前世界高度");
        }
        for (long x = area.minX(); x <= area.maxX(); x++) {
            for (long z = area.minZ(); z <= area.maxZ(); z++) {
                if (!level.isLoaded(new BlockPos((int) x, area.minY(), (int) z))) {
                    throw new IllegalArgumentException("总选区未完整加载，缺少区块：(" + x + ", "
                            + area.minY() + ", " + z + ")，请加载后重新扫描");
                }
            }
        }
        var occupied = new HashSet<BlockPosition>();
        var blocks = new ArrayList<CategoryScanBlock>();
        var sources = java.util.Set.copyOf(dev.stowling.v2.category.CategoryMarkerSource.SMART_SOURCES);
        var markers = new ArrayList<dev.stowling.v2.category.CategoryMarker>();
        var links = new java.util.LinkedHashMap<BlockPosition, BlockPosition>();
        var observedFrames = new ArrayList<CategoryScanSnapshot.Frame>();
        for (long x = area.minX(); x <= area.maxX(); x++) {
            for (long y = area.minY(); y <= area.maxY(); y++) {
                for (long z = area.minZ(); z <= area.maxZ(); z++) {
                    var pos = new BlockPos((int) x, (int) y, (int) z);
                    var p = position(pos);
                    if (occupied.contains(p)) continue;
                    var state = level.getBlockState(pos);
                    if (state.isAir()) continue;
                    occupied.add(p);
                    String id = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
                    String facing = state.hasProperty(BlockStateProperties.HORIZONTAL_FACING)
                            ? state.getValue(BlockStateProperties.HORIZONTAL_FACING).getName()
                            : state.hasProperty(BlockStateProperties.FACING)
                                    ? state.getValue(BlockStateProperties.FACING).getName() : "north";
                    BlockPosition partner = null;
                    String kind = kind(id);
                    if (state.getBlock() instanceof ChestBlock
                            && state.getValue(ChestBlock.TYPE) != ChestType.SINGLE) {
                        var other = ChestBlock.getConnectedBlockPos(pos, state);
                        if (!area.contains(position(other))) {
                            throw new IllegalArgumentException("双箱跨出总选区：" + p
                                    + "，请包含完整箱体后重新扫描");
                        }
                        var otherState = level.getBlockState(other);
                        if (!otherState.is(state.getBlock())
                                || otherState.getValue(ChestBlock.TYPE) == ChestType.SINGLE
                                || !ChestBlock.getConnectedBlockPos(other, otherState).equals(pos)) {
                            throw new IllegalArgumentException("双箱状态尚未同步：" + p);
                        }
                        partner = position(other);
                        occupied.add(partner);
                        kind = "chest";
                    }
                    boolean upper = state.hasProperty(BlockStateProperties.SLAB_TYPE)
                            && state.getValue(BlockStateProperties.SLAB_TYPE)
                                    == net.minecraft.world.level.block.state.properties.SlabType.TOP;
                    int turns = switch (facing) {
                        case "east" -> 1;
                        case "south" -> 2;
                        case "west" -> 3;
                        default -> 0;
                    };
                    var direction = roleSlots ? MinecraftCategoryZoneResolver.roleSupportDirection(state)
                            : displaySupportDirection(state);
                    var support = direction == null ? null : position(pos.relative(direction));
                    if (roleSlots) {
                        MinecraftCategoryZoneResolver.appendBlockMarkers(level, pos, java.util.Set.of(),
                                java.util.Map.of(), sources,
                                markers, true);
                        // Read an existing display and its occupied support face. Placement/survival
                        // checks can reject a block already present in a schematic (e.g. coral on stairs).
                        if (direction != null && area.contains(support)
                                && !level.getBlockState(pos.relative(direction)).isAir()) {
                            links.put(p, support);
                        }
                    }
                    blocks.add(new CategoryScanBlock(p, id, kind, facing, partner, turns, upper,
                            support));
                }
            }
        }
        var frames = MinecraftCategoryZoneResolver.itemFrames(level, area, true);
        for (var frame : frames) {
            var p = position(frame.getPos());
            if (!area.contains(p)) continue;
            var facing = frame.getDirection();
            var support = position(MinecraftCategoryZoneResolver.itemFrameSupport(
                    frame.getPos(), facing));
            if (roleSlots) {
                var item = frame.getItem();
                String itemId = item.isEmpty() ? null : BuiltInRegistries.ITEM.getKey(item.getItem()).toString();
                observedFrames.add(new CategoryScanSnapshot.Frame(p, support, itemId));
                if (itemId != null) markers.add(new dev.stowling.v2.category.CategoryMarker(p, itemId,
                        dev.stowling.v2.category.CategoryMarkerSource.ITEM_FRAME, -1));
            }
            if (!occupied.add(p)) continue;
            var id = BuiltInRegistries.ENTITY_TYPE.getKey(frame.getType()).toString();
            blocks.add(new CategoryScanBlock(p, id, "checker", facing.getName(), null,
                    0, false, support));
        }
        blocks.sort(Comparator.comparingInt((CategoryScanBlock block) -> block.position().x())
                .thenComparingInt(block -> block.position().y())
                .thenComparingInt(block -> block.position().z()));
        if (roleSlots) return new CategoryScanSnapshot(area, level.dimension().identifier().toString(),
                blocks, markers, links, observedFrames);
        var displays = MinecraftCategoryZoneResolver.scanDisplays(level, area, frames);
        return new CategoryScanSnapshot(area, level.dimension().identifier().toString(), blocks,
                displays.markers(), displays.anchors());
    }

    private static BlockPosition position(BlockPos p) {
        return new BlockPosition(p.getX(), p.getY(), p.getZ());
    }

    static Direction displaySupportDirection(BlockState state) {
        var direction = MinecraftCategoryZoneResolver.supportDirection(state);
        if (direction != null) return direction;
        if (state.getBlock() instanceof TorchBlock
                || state.getBlock() instanceof RedstoneTorchBlock) {
            return Direction.DOWN;
        }
        return null;
    }

    private static String kind(String id) {
        if (id.equals("minecraft:chest") || id.equals("minecraft:trapped_chest")) return "single";
        if (id.equals("minecraft:barrel")) return "barrel";
        if (id.endsWith("_slab")) return "slab";
        if (id.endsWith("_stairs")) return "stairs";
        if (id.endsWith("glass") || id.endsWith("glass_pane")) return "glass";
        return "quartz";
    }
}
