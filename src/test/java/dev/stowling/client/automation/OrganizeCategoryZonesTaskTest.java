package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CoordinateCatalog;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePolicy;
import dev.stowling.v2.model.TaskAreaSelection;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskFolderDefinition;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.runtime.TaskRunManager;
import dev.stowling.v2.runtime.TaskRunSnapshot;
import dev.stowling.v2.runtime.TaskRunState;
import dev.stowling.v2.runtime.modules.PickupScan;
import dev.stowling.v2.runtime.modules.StandardTaskModuleFactories;
import dev.stowling.v2.runtime.modules.StorageAutomationPort;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import net.minecraft.core.BlockPos;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class OrganizeCategoryZonesTaskTest {
    private final StoragePolicy policy = new StoragePolicy(StorageMode.MIXED, 50, true, null,
            true, 27, null, false, "fixed-loose");
    private final AreaBounds feet = area(8, 8);
    private final CategoryZoneDefinition zone = new CategoryZoneDefinition(UUID.randomUUID(), "石材",
            List.of(new CategoryBindingDefinition(UUID.randomUUID(), area(0, 0), area(1, 4),
                    ContainerContentsCategoryRule.ID, List.of(), List.of(), feet, policy, false, "石材")));
    private final RegionDefinition overflow = new RegionDefinition(UUID.randomUUID(), "溢出", 9, 64, 0, 9, 64, 0);
    private final RegionDefinition empty = new RegionDefinition(UUID.randomUUID(), "空盒", 10, 64, 0, 10, 64, 0);
    private int calls;
    private boolean failScan;
    private boolean sharedReceivers;
    private boolean stopped;
    private TaskModuleResult outcome = TaskModuleResult.succeeded("已整理 1 个箱子");

    @BeforeAll static void setup() { MinecraftTestBootstrap.initialize(); }

    private static AreaBounds area(int a, int b) { return new AreaBounds(a, 64, 0, b, 64, 0); }

    private static ContainerTarget chest(int x) {
        return new ContainerTarget(new BlockPosition(x, 64, 0), "minecraft:chest");
    }

    private static WorldScanResult.BlockHit hit(int x, int partner) {
        return new WorldScanResult.BlockHit("minecraft:chest", new BlockPos(x, 64, 0), null,
                new BlockPos(partner, 64, 0), Map.of());
    }

    private TaskRunSnapshot run(boolean cancel) {
        var nav = new NavigationPort() {
            public NavigationStatus start(BlockPosition p) { throw new AssertionError(); }
            public NavigationStatus status(BlockPosition p) { throw new AssertionError(); }
            public void cancel() {}
        };
        var base = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        var registry = new TaskModuleRuntimeRegistry(nav, base.droppedItems(),
                (region, types, max) -> ContainerScanResult.success(List.of(chest(0), chest(2),
                        chest(sharedReceivers ? 10 : region.firstX()))),
                base.containerTransfers(), base.containerWithdrawals(), base.containerInspections(),
                base.categoryMarkerCache(), base.foodConsumption(), base.categoryZones(), StandardTaskModuleFactories.create());
        registry.setPickupScan(new PickupScan() {
            public WorldScanResult containers(RegionDefinition region, String dimension) {
                if (failScan) return new WorldScanResult("区块尚未加载", List.of(), List.of());
                return new WorldScanResult("", List.of(hit(1, 0), hit(2, 3), hit(3, 2)), List.of());
            }
        });
        registry.setStorageAutomation(new StorageAutomationPort() {
            public TaskModuleExecutor organize(TaskExecutionContext context, List<ContainerTarget> targets,
                    List<ContainerTarget> excess, List<ContainerTarget> shells) {
                calls++;
                assertEquals(1, targets.size());
                var box = targets.getFirst();
                assertEquals(2, box.position().x());
                assertEquals(policy, box.storagePolicy());
                assertEquals(feet, box.standingArea());
                assertTrue(box.classificationStanding());
                assertEquals(sharedReceivers ? List.of() : List.of(chest(9)), excess);
                assertEquals(List.of(chest(10)), shells);
                return new TaskModuleExecutor() {
                    public TaskModuleResult start() { return TaskModuleResult.running("整理中"); }
                    public TaskModuleResult tick() { return outcome; }
                    public void cancel() { stopped = true; }
                };
            }
            public TaskModuleExecutor deposit(TaskExecutionContext ctx, ContainerTarget target, Map<String, Integer> items) {
                throw new AssertionError();
            }
            public TaskModuleExecutor cleanup(TaskExecutionContext ctx) { throw new AssertionError(); }
        });
        var step = TaskStep.action(UUID.randomUUID(), TaskDefinition.ORGANIZE_ZONES, Map.of(
                "allZones", "true", "overflowRef", "region:" + overflow.id(), "emptyBoxRef", "region:" + empty.id()));
        var task = new TaskDefinition(UUID.randomUUID(), "整理分类区", List.of(step));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(task),
                List.of(overflow, empty), List.of(zone), List.of());
        ConfigValidator.requireValid(config);
        var manager = new TaskRunManager(nav, registry);
        var id = manager.start(task, config, null).runId();
        for (int i = 0; i < 30 && manager.busy(); i++) {
            manager.tick();
            if (cancel && calls > 0 && !stopped) manager.cancel(id);
        }
        assertFalse(manager.busy());
        return manager.runs().stream().filter(r -> r.runId().equals(id)).findFirst().orElseThrow();
    }

    @Test void delegatesOneCompleteBatchAndRetainsTheSummary() {
        var result = run(false);
        assertEquals(TaskRunState.SUCCEEDED, result.state(), result.message());
        assertEquals(1, calls);
        assertEquals(outcome.message(), result.message());
    }

    @Test void unloadedStorageDoesNotStartOrganization() {
        failScan = true;
        var result = run(false);
        assertEquals(TaskRunState.FAILED, result.state());
        assertTrue(result.message().contains("区块尚未加载"));
        assertEquals(0, calls);
    }

    @Test void overlappingReceiverRangesDoNotMixOverflowWithEmptyBoxes() {
        sharedReceivers = true;
        var result = run(false);
        assertEquals(TaskRunState.FAILED, result.state());
        assertTrue(result.message().contains("溢出区没有独立可用的接收箱"));
        assertEquals(1, calls);
    }

    @Test void propagatesStopToOrganization() {
        assertEquals(TaskRunState.CANCELLED, run(true).state());
        assertTrue(stopped);
    }

    @Test void uncertainItemsStopTheRun() {
        outcome = TaskModuleResult.unconfirmed("核对箱子", Map.of("minecraft:stone", 2));
        var result = run(false);
        assertEquals(TaskRunState.FAILED, result.state());
        assertEquals(outcome.message(), result.message());
        assertEquals(1, calls);
    }

    @Test void allZonesFollowsDirectoryOrderAndIncludesNewZones() {
        var another = new CategoryZoneDefinition(UUID.randomUUID(), "新区域", zone.bindings());
        var latest = new CategoryZoneDefinition(UUID.randomUUID(), "新区域二", zone.bindings());
        var catalog = new CoordinateCatalog(List.of(), List.of(), Map.of(),
                List.of("category-zone:" + another.id(), "category-zone:" + zone.id()));
        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), List.of(), List.of(),
                List.of(zone, another, latest), List.of()).withCoordinateCatalog(catalog);
        var step = TaskStep.action(UUID.randomUUID(), TaskDefinition.ORGANIZE_ZONES, Map.of("allZones", "true"));
        var resolved = new TaskAreaSelection(config).resolve(step);
        assertEquals(List.of(another.id(), zone.id(), latest.id()),
                TaskAreaSelection.references(resolved).stream().map(ref -> ref.uuid()).toList());
        assertEquals(Map.of("allZones", "true"), step.parameters());
    }

    @Test void folderUsesCurrentOrderAndNeverFallsBackToEverything() {
        var folder = UUID.randomUUID();
        String first = "category-zone:" + zone.id();
        String second = "category-zone:" + UUID.randomUUID();
        var catalog = new CoordinateCatalog(List.of(new TaskFolderDefinition(folder, "选区")), List.of(),
                Map.of(first, folder, second, folder), List.of(second, first));
        var selection = new TaskAreaSelection(AppConfig.empty().withCoordinateCatalog(catalog));
        var step = TaskStep.action(UUID.randomUUID(), TaskDefinition.ORGANIZE_ZONES,
                Map.of("targetRefs", "[\"folder:" + folder + "\",\"" + first + "\"]"));
        assertEquals("[\"" + second + "\",\"" + first + "\"]", selection.resolve(step).parameters().get("targetRefs"));
        var onlyFolder = TaskStep.action(UUID.randomUUID(), TaskDefinition.ORGANIZE_ZONES,
                Map.of("targetRefs", "[\"folder:" + folder + "\"]"));
        var moved = new TaskAreaSelection(AppConfig.empty().withCoordinateCatalog(
                catalog.move(first, null).move(second, null)));
        assertThrows(IllegalArgumentException.class, () -> moved.resolve(onlyFolder));
    }
}
