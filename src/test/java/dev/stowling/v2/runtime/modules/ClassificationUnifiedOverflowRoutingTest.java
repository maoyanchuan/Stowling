package dev.stowling.v2.runtime.modules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.Gson;
import dev.stowling.automation.ClassificationRemainderPlan;
import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.config.ConfigStore;
import dev.stowling.v2.config.ConfigValidator;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.AutoClassifyAreaDefinition;
import dev.stowling.v2.model.AutoClassifyDefinition;
import dev.stowling.v2.model.AutoClassifyDefinition.Kind;
import dev.stowling.v2.model.AutoClassifyTaskFactory;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CategoryZoneOptions;
import dev.stowling.v2.model.ClassificationRemainderPolicy;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.ResourceReference;
import dev.stowling.v2.model.TaskCleanupRouting;
import dev.stowling.v2.model.TaskFlowNormalizer;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.model.TaskStep;
import dev.stowling.v2.model.UnstackableZoneRouting;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ClassificationUnifiedOverflowRoutingTest {
    @TempDir
    Path directory;

    @Test
    void switchOffPreservesMainlineStepsAndSwitchOnGeneratesUnifiedOverflowSteps() throws Exception {
        var source = new RegionDefinition(UUID.randomUUID(), "Source", 0, 64, 0, 1, 64, 0);
        var unclassifiable = new RegionDefinition(UUID.randomUUID(), "OldUnclassifiable",
                10, 64, 0, 11, 64, 0);
        var warehouse = new RegionDefinition(UUID.randomUUID(), "RobotWarehouse",
                20, 64, 0, 21, 64, 0);
        var totalOverflow = new RegionDefinition(UUID.randomUUID(), "TotalOverflow",
                30, 64, 0, 31, 64, 0);
        var zone = unstackableZone("");
        var remainders = new ClassificationRemainderPolicy(
                true, "region:" + unclassifiable.id(),
                true, "region:" + totalOverflow.id(),
                true);

        var mainline = classificationDefinition(source, zone, warehouse, remainders, false);
        assertFalse(mainline.unifiedOverflowRoutingEnabled());
        var mainlineTasks = AutoClassifyTaskFactory.tasks(mainline, List.of());
        var mainlineSteps = mainlineTasks.getFirst().steps();
        var mainlineUnstackable = mainlineSteps.stream()
                .filter(step -> UnstackableZoneRouting.MODULE.equals(step.moduleId()))
                .findFirst().orElseThrow();
        assertNull(mainlineUnstackable.parameters().get(UnstackableZoneRouting.RELEASE_UNSTORED));
        assertTrue(mainlineSteps.stream().anyMatch(step ->
                ClassificationRemainderPolicy.MODULE.equals(step.moduleId())
                        && ClassificationRemainderPolicy.UNCLASSIFIABLE.equals(
                                step.parameters().get(ClassificationRemainderPolicy.KIND))));
        assertTrue(mainlineSteps.stream().anyMatch(step ->
                ClassificationRemainderPolicy.MODULE.equals(step.moduleId())
                        && ClassificationRemainderPolicy.OVERFLOW.equals(
                                step.parameters().get(ClassificationRemainderPolicy.KIND))));

        var unified = classificationDefinition(source, zone, warehouse, remainders, true);
        assertTrue(unified.unifiedOverflowRoutingEnabled());
        var unifiedTasks = AutoClassifyTaskFactory.tasks(unified, List.of());
        var unifiedSteps = unifiedTasks.getFirst().steps();
        var unifiedUnstackable = unifiedSteps.stream()
                .filter(step -> UnstackableZoneRouting.MODULE.equals(step.moduleId()))
                .findFirst().orElseThrow();
        assertEquals("true", unifiedUnstackable.parameters()
                .get(UnstackableZoneRouting.RELEASE_UNSTORED));
        assertFalse(unifiedSteps.stream().anyMatch(step ->
                ClassificationRemainderPolicy.MODULE.equals(step.moduleId())
                        && ClassificationRemainderPolicy.UNCLASSIFIABLE.equals(
                                step.parameters().get(ClassificationRemainderPolicy.KIND))));
        int robotIndex = indexOf(unifiedSteps, ConfigValidator.ROBOT_WAREHOUSE);
        int overflowIndex = indexOf(unifiedSteps, ClassificationRemainderPolicy.MODULE);
        assertTrue(robotIndex >= 0 && overflowIndex > robotIndex);
        var robotStep = unifiedSteps.get(robotIndex);
        assertEquals("true", robotStep.parameters()
                .get(ClassificationRemainderPolicy.TOTAL_OVERFLOW_FOLLOWS));
        var overflowStep = unifiedSteps.get(overflowIndex);
        assertEquals(ClassificationRemainderPolicy.OVERFLOW_AND_UNCLASSIFIABLE,
                overflowStep.parameters().get(ClassificationRemainderPolicy.KIND));
        assertEquals("true", overflowStep.parameters()
                .get(ClassificationRemainderPolicy.OVERFLOW_PACKING_ENABLED));

        var cleanupRouting = TaskCleanupRouting.fromSteps(unifiedSteps);
        assertEquals("region:" + warehouse.id(), cleanupRouting.robotWarehouse().encode());
        assertEquals("region:" + totalOverflow.id(), cleanupRouting.overflowDestination().encode());
        assertTrue(cleanupRouting.overflowPackingEnabled());

        var config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(), unifiedTasks,
                List.of(source, unclassifiable, warehouse, totalOverflow), List.of(zone),
                List.of(), List.of(), List.of(unified));
        ConfigValidator.requireValid(config);
        var normalized = TaskFlowNormalizer.normalize(config);
        ConfigValidator.requireValid(normalized);

        Path file = directory.resolve("unified-overflow.json");
        var store = new ConfigStore(file);
        var initial = store.loadOrReset();
        store.save(initial.revision(), config);
        var restored = new ConfigStore(file).read().config();
        assertTrue(restored.autoClassifyTasks().getFirst().unifiedOverflowRoutingEnabled());
    }

    @Test
    void remainderPlanSeparatesRobotWarehouseFromUnifiedOverflowAndUnclassifiable() {
        var fullTarget = new ContainerTarget(new BlockPosition(0, 64, 0), "minecraft:chest");
        var openTarget = new ContainerTarget(new BlockPosition(1, 64, 0), "minecraft:chest");
        Map<String, List<ContainerTarget>> routes = Map.of(
                "minecraft:dirt", List.of(),
                "minecraft:stone", List.of(fullTarget),
                "minecraft:cobblestone", List.of(openTarget)
        );
        // Robot warehouse (null kind) and mainline OVERFLOW only select classified full items.
        assertEquals(Set.of("minecraft:stone"),
                ClassificationRemainderPlan.select(routes, (String) null,
                        (target, key) -> target.equals(fullTarget)));
        assertEquals(Set.of("minecraft:stone"),
                ClassificationRemainderPlan.select(routes, ClassificationRemainderPolicy.OVERFLOW,
                        (target, key) -> target.equals(fullTarget)));
        // Mainline UNCLASSIFIABLE only selects unmatched items.
        assertEquals(Set.of("minecraft:dirt"),
                ClassificationRemainderPlan.select(routes,
                        ClassificationRemainderPolicy.UNCLASSIFIABLE,
                        (target, key) -> target.equals(fullTarget)));
        // Unified OVERFLOW_AND_UNCLASSIFIABLE selects unmatched AND classified-full items.
        assertEquals(Set.of("minecraft:dirt", "minecraft:stone"),
                ClassificationRemainderPlan.select(routes,
                        ClassificationRemainderPolicy.OVERFLOW_AND_UNCLASSIFIABLE,
                        (target, key) -> target.equals(fullTarget)));
    }

    @Test
    void unstackableZoneReleasesUnstoredRemaindersOnlyWhenDebugFlagEnabled() {
        var source = new RegionDefinition(UUID.randomUUID(), "Source", 0, 64, 0, 1, 64, 0);
        var zone = unstackableZone("");
        var cache = new ContainerTarget(new BlockPosition(0, 64, 0), "minecraft:chest");
        String sword = "minecraft:diamond_sword";

        // Mainline (releaseUnstored absent): isolates unstackable items from task-level overflow.
        var offWorkspace = new TaskRunWorkspace();
        offWorkspace.setContainerScan(ContainerScanResult.success(List.of(cache)));
        var offStep = TaskStep.action(UUID.randomUUID(), UnstackableZoneRouting.MODULE, Map.of(
                ConfigValidator.CACHE_LOCATION_REF, "region:" + source.id(),
                ConfigValidator.CATEGORY_ZONE_REF, "category-zone:" + zone.id()));
        var offResult = new UnstackableZoneRemaindersModule(
                unstackableContext(offWorkspace, source, zone, Set.of(sword), null), offStep)
                .start();
        assertEquals(TaskModuleState.SUCCEEDED, offResult.state());
        assertTrue(offWorkspace.zoneOwnsUnstackable(sword));

        // Experimental (releaseUnstored=true, unconfigured): releases remainders to task overflow.
        var onWorkspace = new TaskRunWorkspace();
        onWorkspace.setContainerScan(ContainerScanResult.success(List.of(cache)));
        var onStep = TaskStep.action(UUID.randomUUID(), UnstackableZoneRouting.MODULE, Map.of(
                ConfigValidator.CACHE_LOCATION_REF, "region:" + source.id(),
                ConfigValidator.CATEGORY_ZONE_REF, "category-zone:" + zone.id(),
                UnstackableZoneRouting.RELEASE_UNSTORED, "true"));
        var onResult = new UnstackableZoneRemaindersModule(
                unstackableContext(onWorkspace, source, zone, Set.of(sword), null), onStep)
                .start();
        assertEquals(TaskModuleState.SUCCEEDED, onResult.state());
        assertFalse(onWorkspace.zoneOwnsUnstackable(sword));
        assertTrue(onWorkspace.activeUnstackableRemainder(sword));

        // Experimental (releaseUnstored=true, destination configured): tries zone destination first
        // without locking unstored remainders out of task-level overflow.
        var destRegion = new RegionDefinition(UUID.randomUUID(), "ZoneUnclassifiable",
                40, 64, 0, 41, 64, 0);
        var configuredZone = unstackableZone("region:" + destRegion.id());
        var configuredWorkspace = new TaskRunWorkspace();
        configuredWorkspace.setContainerScan(ContainerScanResult.success(List.of(cache)));
        var routedKind = new AtomicReference<String>();
        var configuredStep = TaskStep.action(UUID.randomUUID(), UnstackableZoneRouting.MODULE,
                Map.of(
                        ConfigValidator.CACHE_LOCATION_REF, "region:" + source.id(),
                        ConfigValidator.CATEGORY_ZONE_REF, "category-zone:" + configuredZone.id(),
                        UnstackableZoneRouting.RELEASE_UNSTORED, "true"));
        var configuredResult = new UnstackableZoneRemaindersModule(
                unstackableContext(configuredWorkspace, source, configuredZone, Set.of(sword),
                        destRegion, routedKind), configuredStep).start();
        assertEquals(TaskModuleState.SUCCEEDED, configuredResult.state());
        assertEquals(UnstackableZoneRouting.KIND, routedKind.get());
        assertFalse(configuredWorkspace.zoneOwnsUnstackable(sword));
    }

    @Test
    void nonClassificationTasksIgnoreUnifiedOverflowRoutingFlag() {
        var source = new RegionDefinition(UUID.randomUUID(), "Source", 0, 64, 0, 1, 64, 0);
        var zone = unstackableZone("");
        var detectionRef = "coordinate:" + UUID.randomUUID();
        var pickup = new AutoClassifyDefinition(UUID.randomUUID(), "Pickup", false, true, false,
                detectionRef, 8, "region:" + source.id(), List.of(), TaskPriority.NORMAL, false,
                null, null, null, null, Kind.PICKUP, null, 1, 30, false, null, true, true);
        var combined = new AutoClassifyDefinition(UUID.randomUUID(), "Combined", false, true, true,
                detectionRef, 8, "region:" + source.id(),
                List.of(new AutoClassifyAreaDefinition("category-zone:" + zone.id())),
                TaskPriority.NORMAL, false, null, null, null, null, Kind.COMBINED, null, 1, 30,
                false, null, true, true);
        assertFalse(pickup.unifiedOverflowRoutingEnabled());
        assertFalse(combined.unifiedOverflowRoutingEnabled());
    }

    private static CategoryZoneDefinition unstackableZone(String overflowRef) {
        var options = new Gson().fromJson(
                "{\"scopeMode\":\"selection\",\"recognitionMode\":\"unstackable\","
                        + "\"unstackableOverflowRef\":\"" + overflowRef + "\"}",
                CategoryZoneOptions.class);
        var binding = new CategoryBindingDefinition(UUID.randomUUID(),
                new AreaBounds(0, 64, 0, 0, 64, 0),
                new AreaBounds(0, 60, 0, 0, 60, 0),
                "UNSTACKABLE_ITEMS");
        return new CategoryZoneDefinition(UUID.randomUUID(), "Unstackable",
                List.of(binding), null, options);
    }

    private static AutoClassifyDefinition classificationDefinition(
            RegionDefinition source,
            CategoryZoneDefinition zone,
            RegionDefinition warehouse,
            ClassificationRemainderPolicy remainders,
            boolean unifiedOverflowRoutingEnabled
    ) {
        return new AutoClassifyDefinition(UUID.randomUUID(), "Sort", false, false, true,
                null, null, "region:" + source.id(),
                List.of(new AutoClassifyAreaDefinition("category-zone:" + zone.id())),
                TaskPriority.NORMAL, true, null, null, "region:" + warehouse.id(), null,
                Kind.CLASSIFICATION, null, null, null, null, remainders, true,
                unifiedOverflowRoutingEnabled);
    }

    private static int indexOf(List<TaskStep> steps, String moduleId) {
        for (int index = 0; index < steps.size(); index++) {
            if (moduleId.equals(steps.get(index).moduleId())) {
                return index;
            }
        }
        return -1;
    }

    private static TaskExecutionContext unstackableContext(
            TaskRunWorkspace workspace,
            RegionDefinition source,
            CategoryZoneDefinition zone,
            Set<String> unstackableKeys,
            RegionDefinition extraRegion
    ) {
        return unstackableContext(workspace, source, zone, unstackableKeys, extraRegion, null);
    }

    private static TaskExecutionContext unstackableContext(
            TaskRunWorkspace workspace,
            RegionDefinition source,
            CategoryZoneDefinition zone,
            Set<String> unstackableKeys,
            RegionDefinition extraRegion,
            AtomicReference<String> routedKind
    ) {
        NavigationPort nav = new NavigationPort() {
            @Override
            public NavigationStatus start(BlockPosition target) {
                return NavigationStatus.ARRIVED;
            }
            @Override
            public NavigationStatus status(BlockPosition target) {
                return NavigationStatus.ARRIVED;
            }
            @Override
            public void cancel() {
            }
        };
        var base = TaskModuleRuntimeRegistry.unavailablePorts(nav);
        Map<UUID, RegionDefinition> regions = extraRegion == null
                ? Map.of(source.id(), source)
                : Map.of(source.id(), source, extraRegion.id(), extraRegion);
        var destTarget = extraRegion == null ? null : new ContainerTarget(
                new BlockPosition(extraRegion.firstX(), extraRegion.firstY(), extraRegion.firstZ()),
                "minecraft:chest");
        var regionPort = new dev.stowling.automation.ContainerRegionPort() {
            @Override
            public ContainerScanResult scan(RegionDefinition region, Set<String> types, int limit) {
                if (extraRegion != null && extraRegion.id().equals(region.id())) {
                    return ContainerScanResult.success(List.of(destTarget));
                }
                return ContainerScanResult.success(List.of());
            }
        };
        StorageAutomationPort automation = new StorageAutomationPort() {
            @Override
            public TaskModuleExecutor deposit(TaskExecutionContext context,
                    ContainerTarget target, Map<String, Integer> items) {
                throw new UnsupportedOperationException();
            }
            @Override
            public TaskModuleExecutor cleanup(TaskExecutionContext context) {
                throw new UnsupportedOperationException();
            }
            @Override
            public Set<String> unstackableItems(TaskExecutionContext context,
                    ContainerTarget cache) {
                return unstackableKeys;
            }
            @Override
            public TaskModuleExecutor routeClassificationRemainders(TaskExecutionContext context,
                    ResourceReference cache, ResourceReference destination, String kind) {
                if (routedKind != null) routedKind.set(kind);
                return new TaskModuleExecutor() {
                    @Override
                    public TaskModuleResult start() {
                        return TaskModuleResult.succeeded("zone-routed");
                    }
                    @Override
                    public TaskModuleResult tick() {
                        return start();
                    }
                    @Override
                    public void cancel() {
                    }
                };
            }
        };
        return new TaskExecutionContext(
                nav,
                base.droppedItems(),
                regionPort,
                base.containerTransfers(),
                base.containerWithdrawals(),
                base.containerInspections(),
                base.categoryMarkerCache(),
                base.foodConsumption(),
                base.categoryZones(),
                Map.of(),
                regions,
                Map.of(zone.id(), zone),
                workspace,
                base.inventory(),
                automation,
                Map.of()
        );
    }
}
