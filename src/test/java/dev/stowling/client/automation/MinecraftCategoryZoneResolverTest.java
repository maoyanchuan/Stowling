package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.CategoryMarker;
import dev.stowling.v2.category.CategoryMarkerSource;
import dev.stowling.v2.category.CategoryRuleResult;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.category.DirectBlockIdCategoryRule;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MinecraftCategoryZoneResolverTest {
    @Test
    void pressurePlateUsesItsPhysicalCoordinateAndOnlyItsOwnQuartzSupportIsRemoved() {
        var support = new BlockPosition(222, -24, -74);
        var plate = support.offset(0, 1, 0);
        var separate = support.offset(0, 0, 1);
        LevelReader level = (LevelReader) Proxy.newProxyInstance(LevelReader.class.getClassLoader(),
                new Class<?>[]{LevelReader.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getBlockState")) {
                        return ((BlockPos) args[0]).equals(new BlockPos(plate.x(), plate.y(), plate.z()))
                                ? Blocks.OAK_PRESSURE_PLATE.defaultBlockState()
                                : Blocks.QUARTZ_BLOCK.defaultBlockState();
                    }
                    if (method.getName().equals("getBlockEntity")) return null;
                    throw new UnsupportedOperationException(method.getName());
                });
        var markers = new ArrayList<>(List.of(new CategoryMarker(plate, "minecraft:oak_pressure_plate"),
                new CategoryMarker(support, "minecraft:quartz_block"),
                new CategoryMarker(separate, "minecraft:quartz_block")));
        var anchors = new java.util.HashMap<BlockPosition, BlockPosition>();
        MinecraftCategoryZoneResolver.removeDisplaySupports(level, markers, anchors);
        assertEquals(List.of(new CategoryMarker(plate, "minecraft:oak_pressure_plate"),
                new CategoryMarker(separate, "minecraft:quartz_block")), markers);
        assertEquals(Map.of(plate, support), anchors);
        assertEquals(List.of(new CategoryMarker(support, "minecraft:quartz_block")),
                readBlock(Blocks.QUARTZ_BLOCK, support, Set.of(), Map.of(),
                        Set.copyOf(CategoryMarkerSource.SMART_SOURCES)));
    }

    @Test
    void groundDisplaysUseTheBlockBelowWithoutChangingIndependentSolids() {
        var carpet = Blocks.CARPET.red();
        for (var block : List.of(carpet, Blocks.MOSS_CARPET, Blocks.PALE_MOSS_CARPET,
                Blocks.FIREFLY_BUSH, Blocks.LEAF_LITTER, Blocks.PINK_PETALS, Blocks.WILDFLOWERS,
                Blocks.CACTUS_FLOWER)) {
            assertEquals(net.minecraft.core.Direction.DOWN,
                    MinecraftCategoryZoneResolver.supportDirection(block.defaultBlockState()));
        }
        org.junit.jupiter.api.Assertions.assertNull(MinecraftCategoryZoneResolver.supportDirection(
                Blocks.PALE_MOSS_CARPET.defaultBlockState().setValue(
                        net.minecraft.world.level.block.MossyCarpetBlock.BASE, false)));
        org.junit.jupiter.api.Assertions.assertNull(MinecraftCategoryZoneResolver.supportDirection(
                Blocks.GRASS_BLOCK.defaultBlockState()));
    }

    @Test
    void scanArtUsesActualBlockStateForFloorWallAndCeilingDisplays() {
        var down = net.minecraft.core.Direction.DOWN;
        var up = net.minecraft.core.Direction.UP;
        var south = net.minecraft.core.Direction.SOUTH;
        var properties = Blocks.STONE_BUTTON.defaultBlockState();
        var face = net.minecraft.world.level.block.state.properties.BlockStateProperties.ATTACH_FACE;
        var ceiling = net.minecraft.world.level.block.state.properties.AttachFace.CEILING;
        var wall = net.minecraft.world.level.block.state.properties.AttachFace.WALL;
        var facing = net.minecraft.world.level.block.state.properties.BlockStateProperties
                .HORIZONTAL_FACING;
        for (var block : List.of(Blocks.TORCH, Blocks.REDSTONE_TORCH, Blocks.OAK_PRESSURE_PLATE)) {
            assertEquals(down, MinecraftCategoryScan.displaySupportDirection(
                    block.defaultBlockState()));
        }
        assertEquals(up, MinecraftCategoryScan.displaySupportDirection(
                properties.setValue(face, ceiling)));
        assertEquals(south.getOpposite(), MinecraftCategoryScan.displaySupportDirection(
                properties.setValue(face, wall).setValue(facing, south)));
        org.junit.jupiter.api.Assertions.assertNull(MinecraftCategoryScan.displaySupportDirection(
                Blocks.QUARTZ_BLOCK.defaultBlockState()));
    }

    @Test
    void wallDisplaysUseTheirFacingAndOrdinaryStairsHaveNoAttachment() {
        var east = net.minecraft.core.Direction.EAST;
        var facing = net.minecraft.world.level.block.state.properties.BlockStateProperties
                .HORIZONTAL_FACING;
        for (var block : List.of(Blocks.WALL_TORCH, Blocks.LADDER, Blocks.BRAIN_CORAL_WALL_FAN,
                Blocks.ZOMBIE_WALL_HEAD)) {
            assertEquals(east.getOpposite(), MinecraftCategoryZoneResolver.supportDirection(
                    block.defaultBlockState().setValue(facing, east)));
        }
        org.junit.jupiter.api.Assertions.assertNull(MinecraftCategoryZoneResolver.supportDirection(
                Blocks.QUARTZ_STAIRS.defaultBlockState().setValue(facing, east)));
    }

    @Test
    void frameSupportFollowsTheAttachmentDirectionRatherThanAlwaysRemovingTheLowerCell() {
        var upper = new BlockPos(2, 65, 3);
        assertEquals(upper.below(), MinecraftCategoryZoneResolver.itemFrameSupport(
                upper, net.minecraft.core.Direction.UP));
        assertEquals(upper.west(), MinecraftCategoryZoneResolver.itemFrameSupport(
                upper, net.minecraft.core.Direction.EAST));
        assertEquals(upper.north(), MinecraftCategoryZoneResolver.itemFrameSupport(
                upper, net.minecraft.core.Direction.SOUTH));
    }

    @Test
    void pottedSupportRemovalIsLocalAndLeavesTheSameMaterialAsAStandaloneMarker() {
        var pot = new BlockPosition(0, 65, 3);
        var support = pot.offset(0, -1, 0);
        var separate = support.offset(1, 0, 0);
        LevelReader level = (LevelReader) Proxy.newProxyInstance(LevelReader.class.getClassLoader(),
                new Class<?>[]{LevelReader.class}, (proxy, method, args) -> {
                    if (method.getName().equals("getBlockState")) {
                        return ((BlockPos) args[0]).equals(new BlockPos(0, 65, 3))
                                ? Blocks.POTTED_FERN.defaultBlockState()
                                : Blocks.STONE.defaultBlockState();
                    }
                    if (method.getName().equals("getBlockEntity")) return null;
                    throw new UnsupportedOperationException(method.getName());
                });
        var markers = new ArrayList<>(List.of(new CategoryMarker(pot, "minecraft:fern",
                CategoryMarkerSource.FLOWER_POT, -1), new CategoryMarker(support, STONE),
                new CategoryMarker(separate, STONE)));
        MinecraftCategoryZoneResolver.removePottedSupports(level, markers);
        assertEquals(List.of(new CategoryMarker(pot, "minecraft:fern",
                CategoryMarkerSource.FLOWER_POT, -1), new CategoryMarker(separate, STONE)), markers);
    }

    private static final String CHEST = "minecraft:chest";
    private static final String TRAPPED_CHEST = "minecraft:trapped_chest";
    private static final String BARREL = "minecraft:barrel";
    private static final String STONE = "minecraft:stone";
    private static final BlockPosition MARKER = new BlockPosition(0, 65, 0);

    @BeforeAll
    static void initializeRegistries() {
        MinecraftTestBootstrap.initialize();
    }

    @Test
    void scannedEmptyShelfProvidesItsOwnItemAndFilledShelfProvidesItsContents() {
        var state = Blocks.OAK_SHELF.defaultBlockState();
        var position = new BlockPos(0, 65, 0);
        var shelf = new net.minecraft.world.level.block.entity.ShelfBlockEntity(position, state);
        var sources = Set.copyOf(CategoryMarkerSource.SMART_SOURCES);
        LevelReader level = (LevelReader) Proxy.newProxyInstance(LevelReader.class.getClassLoader(),
                new Class<?>[]{LevelReader.class}, (proxy, method, args) -> switch (method.getName()) {
                    case "getBlockState" -> state;
                    case "getBlockEntity" -> shelf;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        List<CategoryMarker> markers = new ArrayList<>();
        MinecraftCategoryZoneResolver.appendBlockMarkers(level, position, Set.of(), Map.of(),
                sources, markers, false);
        assertTrue(markers.isEmpty());
        MinecraftCategoryZoneResolver.appendBlockMarkers(level, position, Set.of(), Map.of(),
                sources, markers, true);
        assertEquals(List.of(new CategoryMarker(MARKER, "minecraft:oak_shelf")), markers);
        markers.clear();
        shelf.getItems().set(0, new net.minecraft.world.item.ItemStack(Blocks.STONE));
        MinecraftCategoryZoneResolver.appendBlockMarkers(level, position, Set.of(), Map.of(),
                sources, markers, true);
        assertEquals(List.of(new CategoryMarker(MARKER, STONE, CategoryMarkerSource.SHELF, 0)),
                markers);
    }

    @Test
    void smartRecognitionRoutesPlacedContainersToTheirStorageColumns() {
        Set<CategoryMarkerSource> sources = MinecraftCategoryZoneResolver.markerSourcesFor(
                DirectBlockIdCategoryRule.ID, null);
        BlockPosition trappedChest = MARKER.offset(1, 0, 0);
        BlockPosition barrel = MARKER.offset(2, 0, 0);
        List<CategoryMarker> markers = new ArrayList<>();
        markers.addAll(readBlock(Blocks.CHEST, MARKER, Set.of(), Map.of(), sources));
        markers.addAll(readBlock(Blocks.TRAPPED_CHEST, trappedChest, Set.of(), Map.of(), sources));
        markers.addAll(readBlock(Blocks.BARREL, barrel, Set.of(), Map.of(), sources));

        ContainerTarget chestStorage = new ContainerTarget(MARKER.offset(0, -1, 0), CHEST);
        ContainerTarget trappedStorage = new ContainerTarget(trappedChest.offset(0, -1, 0), CHEST);
        ContainerTarget barrelStorage = new ContainerTarget(barrel.offset(0, -1, 0), CHEST);
        CategoryRuleResult result = new DirectBlockIdCategoryRule().resolve(
                markers, List.of(chestStorage, trappedStorage, barrelStorage));

        assertTrue(result.succeeded());
        assertEquals(Map.of(CHEST, List.of(chestStorage), TRAPPED_CHEST, List.of(trappedStorage),
                BARREL, List.of(barrelStorage)), result.categories());
    }

    @Test
    void smartRecognitionUsesThePlacedBlockEvenWithCachedContentsAtTheSamePosition() {
        Set<CategoryMarkerSource> sources = MinecraftCategoryZoneResolver.markerSourcesFor(
                DirectBlockIdCategoryRule.ID, null);
        Map<BlockPosition, Set<String>> cache = Map.of(MARKER, Set.of(STONE));

        assertEquals(List.of(new CategoryMarker(MARKER, CHEST)),
                readBlock(Blocks.CHEST, MARKER, Set.of(), cache, sources));
        assertTrue(readBlock(Blocks.CHEST, MARKER, Set.of(CHEST), cache, sources).isEmpty());
    }

    @Test
    void contentsRecognitionReadsTheCachedItemsAndSkipsUnreadContainers() {
        Set<CategoryMarkerSource> sources = MinecraftCategoryZoneResolver.markerSourcesFor(
                ContainerContentsCategoryRule.ID, null);

        assertEquals(List.of(new CategoryMarker(
                MARKER, STONE, CategoryMarkerSource.CONTAINER_CONTENTS, 0)),
                readBlock(Blocks.BARREL, MARKER, Set.of(), Map.of(MARKER, Set.of(STONE)), sources));
        assertTrue(readBlock(Blocks.BARREL, MARKER, Set.of(), Map.of(), sources).isEmpty());
    }

    @Test
    void explicitSourcesKeepContainerContentsAheadOfPlacedItems() {
        Set<CategoryMarkerSource> sources = MinecraftCategoryZoneResolver.markerSourcesFor(
                DirectBlockIdCategoryRule.ID,
                Set.of(CategoryMarkerSource.PLACED_ITEM, CategoryMarkerSource.CONTAINER_CONTENTS));

        assertEquals(List.of(new CategoryMarker(
                MARKER, STONE, CategoryMarkerSource.CONTAINER_CONTENTS, 0)),
                readBlock(Blocks.CHEST, MARKER, Set.of(), Map.of(MARKER, Set.of(STONE)), sources));
        assertTrue(readBlock(Blocks.CHEST, MARKER, Set.of(), Map.of(), sources).isEmpty());
    }

    private static List<CategoryMarker> readBlock(
            Block block,
            BlockPosition position,
            Set<String> ignoredBlockIds,
            Map<BlockPosition, Set<String>> contents,
            Set<CategoryMarkerSource> sources
    ) {
        LevelReader level = (LevelReader) Proxy.newProxyInstance(
                LevelReader.class.getClassLoader(),
                new Class<?>[]{LevelReader.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getBlockState" -> block.defaultBlockState();
                    case "getBlockEntity" -> null;
                    default -> throw new UnsupportedOperationException(method.getName());
                });
        List<CategoryMarker> markers = new ArrayList<>();
        BlockPos blockPos = new BlockPos(position.x(), position.y(), position.z());
        MinecraftCategoryZoneResolver.appendBlockMarkers(
                level, blockPos, ignoredBlockIds, contents, sources, markers);
        return markers;
    }
}
