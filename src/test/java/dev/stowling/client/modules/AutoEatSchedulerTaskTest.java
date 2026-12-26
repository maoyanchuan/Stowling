package dev.stowling.client.modules;

import com.stowling.modules.cache.ContainerKey;
import com.stowling.modules.cache.ContainerSnapshot;
import com.stowling.modules.cache.ContainerType;
import com.stowling.modules.container.ContainerState;
import com.stowling.modules.container.ContainerStatus;
import com.stowling.modules.inventory.InventoryResult;
import com.stowling.modules.inventory.InventorySlot;
import com.stowling.modules.movement.MovementState;
import com.stowling.modules.scan.BoxScanArea;
import com.stowling.modules.scheduler.InterruptCause;
import com.stowling.modules.scheduler.InterruptDecision;
import com.stowling.modules.scheduler.PreemptionMode;
import com.stowling.modules.scheduler.SchedulerController;
import com.stowling.modules.scheduler.SchedulerServices;
import com.stowling.modules.scheduler.SchedulerTask;
import com.stowling.modules.scheduler.SchedulerTaskContext;
import com.stowling.modules.scheduler.SchedulerTaskRequest;
import com.stowling.modules.scheduler.TaskPriority;
import com.stowling.modules.scheduler.TaskProgress;
import com.stowling.modules.scheduler.TaskResource;
import com.stowling.modules.scheduler.TaskStep;
import com.stowling.modules.warehouse.WarehouseScope;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;
import net.minecraft.core.BlockPos;
import net.minecraft.resources.Identifier;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AutoEatSchedulerTaskTest {
    private static final Identifier OVERWORLD = Identifier.parse("minecraft:overworld");
    private static final String BREAD = "minecraft:bread";
    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-12-27T00:00:00Z"),
            ZoneOffset.UTC);

    @Test
    void onlyEatsLockedAuthorizedFoodAndIgnoresUnlockedCargo() {
        var access = new FakeEatAccess();
        access.foodLevel = 12;
        access.putSlot(0, BREAD, 16, false, Set.of());
        access.putSlot(10, BREAD, 32, false, Set.of());
        access.putSlot(11, BREAD, 16, true, Set.of());

        var task = createTask(access, true, false, 64, true, List.of(), null);
        TaskStep result = runToCompletion(task, access, 10);

        assertEquals(TaskStep.Status.FAILED, result.status());
        assertEquals(16, access.slot(0).count());
        assertEquals(32, access.slot(10).count());
        assertEquals(16, access.slot(11).count());
        assertEquals(0, access.useStarts);
    }

    @Test
    void stopAfterOneBiteStopsImmediatelyAndRestoresHotbar() {
        var access = new FakeEatAccess();
        access.foodLevel = 10;
        access.selectedSlot = 3;
        access.putSlot(12, BREAD, 5, true, Set.of(AutoEatSchedulerTask.ACTOR));
        access.biteFoodGain = 5;

        var task = createTask(access, false, false, 64, true, List.of(), null);
        TaskStep result = runToCompletion(task, access, 20);

        assertEquals(TaskStep.Status.SUCCESS, result.status());
        assertEquals(15, access.foodLevel);
        assertEquals(4, access.slot(12).count());
        assertEquals(3, access.selectedSlot);
        assertTrue(access.slot(0).isEmpty());
        assertFalse(access.useKeyDown);
        assertFalse(access.guardActive);
    }

    @Test
    void stopWhenFullContinuesEatingUntilFull() {
        var access = new FakeEatAccess();
        access.foodLevel = 10;
        access.selectedSlot = 1;
        access.putSlot(2, BREAD, 5, true, Set.of(AutoEatSchedulerTask.ACTOR));
        access.biteFoodGain = 5;

        var scheduler = new SchedulerController(new DummyServices());
        var task = createTask(access, true, false, 64, true, List.of(), null);
        scheduler.submit(task);
        for (int i = 0; i < 30; i++) {
            access.advanceEatingTick();
            scheduler.tick();
            var state = scheduler.getState();
            if (state.current().isEmpty()) {
                break;
            }
        }

        var finished = scheduler.getState().lastFinished().orElseThrow();
        assertEquals(com.stowling.modules.scheduler.SchedulerTaskStatus.SUCCESS, finished.status());
        assertEquals(20, access.foodLevel);
        assertEquals(3, access.slot(2).count());
        assertEquals(1, access.selectedSlot);
        assertFalse(access.guardActive);
    }

    @Test
    void refillsFromWarehouseScopeLocksNewFoodAndEats() {
        var access = new FakeEatAccess();
        access.foodLevel = 14;
        access.selectedSlot = 4;
        var chestPos = new BlockPos(10, 64, 20);
        var chestKey = new ContainerKey(OVERWORLD, chestPos, ContainerType.CHEST);
        access.stockKeys = List.of(chestKey);
        access.containerWithdrawAmount = 8;
        access.biteFoodGain = 6;

        var area = new BoxScanArea(OVERWORLD, chestPos, chestPos);
        var scope = new WarehouseScope(
                List.<WarehouseScope.Area>of(
                        new WarehouseScope.Region(area, WarehouseScope.Mode.TASK)),
                WarehouseScope.Filter.ANY, Set.of());
        var task = createTask(access, true, true, 8, true, List.of(), scope);
        TaskStep result = runToCompletion(task, access, 40);

        assertEquals(TaskStep.Status.SUCCESS, result.status());
        assertEquals(1, access.moveTargets.size());
        assertEquals(chestPos, access.moveTargets.getFirst());
        assertEquals(20, access.foodLevel);
        assertTrue(access.slot(9).locked());
        assertTrue(access.slot(9).allowedActors().contains(AutoEatSchedulerTask.ACTOR));
        assertEquals(7, access.slot(9).count());
        assertEquals(4, access.selectedSlot);
    }

    @Test
    void specialAutoEatPausesRunningTaskAndRestoresItAfterMeal() {
        var scheduler = new SchedulerController(new DummyServices());
        var work = new ScriptedWorkTask("refresh-1");
        var access = new FakeEatAccess();
        access.foodLevel = 14;
        access.putSlot(0, BREAD, 4, true, Set.of(AutoEatSchedulerTask.ACTOR));
        access.biteFoodGain = 6;
        var eat = createTask(access, false, false, 64, true, List.of(), null);

        scheduler.submit(work);
        scheduler.tick();
        assertEquals(1, work.steps);

        scheduler.submit(eat);
        for (int i = 0; i < 6; i++) {
            access.advanceEatingTick();
            scheduler.tick();
        }
        assertEquals(InterruptCause.TEMPORARY_PAUSE, work.lastCause);
        assertEquals(3, work.steps);
        assertEquals("refresh-1", scheduler.getState().lastFinished().orElseThrow().id());
    }

    @Test
    void nonSpecialAutoEatQueuesNormallyWithoutInterruptingRunningTask() {
        var scheduler = new SchedulerController(new DummyServices());
        var work = new ScriptedWorkTask("refresh-2");
        var access = new FakeEatAccess();
        access.foodLevel = 14;
        access.putSlot(0, BREAD, 4, true, Set.of(AutoEatSchedulerTask.ACTOR));
        access.biteFoodGain = 6;
        var eat = createTask(access, false, false, 64, false, List.of(), null);

        scheduler.submit(work);
        scheduler.tick();
        scheduler.submit(eat);
        scheduler.tick();
        scheduler.tick();

        assertEquals(0, work.interrupts);
        assertEquals(3, work.steps);
    }

    private static AutoEatSchedulerTask createTask(FakeEatAccess access, boolean stopWhenFull,
            boolean autoRefill, int refillCount, boolean special,
            List<BlockPos> direct, WarehouseScope scope) {
        var params = new AutoEatParameters(BREAD, 18, stopWhenFull, autoRefill, refillCount,
                special, special ? PreemptionMode.PAUSE : PreemptionMode.INTERRUPT,
                OVERWORLD, direct, scope);
        var priority = special ? TaskPriority.URGENT : TaskPriority.NORMAL;
        var request = new SchedulerTaskRequest("eat-1", AutoEatSchedulerTask.TYPE, priority,
                Set.of(TaskResource.INVENTORY), params, params.preemptionMode());
        return new AutoEatSchedulerTask(request, access, FIXED_CLOCK);
    }

    private static TaskStep runToCompletion(AutoEatSchedulerTask task, FakeEatAccess access,
            int maxTicks) {
        var context = new SchedulerTaskContext(new DummyServices(), 1L);
        for (int i = 0; i < maxTicks; i++) {
            access.advanceEatingTick();
            TaskStep step = task.tick(context);
            if (step.status() != TaskStep.Status.RUNNING) {
                return step;
            }
        }
        throw new AssertionError("task did not finish within " + maxTicks + " ticks");
    }

    private static final class ScriptedWorkTask implements SchedulerTask {
        private final String id;
        private int steps;
        private int interrupts;
        private InterruptCause lastCause;

        private ScriptedWorkTask(String id) {
            this.id = id;
        }

        @Override
        public String id() {
            return id;
        }

        @Override
        public TaskPriority priority() {
            return TaskPriority.NORMAL;
        }

        @Override
        public Set<TaskResource> resources() {
            return Set.of(TaskResource.MOVEMENT);
        }

        @Override
        public TaskProgress progress() {
            return new TaskProgress("work", steps, 3, null);
        }

        @Override
        public InterruptDecision onInterrupted(SchedulerTaskContext context, InterruptCause cause) {
            interrupts++;
            lastCause = cause;
            return cause == InterruptCause.TEMPORARY_PAUSE
                    ? InterruptDecision.resume()
                    : InterruptDecision.finish(TaskStep.partial("interrupted"));
        }

        @Override
        public TaskStep tick(SchedulerTaskContext context) {
            steps++;
            return steps >= 3 ? TaskStep.success("done") : TaskStep.running();
        }
    }

    private static final class FakeEatAccess implements AutoEatAccess {
        private final Map<Integer, SlotData> slots = new HashMap<>();
        private final Set<Integer> workSlots = IntStream.range(9, 36).boxed()
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
        private int foodLevel = 20;
        private int selectedSlot;
        private boolean useKeyDown;
        private boolean guardActive;
        private boolean usingItem;
        private int useStarts;
        private int biteFoodGain = 4;
        private List<ContainerKey> stockKeys = List.of();
        private final List<BlockPos> moveTargets = new ArrayList<>();
        private int containerWithdrawAmount;

        private record SlotData(String itemId, int count, boolean locked, Set<String> actors) {}

        private void putSlot(int index, String itemId, int count, boolean locked,
                Set<String> actors) {
            if (count <= 0) {
                slots.remove(index);
            } else {
                slots.put(index, new SlotData(itemId, count, locked, Set.copyOf(actors)));
            }
        }

        private void advanceEatingTick() {
            if (!usingItem) {
                return;
            }
            usingItem = false;
            SlotData held = slots.get(selectedSlot);
            if (held != null && held.count() > 0) {
                putSlot(selectedSlot, held.itemId(), held.count() - 1,
                        held.locked(), held.actors());
                foodLevel = Math.min(20, foodLevel + biteFoodGain);
            }
        }

        @Override
        public boolean canRunMeal() {
            return true;
        }

        @Override
        public boolean hasOpenScreen() {
            return false;
        }

        @Override
        public int foodLevel() {
            return foodLevel;
        }

        @Override
        public boolean canEatMore() {
            return foodLevel < 20;
        }

        @Override
        public boolean isPlayerUsingItem() {
            return usingItem;
        }

        @Override
        public List<InventorySlot> slots() {
            return IntStream.range(0, 36).mapToObj(this::slot).toList();
        }

        @Override
        public InventorySlot slot(int index) {
            SlotData data = slots.get(index);
            if (data == null) {
                return new InventorySlot(index, "r-" + index, null, "", 0, 0, -1, false, Set.of());
            }
            return new InventorySlot(index, "r-" + index, data.itemId(), data.itemId(),
                    data.count(), 64, -1, data.locked(), data.actors());
        }

        @Override
        public Set<Integer> workSlots() {
            return workSlots;
        }

        @Override
        public int selectedSlot() {
            return selectedSlot;
        }

        @Override
        public boolean canUse(int index) {
            SlotData data = slots.get(index);
            if (data == null) {
                return false;
            }
            if (workSlots.contains(index)) {
                return !data.locked() || data.actors().contains(AutoEatSchedulerTask.ACTOR);
            }
            return data.locked() && data.actors().contains(AutoEatSchedulerTask.ACTOR);
        }

        @Override
        public boolean canUseSelected() {
            return canUse(selectedSlot);
        }

        @Override
        public InventoryResult selectHotbar(int hotbar) {
            if (!canUse(hotbar)) {
                return InventoryResult.LOCKED;
            }
            selectedSlot = hotbar;
            return InventoryResult.SUCCESS;
        }

        @Override
        public InventoryResult equip(int from, int hotbar) {
            InventoryResult swapped = swap(from, hotbar);
            if (swapped != InventoryResult.SUCCESS) {
                return swapped;
            }
            return selectHotbar(hotbar);
        }

        @Override
        public InventoryResult swap(int first, int second) {
            SlotData a = slots.get(first);
            SlotData b = slots.get(second);
            if (a == null) {
                slots.remove(second);
            } else {
                slots.put(second, a);
            }
            if (b == null) {
                slots.remove(first);
            } else {
                slots.put(first, b);
            }
            return InventoryResult.SUCCESS;
        }

        @Override
        public void restoreSelectedSlot(int hotbar) {
            selectedSlot = hotbar;
        }

        @Override
        public boolean lockForAutoEat(int index) {
            SlotData data = slots.get(index);
            if (data == null) {
                return false;
            }
            slots.put(index, new SlotData(data.itemId(), data.count(), true,
                    Set.of(AutoEatSchedulerTask.ACTOR)));
            return true;
        }

        @Override
        public void beginFoodUseGuard() {
            guardActive = true;
        }

        @Override
        public void endFoodUseGuard() {
            guardActive = false;
        }

        @Override
        public boolean startUsingMainHand() {
            useStarts++;
            usingItem = true;
            return true;
        }

        @Override
        public void setUseKeyDown(boolean down) {
            useKeyDown = down;
        }

        @Override
        public List<ContainerKey> stockContainers(WarehouseScope scope, String itemId, Instant at) {
            return stockKeys;
        }

        @Override
        public ContainerKey registeredContainerAt(Identifier dimension, BlockPos pos) {
            return null;
        }

        @Override
        public MovementState moveTo(BlockPos pos, Identifier dimension, boolean start) {
            if (start) {
                moveTargets.add(pos);
            }
            return MovementState.success();
        }

        @Override
        public void cancelMove() {
        }

        @Override
        public ContainerState withdrawFood(BlockPos pos, Identifier dimension,
                Set<Integer> playerSlots, String itemId, int amount, boolean start) {
            int taken = Math.min(amount, containerWithdrawAmount);
            if (taken > 0 && !playerSlots.isEmpty()) {
                int targetSlot = playerSlots.iterator().next();
                putSlot(targetSlot, itemId, taken, false, Set.of());
                containerWithdrawAmount -= taken;
            }
            return new ContainerState(ContainerStatus.SUCCESS, taken, List.of(),
                    List.of(), List.of());
        }

        @Override
        public void cancelContainer() {
        }

        @Override
        public void observe(ContainerKey key, ContainerSnapshot snapshot, Instant observedAt) {
        }
    }

    private static final class DummyServices implements SchedulerServices {
        @Override
        public com.stowling.modules.inventory.InventoryController inventory() {
            return null;
        }

        @Override
        public com.stowling.modules.movement.MovementController movement() {
            return null;
        }

        @Override
        public com.stowling.modules.scan.AreaScanController scan() {
            return null;
        }

        @Override
        public com.stowling.modules.container.ContainerController container() {
            return null;
        }

        @Override
        public com.stowling.modules.shulker.ShulkerController shulker() {
            return null;
        }

        @Override
        public com.stowling.modules.warehouse.Warehouse warehouse() {
            return null;
        }

        @Override
        public void tick() {
        }
    }
}
