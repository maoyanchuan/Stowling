package dev.stowling.v2.runtime.modules;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerTarget;
import dev.stowling.domain.BlockPosition;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class WarehouseSettlementTest {
    private static final String ITEM = "minecraft:anvil";
    private static final ContainerTarget FIRST = new ContainerTarget(new BlockPosition(0, 64, 1), "chest");
    private static final ContainerTarget SECOND = new ContainerTarget(new BlockPosition(2, 64, 1), "barrel");

    @Test
    void reopenReportsOnlyNewMovementsAndDoesNotAddThemToANewerObservation() {
        var stock = new WarehouseStock();
        stock.observe(FIRST, Map.of(ITEM, 8));
        var deposit = stock.begin(FIRST, false);
        assertEquals(Map.of(ITEM, 40), deposit.settle(Map.of(ITEM, 40)));
        assertEquals(Map.of(ITEM, 48), stock.contents(FIRST).orElseThrow());
        stock.observe(FIRST, Map.of(ITEM, 43));
        assertEquals(Map.of(), deposit.settle(Map.of(ITEM, 40)));
        assertEquals(Map.of(ITEM, 3), deposit.settle(Map.of(ITEM, 43)));
        assertEquals(Map.of(ITEM, 43), stock.contents(FIRST).orElseThrow());
        var withdrawal = stock.begin(FIRST, true);
        withdrawal.settle(Map.of(ITEM, 3));
        assertEquals(Map.of(ITEM, 40), stock.contents(FIRST).orElseThrow());
    }

    @Test
    void nextContainerReceivesOnlyTheUnmovedRemainderOfTheRequest() {
        var requested = new ArrayList<Map<String, Integer>>();
        var range = new WarehouseDepositRange<>(List.of(FIRST, SECOND), Map.of(ITEM, 64), true,
                (target, items) -> {
                    requested.add(items);
                    return new Visit(target, target == FIRST ? Map.of(ITEM, 40) : items, Map.of());
                }, (visit, result) -> {});
        range.start();
        range.tick();
        assertEquals(TaskModuleState.SUCCEEDED, range.tick().state());
        assertEquals(List.of(Map.of(ITEM, 64), Map.of(ITEM, 24)), requested);
        assertEquals(Map.of(ITEM, 24), range.details().get(FIRST).confirmedUnmoved());
        assertEquals(Map.of(ITEM, 64), range.confirmed());
        assertTrue(range.remaining().isEmpty());
    }

    @Test
    void unresolvedPartialResultStopsTheWholeRangeAndRemainsAvailableOnRepeatPoll() {
        var range = new WarehouseDepositRange<>(List.of(FIRST, SECOND), Map.of(ITEM, 64), true,
                (target, items) -> new Visit(target, Map.of(ITEM, 40), Map.of(ITEM, 8)),
                (visit, result) -> {});
        var result = range.start();
        assertEquals(TaskModuleState.FAILED, result.state());
        assertSame(result, range.tick());
        assertEquals(Map.of(ITEM, 16), range.details().get(FIRST).confirmedUnmoved());
        assertEquals(Map.of(ITEM, 8), result.unconfirmed());
        assertEquals(Map.of(ITEM, 24), range.remaining());
        assertEquals(List.of(FIRST), List.copyOf(range.details().keySet()));
    }

    private record Visit(ContainerTarget target, Map<String, Integer> transferred,
            Map<String, Integer> unresolved) implements WarehouseDepositRange.Visit {
        public TaskModuleResult start() { return tick(); }

        public TaskModuleResult tick() {
            return unresolved.isEmpty() ? TaskModuleResult.succeeded("settled")
                    : TaskModuleResult.unconfirmed("interrupted", unresolved);
        }

        public void cancel() {}
    }
}
