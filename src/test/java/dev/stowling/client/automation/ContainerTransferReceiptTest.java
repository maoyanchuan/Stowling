package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.*;

import java.util.Map;
import org.junit.jupiter.api.Test;

class ContainerTransferReceiptTest {
    private static final String ANVIL = "minecraft:anvil";

    @Test
    void cleanupAndReopeningDoNotBookTheSameIronAnvilsTwice() {
        var withdrawal = new ContainerTransferReceipt();
        var batch = withdrawal.beginBatch();
        var before = new ContainerItemCounts(0, 1472, 12);
        var after = new ContainerItemCounts(1475, 0, 15);
        var acquired = Map.of(ANVIL, before.confirmedWithdrawal(after, 1472).orElseThrow());
        assertEquals(Map.of(ANVIL, 1472), batch.settle(acquired));
        var deposit = new ContainerTransferReceipt();
        assertTrue(deposit.confirmed().isEmpty());

        var outgoing = deposit.beginBatch();
        var plan = new StorageTransferBatchConfirmation(Map.of(ANVIL, after),
                Map.of(ANVIL, 1472), false, false);
        var originalReply = new ContainerItemCounts(835, 640, 15);
        var accepted = plan.interrupted(key -> originalReply, true, true).accepted();
        assertEquals(Map.of(ANVIL, 640), outgoing.settle(accepted));
        assertTrue(outgoing.settle(accepted).isEmpty());
        assertTrue(batch.settle(acquired).isEmpty());
        assertEquals(832, withdrawal.confirmed().get(ANVIL) - deposit.confirmed().get(ANVIL));
    }

    @Test
    void interruptedWaveUsesOnlyCorroboratedServerCountsForEachExactKey() {
        var before = new ContainerItemCounts(0, 32, 0);
        var named = ANVIL + "#named";
        var plan = new StorageTransferBatchConfirmation(Map.of(ANVIL, before, named, before),
                Map.of(ANVIL, 32, named, 32), true, false);
        var counts = Map.of(ANVIL, new ContainerItemCounts(22, 12, 2),
                named, new ContainerItemCounts(12, 32, 0));
        var finalReply = plan.interrupted(counts::get, true, true);
        assertEquals(Map.of(ANVIL, 20), finalReply.accepted());
        assertEquals(Map.of(named, 32), finalReply.unconfirmed());
        assertEquals(Map.of(ANVIL, 12, named, 32), plan.interrupted(counts::get, true, false).unconfirmed());
        assertTrue(plan.interrupted(counts::get, false, true).accepted().isEmpty());
    }

    @Test
    void partialReplyDoesNotReleaseTheUnansweredQuantityForRetry() {
        var batch = new DepositBatchConfirmation();
        batch.record(ANVIL, 64, key -> new ContainerItemCounts(64, 0, 0));
        assertEquals(Map.of(ANVIL, 64), batch.unconfirmed(false));
        batch.observeDestination(key -> 40);
        assertEquals(Map.of(ANVIL, 40), batch.accepted());
        assertEquals(Map.of(ANVIL, 24), batch.unconfirmed(false));
        assertTrue(batch.unconfirmed(true).isEmpty());
    }
}
