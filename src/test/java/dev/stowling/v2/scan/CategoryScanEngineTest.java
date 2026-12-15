package dev.stowling.v2.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.config.CategoryScanJson;
import dev.stowling.v2.category.CategoryMarker;
import dev.stowling.v2.category.CategoryMarkerSource;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryPositionDraft;
import dev.stowling.v2.model.CategoryStandingPlan;
import dev.stowling.v2.model.CategoryStandingPoint;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.model.CategoryZoneTiler;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

public class CategoryScanEngineTest {
    @Test
    void refreshingAReservedFrameCellRecoversSkippedGroupsAndUpdatesRuntimeItems() {
        var layout = twoGroupScan();
        var first = layout.templates().getFirst();
        var main = new BlockPosition(0, 65, 0);
        var slot = main.offset(0, 1, 0);
        var frame = new CategoryScanBlock(slot, "minecraft:item_frame", "checker", "up", null, 0, false, main);
        var storage = layout.blocks().stream().map(b -> physical(b.position(), "minecraft:chest")).toList();
        var templateBlocks = new ArrayList<>(storage);
        templateBlocks.add(frame);
        var scan = new CategoryScanDefinition(layout.area(), layout.dimension(), "X", 1, 0, 4,
                layout.templates(), templateBlocks, List.of(), new CategoryScanDefinition.CanvasSize(4, 4),
                Map.of(first.id(), List.of(main)), Map.of(first.id(), slot), List.of(), List.of());
        var world = twoGroupWorld(layout);
        var blocks = new ArrayList<CategoryScanBlock>();
        for (int i = 0; i < 4; i++) {
            for (var box : storage) blocks.add(box.shift("X", i));
        }
        blocks.add(frame);
        var markers = new ArrayList<>(world.markers());
        markers.removeIf(m -> m.position().equals(main));
        var before = new CategoryScanSnapshot(scan.area(), scan.dimension(), blocks, markers, Map.of(),
                List.of(new CategoryScanSnapshot.Frame(slot, main, "minecraft:stick")));
        var previous = CategoryScanEngine.evaluate(before, scan, OPTIONS).scan();
        assertEquals(List.of(first.id()), previous.slices().get(1).skippedTemplateIds());
        assertFalse(previous.slices().get(2).reason().isEmpty());

        blocks.remove(frame);
        markers.removeIf(m -> m.position().equals(new BlockPosition(0, 65, 3)));
        for (int i = 0; i < 3; i++) {
            var p = slot.offset(i, 0, 0);
            blocks.add(physical(p, "minecraft:emerald_block"));
            markers.add(new CategoryMarker(p, "minecraft:emerald_block"));
        }
        markers.add(new CategoryMarker(new BlockPosition(2, 65, 3), "minecraft:iron_ingot"));
        var after = new CategoryScanSnapshot(scan.area(), scan.dimension(), blocks, markers);
        var refreshed = CategoryScanEngine.refresh(after, previous, OPTIONS, (stage, data) -> {});
        assertEquals(new CategoryScanResult.RefreshSummary(4, 4, 3, 2, 1), refreshed.refreshSummary());
        assertEquals(storage, CategoryScanEngine.storageBlocks(refreshed.scan()));
        assertEquals("minecraft:emerald_block", refreshed.scan().blocks().getLast().blockId());
        assertEquals(previous.templates(), refreshed.scan().templates());
        assertEquals(previous.unassignedStations(), refreshed.scan().unassignedStations());
        assertEquals(previous.facilities(), refreshed.scan().facilities());
        assertEquals(previous.markerRefreshMode(), refreshed.scan().markerRefreshMode());
        assertEquals(previous.markerAnchors(), refreshed.scan().markerAnchors());
        assertEquals(previous.attachmentSlots(), refreshed.scan().attachmentSlots());
        assertEquals(previous.canvasSize(), refreshed.scan().canvasSize());
        assertEquals(CategoryScanEngine.savedBindings(refreshed.scan()), refreshed.bindings());
        var resolved = categories(after, refreshed);
        assertTrue(resolved.succeeded(), resolved.message());
        assertEquals(6, resolved.categories().get("minecraft:emerald_block").size());
        var emptyMother = new CategoryScanDefinition(scan.area(), scan.dimension(), scan.axis(), scan.step(),
                scan.templateIndex(), scan.sliceCount(), scan.templates(), storage, previous.slices(),
                scan.canvasSize(), scan.markerAnchors(), scan.attachmentSlots(), List.of(), List.of());
        var filled = CategoryScanEngine.refresh(after, emptyMother, OPTIONS, (stage, data) -> {});
        assertEquals(refreshed, filled);
    }

    @Test
    void rescanTranslatesUniqueStationsAndReleasesOnlyUnownedPointsInsideSelection() {
        var layout = twoGroupScan();
        var preview = CategoryScanEngine.evaluate(twoGroupWorld(layout), layout, OPTIONS);
        var shared = new BlockPosition(1, 65, 2);
        var loose = shared.offset(0, 0, 1);
        var first = layout.templates().getFirst();
        var second = layout.templates().getLast();
        var box = first.storageArea().shift(1, 0, 0);
        var reversed = new AreaBounds(box.maxX(), box.maxY(), box.maxZ(), box.minX(), box.minY(), box.minZ());
        var marker = first.markerArea().shift(1, 0, 0);
        var point = new CategoryStandingPoint(CategoryPositionDraft.of(shared), marker, reversed, true, true, "shared");
        var plan = new CategoryStandingPlan(true, List.of(point));
        var oldGroup = new CategoryBindingDefinition(UUID.randomUUID(), marker, reversed, first.ruleId(),
                List.of(), List.of(), null, null, false, "", false, null, plan);
        var otherMarker = second.markerArea().shift(1, 0, 0);
        var moved = new CategoryBindingDefinition(UUID.randomUUID(), otherMarker, CategoryScanEngine.point(loose),
                first.ruleId(), List.of(), List.of(), null, null, false, "", false, null,
                new CategoryStandingPlan(false, List.of(point, new CategoryStandingPoint(CategoryPositionDraft.of(loose),
                        null, null, false, false, "loose"))));
        var looseStation = new CategoryScanDefinition.UnassignedStation("loose", loose);
        var outside = new CategoryScanDefinition.UnassignedStation("outside", new BlockPosition(0, 65, 1));
        var old = new CategoryScanDefinition(layout.area(), layout.dimension(), "X", 1, 1, 4,
                List.of(oldGroup, moved), List.of(), List.of(), null, Map.of(), Map.of(),
                List.of(looseStation, outside), List.of(), "before-task");
        var result = CategoryRescan.fromPrevious(preview, old);
        assertEquals(new CategoryScanResult.StationPreservation(1, 1, 1, null), result.stationPreservation());
        assertEquals(plan.shift(-1, 0), result.scan().templates().getFirst().standingPlan());
        assertEquals(List.of(new CategoryScanDefinition.UnassignedStation("loose", loose.offset(-1, 0, 0))),
                result.scan().unassignedStations());
        assertEquals(CategoryScanEngine.savedBindings(result.scan()), result.bindings());
        assertEquals("before-task", result.scan().markerRefreshMode());

        var shareSecond = new CategoryBindingDefinition(UUID.randomUUID(), otherMarker,
                second.storageArea().shift(1, 0, 0), second.ruleId(), List.of(), List.of(), null, null,
                false, "", false, null, new CategoryStandingPlan(false, List.of(new CategoryStandingPoint(
                        point.position(), null, null, true, false, "shared"))));
        var sharedResult = CategoryRescan.fromPrevious(preview, old.withTemplates(List.of(oldGroup, shareSecond)));
        assertEquals(new CategoryScanResult.StationPreservation(2, 1, 1, null), sharedResult.stationPreservation());
        assertFalse(sharedResult.scan().templates().getLast().standingPlan().enabled());

        var duplicate = new CategoryBindingDefinition(UUID.randomUUID(), marker, reversed, first.ruleId(),
                List.of(), List.of(), null, null, false, "", false, null, plan);
        var collision = CategoryRescan.fromPrevious(preview, old.withTemplates(List.of(oldGroup, duplicate)));
        assertEquals(new CategoryScanResult.StationPreservation(0, 0, 2, null), collision.stationPreservation());
        var wider = new AreaBounds(1, 65, 0, 1, 66, 2);
        var beyond = new CategoryStandingPoint(point.position(), wider, reversed, false, true, "shared");
        var enlarged = new CategoryBindingDefinition(UUID.randomUUID(), wider, reversed, first.ruleId(),
                List.of(), List.of(), null, null, false, "", false, null, new CategoryStandingPlan(true, List.of(beyond)));
        assertEquals(0, CategoryRescan.fromPrevious(preview, old.withTemplates(List.of(enlarged)))
                .stationPreservation().matchedGroups());
    }

    @Test
    void rescanMatchesIndependentRulesByStorageEvenWithoutStationsAndRejectsAmbiguity() {
        var layout = twoGroupScan();
        var first = layout.templates().getFirst();
        var second = layout.templates().getLast();
        var box = new CategoryZoneOptions("selection", "marker", "box", "inside-box", "", false, "", 27);
        var special = new CategoryBindingDefinition(UUID.randomUUID(), second.markerArea(), second.storageArea(),
                second.ruleId(), List.of(), List.of(), null, null, false, "只存盒", true, box);
        var old = layout.withTemplates(List.of(special, first));
        var restored = CategoryRescan.restore(layout, old);
        var result = CategoryScanEngine.evaluate(twoGroupWorld(layout), restored.scan(), OPTIONS);
        assertFalse(result.scan().templates().getFirst().optionsEnabled());
        assertEquals(box, result.scan().templates().getLast().categoryOptions());
        assertEquals("只存盒", result.scan().templates().getLast().name());
        var defaults = CategoryRescan.defaultsForSave(old, result.scan());
        assertEquals(null, defaults.getFirst().categoryOptions());
        assertEquals(box, defaults.getLast().categoryOptions());
        assertTrue(result.bindings().stream().anyMatch(binding -> binding.optionsEnabled()));
        for (var binding : result.bindings()) {
            assertEquals(binding.storageArea().minZ() == 3 ? "BOX_ONLY" : "NORMAL",
                    binding.storagePolicy().mode().name());
        }
        var duplicate = layout.withTemplates(List.of(special, second));
        var missing = layout.withTemplates(List.of(first));
        for (var conflict : List.of(duplicate, missing)) {
            var error = assertThrows(IllegalArgumentException.class, () -> CategoryRescan.restore(conflict, old));
            assertTrue(error.getMessage().contains("只存盒"));
            assertTrue(error.getMessage().contains("无法唯一对应"));
        }
        assertThrows(IllegalArgumentException.class, () -> CategoryRescan.restore(layout, duplicate));
    }

    @Test
    void rescanReportsChangedDimensionAxisOrStepWithoutTransferringStations() {
        var base = twoGroupScan();
        var preview = CategoryScanEngine.evaluate(twoGroupWorld(base), base, OPTIONS);
        var cell = CategoryScanEngine.point(new BlockPosition(0, 64, 0));
        var group = new CategoryBindingDefinition(UUID.randomUUID(), cell, cell, "DIRECT_BLOCK_ID");
        for (int change = 0; change < 3; change++) {
            int step = change == 2 ? 2 : 1;
            var previous = new CategoryScanDefinition(base.area(), change == 0 ? "other" : base.dimension(),
                    change == 1 ? "Z" : "X", step, 0, 4 / step, List.of(group), List.of(), List.of(), null,
                    Map.of(), Map.of(), List.of(), List.of());
            var result = CategoryRescan.fromPrevious(preview, previous);
            assertEquals(new CategoryScanResult.StationPreservation(0, 0, 0, "切片维度、轴向或步长已变化，未能自动保留旧站位"),
                    result.stationPreservation());
            assertEquals(preview.bindings(), result.bindings());
        }
    }

    @Test
    void unassignedStationSurvivesConfirmationAndSaveWithoutAGroupBinding() {
        var world = world(-1, -1);
        var initial = CategoryScanEngine.preview(world, OPTIONS);
        var gson = new Gson();
        var json = gson.toJsonTree(initial.scan()).getAsJsonObject();
        var station = new CategoryScanDefinition.UnassignedStation("station-1",
                new BlockPosition(0, 65, 3));
        json.addProperty("markerRefreshMode", "before-task");
        json.add("unassignedStations", gson.toJsonTree(List.of(station)));
        CategoryScanJson.validate(json);
        var draft = gson.fromJson(json, CategoryScanDefinition.class);
        var confirmed = CategoryScanEngine.evaluate(world, draft.withTemplates(draft.templates()),
                OPTIONS);
        assertEquals("before-task", confirmed.scan().markerRefreshMode());
        var saved = gson.toJsonTree(confirmed.scan());
        CategoryScanJson.validate(saved);
        assertEquals(List.of(station),
                gson.fromJson(saved, CategoryScanDefinition.class).unassignedStations());
        assertEquals(initial.bindings(), confirmed.bindings());
    }

    @Test
    void reservedPairsFollowMirroredChestsAndSurviveEmptySlicesOnBothAxes() {
        int[][] chests = {{0, 2}, {0, 4}, {1, 6}, {2, 0}, {4, 7}, {5, 0}, {7, 7}};
        for (boolean rotate : List.of(false, true)) {
            var boxes = new ArrayList<CategoryScanBlock>();
            for (int z = 0; z < 2; z++) {
                for (var row : chests) {
                    for (int x : List.of(row[0], 17 - row[0])) {
                        var pos = new BlockPosition(x + 20, row[1] - 5, z + 3);
                        var end = pos.offset(1, 0, 0);
                        boxes.add(new CategoryScanBlock(rotate ? swap(pos) : pos, "minecraft:chest",
                                "chest", rotate ? "east" : "north", rotate ? swap(end) : end,
                                0, false));
                    }
                }
            }
            var bounds = rotate ? new AreaBounds(3, -5, 20, 4, 2, 38)
                    : new AreaBounds(20, -5, 3, 38, 2, 4);
            var result = CategoryScanEngine.preview(new CategoryScanSnapshot(bounds,
                    "minecraft:overworld", boxes, List.of()), OPTIONS);
            var scan = result.scan();
            assertEquals(14, scan.attachmentSlots().size());
            assertEquals(14, scan.blocks().size());
            assertTrue(result.bindings().isEmpty());
            var right = new BlockPosition(37, -1, 3);
            var support = new BlockPosition(37, -2, 3);
            var item = new BlockPosition(36, -2, 3);
            var template = scan.templates().stream()
                    .filter(g -> g.storageArea().contains(rotate ? swap(right) : right))
                    .findFirst().orElseThrow();
            assertEquals(rotate ? swap(item) : item, scan.attachmentSlots().get(template.id()));
            assertEquals(List.of(rotate ? swap(support) : support),
                    scan.markerAnchors().get(template.id()));

            // The same chest skeleton can carry a display outside the classic reserved pair.
            var custom = new BlockPosition(38, 0, 3);
            var cell = rotate ? swap(custom) : custom;
            var observed = new CategoryScanSnapshot(bounds, "minecraft:overworld", boxes,
                    List.of(new CategoryMarker(cell, "minecraft:diamond_block")));
            var changed = CategoryScanEngine.preview(observed, OPTIONS);
            assertEquals(1, changed.bindings().size());
            assertEquals(template.storageArea(), changed.bindings().getFirst().storageArea());
            assertTrue(changed.bindings().getFirst().markerArea().contains(cell));
        }
    }

    public static CategoryScanSnapshot displayedChestWorld() {
        var blocks = new ArrayList<CategoryScanBlock>();
        var markers = new ArrayList<CategoryMarker>();
        for (int z = -20; z < -10; z++) {
            var stored = new BlockPosition(216, -23, z);
            var partner = new BlockPosition(217, -23, z);
            blocks.add(new CategoryScanBlock(stored, "minecraft:chest", "chest", "north",
                    partner, 0, false));
            markers.add(new CategoryMarker(stored, "minecraft:chest"));
            markers.add(new CategoryMarker(partner, "minecraft:chest"));
            String id = z == -20 ? "minecraft:chest" : z == -19 ? "minecraft:barrel"
                    : "minecraft:stone";
            var p = new BlockPosition(216, -24, z);
            blocks.add(new CategoryScanBlock(p, id, z == -20 ? "single"
                    : z == -19 ? "barrel" : "quartz", "east", null, 0, false));
            markers.add(new CategoryMarker(p, id));
        }
        return new CategoryScanSnapshot(new AreaBounds(215, -25, -20, 219, -22, -11),
                "minecraft:overworld", blocks, markers);
    }

    public static CategoryScanSnapshot pressurePlateWorld() {
        var blocks = new ArrayList<CategoryScanBlock>();
        var markers = new ArrayList<CategoryMarker>();
        var frames = new ArrayList<CategoryScanSnapshot.Frame>();
        var anchors = new java.util.HashMap<BlockPosition, BlockPosition>();
        for (int z = -74; z < -64; z++) {
            var stored = new BlockPosition(223, -24, z);
            blocks.add(new CategoryScanBlock(stored, "minecraft:chest", "chest", "north",
                    stored.offset(1, 0, 0), 0, false));
            var base = new BlockPosition(222, -24, z);
            var position = base;
            var source = CategoryMarkerSource.PLACED_ITEM;
            String id = "minecraft:stripped_warped_hyphae";
            if (z == -74 || z == -72 || z == -71) {
                blocks.add(new CategoryScanBlock(base, "minecraft:quartz_block", "quartz",
                        "north", null, 0, false));
                position = base.offset(0, 1, 0);
                id = z == -74 ? "minecraft:oak_pressure_plate" : z == -72
                        ? "minecraft:fern" : "minecraft:diamond";
                source = z == -72 ? CategoryMarkerSource.FLOWER_POT : z == -71
                        ? CategoryMarkerSource.ITEM_FRAME : CategoryMarkerSource.PLACED_ITEM;
                markers.add(new CategoryMarker(base, "minecraft:quartz_block"));
                if (source == CategoryMarkerSource.ITEM_FRAME) frames.add(new CategoryScanSnapshot.Frame(position, base, id));
                else anchors.put(position, base);
            }
            blocks.add(new CategoryScanBlock(position,
                    source == CategoryMarkerSource.FLOWER_POT ? "minecraft:potted_fern"
                            : source == CategoryMarkerSource.ITEM_FRAME ? "minecraft:item_frame" : id,
                    "quartz", "north", null, 0, false));
            markers.add(new CategoryMarker(position, id, source, -1));
        }
        return new CategoryScanSnapshot(new AreaBounds(220, -25, -74, 225, -22, -65),
                "minecraft:overworld", blocks, markers, anchors, frames);
    }

    @Test
    void emptyChestAndBarrelDisplaysAreItemsRatherThanExtraStorageOrInventoryReads() {
        var world = displayedChestWorld();
        var result = CategoryScanEngine.preview(world, OPTIONS);
        assertEquals("Z", result.scan().axis());
        assertEquals(1, result.scan().templates().size());
        assertEquals(10, result.bindings().size());
        assertEquals(1, CategoryScanEngine.storageBlocks(result.scan()).size());
        var resolved = categories(world, result);
        assertTrue(resolved.succeeded(), resolved.message());
        assertEquals(new BlockPosition(216, -23, -20),
                resolved.categories().get("minecraft:chest").getFirst().position());
        assertEquals(1, resolved.categories().get("minecraft:chest").size());
        assertEquals(new BlockPosition(216, -23, -19),
                resolved.categories().get("minecraft:barrel").getFirst().position());
        assertEquals(result.bindings(), CategoryScanEngine.savedBindings(result.scan()));
    }

    @Test
    void frameInNeighboringSliceLeavesItsVisibleSupportIdentified() {
        var base = new BlockPosition(0, 64, 0);
        var frame = base.offset(1, 0, 0);
        var stone = new CategoryScanBlock(base, "minecraft:stone", "quartz",
                "north", null, 0, false);
        var display = new CategoryScanBlock(frame, "minecraft:item_frame", "checker",
                "north", null, 0, false);
        var world = new CategoryScanSnapshot(new AreaBounds(0, 64, 0, 1, 64, 0),
                "minecraft:overworld", List.of(stone, display), List.of(),
                java.util.Map.of(frame, base));
        var supportSlice = new AreaBounds(0, 64, 0, 0, 64, 0);
        var frameSlice = new AreaBounds(1, 64, 0, 1, 64, 0);
        assertEquals(base, CategoryScanEngine.motherBlocks(world, supportSlice)
                .getFirst().displaySupport());
        assertEquals(base, CategoryScanEngine.motherBlocks(world, frameSlice)
                .getFirst().displaySupport());
    }

    @Test
    void potsOnStorageUseTheirPhysicalSlotDuringPreviewAndConfirmation() {
        var blocks = new ArrayList<CategoryScanBlock>();
        var markers = new ArrayList<CategoryMarker>();
        var links = new java.util.HashMap<BlockPosition, BlockPosition>();
        for (int x = 0; x < 4; x++) {
            var chest = new BlockPosition(x, 64, 1);
            var slot = chest.offset(0, 1, 0);
            blocks.add(new CategoryScanBlock(chest, "minecraft:chest", "chest", "east",
                    chest.offset(0, 0, 1), 0, false));
            markers.add(new CategoryMarker(slot, "minecraft:fern",
                    CategoryMarkerSource.FLOWER_POT, -1));
            links.put(slot, chest);
        }
        var area = new AreaBounds(0, 64, 1, 3, 65, 2);
        var world = new CategoryScanSnapshot(area, "minecraft:overworld", blocks, markers, links);
        var preview = CategoryScanEngine.preview(world, OPTIONS);
        var scan = preview.scan();
        var group = scan.templates().getFirst();
        assertEquals(List.of(markers.getFirst().position()), scan.markerAnchors().get(group.id()));
        assertEquals(4, preview.bindings().size());
        var confirmed = CategoryScanEngine.evaluate(world, scan, OPTIONS);
        assertEquals(preview.bindings(), confirmed.bindings());
    }

    @Test
    void differentDisplayFormsShareOneSlotWithoutCopyingTheMotherItemOrSupport() {
        var world = pressurePlateWorld();
        var result = CategoryScanEngine.preview(world, OPTIONS);
        assertEquals(10, result.bindings().size());
        var plate = result.scan().blocks().stream()
                .filter(block -> block.blockId().equals("minecraft:oak_pressure_plate"))
                .findFirst().orElseThrow();
        assertEquals(plate.position().offset(0, -1, 0), plate.displaySupport());
        var template = result.scan().templates().getFirst();
        assertEquals(List.of(new BlockPosition(222, -24, -74)),
                result.scan().markerAnchors().get(template.id()));
        var resolved = categories(world, result);
        assertTrue(resolved.succeeded(), resolved.message());
        assertEquals(new BlockPosition(223, -24, -74),
                resolved.categories().get("minecraft:oak_pressure_plate").getFirst().position());
        assertEquals(7, resolved.categories().get("minecraft:stripped_warped_hyphae").size());
        assertFalse(resolved.categories().containsKey("minecraft:quartz_block"));
        assertTrue(resolved.categories().containsKey("minecraft:fern"));
        assertTrue(resolved.categories().containsKey("minecraft:diamond"));
    }

    @Test
    void unrelatedExtraContainerAndMissingStorageRemainWholeSliceFailures() {
        var world = displayedChestWorld();
        var initial = CategoryScanEngine.preview(world, OPTIONS);
        var blocks = new ArrayList<>(world.blocks());
        blocks.add(new CategoryScanBlock(new BlockPosition(219, -22, -18), "minecraft:chest",
                "single", "east", null, 0, false));
        blocks.removeIf(block -> block.position().equals(new BlockPosition(216, -23, -17)));
        var result = CategoryScanEngine.evaluate(new CategoryScanSnapshot(world.area(),
                world.dimension(), blocks, world.markers()), initial.scan(), OPTIONS);
        assertEquals(8, result.bindings().size());
        assertTrue(result.scan().slices().get(2).reason().contains("母版之外"));
        assertTrue(result.scan().slices().get(3).reason().contains("双箱"));
        assertEquals(result.bindings(), CategoryScanEngine.savedBindings(result.scan()));
    }

    @Test
    void puttingADisplayContainerInTheMotherDoesNotTurnItIntoStorage() {
        var world = displayedChestWorld();
        var initial = CategoryScanEngine.preview(world, OPTIONS);
        var template = initial.scan().templates().getFirst();
        var display = new CategoryScanBlock(new BlockPosition(216, -24,
                initial.scan().mother().minZ()), "minecraft:chest", "single", "east", null, 0, false);
        var blocks = new ArrayList<>(initial.scan().blocks());
        blocks.removeIf(block -> block.bounds().contains(display.position()));
        blocks.add(display);
        var mother = new CategoryScanDefinition(initial.scan().area(), initial.scan().dimension(),
                initial.scan().axis(), initial.scan().step(), initial.scan().templateIndex(),
                initial.scan().sliceCount(), List.of(template), blocks, initial.scan().slices(),
                null, initial.scan().markerAnchors());
        assertEquals(initial.bindings(), CategoryScanEngine.savedBindings(mother));
        assertEquals(1, CategoryScanEngine.storageBlocks(mother).size());
        var contents = new CategoryZoneOptions("single", "container-item", "bulk", "inside-box",
                "", false, "", 27);
        assertThrows(IllegalArgumentException.class, () ->
                CategoryScanEngine.evaluate(world, mother, contents));
    }

    @Test
    void realPressurePlateCoordinateExclusionsAndRedrawingStillRecomputeResults() {
        var world = pressurePlateWorld();
        var initial = CategoryScanEngine.preview(world, OPTIONS);
        var options = new CategoryZoneOptions("single", "marker", "bulk", "inside-box", "",
                false, "", 27, true, List.of(new dev.stowling.v2.model.CategoryPositionDraft(
                        222, -23, -74)), false, false, List.of());
        var result = CategoryScanEngine.evaluate(world, initial.scan(), options);
        assertEquals(9, result.bindings().size());
        assertFalse(result.scan().slices().getFirst().reason().isEmpty());
        var prior = initial.scan().templates().getFirst();
        var edited = initial.scan().withTemplates(List.of(binding(prior,
                new AreaBounds(220, -24, -74, 220, -23, -74), prior.storageArea())));
        assertTrue(edited.markerAnchors().isEmpty());
        assertTrue(CategoryScanEngine.evaluate(world, edited, OPTIONS).bindings().isEmpty());
    }

    private static dev.stowling.automation.CategoryZoneResult categories(CategoryScanSnapshot world,
            CategoryScanResult result) {
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Scan", result.bindings(),
                null, OPTIONS, world.area(), result.scan());
        return dev.stowling.client.automation.MinecraftCategoryZoneResolverTest.resolveObserved(zone, world, null);
    }

    @Test
    void reportedSameHeightMarkerDoesNotRequireAnExtraUpperRow() {
        var area = new AreaBounds(218, -18, -15, 221, -18, -6);
        var blocks = new ArrayList<CategoryScanBlock>();
        var markers = new ArrayList<CategoryMarker>();
        for (int z = -15; z <= -6; z++) {
            blocks.add(new CategoryScanBlock(new BlockPosition(219, -18, z),
                    "minecraft:chest", "chest", "north", new BlockPosition(220, -18, z),
                    0, false));
            var display = new BlockPosition(218, -18, z);
            blocks.add(new CategoryScanBlock(display, "minecraft:deepslate_gold_ore", "quartz",
                    "north", null, 0, false));
            markers.add(new CategoryMarker(display, "minecraft:deepslate_gold_ore"));
        }
        var result = CategoryScanEngine.preview(new CategoryScanSnapshot(area,
                "minecraft:overworld", blocks, markers), OPTIONS);
        assertEquals("Z", result.scan().axis());
        assertEquals(10, result.bindings().size());
        assertTrue(result.scan().templates().getFirst().markerArea()
                .contains(new BlockPosition(218, -18, -15)));
        assertEquals(-18, result.scan().templates().getFirst().markerArea().maxY());
    }

    @Test
    void displaysBelowEitherChestHalfWorkInBothHorizontalMappings() {
        for (boolean rotate : List.of(false, true)) {
            for (int half : List.of(1, 2)) {
                var blocks = new ArrayList<CategoryScanBlock>();
                var markers = new ArrayList<CategoryMarker>();
                for (int z = 0; z < 10; z++) {
                    var start = new BlockPosition(1, 65, z);
                    var end = new BlockPosition(2, 65, z);
                    var display = new BlockPosition(half, 64, z);
                    if (rotate) {
                        start = swap(start);
                        end = swap(end);
                        display = swap(display);
                    }
                    blocks.add(new CategoryScanBlock(start, "minecraft:chest", "chest",
                            rotate ? "east" : "north", end, 0, false));
                    blocks.add(new CategoryScanBlock(display, "minecraft:deepslate_gold_ore",
                            "quartz", "north", null, 0, false));
                    markers.add(new CategoryMarker(display, "minecraft:deepslate_gold_ore"));
                }
                var area = rotate ? new AreaBounds(0, 64, 0, 9, 66, 3)
                        : new AreaBounds(0, 64, 0, 3, 66, 9);
                var result = CategoryScanEngine.preview(new CategoryScanSnapshot(area,
                        "minecraft:overworld", blocks, markers), OPTIONS);
                assertEquals(10, result.bindings().size());
                assertEquals(64, result.scan().templates().getFirst().markerArea().maxY());
                assertEquals(result.bindings(), CategoryScanEngine.savedBindings(result.scan()));
            }
        }
    }

    @Test
    void correctedSteppedRingProducesAnEditableMotherWithoutExpandingTheSelection() {
        int[][] chests = {{5, 9}, {8, 9}, {11, 9}, {14, 9}, {2, 8}, {17, 8},
                {1, 6}, {18, 6}, {1, 4}, {18, 4}, {3, 2}, {6, 2}, {13, 2}, {16, 2}};
        int[][] displays = {{4, 9}, {7, 9}, {13, 9}, {16, 9}, {3, 7}, {17, 7},
                {2, 5}, {18, 5}, {2, 3}, {18, 3}, {5, 2}, {8, 3}, {12, 3}, {15, 2}};
        var blocks = new ArrayList<CategoryScanBlock>();
        var markers = new ArrayList<CategoryMarker>();
        for (int z = 0; z < 10; z++) {
            for (var chest : chests) {
                var start = new BlockPosition(chest[0], chest[1], z);
                var end = start.offset(1, 0, 0);
                blocks.add(new CategoryScanBlock(start, "minecraft:chest", "chest", "north",
                        end, 0, false));
                markers.add(new CategoryMarker(start, "minecraft:chest"));
                markers.add(new CategoryMarker(end, "minecraft:chest"));
            }
            for (var display : displays) {
                var p = new BlockPosition(display[0], display[1], z);
                blocks.add(new CategoryScanBlock(p, "minecraft:deepslate_gold_ore", "quartz",
                        "north", null, 0, false));
                markers.add(new CategoryMarker(p, "minecraft:deepslate_gold_ore"));
            }
        }
        var area = new AreaBounds(0, 1, 0, 20, 9, 9);
        var result = CategoryScanEngine.preview(new CategoryScanSnapshot(area,
                "minecraft:overworld", blocks, markers), OPTIONS);
        assertEquals("Z", result.scan().axis());
        assertEquals(chests.length, result.scan().templates().size());
        assertEquals(10 * chests.length, result.bindings().size(), result.scan().slices().toString());
        for (var template : result.scan().templates()) {
            assertTrue(result.scan().mother().contains(template.markerArea()));
            for (var block : result.scan().blocks()) {
                if (!block.container()) continue;
                assertFalse(template.markerArea().contains(block.position()));
                assertFalse(template.markerArea().contains(block.partner()));
            }
        }
    }

    @Test
    void inconsistentAttachmentDirectionsRequireCorrection() {
        var world = pressurePlateWorld();
        var frame = world.frames().getFirst();
        var side = new CategoryScanSnapshot.Frame(frame.support().offset(-1, 0, 0),
                frame.support(), frame.itemId());
        var markers = world.markers().stream().map(m -> m.source() == CategoryMarkerSource.ITEM_FRAME
                ? new CategoryMarker(side.position(), side.itemId(), m.source(), -1) : m).toList();
        var snapshot = new CategoryScanSnapshot(world.area(), world.dimension(), world.blocks(), markers,
                world.markerAnchors(), List.of(side));
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                CategoryScanEngine.preview(snapshot, OPTIONS)).getMessage().contains("多个附着方向"));
    }

    @Test
    void variedDisplaySlotsOutrankFixedTrimAndDelimitCorridorFixtures() {
        for (boolean rotate : List.of(false, true)) {
            var blocks = new ArrayList<CategoryScanBlock>();
            var markers = new ArrayList<CategoryMarker>();
            for (int z = 0; z < 6; z++) {
                for (int x : List.of(0, 8)) {
                    var p = new BlockPosition(x, 0, z);
                    var q = p.offset(1, 0, 0);
                    blocks.add(new CategoryScanBlock(rotate ? swap(p) : p, "minecraft:chest",
                            "chest", rotate ? "east" : "north", rotate ? swap(q) : q, 0, false));
                }
                for (int x : List.of(1, 2, 7, 8)) {
                    var p = new BlockPosition(x, 1, z);
                    String item = x == 1 || x == 8 ? "minecraft:quartz_stairs"
                            : z % 2 == 0 ? "minecraft:stone" : "minecraft:dirt";
                    markers.add(new CategoryMarker(rotate ? swap(p) : p, item));
                }
                if (z == 1 || z == 2) {
                    var p = new BlockPosition(4, 1, z);
                    blocks.add(new CategoryScanBlock(rotate ? swap(p) : p, "minecraft:barrel",
                            "barrel", "up", null, 0, false));
                }
                if (z == 1 || z == 3) {
                    var p = new BlockPosition(4, 0, z);
                    blocks.add(new CategoryScanBlock(rotate ? swap(p) : p, "minecraft:hopper",
                            "quartz", "north", null, 0, false));
                }
            }
            var bounds = rotate ? new AreaBounds(0, 0, 0, 5, 1, 9)
                    : new AreaBounds(0, 0, 0, 9, 1, 5);
            var world = new CategoryScanSnapshot(bounds, "minecraft:overworld", blocks, markers);
            var result = CategoryScanEngine.preview(world, OPTIONS);
            assertEquals(12, result.bindings().size(), result.scan().slices().toString());
            assertEquals(rotate ? "X" : "Z", result.scan().axis());
            assertEquals(2, result.scan().facilities().size());
            assertEquals(result.bindings(), CategoryScanEngine.savedBindings(result.scan()));
            var categories = categories(world, result).categories();
            assertFalse(categories.containsKey("minecraft:quartz_stairs"));
            assertEquals(2, categories.size());
        }
    }

    @Test
    void otherSlicesDoNotAddAnEmptyFrameOrItsMirrorToTheMother() {
        for (boolean rotate : List.of(false, true)) {
            for (boolean obstructed : List.of(false, true)) {
                var blocks = new ArrayList<CategoryScanBlock>();
                var markers = new ArrayList<CategoryMarker>();
                var frames = new ArrayList<CategoryScanSnapshot.Frame>();
                for (int depth = 0; depth < 16; depth++) {
                    for (int x : List.of(1, 6)) {
                        var p = new BlockPosition(x, 1, depth);
                        var q = p.offset(1, 0, 0);
                        blocks.add(new CategoryScanBlock(rotate ? swap(p) : p, "minecraft:chest",
                                "chest", rotate ? "east" : "north", rotate ? swap(q) : q,
                                0, false));
                    }
                    for (int x : List.of(0, 8)) {
                        var p = new BlockPosition(x, 1, depth);
                        markers.add(new CategoryMarker(rotate ? swap(p) : p, "minecraft:stone"));
                    }
                    if (depth == 13) {
                        var base = new BlockPosition(0, 1, depth);
                        var frame = base.offset(0, -1, 0);
                        var physical = rotate ? swap(frame) : frame;
                        var support = rotate ? swap(base) : base;
                        frames.add(new CategoryScanSnapshot.Frame(physical, support, null));
                        blocks.add(new CategoryScanBlock(physical, "minecraft:item_frame",
                                "checker", "down", null, 0, false, support));
                        if (obstructed) {
                            var p = new BlockPosition(8, 0, depth);
                            blocks.add(new CategoryScanBlock(rotate ? swap(p) : p,
                                    "minecraft:glass", "glass", "north", null, 0, false));
                        }
                    }
                }
                var area = rotate ? new AreaBounds(0, 0, 0, 15, 1, 8)
                        : new AreaBounds(0, 0, 0, 8, 1, 15);
                var world = new CategoryScanSnapshot(area, "minecraft:overworld", blocks,
                        markers, java.util.Map.of(), frames);
                var result = CategoryScanEngine.preview(world, OPTIONS);
                assertEquals(31, result.bindings().size());
                assertFalse(result.scan().blocks().stream()
                        .anyMatch(b -> b.kind().equals("checker")));
                var frameLayer = CategoryScanDefinition.slab(area, result.scan().axis(), 1, 13);
                var frame = CategoryScanEngine.motherBlocks(world, frameLayer).stream()
                        .filter(b -> b.kind().equals("checker")).findFirst().orElseThrow();
                var position = new BlockPosition(0, 0, 13);
                assertEquals(rotate ? swap(position) : position, frame.position());
                for (var group : result.scan().templates()) {
                    var anchor = result.scan().markerAnchors().get(group.id()).getFirst();
                    var neighbor = result.scan().attachmentSlots().get(group.id());
                    assertEquals((rotate ? anchor.z() : anchor.x()) == 0 ? anchor.offset(0, -1, 0) : null, neighbor);
                }
                assertEquals(result.bindings(), CategoryScanEngine.savedBindings(result.scan()));
            }
        }
    }

    public static CategoryScanSnapshot roleWorld() {
        var blocks = new ArrayList<CategoryScanBlock>();
        var markers = new ArrayList<CategoryMarker>();
        var links = new java.util.HashMap<BlockPosition, BlockPosition>();
        var frames = new ArrayList<CategoryScanSnapshot.Frame>();
        for (int z = 0; z < 68; z++) {
            for (int x : List.of(1, 8)) {
                var p = new BlockPosition(x, 1, z);
                blocks.add(new CategoryScanBlock(p, "minecraft:chest", "chest", "north", p.offset(1, 0, 0), 0, false));
            }
            var edge = new BlockPosition(0, 0, z);
            blocks.add(physical(edge, "minecraft:hopper"));
            if (z % 4 == 1) {
                blocks.add(physical(new BlockPosition(5, 1, z), z % 8 == 1 ? "minecraft:barrel" : "minecraft:shulker_box"));
                blocks.add(physical(new BlockPosition(5, 0, z), "minecraft:hopper"));
            }
            var main = new BlockPosition(3, 1, z);
            var neighbor = main.offset(0, 1, 0);
            var right = new BlockPosition(7, 1, z);
            blocks.add(physical(right, "minecraft:emerald_block"));
            markers.add(new CategoryMarker(right, "minecraft:emerald_block"));
            var trim = new BlockPosition(2, 2, z);
            blocks.add(physical(trim, "minecraft:white_stained_glass"));
            markers.add(new CategoryMarker(trim, "minecraft:white_stained_glass"));
            String id = switch (z) {
                case 1, 2, 3, 4 -> "minecraft:calcite";
                case 5 -> "minecraft:chorus_flower";
                case 6 -> "minecraft:barrel";
                case 7 -> "minecraft:trapped_chest";
                case 8 -> null;
                default -> "minecraft:stone";
            };
            if (id != null) {
                blocks.add(physical(main, id));
                markers.add(new CategoryMarker(main, id));
            }
            if (z == 1 || z == 2 || z == 5) {
                String item = z == 1 ? "minecraft:calcite" : z == 5 ? "minecraft:poppy" : null;
                frames.add(new CategoryScanSnapshot.Frame(neighbor, main, item));
                blocks.add(new CategoryScanBlock(neighbor, "minecraft:item_frame", "checker", "up", null, 0, false, main));
                if (item != null) markers.add(new CategoryMarker(neighbor, item, CategoryMarkerSource.ITEM_FRAME, -1));
            }
            if (z == 3) {
                links.put(neighbor, main);
                blocks.add(physical(neighbor, "minecraft:potted_fern"));
                markers.add(new CategoryMarker(neighbor, "minecraft:fern", CategoryMarkerSource.FLOWER_POT, -1));
            }
        }
        return new CategoryScanSnapshot(new AreaBounds(0, 0, 0, 9, 2, 67), "minecraft:overworld",
                blocks, markers, links, frames);
    }

    private static CategoryScanBlock physical(BlockPosition p, String id) {
        return new CategoryScanBlock(p, id, "quartz", "north", null, 0, false);
    }

    @Test
    void fifteenColumnBanksKeepTheirMirroredSlotsAndDoNotAssignFixedWiring() {
        // Row zero is the ceiling. Each tuple gives the left chest half, main cell and neighbor.
        int[][] layout = {{5,0,6,1,6,2}, {2,0,3,1,3,2}, {7,2,7,4,6,4}, {0,2,1,2,1,3},
                {0,5,0,4,1,4}, {0,8,0,10,1,10}, {7,11,7,10,6,10}, {0,11,1,12,1,11},
                {5,13,6,13,6,12}, {2,13,3,13,3,12}};
        var blocks = new ArrayList<CategoryScanBlock>();
        var markers = new ArrayList<CategoryMarker>();
        var frames = new ArrayList<CategoryScanSnapshot.Frame>();
        var links = new java.util.HashMap<BlockPosition, BlockPosition>();
        var expected = new java.util.HashMap<BlockPosition, String>();
        for (int z = 0; z < 8; z++) {
            for (int x : List.of(0, 14)) {
                for (int y : List.of(6, 7)) blocks.add(physical(new BlockPosition(x, y, z), "minecraft:hopper"));
            }
            if (z % 2 == 0) {
                blocks.add(physical(new BlockPosition(7, 0, z), "minecraft:hopper"));
                blocks.add(physical(new BlockPosition(7, 1, z), z == 0 ? "minecraft:barrel" : "minecraft:shulker_box"));
            }
            // Constant stairs alternately carrying redstone appeared more occupied than a real display.
            for (int x : List.of(1, 13)) {
                var support = new BlockPosition(x, 6, z);
                blocks.add(physical(support, "minecraft:smooth_quartz_stairs"));
                markers.add(new CategoryMarker(support, "minecraft:smooth_quartz_stairs"));
                if (z % 2 == 0) {
                    var wire = support.offset(0, 1, 0);
                    blocks.add(physical(wire, "minecraft:redstone_wire"));
                    markers.add(new CategoryMarker(wire, "minecraft:redstone"));
                    links.put(wire, support);
                }
            }
            for (var g : layout) {
                var box = new BlockPosition(g[1], 7 - g[0], z);
                var main = new BlockPosition(g[3], 7 - g[2], z);
                var neighbor = new BlockPosition(g[5], 7 - g[4], z);
                blocks.add(new CategoryScanBlock(box, "minecraft:chest", "chest", "north",
                        box.offset(1, 0, 0), 0, false));
                String id = "minecraft:" + List.of("stone", "granite", "diorite", "oak_log",
                        "oak_planks", "andesite", "dirt", "mud").get(z);
                if (g[3] == 13 && g[2] == 3 && z < 3) {
                    id = "minecraft:" + List.of("barrel", "chest", "trapped_chest").get(z);
                }
                if (z == 3 && g[2] == 1 && g[3] == 2) id = "minecraft:cut_copper_stairs";
                if (z == 3 && g[2] == 0 && g[3] == 4) id = "minecraft:cut_copper_slab";
                if (z == 3 && g[3] == 12) id = "minecraft:copper_chest";
                boolean framed = z == 3 || z == 4 && g[3] == 2;
                boolean sign = z == 5 && g[3] == 12;
                boolean floor = g[3] == 10 && g[2] == 7 && z >= 5;
                String base = framed || sign || floor ? "minecraft:calcite" : id;
                blocks.add(physical(main, base));
                markers.add(new CategoryMarker(main, base));
                if (framed) {
                    if (z == 4) id = null;
                    frames.add(new CategoryScanSnapshot.Frame(neighbor, main, id));
                    if (id != null) markers.add(new CategoryMarker(neighbor, id, CategoryMarkerSource.ITEM_FRAME, -1));
                } else if (sign || floor) {
                    String block = sign ? "oak_wall_sign" : List.of("lantern", "brain_coral_fan", "tripwire").get(z - 5);
                    id = "minecraft:" + (sign ? "oak_sign" : block.equals("tripwire") ? "string" : block);
                    blocks.add(new CategoryScanBlock(neighbor, "minecraft:" + block, "quartz",
                            sign ? "west" : "north", null, 0, false));
                    markers.add(new CategoryMarker(neighbor, id));
                    // Like alpha.403 these particular cells have no exported attachment edge.
                }
                if (id != null) expected.put(box, id);
            }
        }
        var world = new CategoryScanSnapshot(new AreaBounds(0, 0, 0, 14, 7, 7),
                "minecraft:overworld", blocks, markers, links, frames);
        var result = CategoryScanEngine.preview(world, OPTIONS);
        var scan = result.scan();
        assertEquals(6, scan.facilities().size());
        assertEquals(10, scan.templates().size());
        assertEquals(79, result.bindings().size(), scan.slices().toString());
        for (var g : layout) {
            int z = scan.templateIndex();
            var box = new BlockPosition(g[1], 7 - g[0], z);
            var group = scan.templates().stream().filter(t -> t.storageArea().contains(box)).findFirst().orElseThrow();
            assertEquals(List.of(new BlockPosition(g[3], 7 - g[2], z)), scan.markerAnchors().get(group.id()));
            assertEquals(new BlockPosition(g[5], 7 - g[4], z), scan.attachmentSlots().get(group.id()));
        }
        // With every material allowed, these explicitly declared neighbors must still suppress their supports.
        var confirmed = CategoryScanEngine.evaluate(world, scan, OPTIONS);
        assertEquals(79, confirmed.bindings().size(), confirmed.scan().slices().toString());
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Mirror", confirmed.bindings(), null,
                OPTIONS, world.area(), confirmed.scan());
        var read = dev.stowling.client.automation.MinecraftCategoryZoneResolverTest.resolveObserved(zone, world, null);
        var actual = new java.util.HashMap<BlockPosition, String>();
        read.categories().forEach((id, targets) -> targets.forEach(target ->
                assertEquals(null, actual.put(target.position(), id))));
        assertEquals(expected, actual);

        // The same wall sign facing the other direction cannot suppress this group's main cell.
        var changed = blocks.stream().map(block -> block.blockId().equals("minecraft:oak_wall_sign")
                ? new CategoryScanBlock(block.position(), block.blockId(), block.kind(), "east", null, 1, false)
                : block).toList();
        var reversed = CategoryScanEngine.evaluate(new CategoryScanSnapshot(world.area(), world.dimension(),
                changed, markers, links, frames), scan, OPTIONS);
        assertTrue(reversed.scan().slices().get(5).reason().contains("多个独立物品"));
    }

    @Test
    void rolePreviewReservesObservedNeighborAndFiltersOnlyPlacedSupports() {
        var world = roleWorld();
        var preview = CategoryScanEngine.preview(world, null);
        var scan = preview.scan();
        assertEquals("Z", scan.axis());
        assertEquals(1, scan.step());
        assertEquals(2, scan.templates().size());
        assertEquals(3, scan.facilities().size());
        assertEquals(List.of("minecraft:calcite"), preview.detectedSupportBlockIds());
        var main = new BlockPosition(3, 1, scan.templateIndex());
        var group = scan.templates().stream().filter(g -> g.storageArea().minX() == 1).findFirst().orElseThrow();
        assertEquals(List.of(main), scan.markerAnchors().get(group.id()));
        assertEquals(main.offset(0, 1, 0), scan.attachmentSlots().get(group.id()));
        assertTrue(scan.slices().stream().allMatch(slice -> slice.reason().isEmpty()), scan.slices().toString());
        assertEquals(List.of(2, 4, 8), scan.slices().stream().filter(slice ->
                slice.skippedTemplateIds().contains(group.id())).map(CategoryScanSlice::index).toList());
        assertEquals(preview.bindings(), CategoryScanEngine.savedBindings(scan));
        // Confirmation honors the user's removal of calcite, including at the bare main cell.
        var confirmed = CategoryScanEngine.evaluate(world, scan, OPTIONS);
        assertTrue(confirmed.scan().slices().get(4).skippedTemplateIds().isEmpty());
        assertEquals(List.of(group.id()), confirmed.scan().slices().get(2).skippedTemplateIds());
        assertTrue(confirmed.detectedSupportBlockIds().isEmpty());
    }

    @Test
    void roleVerificationReportsUnexpectedContainersMissingPairsAndIndependentMarkers() {
        var world = roleWorld();
        var scan = CategoryScanEngine.preview(world, OPTIONS).scan();
        var blocks = new ArrayList<>(world.blocks());
        blocks.removeIf(b -> b.position().equals(new BlockPosition(1, 1, 10))
                || b.position().equals(new BlockPosition(0, 0, 11))
                || b.position().equals(new BlockPosition(5, 1, 13)));
        blocks.add(physical(new BlockPosition(1, 1, 10), "minecraft:chest"));
        blocks.add(physical(new BlockPosition(4, 0, 12), "minecraft:hopper"));
        blocks.add(physical(new BlockPosition(5, 1, 13), "minecraft:trapped_chest"));
        var markers = new ArrayList<>(world.markers());
        markers.add(new CategoryMarker(new BlockPosition(3, 2, 9), "minecraft:dirt"));
        var changed = new CategoryScanSnapshot(world.area(), world.dimension(), blocks, markers,
                world.markerAnchors(), world.frames());
        var verified = CategoryScanEngine.evaluate(changed, scan, OPTIONS);
        var slices = verified.scan().slices();
        for (int index = 9; index <= 13; index++) assertFalse(slices.get(index).reason().isEmpty(), "slice " + index);
        assertTrue(slices.get(9).reason().contains("多个独立物品"));
        assertTrue(slices.get(10).reason().contains("双箱"));
        assertTrue(slices.get(11).reason().contains("设施"));
        assertTrue(slices.get(12).reason().contains("母版之外"));
        assertTrue(slices.get(13).reason().contains("母版之外"));
        assertTrue(slices.get(14).reason().isEmpty());
    }

    public static final AreaBounds AREA = new AreaBounds(0, 64, 0, 9, 66, 5);
    public static final CategoryZoneOptions OPTIONS = new CategoryZoneOptions(
            "single", "marker", "bulk", "inside-box", "", false, "", 27);

    @Test
    void savedMaterialAndPositionExclusionsAlsoGuideCandidateScoring() {
        var base = world(-1, -1);
        var markers = new ArrayList<CategoryMarker>();
        var excluded = new ArrayList<dev.stowling.v2.model.CategoryPositionDraft>();
        for (int x = 0; x < 10; x++) {
            var left = new BlockPosition(x, 64, 0);
            markers.add(new CategoryMarker(left, "minecraft:grass_block"));
            excluded.add(dev.stowling.v2.model.CategoryPositionDraft.of(left));
            markers.add(new CategoryMarker(new BlockPosition(x, 64, 3),
                    "minecraft:deepslate_gold_ore"));
        }
        var snapshot = new CategoryScanSnapshot(AREA, base.dimension(), base.blocks(), markers);
        var disabled = new CategoryZoneOptions("single", "marker", "bulk", "inside-box", "",
                false, "minecraft:grass_block", 27, false, excluded, false, false, List.of());
        var material = new CategoryZoneOptions("single", "marker", "bulk", "inside-box", "",
                true, "minecraft:grass_block", 27);
        var positions = new CategoryZoneOptions("single", "marker", "bulk", "inside-box", "",
                false, "", 27, true, excluded, false, false, List.of());
        assertTrue(assertThrows(IllegalArgumentException.class, () ->
                CategoryScanEngine.preview(snapshot, disabled)).getMessage().contains("无法唯一归属"));
        for (var options : List.of(material, positions)) {
            var result = CategoryScanEngine.preview(snapshot, options);
            assertEquals(3, result.scan().templates().getFirst().markerArea().minZ());
            assertEquals(10, result.bindings().size());
        }
    }

    @Test
    void independentItemsInAReservedPairSkipTheWholeSlice() {
        var world = world(-1, -1);
        var scan = CategoryScanEngine.preview(world, OPTIONS).scan();
        var markers = new ArrayList<>(world.markers());
        markers.add(new CategoryMarker(new BlockPosition(0, 65, 3), "minecraft:dirt"));
        var changed = new CategoryScanSnapshot(world.area(), world.dimension(), world.blocks(), markers,
                world.markerAnchors(), world.frames());
        var result = CategoryScanEngine.evaluate(changed, scan, OPTIONS);
        assertTrue(result.scan().slices().getFirst().reason().contains("多个独立物品"));
        assertEquals(9, result.bindings().size());
    }

    public static CategoryScanSnapshot world(int missing, int single) {
        var blocks = new ArrayList<CategoryScanBlock>();
        var markers = new ArrayList<CategoryMarker>();
        var frames = new ArrayList<CategoryScanSnapshot.Frame>();
        var anchors = new java.util.HashMap<BlockPosition, BlockPosition>();
        for (int i = 0; i < 10; i++) {
            if (i != missing) blocks.add(new CategoryScanBlock(new BlockPosition(i, 64, 1),
                    "minecraft:chest", i == single ? "single" : "chest", "east",
                    i == single ? null : new BlockPosition(i, 64, 2), 0, false));
            var position = new BlockPosition(i, i % 3 == 0 ? 64 : 65, 3);
            var source = switch (i % 3) {
                case 1 -> CategoryMarkerSource.ITEM_FRAME;
                case 2 -> CategoryMarkerSource.FLOWER_POT;
                default -> CategoryMarkerSource.PLACED_ITEM;
            };
            String id = "minecraft:" + (i % 3 == 0 ? "stone" : i % 3 == 1 ? "dirt" : "fern");
            markers.add(new CategoryMarker(position, id, source, -1));
            if (source == CategoryMarkerSource.ITEM_FRAME) {
                frames.add(new CategoryScanSnapshot.Frame(position, position.offset(0, -1, 0), id));
            } else if (source == CategoryMarkerSource.FLOWER_POT) {
                anchors.put(position, position.offset(0, -1, 0));
            }
            blocks.add(new CategoryScanBlock(position,
                    source == CategoryMarkerSource.FLOWER_POT ? "minecraft:potted_fern"
                            : source == CategoryMarkerSource.ITEM_FRAME ? "minecraft:item_frame" : id,
                    "quartz", "north", null, 0, false));
        }
        return new CategoryScanSnapshot(AREA, "minecraft:overworld", blocks, markers, anchors, frames);
    }

    @Test
    void mixedDisplaysDoNotVoteOnLayoutAndEachSliceReadsItsOwnItem() {
        var world = world(-1, -1);
        var result = CategoryScanEngine.preview(world, OPTIONS);
        assertEquals("X", result.scan().axis());
        assertEquals(1, result.scan().step());
        assertEquals(1, result.scan().templates().size());
        assertEquals(10, result.bindings().size());
        assertTrue(result.scan().slices().stream().allMatch(slice -> slice.reason().isEmpty()));
        var categories = categories(world, result);
        assertTrue(categories.succeeded(), categories.message());
        assertEquals(4, categories.categories().get("minecraft:stone").size());
        assertEquals(3, categories.categories().get("minecraft:dirt").size());
        assertEquals(3, categories.categories().get("minecraft:fern").size());
    }

    @Test
    void majorityMotherCanComeAfterAnAbnormalFirstSlice() {
        var result = CategoryScanEngine.preview(world(-1, 0), OPTIONS);
        assertEquals(1, result.scan().templateIndex());
        assertEquals(9, result.bindings().size());
        assertFalse(result.scan().slices().getFirst().reason().isEmpty());
        assertEquals(1, result.scan().templates().getFirst().storageArea().minX());
        assertEquals(1, result.bindings().getFirst().storageArea().minX());
    }

    @Test
    void missingThirdSliceNeverRenumbersLaterCoordinatesAndReconstructionKeepsTheHole() {
        var result = CategoryScanEngine.preview(world(2, -1), OPTIONS);
        assertEquals(List.of(0, 1, 3, 4, 5, 6, 7, 8, 9), result.bindings().stream()
                .map(binding -> binding.storageArea().minX()).toList());
        var third = result.scan().slices().get(2);
        assertEquals(new BlockPosition(2, 64, 0), third.origin());
        assertTrue(third.reason().contains("双箱"));
        assertEquals(result.bindings(), CategoryScanEngine.savedBindings(result.scan()));
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Scanned", result.bindings(),
                null, OPTIONS, AREA, result.scan());
        assertEquals(result.scan().templates().getFirst(), CategoryZoneTiler.templateFor(zone, 2));
    }

    @Test
    void skippingEmptyGroupsPreservesBindingOrderAndTemplateOwnershipAcrossPartialSlices() {
        var scan = twoGroupScan();
        var world = twoGroupWorld(scan);
        var result = CategoryScanEngine.evaluate(world, scan, OPTIONS);
        var slices = result.scan().slices();
        var firstId = scan.templates().getFirst().id();
        var secondId = scan.templates().getLast().id();
        assertEquals(List.of(List.of(), List.of(firstId), List.of(), List.of(secondId)),
                slices.stream().map(CategoryScanSlice::skippedTemplateIds).toList());
        assertEquals(List.of("", "", "本片全部 2 个组的候选展示位均没有有效标记", ""),
                slices.stream().map(CategoryScanSlice::reason).toList());
        assertEquals(List.of(0, 0, 0, 1, 3, 3), result.bindings().stream()
                .map(b -> b.storageArea().minX()).toList());
        assertEquals(List.of(0, 1, 3, 3, 0, 1), result.bindings().stream()
                .map(b -> b.storageArea().minZ()).toList());
        var gson = new Gson();
        var restored = gson.fromJson(gson.toJson(result.scan()), CategoryScanDefinition.class);
        assertEquals(result.bindings(), CategoryScanEngine.savedBindings(restored));
        var zone = new CategoryZoneDefinition(new UUID(0, 3), "扫描", result.bindings(),
                null, OPTIONS, scan.area(), restored);
        for (int i = 0; i < zone.bindings().size(); i++) {
            var expected = zone.bindings().get(i).storageArea().minZ() == 3 ? secondId : firstId;
            assertEquals(expected, CategoryZoneTiler.templateFor(zone, i).id());
        }
    }

    @Test
    void savedSliceRejectsUnknownDuplicateOrInconsistentSkippedGroups() {
        var scan = twoGroupScan();
        var verified = CategoryScanEngine.evaluate(twoGroupWorld(scan), scan, OPTIONS).scan();
        var first = scan.templates().getFirst().id();
        var second = scan.templates().getLast().id();
        var origin = verified.slices().getFirst().origin();
        for (var invalid : List.of(new CategoryScanSlice(0, origin, "", List.of(new UUID(0, 4))),
                new CategoryScanSlice(0, origin, "", List.of(first, first)),
                new CategoryScanSlice(0, origin, "", List.of(first, second)),
                new CategoryScanSlice(0, origin, "失败", List.of(first)))) {
            var slices = new ArrayList<>(verified.slices());
            slices.set(0, invalid);
            assertThrows(IllegalArgumentException.class, () -> new CategoryScanDefinition(scan.area(),
                    scan.dimension(), scan.axis(), scan.step(), scan.templateIndex(), scan.sliceCount(),
                    scan.templates(), scan.blocks(), slices));
        }
    }

    @Test
    void policyAndNameChangesReusePartialSlices() {
        var scan = twoGroupScan();
        var world = twoGroupWorld(scan);
        var verified = CategoryScanEngine.evaluate(world, scan, OPTIONS).scan();

        var mixed = new CategoryZoneOptions("single", "marker", "mixed", "inside-box", "",
                false, "", 18, false, List.of(), false, false, List.of(), "", true, false);
        var edited = verified.templates().stream().map(t -> new CategoryBindingDefinition(t.id(),
                t.markerArea(), t.storageArea(), t.ruleId(), t.ignoredMarkerBlockIds(), t.containerOverrides(),
                t.standingArea(), mixed.storagePolicy(t.storagePolicy()), false, "新" + t.name())).toList();
        var requested = verified.withTemplates(edited);
        var reused = CategoryScanEngine.reuseVerifiedSlices(verified, OPTIONS, requested, edited, mixed);
        assertEquals(verified.slices(), reused.scan().slices());
        assertEquals(CategoryScanEngine.evaluate(world, requested, mixed).bindings(), reused.bindings());
        assertEquals(List.of("新A", "新A", "新B", "新B", "新A", "新A"),
                reused.bindings().stream().map(CategoryBindingDefinition::name).toList());
        assertTrue(reused.bindings().stream().allMatch(b -> b.storagePolicy().equals(edited.getFirst().storagePolicy())));
    }

    @Test
    void skippingEmptyGroupsStillRejectsMissingContainersAndAmbiguousMarkers() {
        var scan = twoGroupScan();
        var world = twoGroupWorld(scan);
        var blocks = world.blocks().stream().filter(b -> !b.position().equals(new BlockPosition(1, 64, 0)))
                .toList();
        var markers = new ArrayList<>(world.markers());
        markers.add(new CategoryMarker(new BlockPosition(3, 66, 0), "minecraft:dirt"));
        var changed = new CategoryScanSnapshot(scan.area(), scan.dimension(), blocks, markers);
        var result = CategoryScanEngine.evaluate(changed, scan, OPTIONS);
        assertTrue(result.scan().slices().get(1).reason().contains("容器 (1, 64, 0)"));
        var classifierFailure = result.scan().slices().get(3).reason();
        assertTrue(classifierFailure.contains("多个物品"));
        assertFalse(classifierFailure.contains("BlockPosition["));
        assertEquals(List.of(0, 0, 0), result.bindings().stream().map(b -> b.storageArea().minX()).toList());
        assertTrue(result.scan().slices().stream().allMatch(slice -> slice.skippedTemplateIds().isEmpty()));

        var a = scan.templates().getFirst();
        var b = scan.templates().getLast();
        var overlap = scan.withTemplates(List.of(a, binding(b, a.markerArea(), b.storageArea())));
        var conflict = CategoryScanEngine.evaluate(world, overlap, OPTIONS);
        assertEquals("展示物 (3, 65, 0) 同时落入多个组，无法可靠归属", conflict.scan().slices().get(3).reason());
        assertTrue(conflict.bindings().isEmpty());
        assertTrue(conflict.scan().slices().stream().allMatch(slice -> slice.skippedTemplateIds().isEmpty()));

        var emptyArea = new AreaBounds(0, 64, 2, 0, 64, 2);
        var extra = new CategoryBindingDefinition(new UUID(0, 4), emptyArea, emptyArea, a.ruleId());
        var noStorage = CategoryScanEngine.evaluate(world, scan.withTemplates(List.of(a, b, extra)), OPTIONS);
        assertTrue(noStorage.bindings().isEmpty());
        assertTrue(noStorage.scan().slices().stream().allMatch(slice -> slice.skippedTemplateIds().isEmpty()
                && slice.reason().contains("储存范围没有容器：(" + slice.index() + ", 64, 2)")));
    }

    private static CategoryScanDefinition twoGroupScan() {
        var area = new AreaBounds(0, 64, 0, 3, 66, 3);
        var first = new CategoryBindingDefinition(new UUID(0, 1), new AreaBounds(0, 66, 0, 0, 65, 0),
                new AreaBounds(0, 64, 0, 0, 64, 1), "DIRECT_BLOCK_ID", List.of(), List.of(),
                null, null, false, "A");
        var second = new CategoryBindingDefinition(new UUID(0, 2), new AreaBounds(0, 65, 3, 0, 65, 3),
                new AreaBounds(0, 64, 3, 0, 64, 3), "DIRECT_BLOCK_ID", List.of(), List.of(),
                null, null, false, "B");
        var blocks = List.of(0, 1, 3).stream().map(z -> new CategoryScanBlock(new BlockPosition(0, 64, z),
                "minecraft:barrel", "barrel", "east", null, 0, false)).toList();
        return new CategoryScanDefinition(area, "minecraft:overworld", "X", 1, 0, 4,
                List.of(first, second), blocks, List.of());
    }

    private static CategoryScanSnapshot twoGroupWorld(CategoryScanDefinition scan) {
        var blocks = new ArrayList<CategoryScanBlock>();
        for (int i = 0; i < scan.sliceCount(); i++) {
            for (var block : scan.blocks()) blocks.add(block.shift(scan.axis(), scan.delta(i)));
        }
        var markers = List.of(new CategoryMarker(new BlockPosition(0, 65, 0), "minecraft:stone"),
                new CategoryMarker(new BlockPosition(0, 65, 3), "minecraft:iron_ingot"),
                new CategoryMarker(new BlockPosition(1, 65, 3), "minecraft:iron_ingot"),
                new CategoryMarker(new BlockPosition(3, 65, 0), "minecraft:stone"));
        return new CategoryScanSnapshot(scan.area(), scan.dimension(), blocks, markers);
    }

    @Test
    void correctedCandidatePositionsAreReadAgainAndNoOldPreviewConclusionIsReused() {
        var world = world(-1, -1);
        var initial = CategoryScanEngine.preview(world, OPTIONS).scan();
        var template = initial.templates().getFirst();
        var changed = binding(template, new AreaBounds(0, 64, 4, 0, 65, 4), template.storageArea());
        var corrected = initial.withTemplates(List.of(changed));
        var empty = CategoryScanEngine.evaluate(world, corrected, OPTIONS);
        assertTrue(empty.bindings().isEmpty());
        var first = empty.scan().slices().getFirst();
        assertEquals("组「" + changed.name() + "」的候选展示位 (0, 64, 4) → (0, 65, 4) 没有有效标记",
                first.reason());
        assertTrue(first.skippedTemplateIds().isEmpty());
        var moved = world.markers().stream().map(marker -> new CategoryMarker(
                marker.position().offset(0, 0, 1), marker.itemId(), marker.source(), -1)).toList();
        var updated = new CategoryScanSnapshot(AREA, world.dimension(), world.blocks(), moved);
        assertEquals(10, CategoryScanEngine.evaluate(updated, corrected, OPTIONS).bindings().size());
    }

    @Test
    void ambiguityAcrossGroupsSkipsTheWholeSliceRatherThanKeepingTheFirstGroup() {
        var world = world(-1, -1);
        var initial = CategoryScanEngine.preview(world, OPTIONS).scan();
        var extraBlocks = new ArrayList<>(world.blocks());
        for (int i = 0; i < 10; i++) extraBlocks.add(new CategoryScanBlock(
                new BlockPosition(i, 66, 1), "minecraft:barrel", "barrel", "east", null, 0, false));
        var template = initial.templates().getFirst();
        var second = new CategoryBindingDefinition(UUID.randomUUID(), template.markerArea(),
                new AreaBounds(0, 66, 1, 0, 66, 1), "DIRECT_BLOCK_ID");
        var blocks = new ArrayList<>(initial.blocks());
        blocks.add(extraBlocks.get(extraBlocks.size() - 10));
        var edited = new CategoryScanDefinition(AREA, initial.dimension(), "X", 1, 0, 10,
                List.of(template, second), blocks, List.of());
        var result = CategoryScanEngine.evaluate(new CategoryScanSnapshot(AREA, initial.dimension(),
                extraBlocks, world.markers()), edited, OPTIONS);
        assertTrue(result.bindings().isEmpty());
        assertTrue(result.scan().slices().stream().allMatch(slice -> slice.reason().contains("多个组")));
    }

    @Test
    void geometryMismatchInOneGroupDoesNotLeaveHalfASlice() {
        var world = world(-1, -1);
        var initial = CategoryScanEngine.preview(world, OPTIONS).scan();
        var blocks = new ArrayList<>(world.blocks());
        var markers = new ArrayList<>(world.markers());
        for (int i = 0; i < 10; i++) {
            if (i != 2) blocks.add(new CategoryScanBlock(new BlockPosition(i, 66, 1),
                    "minecraft:barrel", "barrel", "east", null, 0, false));
            markers.add(new CategoryMarker(new BlockPosition(i, 66, 4), "minecraft:diamond"));
        }
        var first = initial.templates().getFirst();
        var second = new CategoryBindingDefinition(UUID.randomUUID(),
                new AreaBounds(0, 66, 4, 0, 66, 4),
                new AreaBounds(0, 66, 1, 0, 66, 1), "DIRECT_BLOCK_ID");
        var motherBlocks = new ArrayList<>(initial.blocks());
        motherBlocks.add(new CategoryScanBlock(new BlockPosition(0, 66, 1), "minecraft:barrel",
                "barrel", "east", null, 0, false));
        var edited = new CategoryScanDefinition(AREA, world.dimension(), "X", 1, 0, 10,
                List.of(first, second), motherBlocks, List.of());
        var result = CategoryScanEngine.evaluate(new CategoryScanSnapshot(AREA, world.dimension(),
                blocks, markers), edited, OPTIONS);
        assertEquals(18, result.bindings().size());
        assertTrue(result.bindings().stream().noneMatch(binding -> binding.storageArea().minX() == 2));
        assertEquals(result.bindings(), CategoryScanEngine.savedBindings(result.scan()));
    }

    @Test
    void reversedCornersAreEquivalentAndZMappingKeepsTheRightWorldAxis() {
        var original = world(2, -1);
        var area = new AreaBounds(5, 66, 9, 0, 64, 0);
        var blocks = original.blocks().stream().map(block -> new CategoryScanBlock(
                swap(block.position()), block.blockId(), block.kind(), "north",
                block.partner() == null ? null : swap(block.partner()), block.turns(), block.upper()))
                .toList();
        var markers = original.markers().stream().map(marker -> new CategoryMarker(
                swap(marker.position()), marker.itemId(), marker.source(), -1)).toList();
        var anchors = new java.util.HashMap<BlockPosition, BlockPosition>();
        original.markerAnchors().forEach((marker, anchor) -> anchors.put(swap(marker), swap(anchor)));
        var result = CategoryScanEngine.preview(new CategoryScanSnapshot(area, original.dimension(),
                blocks, markers, anchors, original.frames().stream().map(frame -> new CategoryScanSnapshot.Frame(
                        swap(frame.position()), swap(frame.support()), frame.itemId())).toList()), OPTIONS);
        assertEquals("Z", result.scan().axis());
        assertEquals(List.of(0, 1, 3, 4, 5, 6, 7, 8, 9), result.bindings().stream()
                .map(binding -> binding.storageArea().minZ()).toList());
    }

    @Test
    void changedSelectionDimensionAndNonIntegralOrOversizeInputsCannotBecomeSavedScans() {
        var world = world(-1, -1);
        var scan = CategoryScanEngine.preview(world, OPTIONS).scan();
        assertThrows(IllegalArgumentException.class, () -> CategoryScanEngine.evaluate(
                new CategoryScanSnapshot(AREA, "minecraft:the_nether", world.blocks(), world.markers()),
                scan, OPTIONS));
        assertThrows(IllegalArgumentException.class, () -> CategoryScanEngine.evaluate(
                new CategoryScanSnapshot(new AreaBounds(0, 64, 0, 10, 66, 5), world.dimension(),
                        world.blocks(), world.markers()), scan, OPTIONS));
        assertThrows(IllegalArgumentException.class, () -> CategoryScanDefinition.validateArea(
                new AreaBounds(Integer.MIN_VALUE, 0, 0, Integer.MAX_VALUE, 1, 1)));
    }

    @Test
    void tiedLayoutsFailWithoutGuessingAndEmptyWorldsCannotGenerateAMother() {
        var base = world(-1, -1);
        var grid = new ArrayList<CategoryScanBlock>();
        for (int x = 0; x < 2; x++) {
            for (int z = 0; z < 2; z++) grid.add(physical(new BlockPosition(x, 64, z), "minecraft:barrel"));
        }
        var tied = new CategoryScanSnapshot(new AreaBounds(0, 64, 0, 1, 65, 1), base.dimension(), grid, List.of());
        assertTrue(assertThrows(IllegalArgumentException.class, () -> CategoryScanEngine.preview(tied, OPTIONS))
                .getMessage().contains("并列"));
        assertThrows(IllegalArgumentException.class, () -> CategoryScanEngine.preview(
                new CategoryScanSnapshot(AREA, base.dimension(), List.of(), List.of()), OPTIONS));
    }

    @Test
    void reuseVerifiedSlicesAllowsPolicyChangesWithoutWorldReadAndRejectsRecognitionOrGeometryChanges() {
        var initial = CategoryScanEngine.preview(world(2, -1), OPTIONS);
        var mixedOptions = new CategoryZoneOptions("single", "marker", "mixed", "inside-box", "",
                false, "", 18, false, List.of(), false, false, List.of(), "", true, false);
        var priorTemplate = initial.scan().templates().getFirst();
        var policyTemplate = new CategoryBindingDefinition(priorTemplate.id(),
                priorTemplate.markerArea(), priorTemplate.storageArea(), priorTemplate.ruleId(),
                priorTemplate.ignoredMarkerBlockIds(), priorTemplate.containerOverrides(),
                priorTemplate.standingArea(), mixedOptions.storagePolicy(priorTemplate.storagePolicy()),
                false, "混合组", false, null, priorTemplate.standingPlan());
        var reused = CategoryScanEngine.reuseVerifiedSlices(initial.scan(), OPTIONS,
                initial.scan(), List.of(policyTemplate), mixedOptions);
        assertEquals(9, reused.bindings().size());
        assertEquals(reused.bindings(), CategoryScanEngine.savedBindings(reused.scan()));
        assertTrue(reused.bindings().stream().allMatch(b ->
                b.storagePolicy().mode() == dev.stowling.v2.model.StorageMode.MIXED
                        && Integer.valueOf(18).equals(b.storagePolicy().looseSlots())
                        && b.storagePolicy().refillLoose()
                        && "混合组".equals(b.name())));
        var recognitionChanged = new CategoryZoneOptions("single", "marker", "mixed", "inside-box",
                "", false, "", 18, false, List.of(), true, false, List.of(), "", true, false);
        assertEquals(null, CategoryScanEngine.reuseVerifiedSlices(initial.scan(), OPTIONS,
                initial.scan(), List.of(policyTemplate), recognitionChanged));
        var shiftedMarker = binding(priorTemplate,
                new AreaBounds(0, 64, 4, 0, 64, 4), priorTemplate.storageArea());
        assertEquals(null, CategoryScanEngine.reuseVerifiedSlices(initial.scan(), OPTIONS,
                initial.scan(), List.of(shiftedMarker), OPTIONS));
    }

    private static CategoryBindingDefinition binding(CategoryBindingDefinition original,
            AreaBounds marker, AreaBounds storage) {
        return new CategoryBindingDefinition(original.id(), marker, storage, original.ruleId(),
                original.ignoredMarkerBlockIds(), List.of(), null, original.storagePolicy(),
                false, original.name(), false, null);
    }

    private static BlockPosition swap(BlockPosition p) {
        return new BlockPosition(p.z(), p.y(), p.x());
    }
}
