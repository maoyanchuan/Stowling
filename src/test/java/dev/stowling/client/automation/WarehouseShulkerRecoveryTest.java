package dev.stowling.client.automation;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.automation.PlayerInventorySnapshot;
import dev.stowling.automation.ShulkerOperationsPort;
import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.PlayerInventoryManager;
import dev.stowling.v2.runtime.modules.StorageAutomationPort.BatchRecoveryResult;
import dev.stowling.v2.runtime.modules.StorageAutomationPort.BatchRecoveryStatus;
import dev.stowling.v2.runtime.modules.TaskModuleExecutor;
import dev.stowling.v2.runtime.modules.TaskModuleResult;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemContainerContents;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class WarehouseShulkerRecoveryTest {
    private final UUID owner = UUID.randomUUID();
    private final ShulkerHandle a = handle(1), b = handle(2), c = handle(3), d = handle(4);
    private final List<ShulkerHandle> all = List.of(a, b, c, d);
    private final List<RecoverRequest> requests = new ArrayList<>();
    private final List<BatchRecoveryResult> results = new ArrayList<>();
    private final ArrayDeque<RecoverResult> responses = new ArrayDeque<>();
    private int deposits;

    private ShulkerHandle handle(int x) {
        return new ShulkerHandle(UUID.randomUUID(), owner, "world", new BlockPosition(x, 64, 1), "box",
                Map.of("stone", x), null, false);
    }

    private RecoveredBox item(ShulkerHandle handle) {
        return new RecoveredBox(handle, "actual", handle.expectedContents());
    }

    private PlacementConstraints constraints() {
        return new PlacementConstraints("world", a.position(), SiteSearchScope.BASELINE, null,
                new FallbackPolicy(List.of()), SiteScoreOrder.PLAYER_AND_ANCHOR,
                false, false, false, true, false, Set.of(), Set.of());
    }

    @Test void materialSourceIsWithdrawnOnlyAfterAnAvailableSiteCheck() {
        var constraints = constraints();
        var events = new ArrayList<String>();
        var checks = new ArrayDeque<>(List.of(
                new SiteCheckResult(Availability.UNAVAILABLE, PlacementFailure.NO_VALID_SITE),
                new SiteCheckResult(Availability.AVAILABLE, null)));
        var port = new ShulkerOperationsPort() {
            public SiteCheckResult checkPlacementAvailability(SiteCheckRequest request) {
                assertEquals(new SiteCheckRequest(constraints), request);
                events.add("check");
                if (checks.isEmpty()) throw new IllegalStateException("scan failed");
                return checks.remove();
            }
            public CompletionStage<PlaceResult> place(PlaceRequest request) { return fail("unexpected placement"); }
            public CompletionStage<RecoverResult> recover(RecoverRequest request) { return fail("unexpected recovery"); }
        };
        Runnable visit = () -> MinecraftStorageAutomation.MaterialCollection.withdrawSourceBox(port, constraints,
                () -> events.add("skip"), () -> events.add("withdraw"));
        visit.run();
        assertEquals(List.of("check", "skip"), events);
        visit.run();
        assertEquals(List.of("check", "skip", "check", "withdraw"), events);
        assertThrows(IllegalStateException.class, visit::run);
        assertEquals(List.of("check", "skip", "check", "withdraw", "check"), events);
    }

    @Test void twoIntakeExchangesRestoreIntoTheirOwnBoxesAndKeepOnlyConfirmedStashQuantities() {
        var supply = new ContainerTarget(c.position(), "chest");
        var deposited = Map.of("stone", 32);
        var first = new MinecraftStorageAutomation.IntakeStash(supply, constraints(), deposited, Map.of("box", 1));
        var second = new MinecraftStorageAutomation.IntakeStash(supply, constraints(), deposited, Map.of("box", 1));
        var boxA = new PlacedBox("box", new ContainerTarget(a.position(), "shulker_box"), "world", a);
        var boxB = new PlacedBox("box", new ContainerTarget(b.position(), "shulker_box"), "world", b);
        var placementA = new CompletableFuture<PlaceResult>();
        var placementB = new CompletableFuture<PlaceResult>();
        first.trackPlacement(placementA);
        second.trackPlacement(placementB);
        placementA.complete(new PlaceResult(PlaceStatus.PLACED, null, List.of(boxA), null, List.of()));
        placementB.complete(new PlaceResult(PlaceStatus.STOPPED, null, List.of(boxB), null, List.of()));
        var restored = new ArrayList<PlacedBox>();
        second.makeRestoreSpace(restored::add, key -> fail("placed box was replayed"));
        first.makeRestoreSpace(restored::add, key -> fail("placed box was replayed"));
        assertEquals(List.of(boxB, boxA), restored);
        second.settleWithdrawal(deposited, Map.of("stone", 10));
        second.settleWithdrawal(deposited, Map.of("stone", 14));
        assertEquals(Map.of("stone", 18), second.remaining);
        assertEquals(deposited, first.remaining);
    }

    @Test void anUnsettledPlacementClickCannotBeReplayedToRestoreAStash() {
        var target = new ContainerTarget(a.position(), "shulker_box");
        var stash = new MinecraftStorageAutomation.IntakeStash(target, constraints(), Map.of("stone", 8), Map.of("box", 1));
        var placements = new ArrayList<String>();
        stash.makeRestoreSpace(box -> fail("not yet placed"), placements::add);
        var pending = new CompletableFuture<PlaceResult>();
        stash.trackPlacement(pending);
        pending.complete(new PlaceResult(PlaceStatus.STOPPED, null, List.of(),
                new UnconfirmedPlacement("box", target, "world"), List.of()));
        assertThrows(IllegalStateException.class,
                () -> stash.makeRestoreSpace(box -> fail("unconfirmed box used"), placements::add));
        assertEquals(List.of("box"), placements);
    }

    @Test void packedMaterialIsCreditedToTheActualRecoveredBoxWithItsObservedQuantity() {
        MinecraftTestBootstrap.initialize();
        var actual = new ItemStack(Items.SHULKER_BOX);
        actual.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(List.of(new ItemStack(Items.STONE, 17))));
        var actualKey = MinecraftItemIdentity.key(actual);
        var recovered = new RecoveredBox(a, actualKey, Map.of("minecraft:stone", 20));
        var boxContents = new LinkedHashMap<String, Map<String, Integer>>();
        assertEquals(actualKey, MinecraftStorageAutomation.MaterialCollection.recordPackedBox(recovered, actual, boxContents));
        assertEquals(Map.of(actualKey, Map.of("minecraft:stone", 17)), boxContents);
    }

    @Test void spaceForAnIntakeBoxUsesOneLooseStackFromTheLinkedPickupAccount() {
        MinecraftTestBootstrap.initialize();
        String key = "minecraft:stone";
        var pickup = UUID.randomUUID();
        var snapshot = new java.util.concurrent.atomic.AtomicReference<>(new PlayerInventorySnapshot(Map.of()));
        var inventory = new PlayerInventoryManager(() -> Optional.of(snapshot.get()));
        inventory.observe();
        inventory.retainCollectionTasks(Set.of(pickup));
        snapshot.set(new PlayerInventorySnapshot(Map.of(key, 128)));
        inventory.recordPickup(pickup, key, 128);
        var account = inventory.account(owner);
        account.setRecoveryInputTask(pickup);
        var slots = List.of(new ItemStack(Items.STONE, 64), new ItemStack(Items.STONE, 64));
        assertSame(slots.getLast(), RecoverySpaceDeposit.movableStack(slots, i -> i == 0, Set.of(), inventory, account));
        assertEquals(Map.of(key, 64), account.managedItems());
        assertTrue(RecoverySpaceDeposit.movableStack(slots, i -> i == 0, Set.of(key), inventory, account).isEmpty());
        assertEquals(Map.of(key, 64), account.managedItems());
    }

    private RecoverResult need(ShulkerHandle done, List<ShulkerHandle> rest) {
        return new RecoverResult(RecoverStatus.NEED_RECOVERY_SPACE, List.of(item(done)), null, null, rest, 1);
    }

    private WarehouseShulkerRecovery coordinator(boolean space) {
        return new WarehouseShulkerRecovery(new RecoverRequest(all, true), request -> {
            requests.add(request);
            return CompletableFuture.completedFuture(responses.remove());
        }, () -> fail("unexpected stop"), need -> new TaskModuleExecutor() {
            @Override public TaskModuleResult start() { return tick(); }
            @Override public TaskModuleResult tick() {
                assertEquals(1, need.requiredFreeSlots());
                deposits++;
                return space ? TaskModuleResult.succeeded("space") : TaskModuleResult.failed("full");
            }
            @Override public void cancel() {}
        }, results::add);
    }

    @Test void resumesExactlyTheRemainderAndAggregatesOnceAcrossMultipleDeposits() {
        responses.add(need(a, List.of(b, c, d)));
        responses.add(need(b, List.of(c, d)));
        responses.add(new RecoverResult(RecoverStatus.ALL_RECOVERED, List.of(item(c), item(d)), null, null, List.of(), 0));
        var coordinator = coordinator(true);
        coordinator.start();
        coordinator.tick();
        assertTrue(results.isEmpty());
        coordinator.tick();
        coordinator.tick();
        assertEquals(2, deposits);
        assertEquals(List.of(new RecoverRequest(all, true), new RecoverRequest(List.of(b, c, d), true),
                new RecoverRequest(List.of(c, d), true)), requests);
        assertEquals(List.of(new BatchRecoveryResult(BatchRecoveryStatus.ALL_RECOVERED,
                List.of(item(a), item(b), item(c), item(d)), null, null, List.of())), results);
    }

    @Test void exhaustedRangePreservesRecoveredPrefix() {
        responses.add(need(a, List.of(b, c, d)));
        var coordinator = coordinator(false);
        coordinator.start();
        coordinator.tick();
        assertEquals(List.of(new BatchRecoveryResult(BatchRecoveryStatus.RECOVERY_SPACE_EXHAUSTED,
                List.of(item(a)), null, null, List.of(b, c, d))), results);
        assertEquals(1, requests.size());
    }

    @Test void anUnavailableDepositRangeLeavesNoInFlightDigOrDeposit() {
        var coordinator = new WarehouseShulkerRecovery(new RecoverRequest(all, false),
                request -> CompletableFuture.completedFuture(need(a, List.of(b, c, d))),
                () -> fail("unexpected stop"), need -> { throw new IllegalStateException("invalid range"); },
                results::add);
        assertThrows(IllegalStateException.class, coordinator::start);
        assertTrue(coordinator.safeToStop());
        coordinator.requestStop();
        coordinator.tick();
        assertEquals(List.of(new BatchRecoveryResult(BatchRecoveryStatus.STOPPED,
                List.of(item(a)), null, null, List.of(b, c, d))), results);
    }

    @Test void unconfirmedAndStoppedKeepTheFailedHandleSeparateFromTheSuffix() {
        for (var status : List.of(RecoverStatus.UNCONFIRMED, RecoverStatus.STOPPED)) {
            results.clear();
            responses.add(need(a, List.of(b, c, d)));
            var reason = status == RecoverStatus.UNCONFIRMED ? RecoveryFailureReason.DIMENSION_MISMATCH : null;
            responses.add(new RecoverResult(status, List.of(item(b)), c, reason, List.of(d), 0));
            var coordinator = coordinator(true);
            coordinator.start();
            coordinator.tick();
            assertEquals(List.of(new BatchRecoveryResult(BatchRecoveryStatus.valueOf(status.name()),
                    List.of(item(a), item(b)), c, reason, List.of(d))), results);
        }
    }

    @Test void interruptWaitsForTheActiveRecoveryReceipt() {
        var pending = new CompletableFuture<RecoverResult>();
        boolean[] stop = {false};
        var coordinator = new WarehouseShulkerRecovery(new RecoverRequest(all, false), request -> pending,
                () -> stop[0] = true, need -> fail("unexpected deposit"), results::add);
        coordinator.start();
        coordinator.requestStop();
        assertTrue(stop[0]);
        coordinator.tick();
        assertTrue(results.isEmpty());
        pending.complete(new RecoverResult(RecoverStatus.STOPPED, List.of(item(a)), b, null, List.of(c, d), 0));
        coordinator.tick();
        assertEquals(List.of(new BatchRecoveryResult(BatchRecoveryStatus.STOPPED, List.of(item(a)),
                b, null, List.of(c, d))), results);
    }

    @Test void uncertainDepositEndsRecoveryWithItsTransferReceiptAndOriginalRemainder() {
        var remainder = List.of(b, c, d);
        var uncertain = TaskModuleResult.unconfirmed("deposit", Map.of("stone", 2));
        var coordinator = new WarehouseShulkerRecovery(new RecoverRequest(all, false), request -> {
            requests.add(request);
            return CompletableFuture.completedFuture(need(a, remainder));
        }, () -> fail("unexpected stop"), result -> new TaskModuleExecutor() {
            public TaskModuleResult start() { return tick(); }
            public TaskModuleResult tick() { return uncertain; }
            public void cancel() {}
        }, results::add);
        coordinator.start();
        assertEquals(uncertain, coordinator.tick());
        assertEquals(uncertain, coordinator.tick());
        assertEquals(List.of(new BatchRecoveryResult(BatchRecoveryStatus.UNCONFIRMED,
                List.of(item(a)), null, null, remainder, Map.of("stone", 2))), results);
        assertEquals(List.of(new RecoverRequest(all, false)), requests);
    }
}
