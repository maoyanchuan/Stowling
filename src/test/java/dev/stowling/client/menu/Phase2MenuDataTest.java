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
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.control.CoordinateRequest;
import dev.stowling.v2.control.RegionRequest;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.RegionStorageMode;
import dev.stowling.v2.runtime.TaskRunManager;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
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
