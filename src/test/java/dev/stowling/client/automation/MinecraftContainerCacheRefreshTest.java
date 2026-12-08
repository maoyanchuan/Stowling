package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.stowling.automation.CategoryMarkerCachePort;
import dev.stowling.automation.ContainerInspectionPort;
import dev.stowling.automation.ContainerInspectionResult;
import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.ContainerContentsCategoryRule;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.ContainerCacheRefresh;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.runtime.modules.TaskExecutionContext;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import dev.stowling.v2.runtime.modules.TaskModuleState;
import dev.stowling.v2.runtime.modules.TaskRunWorkspace;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class MinecraftContainerCacheRefreshTest {
    private static final BlockPosition FIRST = new BlockPosition(15, 64, 0);
    private static final BlockPosition MARKER = new BlockPosition(64, 64, 0);
    private static final AreaBounds STANDING = new AreaBounds(20, 65, 0, 20, 65, 0);

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void internalMarkerRefreshKeepsItsOriginalSessionAndOrder(boolean enabled) {
        var world = new World();
        world.scanTargets = List.of(new ContainerTarget(MARKER, "minecraft:chest"));
        var inspection = new Inspection();
        var cache = new MarkerCache();
        var refresh = categoryRefresh(world, inspection, cache,
                Map.of("categoryStorageOnlyEnabled", Boolean.toString(enabled),
                        "markerOnly", "true", "reuseSafeHandEnabled", "true",
                        "nearbyRouteEnabled", "true"));
        assertEquals(TaskModuleState.RUNNING, refresh.start().state());
        assertEquals(TaskModuleState.SUCCEEDED, finish(refresh).state());
        assertEquals(List.of(MARKER), inspection.opened);
        assertEquals(1, cache.writes);
        assertEquals(List.of(Map.of(MARKER, Set.of("minecraft:glass"))), List.copyOf(cache.saved.values()));
        assertEquals(0, inspection.sessions);
    }

    @Test
    void classificationMarkerRefreshUsesBaselineStances() {
        for (boolean enabled : List.of(false, true)) {
            var world = new World();
            world.scanTargets = List.of(new ContainerTarget(MARKER, "minecraft:chest"));
            var inspection = new Inspection();
            var markers = new AreaBounds(64, 64, 0, 64, 64, 0);
            var plan = new dev.stowling.v2.model.CategoryStandingPlan(true, List.of(
                    new dev.stowling.v2.model.CategoryStandingPoint(
                            new dev.stowling.v2.model.CategoryPositionDraft(20, 64, 0),
                            null, null, false)));
            var binding = new CategoryBindingDefinition(UUID.randomUUID(), markers, markers,
                    ContainerContentsCategoryRule.ID, List.of(), List.of(), null, null,
                    false, "组", false, null, plan);
            var zone = new CategoryZoneDefinition(UUID.randomUUID(), "仓库", List.of(binding));
            var ports = TaskModuleRuntimeRegistry.unavailablePorts(world);
            var workspace = new TaskRunWorkspace();
            workspace.configureClassificationTask(enabled);
            var context = new TaskExecutionContext(world, ports.droppedItems(),
                    ports.containerRegions(), ports.containerTransfers(), ports.containerWithdrawals(),
                    inspection, new MarkerCache(), ports.categoryZones(), Map.of(), Map.of(),
                    Map.of(zone.id(), zone), workspace);
            var options = ContainerCacheRefresh.from(Map.of("targetRef", "category-zone:" + zone.id(),
                    "markerOnly", "true"));
            var refresh = new MinecraftContainerCacheRefresh(context, options, world);
            refresh.start();
            assertEquals(TaskModuleState.SUCCEEDED, finish(refresh).state());
            assertEquals(enabled ? STANDING : null, inspection.targets.getFirst().standingArea());
            assertEquals(enabled, inspection.targets.getFirst().classificationStanding());
        }
    }

    @Test
    void markerScanSplitsAtChunkEdgesWithoutExtendingTheSelection() {
        var area = new AreaBounds(16, 70, 0, -1, 64, 0);
        var chunks = ContainerCacheRefreshPlan.chunks(UUID.randomUUID(), "Test", area);
        assertEquals(List.of(-1, 0, 16), chunks.stream().map(RegionDefinition::firstX).toList());
        assertEquals(List.of(-1, 15, 16), chunks.stream().map(RegionDefinition::secondX).toList());
    }

    private static TaskModuleResult finish(MinecraftContainerCacheRefresh refresh) {
        for (int tick = 0; tick < 50; tick++) {
            var result = refresh.tick();
            if (result.state() == TaskModuleState.SUCCEEDED
                    || result.state() == TaskModuleState.FAILED) return result;
        }
        throw new AssertionError("Refresh did not finish");
    }

    private static MinecraftContainerCacheRefresh categoryRefresh(World world,
            Inspection inspection, MarkerCache cache, Map<String, String> parameters) {
        UUID zoneId = UUID.randomUUID();
        var binding = new CategoryBindingDefinition(UUID.randomUUID(),
                new AreaBounds(64, 64, 0, 64, 64, 0),
                new AreaBounds(16, 64, 0, 18, 64, 0), ContainerContentsCategoryRule.ID, List.of(),
                List.of(), STANDING);
        var second = new CategoryBindingDefinition(UUID.randomUUID(),
                new AreaBounds(80, 64, 0, 80, 64, 0),
                new AreaBounds(-10, 64, 0, -9, 64, 0), "DIRECT_BLOCK_ID", List.of());
        var zone = new CategoryZoneDefinition(zoneId, "Storage", List.of(binding, second));
        var ports = TaskModuleRuntimeRegistry.unavailablePorts(world);
        var context = new TaskExecutionContext(world, ports.droppedItems(),
                ports.containerRegions(), ports.containerTransfers(), ports.containerWithdrawals(),
                inspection, cache, ports.categoryZones(), Map.of(), Map.of(), Map.of(zoneId, zone),
                new TaskRunWorkspace());
        var values = new java.util.HashMap<>(parameters);
        values.put("targetRef", "category-zone:" + zoneId);
        return new MinecraftContainerCacheRefresh(context, ContainerCacheRefresh.from(values), world);
    }

    private static final class World
            implements MinecraftContainerCacheRefresh.RefreshWorld, NavigationPort {
        private List<ContainerTarget> scanTargets;

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public BlockPosition position() {
            return FIRST;
        }

        @Override
        public String scope() {
            return "test";
        }

        @Override
        public boolean chunkLoaded(BlockPosition center) {
            return true;
        }

        @Override
        public ContainerScanResult scan(RegionDefinition chunk, ContainerCacheRefresh options) {
            return ContainerScanResult.success(scanTargets);
        }

        @Override
        public NavigationStatus start(BlockPosition target) {
            return NavigationStatus.NAVIGATING;
        }

        @Override
        public NavigationStatus status(BlockPosition target) {
            return NavigationStatus.ARRIVED;
        }

        @Override
        public void cancel() {
        }
    }

    private static final class Inspection implements ContainerInspectionPort {
        private final List<BlockPosition> opened = new ArrayList<>();
        private final List<ContainerTarget> targets = new ArrayList<>();
        private int sessions;

        @Override
        public ContainerInspectionPort openReadSession() {
            sessions++;
            return new Inspection();
        }

        @Override
        public ContainerInspectionResult startInspection(ContainerTarget target) {
            opened.add(target.position());
            targets.add(target);
            return ContainerInspectionResult.pending("pending");
        }

        @Override
        public ContainerInspectionResult pollInspection() {
            return ContainerInspectionResult.success("样品", Set.of("minecraft:glass"));
        }

        @Override
        public void cancelInspection() {
        }
    }

    private static final class MarkerCache implements CategoryMarkerCachePort {
        private int writes;
        private Map<UUID, Map<BlockPosition, Set<String>>> saved;

        @Override
        public Optional<Map<BlockPosition, Set<String>>> contents(UUID bindingId) {
            return Optional.empty();
        }

        @Override
        public void replaceBindings(Map<UUID, Map<BlockPosition, Set<String>>> contents) {
            saved = Map.copyOf(contents);
            writes++;
        }
    }
}
