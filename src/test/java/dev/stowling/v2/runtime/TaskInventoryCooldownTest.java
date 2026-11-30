package dev.stowling.v2.runtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerScanResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.ContainerTransferPort;
import dev.stowling.automation.ContainerTransferResult;
import dev.stowling.automation.DroppedItem;
import dev.stowling.automation.DroppedItemObserverPort;
import dev.stowling.automation.InventorySlotFixture;
import dev.stowling.automation.NavigationPort;
import dev.stowling.automation.NavigationStatus;
import dev.stowling.automation.PlayerInventorySnapshot;
import dev.stowling.automation.WorldObservation;
import dev.stowling.domain.BlockPosition;
import dev.stowling.schedule.StopOutcome;
import dev.stowling.v2.model.AppConfig;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.AutoClassifyAreaDefinition;
import dev.stowling.v2.model.AutoClassifyDefinition;
import dev.stowling.v2.model.AutoClassifyTaskFactory;
import dev.stowling.v2.model.CategoryBindingDefinition;
import dev.stowling.v2.model.CategoryZoneDefinition;
import dev.stowling.v2.model.CoordinatePoint;
import dev.stowling.v2.model.RegionDefinition;
import dev.stowling.v2.model.TaskDefinition;
import dev.stowling.v2.model.TaskFlowTemplates;
import dev.stowling.v2.model.TaskPriority;
import dev.stowling.v2.runtime.modules.StandardTaskModuleFactories;
import dev.stowling.v2.runtime.modules.TaskModuleRuntimeRegistry;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TaskInventoryCooldownTest {
    private static final String STONE = "minecraft:stone";

    @Test
    void combinedInventoryRecoveryWaitsForTheClassificationSubtasksCooldown() {
        var scenario = new Scenario();
        scenario.failClassification();
        scenario.backpack.put(STONE, 3);
        scenario.tick(101);

        assertEquals(0, scenario.runsOf(scenario.combined.id()));
        var inventory = scenario.runs.playerInventory();
        assertEquals(3, inventory.items().getFirst().classificationCount());
        assertFalse(inventory.busy());
        assertTrue(scenario.runs.setPlayerInventoryLocked(inventory.revision(), 35, true)
                .lockedSlots().contains(35));

        scenario.clock.advance(60);
        scenario.tick(1);
        assertEquals(1, scenario.runsOf(scenario.combined.id()));
    }

    @Test
    void confirmedPickupDepositsDuringCooldownTriggerOneClassificationAtExpiry() {
        var scenario = new Scenario();
        scenario.failClassification();
        scenario.cacheAccessible = true;
        for (int batch : List.of(2, 3)) {
            scenario.backpack.put(STONE, batch);
            var run = scenario.runs.start(scenario.pickup, scenario.config, TaskPriority.NORMAL);
            scenario.tick(80);
            assertEquals(TaskRunState.SUCCEEDED, scenario.runs.runs().stream()
                    .filter(item -> item.runId().equals(run.runId())).findFirst().orElseThrow().state());
        }
        assertEquals(5, scenario.deposited);
        scenario.cacheAccessible = false;
        scenario.clock.advance(59);
        scenario.tick(1);
        assertEquals(1, scenario.runsOf(scenario.combined.classificationTaskId()));
        scenario.clock.advance(1);
        scenario.tick(1);
        assertEquals(2, scenario.runsOf(scenario.combined.classificationTaskId()));
        scenario.tick(40);
        scenario.clock.advance(180);
        scenario.tick(1);
        assertEquals(2, scenario.runsOf(scenario.combined.classificationTaskId()));
    }

    private static final class Scenario
            implements NavigationPort, DroppedItemObserverPort, ContainerTransferPort {
        private final Map<String, Integer> backpack = new HashMap<>();
        private final InventorySlotFixture slots = new InventorySlotFixture();
        private final TestClock clock = new TestClock();
        private final AutoClassifyDefinition combined;
        private final TaskDefinition pickup;
        private final AppConfig config;
        private final TaskRunManager runs;
        private boolean cacheAccessible;
        private int deposited;

        private Scenario() {
            var point = new CoordinatePoint(UUID.randomUUID(), "Pickup area", 0, 64, 0);
            var cache = new RegionDefinition(UUID.randomUUID(), "Cache", 2, 64, 0, 2, 64, 0);
            var area = new AreaBounds(5, 64, 0, 5, 64, 0);
            var zone = new CategoryZoneDefinition(UUID.randomUUID(), "Storage", List.of(
                    new CategoryBindingDefinition(UUID.randomUUID(), area, area, "DIRECT_BLOCK_ID")));
            String pointRef = "coordinate:" + point.id();
            String cacheRef = "region:" + cache.id();
            combined = new AutoClassifyDefinition(UUID.randomUUID(), "Combined", true, true, true,
                    pointRef, 2, cacheRef, List.of(new AutoClassifyAreaDefinition("category-zone:" + zone.id())),
                    TaskPriority.NORMAL, false, null, null, null, null, AutoClassifyDefinition.Kind.COMBINED,
                    null, null, null, null, null, null, false, true);
            pickup = new TaskDefinition(UUID.randomUUID(), "Independent pickup",
                    TaskFlowTemplates.pickupToCache(pointRef, cacheRef, Map.of()));
            var tasks = new ArrayList<>(AutoClassifyTaskFactory.tasks(combined, List.of()));
            tasks.add(pickup);
            // Omit cache triggers to exercise the inventory scheduler's own event subscription.
            config = new AppConfig(AppConfig.CURRENT_SCHEMA_VERSION, List.of(point), tasks, List.of(cache),
                    List.of(zone), List.of(), List.of(), List.of(combined));
            var base = TaskModuleRuntimeRegistry.unavailablePorts(this);
            var chest = new ContainerTarget(new BlockPosition(2, 64, 0), "minecraft:chest");
            var registry = new TaskModuleRuntimeRegistry(this, this, (region, types, volume) ->
                    cacheAccessible ? ContainerScanResult.success(List.of(chest))
                            : ContainerScanResult.failure("Cache inaccessible"), this,
                    base.containerWithdrawals(), base.categoryZones(), StandardTaskModuleFactories.create());
            runs = new TaskRunManager(this, registry, WorldObservation::disconnected, clock);
            runs.refreshTriggers(config);
        }

        private void failClassification() {
            var classification = config.tasks().stream()
                    .filter(task -> task.id().equals(combined.classificationTaskId())).findFirst().orElseThrow();
            runs.start(classification, config, TaskPriority.NORMAL);
            tick(40);
            assertEquals(TaskRunState.FAILED, runs.runs().getFirst().state());
            assertEquals(classification.id(), runs.failureCooldowns().getFirst().taskId());
        }

        private void tick(int count) {
            for (int tick = 0; tick < count; tick++) runs.tick();
        }

        private long runsOf(UUID taskId) {
            return runs.runs().stream().filter(run -> run.taskId().equals(taskId)).count();
        }

        @Override
        public List<DroppedItem> observe(BlockPosition center, int radius) { return List.of(); }

        @Override
        public List<DroppedItem> observe(RegionDefinition region) { return List.of(); }

        @Override
        public Optional<PlayerInventorySnapshot> playerInventorySnapshot() {
            return Optional.of(slots.snapshot(backpack));
        }

        @Override
        public NavigationStatus start(BlockPosition target) { return NavigationStatus.ARRIVED; }

        @Override
        public NavigationStatus status(BlockPosition target) { return NavigationStatus.ARRIVED; }

        @Override
        public void cancel() {}

        @Override
        public StopOutcome requestStop() { return StopOutcome.CLEAN; }

        @Override
        public ContainerTransferResult startDeposit(ContainerTarget target, Map<String, Integer> items) {
            assertEquals(backpack, items);
            deposited += items.get(STONE);
            backpack.clear();
            return ContainerTransferResult.succeeded("Stored", Map.of());
        }

        @Override
        public ContainerTransferResult pollDeposit() { throw new AssertionError("synchronous deposit"); }

        @Override
        public void cancelDeposit() {}
    }

    private static final class TestClock extends Clock {
        private Instant now = Instant.EPOCH;

        private void advance(long seconds) { now = now.plusSeconds(seconds); }

        @Override
        public Instant instant() { return now; }

        @Override
        public ZoneId getZone() { return ZoneOffset.UTC; }

        @Override
        public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
    }
}
