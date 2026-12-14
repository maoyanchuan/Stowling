package dev.stowling.client.automation;

import dev.stowling.automation.CategoryZoneResult;
import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.category.UnstackableCategoryRule;
import dev.stowling.v2.model.*;
import dev.stowling.v2.runtime.modules.WarehouseStock;
import java.util.*;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class RestockTargetsTest {
    private static final String ITEM = "minecraft:stone";
    private static final String BOX = "minecraft:blue_shulker_box#s1@minecraft:stone";
    private static ContainerTarget target(int x, StoragePolicy policy) {
        return new ContainerTarget(new BlockPosition(x, 0, 0), "minecraft:chest", null, policy);
    }
    private static RestockStock read(int slots, RestockStock.Stack... stacks) {
        return new RestockStock(slots, List.of(stacks));
    }
    private static RestockStock.Stack loose(int n, int size) {
        return new RestockStock.Stack(ITEM, n, size, Map.of());
    }
    private static RestockStock.Stack box(int n) {
        return new RestockStock.Stack(BOX, 1, 1, Map.of(ITEM, n));
    }

    @Test void restockUsesSharedHistoryUntilAnActualVisitOrInvalidation() {
        var target = target(1, StoragePolicy.DEFAULT);
        var old = read(27, loose(32, 64));
        var stock = new WarehouseStock(ContainerTarget::physicalPosition, t -> Optional.of(old));
        assertEquals(old, RestockStock.recorded(stock, target).orElseThrow());
        var current = read(27, loose(45, 64));
        stock.observe(target, current);
        assertEquals(current, RestockStock.recorded(stock, target).orElseThrow());
        stock.forget(target);
        assertTrue(RestockStock.recorded(stock, target).isEmpty());
    }

    @Test void shortlistKeepsCachedFullChestsAndPreservesZoneOrder() {
        var full = target(1, StoragePolicy.DEFAULT);
        var partial = target(2, StoragePolicy.DEFAULT);
        var missing = target(3, StoragePolicy.DEFAULT);
        var history = new WarehouseStock();
        history.observe(full, read(1, loose(64, 64)));
        history.observe(partial, read(1, loose(63, 64)));
        var zones = List.of(CategoryZoneResult.success(Map.of(ITEM, List.of(full, partial))),
                CategoryZoneResult.success(Map.of(UnstackableCategoryRule.CATEGORY + "/potions", List.of(missing))),
                CategoryZoneResult.success(Map.of(ITEM, List.of(missing, partial))));
        var shortlist = RestockTargets.shortlist(zones, history, key -> {
            assertEquals(ITEM, key);
            return 64;
        }, ref -> List.of());
        assertEquals(List.of(full, partial, missing), shortlist.stream().map(RestockTargets.Candidate::target).toList());
        assertTrue(history.contents(missing).isEmpty());
    }

    @Test void allFourPoliciesUseRealStackLimitsAndApplyRoundAllowance() {
        for (int size : List.of(16, 64)) {
            for (var mode : StorageMode.values()) {
                var policy = new StoragePolicy(mode, 50, false, null, false,
                        mode == StorageMode.PER_ITEM_MIXED ? 2 : null, null);
                var t = target(1, policy);
                var gap = RestockTargets.assess(ITEM, size, List.of(new RestockTargets.Candidate(ITEM, size, t, false)), 2,
                        Map.of(t.position(), read(54, loose(size / 2, size), box(26 * size))));
                int looseSlots = switch (mode) {
                    case NORMAL -> 53;
                    case BOX_ONLY -> 0;
                    case MIXED -> 27;
                    case PER_ITEM_MIXED -> 2;
                };
                int boxes = mode == StorageMode.NORMAL ? 0 : 52 - Math.max(0, looseSlots - 1);
                int looseRoom = Math.max(0, looseSlots * size - size / 2);
                int topUp = mode == StorageMode.NORMAL ? 0 : size;
                assertEquals(looseRoom + boxes * 27L * size + topUp, gap.capacity(), mode.name());
                assertEquals(2, gap.wantedItems());
                var delivery = RestockTargets.deliver(gap, gap.capacity() + 7, Map.of("planks", 3L), Map.of("bucket", 1L));
                var move = delivery.allocations().getFirst();
                assertEquals(looseRoom, move.loose());
                assertEquals(boxes, move.fullBoxes());
                assertEquals(topUp, move.topUps().stream().mapToInt(RestockTargets.TopUp::capacity).sum());
                assertEquals(Map.of(ITEM, 7L, "planks", 3L, "bucket", 1L), delivery.remainder());
            }
        }
    }

    @Test void unreadIsUnknownAndSharedExternalHalfBoxesCountOnlyOnce() {
        String ref = "region:" + UUID.randomUUID();
        var policy = new StoragePolicy(StorageMode.BOX_ONLY, 0, true, null, false, null, ref);
        var a = target(1, policy);
        var b = target(2, policy);
        var failed = target(3, policy);
        var ext = target(4, policy);
        var occupied = read(1, box(432));
        var history = new WarehouseStock();
        history.observe(a, occupied);
        var claims = RestockTargets.shortlist(List.of(CategoryZoneResult.success(Map.of(ITEM, List.of(a, b, failed)))),
                history, k -> 16, key -> List.of(ext, ext, a));
        assertEquals(List.of(a, b, failed, ext), claims.stream().map(RestockTargets.Candidate::target).toList());
        var observed = Map.of(a.position(), occupied, b.position(), occupied, ext.position(), read(54, box(1)));
        var gap = RestockTargets.assess(ITEM, 16, claims, 8, observed);
        assertEquals(431, gap.capacity());
        assertEquals(8, gap.wantedItems());
        assertEquals("", gap.reason());
        assertEquals(List.of(failed), gap.unknown());
        assertEquals("库存未知", RestockTargets.assess(ITEM, 16, claims, 8, Map.of()).reason());
    }

    @Test void mixedKeepsOneWholeBoxWhenUnpackingWouldStrandTheRest() {
        var t = target(1, new StoragePolicy(StorageMode.MIXED, 50, false, null, false, 1, null));
        var gap = RestockTargets.assess(ITEM, 64, List.of(new RestockTargets.Candidate(ITEM, 64, t, false)),
                1, Map.of(t.position(), read(2)));
        var whole = RestockTargets.deliver(gap, 1728, Map.of(), Map.of());
        assertEquals(1, whole.allocations().getFirst().fullBoxes());
        assertTrue(whole.remainder().isEmpty());
        var extra = RestockTargets.deliver(gap, 1740, Map.of(), Map.of());
        assertEquals(12, extra.allocations().getFirst().loose());
        assertEquals(1, extra.allocations().getFirst().fullBoxes());
    }
}

