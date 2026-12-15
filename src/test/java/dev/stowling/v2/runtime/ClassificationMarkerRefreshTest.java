package dev.stowling.v2.runtime;

import static dev.stowling.v2.scan.CategoryScanEngineTest.OPTIONS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import dev.stowling.automation.CategoryZoneResult;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.control.V2ControlServiceImpl;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.AutoClassifyAreaDefinition;
import dev.stowling.v2.model.AutoClassifyDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.runtime.modules.StandardTaskModuleFactories;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import dev.stowling.v2.scan.CategoryScanDefinition;
import dev.stowling.v2.scan.CategoryScanEngine;
import dev.stowling.v2.scan.CategoryScanEngineTest;
import dev.stowling.v2.scan.CategoryScanSnapshot;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class ClassificationMarkerRefreshTest {
    @TempDir Path directory;
    private final CategoryScanSnapshot world = CategoryScanEngineTest.world(-1, -1);
    private final List<CategoryZoneDefinition> resolved = new ArrayList<>();
    private int reads;
    private ConfigStore store;
    private TaskRunManager manager;

    @ParameterizedTest
    @EnumSource(value = AutoClassifyDefinition.Kind.class, names = {"CLASSIFICATION", "COMBINED"})
    void eachRunReadsOnceAndUsesRecoveredBindingsImmediately(AutoClassifyDefinition.Kind kind) throws Exception {
        var zone = scanZone("before-task");
        connect(zone, () -> world);
        var initial = store.read();
        classify(zone, kind);
        var updated = new ConfigStore(directory.resolve("config.json")).read();
        var persisted = updated.config().categoryZones().getFirst();
        assertNotEquals(initial.revision(), updated.revision());
        assertEquals(10, persisted.bindings().size());
        assertTrue(persisted.scan().slices().get(2).reason().isEmpty());
        assertEquals(List.of(persisted, persisted), resolved);
        assertEquals(1, reads);

        var path = directory.resolve("config.json");
        Files.setLastModifiedTime(path, FileTime.fromMillis(100000));
        var timestamp = Files.getLastModifiedTime(path);
        classify(zone, kind);
        assertEquals(2, reads);
        assertEquals(List.of(persisted, persisted, persisted, persisted), resolved);
        assertEquals(updated.revision(), store.read().revision());
        assertEquals(timestamp, Files.getLastModifiedTime(path));
    }

    @ParameterizedTest
    @ValueSource(strings = {"unloaded", "no-world", "wrong-dimension", "empty", "read-failure"})
    void failedRefreshKeepsSavedBindingsInTheRunningTask(String condition) {
        var zone = scanZone("before-task");
        connect(zone, () -> switch (condition) {
            case "no-world" -> throw new IllegalArgumentException("当前没有可扫描的游戏世界");
            case "unloaded" -> throw new IllegalArgumentException("选区未完整加载");
            case "wrong-dimension" -> new CategoryScanSnapshot(world.area(), "minecraft:the_end",
                    world.blocks(), world.markers(), world.markerAnchors(), world.frames());
            case "empty" -> new CategoryScanSnapshot(world.area(), world.dimension(), List.of(), List.of());
            default -> throw new IllegalStateException("现场读取失败");
        });
        var original = store.read();
        var run = classify(zone, AutoClassifyDefinition.Kind.CLASSIFICATION);
        assertEquals(1, reads);
        assertEquals(List.of(zone, zone), resolved);
        assertEquals(original, new ConfigStore(directory.resolve("config.json")).read());
        assertTrue(manager.diagnostics().readRun(run).events().stream().anyMatch(event ->
                event.kind().equals("WARN") && event.details().contains("沿用已保存绑定")));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void manualResourcesNeverRequestAnAutomaticObservation(boolean scanned) {
        var scannedZone = scanZone("manual");
        var zone = scanned ? scannedZone : new CategoryZoneDefinition(UUID.randomUUID(), "Manual",
                List.of(scannedZone.bindings().getFirst()));
        connect(zone, () -> world);
        var revision = store.read().revision();
        classify(zone, AutoClassifyDefinition.Kind.CLASSIFICATION);
        assertEquals(0, reads);
        assertEquals(List.of(zone, zone), resolved);
        assertEquals(revision, store.read().revision());
    }

    @Test
    void unavailableTargetDoesNotPreventTheNextTargetFromUpdating() {
        var second = scanZone("before-task");
        var firstWorld = CategoryScanEngineTest.displayedChestWorld();
        var firstScan = CategoryScanEngine.preview(firstWorld, OPTIONS).scan();
        var first = new CategoryZoneDefinition(UUID.randomUUID(), "First", CategoryScanEngine.savedBindings(firstScan),
                null, OPTIONS, firstWorld.area(), withMode(firstScan, "before-task"));
        var targets = List.of(first, second);
        var requests = new ArrayList<AreaBounds>();
        connect(targets, area -> {
            requests.add(area);
            if (area.equals(firstWorld.area())) throw new IllegalArgumentException("选区未完整加载");
            return world;
        });
        classify(targets, AutoClassifyDefinition.Kind.CLASSIFICATION);
        var zones = new ConfigStore(directory.resolve("config.json")).read().config().categoryZones();
        assertEquals(first, zones.getFirst());
        assertEquals(10, zones.getLast().bindings().size());
        assertEquals(List.of(firstWorld.area(), world.area()), requests);
        assertEquals(List.of(first, first, zones.getLast(), zones.getLast()), resolved);
    }

    @Test
    void unrelatedTaskUsingTheSameResolverNeverRefreshes() {
        var zone = scanZone("before-task");
        connect(zone, () -> world);
        var task = new TaskDefinition(UUID.randomUUID(), "Other", List.of(resolve(zone)));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(task),
                List.of(), List.of(zone));
        manager.startOnce(task, config);
        manager.tick();
        assertEquals(List.of(zone), resolved);
        assertEquals(0, reads);
    }

    @Test
    void automaticRefreshRetainsSelectedCellAndSuppressesOtherSupportsOnReopen() throws Exception {
        var saved = scanZone("before-task");
        var assignment = new dev.stowling.v2.model.SupportBlockAssignment("minecraft:stone",
                world.dimension(), new BlockPosition(3, 64, 3));
        var zone = new CategoryZoneDefinition(saved.id(), saved.name(), saved.bindings(), null,
                OPTIONS, world.area(), saved.scan(), List.of(assignment));
        connect(zone, () -> world);
        classify(zone, AutoClassifyDefinition.Kind.CLASSIFICATION);
        var reopened = new ConfigStore(directory.resolve("config.json")).read().config().categoryZones().getFirst();
        assertEquals(List.of(assignment), reopened.supportBlockAssignments());
        assertEquals(List.of(reopened, reopened), resolved);
        var destinations = dev.stowling.client.automation.MinecraftCategoryZoneResolverTest.resolveObserved(
                reopened, world, null).categories().get("minecraft:stone");
        assertEquals(List.of(new BlockPosition(3, 64, 1)),
                destinations.stream().map(dev.stowling.automation.ContainerTarget::position).toList());
    }

    private CategoryZoneDefinition scanZone(String mode) {
        var mother = CategoryScanEngine.preview(world, OPTIONS).scan();
        var scan = withMode(mother, mode);
        // The third slice has a chest but no display. It can become valid on the next run.
        var emptyDisplay = new CategoryScanSnapshot(world.area(), world.dimension(),
                world.blocks().stream().filter(b -> b.position().x() != 2 || b.container()).toList(),
                world.markers().stream().filter(m -> m.position().x() != 2).toList(),
                world.markerAnchors(), world.frames());
        var saved = CategoryScanEngine.evaluate(emptyDisplay, scan, OPTIONS);
        assertEquals(9, saved.bindings().size());
        return new CategoryZoneDefinition(UUID.randomUUID(), "Scan", saved.bindings(), null,
                OPTIONS, world.area(), saved.scan());
    }

    private static CategoryScanDefinition withMode(CategoryScanDefinition scan, String mode) {
        var gson = new Gson();
        var json = gson.toJsonTree(scan).getAsJsonObject();
        json.addProperty("markerRefreshMode", mode);
        return gson.fromJson(json, CategoryScanDefinition.class);
    }

    private void connect(CategoryZoneDefinition zone, Supplier<CategoryScanSnapshot> observation) {
        connect(List.of(zone), area -> observation.get());
    }

    private void connect(List<CategoryZoneDefinition> zones, Function<AreaBounds, CategoryScanSnapshot> observation) {
        store = new ConfigStore(directory.resolve("config.json"));
        store.save(store.loadOrReset().revision(), new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION,
                List.of(), List.of(), List.of(), zones));
        var navigation = new NavigationPort() {
            public NavigationStatus start(BlockPosition target) { throw new AssertionError(); }
            public NavigationStatus status(BlockPosition target) { throw new AssertionError(); }
            public void cancel() {}
        };
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(navigation);
        var registry = new TaskModuleRuntimeRegistry(navigation, ports.droppedItems(), ports.containerRegions(),
                ports.containerTransfers(), ports.containerWithdrawals(), (resource, types, volume) -> {
                    resolved.add(resource);
                    return CategoryZoneResult.success(Map.of());
                }, StandardTaskModuleFactories.create());
        manager = new TaskRunManager(navigation, registry);
        new V2ControlServiceImpl(store, manager, List::of).withCategoryScanner((area, dimension) -> {
            reads++;
            assertEquals(zones.stream().filter(zone -> zone.scan().area().equals(area))
                    .findFirst().orElseThrow().scan().dimension(), dimension);
            return observation.apply(area);
        }, Map.of());
    }

    private UUID classify(CategoryZoneDefinition zone, AutoClassifyDefinition.Kind kind) {
        return classify(List.of(zone), kind);
    }

    private UUID classify(List<CategoryZoneDefinition> zones, AutoClassifyDefinition.Kind kind) {
        var targets = zones.stream().map(zone -> new AutoClassifyAreaDefinition("category-zone:" + zone.id())).toList();
        var settings = new AutoClassifyDefinition(UUID.randomUUID(), "Classification", false, false, true,
                "coordinate:" + UUID.randomUUID(), null, "region:" + UUID.randomUUID(),
                targets, TaskPriority.NORMAL,
                false, null, null, null, null, kind, null);
        var task = new TaskDefinition(settings.classificationTaskId(), settings.name(),
                zones.stream().flatMap(zone -> java.util.stream.Stream.of(resolve(zone), resolve(zone))).toList());
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(task),
                List.of(), zones, List.of(), List.of(), List.of(settings));
        var run = manager.startOnce(task, config);
        manager.tick();
        var finished = manager.runs().stream().filter(item -> item.runId().equals(run.runId())).findFirst().orElseThrow();
        assertEquals(TaskRunState.SUCCEEDED, finished.state(), finished.message());
        return run.runId();
    }

    private static TaskStep resolve(CategoryZoneDefinition zone) {
        return TaskStep.action(UUID.randomUUID(), ConfigValidator.RESOLVE_CONTAINER_CATEGORIES, Map.of(
                ConfigValidator.CATEGORY_ZONE_REF, "category-zone:" + zone.id(),
                ConfigValidator.ALLOW_EMPTY_CONTAINER_SCAN, "true"));
    }
}
