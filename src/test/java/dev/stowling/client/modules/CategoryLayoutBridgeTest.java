package dev.stowling.client.modules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.stowling.modules.category.CategoryLayoutAnalyzer;
import com.stowling.modules.category.CategoryLayoutResult;
import com.stowling.modules.category.CategoryWorldObservation;
import com.stowling.modules.category.CategoryWorldObservation.BlockKind;
import com.stowling.modules.category.CategoryWorldObservation.MarkerObservation;
import com.stowling.modules.category.CategoryWorldObservation.MarkerSource;
import com.stowling.modules.category.CategoryWorldObservation.ObservedBlock;
import com.stowling.modules.category.ScanOperation;
import com.stowling.modules.warehouse.Warehouse;
import com.stowling.modules.warehouse.WarehouseEntry;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.control.CategoryBindingRequest;
import dev.stowling.v2.control.CategoryScanRequest;
import dev.stowling.v2.control.CategoryZoneRequest;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.scan.CategoryScanResult;
import dev.stowling.v2.scan.SavedCategoryLayout;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class CategoryLayoutBridgeTest {
    @Test
    void mapsPreviewToModuleAndBackWithContainerContents() {
        var area = new AreaBounds(0, 64, 0, 0, 64, 0);
        var options = new CategoryZoneOptions("single", "auto", "bulk", "inside-box", "",
                false, "", 27);
        var request = new CategoryScanRequest(area, null, options, false, null);
        var moduleRequest = CategoryLayoutBridge.toModuleRequest(request);
        assertEquals(ScanOperation.PREVIEW, moduleRequest.operation());
        assertEquals(com.stowling.modules.category.RecognitionMode.AUTO,
                moduleRequest.recognitionMode());
        var markerOptions = new CategoryZoneOptions("single", "marker", "bulk", "inside-box", "",
                false, "", 27);
        assertEquals(com.stowling.modules.category.RecognitionMode.MARKER,
                CategoryLayoutBridge.toModuleRequest(
                        new CategoryScanRequest(area, null, markerOptions, false, null))
                        .recognitionMode());
        var containerOptions = new CategoryZoneOptions("single", "container-item", "bulk",
                "inside-box", "", false, "", 27);
        assertEquals(com.stowling.modules.category.RecognitionMode.CONTAINER_CONTENTS,
                CategoryLayoutBridge.toModuleRequest(
                        new CategoryScanRequest(area, null, containerOptions, false, null))
                        .recognitionMode());
        var enabledRequest = new CategoryScanRequest(area, null, options, false, null,
                List.of(), List.of(), false, true, true);
        var enabledModule = CategoryLayoutBridge.toModuleRequest(enabledRequest);
        assertTrue(enabledModule.autoStandingEnabled());
        assertTrue(enabledModule.boxPlacementEnabled());
        var world = new CategoryWorldObservation(new BlockPos(0, 64, 0),
                new BlockPos(0, 64, 0), Identifier.parse("minecraft:overworld"), 4.5,
                List.of(new ObservedBlock(new BlockPos(0, 64, 0),
                        Identifier.parse("minecraft:barrel"),
                        BlockKind.BARREL, Direction.NORTH, null, 0, false, false, true, true,
                        false, false)),
                List.of(new MarkerObservation(new BlockPos(0, 64, 0),
                        Identifier.parse("minecraft:stone"),
                        MarkerSource.CONTAINER_CONTENTS, 0)), Map.of(), List.of(), null, Map.of());
        CategoryLayoutResult moduleResult = CategoryLayoutAnalyzer.analyze(moduleRequest, world);
        CategoryScanResult panel = CategoryLayoutBridge.toPanelResult(
                request, moduleResult, UUID.randomUUID());
        assertEquals(1, panel.scan().sliceCount());
        assertFalse(panel.bindings().isEmpty());
        assertEquals("MARKER_CONTAINER_CONTENTS", panel.bindings().getFirst().ruleId());

        // VERIFY in auto mode must preserve container-contents rule and succeed
        var verifyReq = new CategoryScanRequest(area, panel.scan(), options, false, null);
        var verifyModuleReq = CategoryLayoutBridge.toModuleRequest(verifyReq);
        assertEquals(ScanOperation.VERIFY, verifyModuleReq.operation());
        assertEquals(com.stowling.modules.category.RecognitionMode.CONTAINER_CONTENTS,
                verifyModuleReq.recognitionMode());
        CategoryLayoutResult verifyRes = CategoryLayoutAnalyzer.analyze(verifyModuleReq, world);
        CategoryScanResult verifiedPanel = CategoryLayoutBridge.toPanelResult(
                verifyReq, verifyRes, UUID.randomUUID());
        assertEquals(1, verifiedPanel.bindings().size());
        assertEquals("MARKER_CONTAINER_CONTENTS", verifiedPanel.bindings().getFirst().ruleId());
    }

    @Test
    void convertsAllSkippedDisplaySliceToWholeSliceReasonWithoutThrowing() {
        var area = new AreaBounds(0, 64, 0, 0, 64, 0);
        var markerOptions = new CategoryZoneOptions("single", "marker", "bulk", "inside-box", "",
                false, "", 27);
        var groupId = UUID.randomUUID();
        var template = new CategoryBindingDefinition(groupId, area, area, "DIRECT_BLOCK_ID",
                List.of(), List.of(), null, dev.stowling.v2.model.StoragePolicy.DEFAULT, false,
                "组 1", false, markerOptions, new dev.stowling.v2.model.CategoryStandingPlan(
                        false, List.of()));
        var existingScan = new dev.stowling.v2.scan.CategoryScanDefinition(area,
                "minecraft:overworld", "X", 1, 0, 1, List.of(template),
                List.of(new dev.stowling.v2.scan.CategoryScanBlock(new BlockPosition(0, 64, 0),
                        "minecraft:barrel", "barrel", "north", null, 0, false)),
                List.of());
        var verifyReq = new CategoryScanRequest(area, existingScan, markerOptions, false, null);
        var world = new CategoryWorldObservation(new BlockPos(0, 64, 0),
                new BlockPos(0, 64, 0), Identifier.parse("minecraft:overworld"), 4.5,
                List.of(new ObservedBlock(new BlockPos(0, 64, 0),
                        Identifier.parse("minecraft:barrel"),
                        BlockKind.BARREL, Direction.NORTH, null, 0, false, false, true, true,
                        false, false)),
                List.of(), Map.of(), List.of(), null, Map.of());
        var result = CategoryLayoutAnalyzer.analyze(
                CategoryLayoutBridge.toModuleRequest(verifyReq), world);
        var panel = CategoryLayoutBridge.toPanelResult(verifyReq, result, UUID.randomUUID());
        assertEquals(1, panel.scan().slices().size());
        assertFalse(panel.scan().slices().getFirst().reason().isEmpty());
        assertTrue(panel.scan().slices().getFirst().skippedTemplateIds().isEmpty());
    }

    @Test
    void warehouseAccessCarriesStandingAndPackingPositions() {
        var area = new AreaBounds(0, 64, 0, 0, 64, 0);
        var template = new CategoryBindingDefinition(UUID.randomUUID(),
                new AreaBounds(0, 64, 0, 0, 64, 0), area, "DIRECT_BLOCK_ID", List.of(), List.of(),
                new AreaBounds(0, 63, 0, 0, 63, 0),
                new dev.stowling.v2.model.StoragePolicy(
                        dev.stowling.v2.model.StorageMode.NORMAL, 50, false,
                        new AreaBounds(2, 64, 0, 2, 64, 0)), false, "", false, null,
                new dev.stowling.v2.model.CategoryStandingPlan(true, List.of(
                        new dev.stowling.v2.model.CategoryStandingPoint(
                                new dev.stowling.v2.model.CategoryPositionDraft(1, 63, 0),
                                null, null, false, false))));
        var scan = new dev.stowling.v2.scan.CategoryScanDefinition(area, "minecraft:overworld", "X",
                1, 0, 1, List.of(template),
                List.of(new dev.stowling.v2.scan.CategoryScanBlock(new BlockPosition(0, 64, 0),
                        "minecraft:barrel", "barrel", "north", null, 0, false)),
                List.of(new dev.stowling.v2.scan.CategoryScanSlice(
                        0, new BlockPosition(0, 64, 0), "")));
        var zone = new CategoryZoneDefinition(UUID.randomUUID(), "zone", List.of(template), null,
                null, area, scan);
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(),
                List.of(),
                List.of(zone));
        var warehouse = new Warehouse(0.75);
        new WarehouseViewAdapter(new LiveCacheStore(() -> {})).syncLayout(config, warehouse);
        var key = new com.stowling.modules.cache.ContainerKey(
                Identifier.parse("minecraft:overworld"),
                new BlockPos(0, 64, 0), com.stowling.modules.cache.ContainerType.BARREL);
        WarehouseEntry entry = warehouse.find(key).orElseThrow();
        assertEquals(new BlockPos(1, 63, 0), entry.access().standingBlock());
        assertEquals(new BlockPos(2, 64, 0), entry.access().boxPosition());
    }

    @Test
    void savesMultiSliceDoubleChestMarkerAndStorageInAutoMode(@TempDir Path dir) {
        var area = new AreaBounds(-4, -60, 19, 0, -57, 22);
        var autoOptions = new CategoryZoneOptions("single", "auto", "bulk", "inside-box", "",
                false, "", 27);
        var world = fiveSliceFourDoubleChestWorld();

        var previewReq = new CategoryScanRequest(area, null, autoOptions, false, null);
        var previewRes = CategoryLayoutAnalyzer.analyze(
                CategoryLayoutBridge.toModuleRequest(previewReq), world);
        var previewPanel = CategoryLayoutBridge.toPanelResult(
                previewReq, previewRes, UUID.randomUUID());
        assertEquals(5, previewPanel.scan().sliceCount());
        assertEquals(20, previewPanel.bindings().size());
        assertEquals("MARKER_CONTAINER_CONTENTS",
                previewPanel.scan().templates().getFirst().ruleId());

        // Split bottom double chest into markerArea and top three into storageArea.
        var base = previewPanel.scan().templates().getFirst();
        var editedTemplate = new CategoryBindingDefinition(base.id(),
                new AreaBounds(-4, -60, 21, -4, -60, 22),
                new AreaBounds(-4, -59, 21, -4, -57, 22),
                base.ruleId(), List.of(), List.of(), null, base.storagePolicy(), false,
                base.name(), false, autoOptions, base.standingPlan());
        var editedScan = previewPanel.scan().withTemplates(List.of(editedTemplate));

        var store = new ConfigStore(dir.resolve("auto-double-chest.json"));
        store.loadOrReset();
        var service = new V2ControlServiceImpl(store, List::of);
        service.setCategoryScanner(req -> {
            var res = CategoryLayoutAnalyzer.analyze(
                    CategoryLayoutBridge.toModuleRequest(req), world);
            return CategoryLayoutBridge.toPanelResult(req, res, UUID.randomUUID());
        });

        var bindingReq = new CategoryBindingRequest(-4, -60, 21, -4, -60, 22,
                -4, -59, 21, -4, -57, 22, "MARKER_CONTAINER_CONTENTS", List.of(), List.of());
        var created = service.createCategoryZone(new CategoryZoneRequest(
                "新分类区", List.of(bindingReq), null, autoOptions, area, editedScan));
        var zone = created.categoryZones().getFirst();
        assertEquals(15, zone.bindings().size());
        assertEquals(15, new HashSet<>(zone.bindings().stream()
                .map(CategoryBindingDefinition::id).toList()).size());
        assertTrue(zone.bindings().stream().allMatch(b ->
                "MARKER_CONTAINER_CONTENTS".equals(b.ruleId())));
        assertTrue(zone.bindings().stream().noneMatch(b -> b.storageArea().minY() == -60));

        // Explicit switch to marker mode must verify honestly and yield zero bindings here.
        var markerOptions = new CategoryZoneOptions("single", "marker", "bulk", "inside-box", "",
                false, "", 27);
        var verifyMarker = new CategoryScanRequest(area, editedScan, markerOptions, false, null);
        var markerRes = CategoryLayoutAnalyzer.analyze(
                CategoryLayoutBridge.toModuleRequest(verifyMarker), world);
        var markerPanel = CategoryLayoutBridge.toPanelResult(
                verifyMarker, markerRes, UUID.randomUUID());
        assertTrue(markerPanel.bindings().isEmpty());
        assertTrue(markerPanel.scan().slices().stream().noneMatch(s -> s.reason().isEmpty()));
    }

    @Test
    void savesSingleContainerMarkerEqualsStorageInAutoMode(@TempDir Path dir) {
        var area = new AreaBounds(0, 64, 0, 0, 64, 0);
        var autoOptions = new CategoryZoneOptions("single", "auto", "bulk", "inside-box", "",
                false, "", 27);
        var world = new CategoryWorldObservation(new BlockPos(0, 64, 0),
                new BlockPos(0, 64, 0), Identifier.parse("minecraft:overworld"), 4.5,
                List.of(new ObservedBlock(new BlockPos(0, 64, 0),
                        Identifier.parse("minecraft:barrel"),
                        BlockKind.BARREL, Direction.NORTH, null, 0, false, false, true, true,
                        false, false)),
                List.of(new MarkerObservation(new BlockPos(0, 64, 0),
                        Identifier.parse("minecraft:stone"),
                        MarkerSource.CONTAINER_CONTENTS, 0)), Map.of(), List.of(), null, Map.of());
        var store = new ConfigStore(dir.resolve("single-barrel.json"));
        store.loadOrReset();
        var service = new V2ControlServiceImpl(store, List::of);
        service.setCategoryScanner(req -> {
            var res = CategoryLayoutAnalyzer.analyze(
                    CategoryLayoutBridge.toModuleRequest(req), world);
            return CategoryLayoutBridge.toPanelResult(req, res, UUID.randomUUID());
        });
        var preview = service.scanCategoryZone(area, null, autoOptions);
        var bindingReq = new CategoryBindingRequest(0, 64, 0, 0, 64, 0,
                0, 64, 0, 0, 64, 0, "MARKER_CONTAINER_CONTENTS", List.of(), List.of());
        var created = service.createCategoryZone(new CategoryZoneRequest(
                "单木桶分类区", List.of(bindingReq), null, autoOptions, area, preview.scan()));
        assertEquals(1, created.categoryZones().getFirst().bindings().size());
        assertEquals("MARKER_CONTAINER_CONTENTS",
                created.categoryZones().getFirst().bindings().getFirst().ruleId());
    }

    @Test
    void rejectsContainerOutsideBothMarkerAndStorageAreas() {
        var area = new AreaBounds(-4, -60, 19, 0, -57, 22);
        var autoOptions = new CategoryZoneOptions("single", "auto", "bulk", "inside-box", "",
                false, "", 27);
        var world = fiveSliceFourDoubleChestWorld();
        var previewReq = new CategoryScanRequest(area, null, autoOptions, false, null);
        var previewPanel = CategoryLayoutBridge.toPanelResult(previewReq,
                CategoryLayoutAnalyzer.analyze(
                        CategoryLayoutBridge.toModuleRequest(previewReq), world),
                UUID.randomUUID());
        var base = previewPanel.scan().templates().getFirst();
        var incomplete = new CategoryBindingDefinition(base.id(),
                new AreaBounds(-4, -60, 19, -4, -60, 19),
                new AreaBounds(-4, -59, 21, -4, -57, 22),
                base.ruleId(), List.of(), List.of(), null, base.storagePolicy(), false,
                base.name(), false, autoOptions, base.standingPlan());
        var brokenScan = previewPanel.scan().withTemplates(List.of(incomplete));
        assertThrows(IllegalArgumentException.class,
                () -> SavedCategoryLayout.savedBindings(brokenScan));
    }

    private static CategoryWorldObservation fiveSliceFourDoubleChestWorld() {
        List<ObservedBlock> blocks = new ArrayList<>();
        for (int x = -4; x <= 0; x++) {
            blocks.add(new ObservedBlock(new BlockPos(x, -60, 19),
                    Identifier.parse("minecraft:white_stained_glass"),
                    BlockKind.GLASS, Direction.NORTH, null, 0, false, false, true, true,
                    false, false));
            blocks.add(new ObservedBlock(new BlockPos(x, -60, 20),
                    Identifier.parse("minecraft:birch_trapdoor"),
                    BlockKind.DIRECT, Direction.SOUTH, null, 2, true, false, false, false,
                    false, false));
            for (int y = -60; y <= -57; y++) {
                blocks.add(new ObservedBlock(new BlockPos(x, y, 21),
                        Identifier.parse("minecraft:chest"),
                        BlockKind.CHEST, Direction.EAST, new BlockPos(x, y, 22), 1, false,
                        false, true, true, false, false));
            }
        }
        return new CategoryWorldObservation(new BlockPos(-4, -60, 19), new BlockPos(0, -57, 22),
                Identifier.parse("minecraft:overworld"), 4.5, blocks, List.of(), Map.of(),
                List.of(), null, Map.of());
    }
}


