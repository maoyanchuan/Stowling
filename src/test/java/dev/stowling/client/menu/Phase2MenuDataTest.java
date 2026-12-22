package dev.stowling.client.menu;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.client.menu.LocationMenuData.KindFilter;
import dev.stowling.domain.BlockPosition;
import dev.stowling.inventory.WarehouseInventory;
import dev.stowling.inventory.WarehouseInventory.Area;
import dev.stowling.inventory.WarehouseInventory.Container;
import dev.stowling.inventory.WarehouseInventory.Entry;
import dev.stowling.schedule.StopOutcome;
import dev.stowling.v2.category.CategoryMarker;
import dev.stowling.v2.category.CategoryMarkerSource;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.control.CategoryZoneRequest;
import dev.stowling.v2.control.CategoryZoneUpdateRequest;
import dev.stowling.v2.control.CoordinateRequest;
import dev.stowling.v2.control.RegionRequest;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.runtime.TaskRunManager;
import dev.stowling.v2.scan.CategoryScanBlock;
import dev.stowling.v2.scan.CategoryScanSnapshot;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class Phase2MenuDataTest {
    @TempDir Path directory;

    private V2ControlServiceImpl controls() {
        var store = new ConfigStore(directory.resolve("phase2.json"));
        store.loadOrReset();
        var runs = new TaskRunManager(new NavigationPort() {
            public NavigationStatus start(BlockPosition target) {
                return NavigationStatus.NAVIGATING;
            }

            public NavigationStatus status(BlockPosition target) {
                return NavigationStatus.NAVIGATING;
            }

            public void cancel() {
                // No game client in this test.
            }

            public StopOutcome requestStop() {
                return StopOutcome.CLEAN;
            }
        });
        return new V2ControlServiceImpl(store, runs, List::of);
    }

    @Test
    void parsesF3ISetblockAndPlainCoordinateTriples() {
        assertArrayEquals(new int[] {-12, 64, 305},
                MenuItems.parseCoordinateTriple(
                        "/setblock -12 64 305 minecraft:chest[facing=north]{Items:[{Slot:0b}]}"));
        assertArrayEquals(new int[] {10, -40, 20},
                MenuItems.parseCoordinateTriple("10, -40, 20"));
        assertNull(MenuItems.parseCoordinateTriple("10 20"));
        assertNull(MenuItems.parseCoordinateTriple("10 20.5 30"));
        assertNull(MenuItems.parseCoordinateTriple("/setblock nope 64 0 minecraft:stone"));
    }

    @Test
    void aggregatesAndFiltersWarehouseInventoryByAreaAndQuery() {
        var area = new Area("region:1", "主仓", "minecraft:overworld",
                List.of(new AreaBounds(0, 60, 0, 10, 70, 10)), "主仓", List.of());
        var c1 = new Container("c1", "箱1", "minecraft:overworld",
                List.of(new BlockPosition(2, 64, 2)), Instant.now(), 54, 10, 1, 1, 0,
                List.of(new Entry("k1", "minecraft:stone", "石头", 64, 1728, 64, "", 1)),
                List.of());
        var c2 = new Container("c2", "箱2", "minecraft:overworld",
                List.of(new BlockPosition(50, 64, 50)), Instant.now(), 54, 5, 0, 0, 1,
                List.of(new Entry("k1", "minecraft:stone", "石头", 32, 0, 64, "", 0),
                        new Entry("k2", "minecraft:dirt", "泥土", 128, 0, 64, "", 0)),
                List.of());
        var snapshot = new WarehouseInventory("OK", "ok", "minecraft:overworld",
                Instant.now(), List.of(c1, c2), List.of(area));

        var all = StorageMenuData.summarize(snapshot, "", "");
        assertEquals(2, all.itemCount());
        assertEquals(2, all.containerCount());
        assertEquals(1, all.fullBoxes());
        assertEquals(1, all.partialBoxes());
        assertEquals(1, all.emptyBoxes());
        assertEquals("石头", all.items().getFirst().name());
        assertEquals(1824L, all.items().getFirst().total());

        var inArea = StorageMenuData.summarize(snapshot, "region:1", "stone");
        assertEquals(1, inArea.itemCount());
        assertEquals(1, inArea.containerCount());
        assertEquals(1792L, inArea.items().getFirst().total());
        assertEquals("主仓", inArea.items().getFirst().locations().getFirst().partition());
    }

    private static CategoryScanSnapshot doubleChests(AreaBounds area) {
        var blocks = new ArrayList<CategoryScanBlock>();
        var markers = new ArrayList<CategoryMarker>();
        var frames = new ArrayList<CategoryScanSnapshot.Frame>();
        for (int x : List.of(area.minX(), area.maxX())) {
            var frame = new BlockPosition(x, -60, 3);
            var support = new BlockPosition(x, -61, 3);
            String item = x == area.minX() ? "minecraft:stone" : "minecraft:cobblestone";
            blocks.add(new CategoryScanBlock(new BlockPosition(x, -60, 1), "minecraft:chest",
                    "chest", "east", new BlockPosition(x, -60, 2), 1, false));
            blocks.add(new CategoryScanBlock(frame, "minecraft:item_frame", "checker", "up",
                    null, 0, false, support));
            markers.add(new CategoryMarker(frame, item, CategoryMarkerSource.ITEM_FRAME, -1));
            frames.add(new CategoryScanSnapshot.Frame(frame, support, item));
        }
        return new CategoryScanSnapshot(area, "minecraft:overworld", blocks, markers, Map.of(), frames);
    }

    @Test
    void savesEditsAndCopiesScannedDoubleChestsAcrossAnEmptyColumn() {
        var area = new AreaBounds(4, -60, 1, 6, -60, 3);
        var service = controls().withCategoryScanner(Phase2MenuDataTest::doubleChests);
        var options = LocationMenuData.defaultOptions();
        var policy = options.storagePolicy(StoragePolicy.DEFAULT);
        var preview = service.scanCategoryZone(area, null, options);
        var confirmed = service.scanCategoryZone(area, preview.scan(), options);
        assertEquals(2, confirmed.bindings().size());
        var requests = LocationMenuData.toBindingRequests(confirmed.bindings(), confirmed.scan(), policy);
        assertEquals(1, requests.size());
        assertEquals(2, LocationMenuData.toBindingRequests(confirmed.bindings(), null, policy).size());
        assertTrue(LocationMenuData.toBindingRequests(List.of(), confirmed.scan(), policy).isEmpty());

        var created = service.createCategoryZone(new CategoryZoneRequest(
                "test1", requests, null, options, area, confirmed.scan()));
        var zone = created.categoryZones().getFirst();
        assertEquals(2, zone.bindings().size());
        service.updateCategoryZone(zone.id(), new CategoryZoneUpdateRequest(
                created.revision(), "双箱", LocationMenuData.toBindingRequests(zone.bindings(),
                        zone.scan(), policy), null, options, area, zone.scan()));
        var directory = service.coordinateDirectory();
        var copy = LocationMenuData.copyEntry(service, directory, LocationMenuData.listEntries(directory).getFirst());
        assertEquals(1, service.coordinateDirectory().categoryZones().size());
        assertEquals(options, copy.options());
        var target = copy.area().shift(10, 0, 0);
        var layout = service.scanCategoryZone(target, null, copy.options());
        var scanned = service.scanCategoryZone(target, layout.scan(), copy.options());
        service.createCategoryZone(new CategoryZoneRequest(copy.name(),
                LocationMenuData.toBindingRequests(scanned.bindings(), scanned.scan(), policy),
                null, copy.options(), target, scanned.scan()));

        var saved = controls().coordinateDirectory().categoryZones();
        assertEquals(List.of("双箱", "双箱 副本"), saved.stream().map(z -> z.name()).toList());
        for (var result : saved) {
            assertEquals(1, result.scan().templates().size());
            int offset = result.id().equals(zone.id()) ? 0 : 10;
            assertEquals(2, result.bindings().size());
            for (int i = 0; i < 2; i++) {
                var expected = confirmed.bindings().get(i);
                var actual = result.bindings().get(i);
                assertEquals(expected.storageArea().shift(offset, 0, 0), actual.storageArea());
                assertEquals(expected.markerArea().shift(offset, 0, 0), actual.markerArea());
            }
        }
    }

    @Test
    void regionMenuShowsEffectiveModeAndCopiesBothStorageFields() {
        var service = controls();
        service.createRegion(new RegionRequest("放盒区", 0, 60, 0, 5, 65, 5, RegionStorageMode.BOX_PURE), false);
        service.createRegion(new RegionRequest("散装区", 6, 60, 0, 9, 65, 5, RegionStorageMode.NORMAL), true);
        var directory = service.coordinateDirectory();
        for (var entry : LocationMenuData.listEntries(directory)) {
            String label = entry.name().equals("放盒区") ? "普通区域" : "普通散装";
            assertTrue(entry.summary().endsWith(label), entry.summary());
            LocationMenuData.copyEntry(service, directory, entry);
        }
        var saved = controls().coordinateDirectory().regions();
        assertEquals(4, saved.size());
        for (var original : directory.regions()) {
            var copy = saved.stream().filter(r -> r.name().equals(original.name() + " 副本")).findFirst().orElseThrow();
            assertEquals(original.storageEnabled(), copy.storageEnabled());
            assertEquals(original.storageMode(), copy.storageMode());
        }
    }

    @Test
    void listsFiltersAndCopiesSavedLocationsAndFolders() {
        var controls = controls();
        var dir = controls.coordinateDirectory();
        var folderId = UUID.randomUUID();
        dir = controls.editCoordinateDirectory(dir.revision(),
                catalog -> catalog.editFolder(folderId, "仓库"));
        var pointRes = controls.createCoordinate(new CoordinateRequest(
                "入口点", 1, 64, 2, "minecraft:overworld", 8));
        var pointId = pointRes.coordinates().getFirst().id();
        controls.placeCoordinateBookmark(pointRes.revision(), "coordinate:" + pointId,
                folderId, null);
        controls.createRegion(new RegionRequest(
                "缓存区", 0, 60, 0, 5, 65, 5, RegionStorageMode.BOX_MIXED));

        var loaded = controls.coordinateDirectory();
        var entries = LocationMenuData.listEntries(loaded);
        assertEquals(2, entries.size());
        var pointEntry = entries.stream()
                .filter(e -> e.kind() == KindFilter.POINT).findFirst().orElseThrow();
        assertEquals("仓库", pointEntry.folderName());
        assertTrue(pointEntry.matches(KindFilter.POINT, "入口"));

        LocationMenuData.copyEntry(controls, loaded, pointEntry);
        var afterCopy = LocationMenuData.listEntries(controls.coordinateDirectory());
        assertEquals(3, afterCopy.size());
        assertTrue(afterCopy.stream().anyMatch(e -> e.name().equals("入口点 副本")
                && e.folderName().equals("仓库")));
    }
}
