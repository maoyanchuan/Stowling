package dev.stowling.automation;

import dev.stowling.automation.ShulkerOperationsPort.*;
import dev.stowling.domain.BlockPosition;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class ShulkerOperationsTest {
    private final UUID owner = UUID.randomUUID();
    private final BlockPosition site = new BlockPosition(1, 65, 1);
    private final ContainerTarget target = new ContainerTarget(site, "minecraft:shulker_box");
    private final List<ShulkerHandle> registered = new ArrayList<>();
    private final PlacementConstraints constraints = new PlacementConstraints("world", site, SiteSearchScope.BASELINE,
            null, new FallbackPolicy(List.of()), SiteScoreOrder.NEAREST_ANCHOR, false, false, false, true,
            false, Set.of(), Set.of());

    private ShulkerPlacementBatch batch(PlacementMode mode, String... keys) {
        return new ShulkerPlacementBatch(new PlaceRequest(owner, mode, List.of(keys), constraints));
    }

    private void confirm(ShulkerPlacementBatch batch) {
        batch.confirmed(target, () -> {
            var handle = new ShulkerHandle(UUID.randomUUID(), owner, "world", site, batch.current(), Map.of(), null, false);
            registered.add(handle);
            return handle;
        });
    }

    @Test void singleAndOrderedBatchCanCompleteIncludingRepeatedKeys() {
        for (var keys : List.of(List.of("a"), List.of("b", "a", "b"))) {
            registered.clear();
            var batch = batch(PlacementMode.TEMPORARY, keys.toArray(String[]::new));
            while (!batch.complete()) confirm(batch);
            var result = batch.finish(false, null, null);
            assertEquals(PlaceStatus.PLACED, result.status());
            assertEquals(keys, result.placed().stream().map(PlacedBox::boxItemKey).toList());
            assertEquals(registered, result.placed().stream().map(PlacedBox::handle).toList());
            assertNull(result.unconfirmed());
            assertTrue(result.unplaced().isEmpty());
        }
    }

    @Test void failureAndUnconfirmedClickPartitionTheSamePrefixDifferently() {
        var batch = batch(PlacementMode.TEMPORARY, "first", "second", "third");
        confirm(batch);
        var failed = batch.finish(false, PlacementFailure.NO_VALID_SITE, null);
        assertEquals(PlaceStatus.FAILED, failed.status());
        assertEquals(PlacementFailure.NO_VALID_SITE, failed.reason());
        assertEquals(List.of("second", "third"), failed.unplaced());
        var uncertain = batch.finish(false, null, target);
        assertEquals(PlaceStatus.UNCONFIRMED, uncertain.status());
        assertEquals(failed.placed(), uncertain.placed());
        assertEquals(new UnconfirmedPlacement("second", target, "world"), uncertain.unconfirmed());
        assertEquals(List.of("third"), uncertain.unplaced());
    }

    @Test void stopsBeforeAndAfterClickInBothModes() {
        for (var mode : PlacementMode.values()) {
            registered.clear();
            var batch = batch(mode, "box", "next");
            var intent = new ShulkerPlacementIntent();
            AtomicInteger debits = new AtomicInteger();
            assertFalse(intent.settle(true, OptionalInt.of(0), debits::incrementAndGet));
            var before = batch.finish(true, null, null);
            assertEquals(PlaceStatus.STOPPED, before.status());
            assertEquals(List.of("box", "next"), before.unplaced());
            assertTrue(registered.isEmpty());
            intent.sent(1);
            assertFalse(intent.settle(true, OptionalInt.empty(), debits::incrementAndGet));
            assertFalse(intent.settle(false, OptionalInt.of(0), debits::incrementAndGet));
            var pending = batch.finish(true, null, target);
            assertEquals(PlaceStatus.STOPPED, pending.status());
            assertEquals("box", pending.unconfirmed().boxItemKey());
            assertEquals(List.of("next"), pending.unplaced());
            assertEquals(0, debits.get());
            assertTrue(intent.settle(true, OptionalInt.of(0), debits::incrementAndGet));
            assertTrue(intent.settle(true, OptionalInt.of(0), debits::incrementAndGet));
            assertEquals(1, debits.get());
            confirm(batch);
            var after = batch.finish(true, null, null);
            assertEquals(PlaceStatus.STOPPED, after.status());
            assertNull(after.unconfirmed());
            var box = after.placed().getFirst();
            assertEquals(target, box.target());
            assertEquals("world", box.dimensionId());
            if (mode == PlacementMode.TEMPORARY) assertEquals(registered.getFirst(), box.handle());
            else { assertNull(box.handle()); assertTrue(registered.isEmpty()); }
        }
    }

    @Test void rollbackRequiresFreshInventoryExactCountOriginalHandAndEmptySite() {
        var intent = new ShulkerPlacementIntent();
        var batch = batch(PlacementMode.TEMPORARY, "box");
        intent.sent(2);
        assertFalse(intent.confirmRollback(false, true, true, OptionalInt.of(2)));
        assertFalse(intent.confirmRollback(true, false, true, OptionalInt.of(2)));
        assertFalse(intent.confirmRollback(true, true, false, OptionalInt.of(2)));
        assertFalse(intent.confirmRollback(true, true, true, OptionalInt.empty()));
        assertFalse(intent.confirmRollback(true, true, true, OptionalInt.of(1)));
        assertFalse(intent.confirmRollback(true, true, true, OptionalInt.of(3)));
        assertFalse(batch.retryRollback(intent));
        assertEquals(ShulkerPlacementIntent.State.CLICK_SENT, intent.state());
        assertTrue(intent.settle(true, OptionalInt.of(1), () -> {}));
        assertFalse(intent.confirmRollback(true, true, true, OptionalInt.of(2)));
    }

    @Test void rollbackNeverDebitsOrRegistersAndRetriesTwicePerBox() {
        var batch = batch(PlacementMode.TEMPORARY, "box", "box");
        for (int box = 0; box < 2; box++) {
            for (int attempt = 0; attempt < 3; attempt++) {
                var intent = new ShulkerPlacementIntent();
                intent.sent(1);
                assertTrue(intent.confirmRollback(true, true, true, OptionalInt.of(1)));
                assertFalse(intent.settle(true, OptionalInt.of(0), () -> fail("double debit")));
                assertEquals(attempt < 2, batch.retryRollback(intent));
                assertEquals(box, registered.size());
            }
            var stopped = batch.finish(true, null, null);
            assertNull(stopped.unconfirmed());
            assertEquals(2 - box, stopped.unplaced().size());
            if (box == 0) confirm(batch);
        }
    }

    @Test void recoveryChecksDimensionThenExistingReceiptBeforeAskingForSpace() {
        var placed = batch(PlacementMode.TEMPORARY, "a", "b", "c");
        while (!placed.complete()) confirm(placed);
        var batch = new ShulkerRecoveryBatch(new RecoverRequest(registered, true));
        var first = new RecoveredBox(registered.getFirst(), "actual-a", Map.of());
        batch.confirmed(first);
        var wrongWorld = batch.beforeDig("other", () -> fail("inspected another dimension"),
                () -> fail("checked space in another dimension"));
        assertEquals(RecoveryFailureReason.DIMENSION_MISMATCH, wrongWorld.reason());
        assertEquals(registered.get(1), wrongWorld.failedHandle());
        assertEquals(List.of(registered.getLast()), wrongWorld.remainingHandles());
        assertNull(batch.beforeDig("world", () -> true, () -> fail("checked space for an existing pickup")));
        var full = batch.beforeDig("world", () -> false, () -> false);
        assertEquals(RecoverStatus.NEED_RECOVERY_SPACE, full.status());
        assertEquals(1, full.requiredFreeSlots());
        assertEquals(List.of(first), full.recoveredItems());
        assertEquals(registered.subList(1, 3), full.remainingHandles());
    }
}
