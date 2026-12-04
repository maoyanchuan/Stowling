package dev.stowling.client.automation;

import static dev.stowling.client.automation.DepositBatchConfirmation.Mode.LIVE;
import static dev.stowling.client.automation.DepositBatchConfirmation.Mode.SERVER_SNAPSHOT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.stowling.automation.ContainerInteractionBatch;
import dev.stowling.automation.ContainerSyncTracker;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class DepositBatchConfirmationTest {
    @Test
    void aFullUnlockedBackpackSharesOneBatchAndWaitsForItsLastServerSnapshot() {
        Object menu = new Object();
        var batch = new DepositBatchConfirmation();
        var budget = new ContainerInteractionBatch("oak_log", true);
        for (int slot = 0; slot < 34; slot++) {
            assertTrue(budget.accepts("oak_log", 1));
            budget.record(64, 1);
            batch.record("oak_log", 64, key -> new ContainerItemCounts(2176, 128, 0));
        }
        assertEquals(2176, budget.count());
        var batchReplies = new ContainerSyncTracker.Batch(menu, 10);
        batchReplies.expect(34);

        for (int response = 1; response < 34; response++) {
            int containerCount = 128 + response * 64;
            assertFalse(observe(batch, batchReplies, menu, 10 + response,
                    key -> new ContainerItemCounts(2176, containerCount, 0)));
            assertFalse(batch.settled());
            assertTrue(batch.accepted().isEmpty());
        }

        assertTrue(observe(batch, batchReplies, menu, 44, key -> new ContainerItemCounts(2176, 2304, 0)));
        assertTrue(batch.fullyAccepted());
        assertEquals(Map.of("oak_log", 2176), batch.accepted());
    }

    @Test
    void mixedItemWaveConfirmsPartialAndRejectedStacksOnlyAfterAllResponses() {
        Object menu = new Object();
        var batch = new DepositBatchConfirmation();
        var before = Map.of("stone", new ContainerItemCounts(128, 20, 0),
                "disc#a", new ContainerItemCounts(1, 0, 0), "disc#b", new ContainerItemCounts(1, 0, 0));
        batch.record("stone", 64, before::get);
        batch.record("disc#a", 1, before::get);
        batch.record("stone", 64, before::get);
        batch.record("disc#b", 1, before::get);
        var batchReplies = new ContainerSyncTracker.Batch(menu, 5);
        batchReplies.expect(4);
        var after = Map.of("stone", new ContainerItemCounts(63, 85, 0),
                "disc#a", new ContainerItemCounts(0, 1, 0), "disc#b", new ContainerItemCounts(1, 0, 0));

        assertFalse(observe(batch, batchReplies, menu, 8, after::get));
        assertFalse(batch.settled());
        assertTrue(batch.accepted().isEmpty());
        assertTrue(observe(batch, batchReplies, menu, 9, after::get));
        assertTrue(batch.settled());
        assertFalse(batch.fullyAccepted());
        assertEquals(Map.of("stone", 65, "disc#a", 1), batch.accepted());
    }

    @Test
    void laterWavesCannotUseAnEarlierResponseOrAReplacementMenu() {
        Object menu = new Object();
        var batch = new DepositBatchConfirmation();
        batch.record("stone", 128, key -> new ContainerItemCounts(128, 2176, 0));
        var batchReplies = new ContainerSyncTracker.Batch(menu, 44);
        batchReplies.expect(2);

        assertFalse(observe(batch, batchReplies, menu, 44, key -> new ContainerItemCounts(0, 2304, 0)));
        assertFalse(observe(batch, batchReplies, menu, 45, key -> new ContainerItemCounts(0, 2304, 0)));
        assertFalse(observe(batch, batchReplies, new Object(), 100, key -> new ContainerItemCounts(0, 2304, 0)));
        assertTrue(batch.accepted().isEmpty());
        assertTrue(observe(batch, batchReplies, menu, 46, key -> new ContainerItemCounts(0, 2304, 0)));
        assertEquals(Map.of("stone", 128), batch.accepted());
    }

    @Test
    void aServerWaveMustIncludeAtLeastOneResponse() {
        var replies = new ContainerSyncTracker.Batch(new Object(), 1);
        assertThrows(IllegalArgumentException.class, () -> replies.expect(0));
    }

    @Test
    void clientPredictionNeverConfirmsAnOrdinaryBatch() {
        Object menu = new Object();
        var batch = new DepositBatchConfirmation();
        batch.record("stone", 64, key -> new ContainerItemCounts(64, 0, 0));
        var batchReplies = new ContainerSyncTracker.Batch(menu, 1);
        batchReplies.expect(1);
        for (int tick = 0; tick < 100; tick++) {
            assertFalse(observe(batch, batchReplies, menu, 1, key -> new ContainerItemCounts(0, 64, 0)));
        }
        assertFalse(batch.settled());
        assertTrue(batch.accepted().isEmpty());
    }

    @Test
    void sameMenuServerSnapshotConfirmsDespiteRefillAndDelayedReceipts() {
        Object menu = new Object();
        var batch = new DepositBatchConfirmation();
        batch.record("stone", 64, key -> new ContainerItemCounts(64, 20, 0));
        var batchReplies = new ContainerSyncTracker.Batch(menu, 3);
        batchReplies.expect(1);
        assertTrue(observe(batch, batchReplies, menu, 4, key -> new ContainerItemCounts(128, 84, 0)));
        assertTrue(batch.fullyAccepted());
        assertEquals(Map.of("stone", 64), batch.accepted());
    }

    @Test
    void reusedWindowOrOldGenerationCannotConfirmAnotherBatch() {
        Object first = new Object();
        Object second = new Object();
        var batch = new DepositBatchConfirmation();
        batch.record("stone", 64, key -> new ContainerItemCounts(64, 0, 0));
        var batchReplies = new ContainerSyncTracker.Batch(second, 2);
        batchReplies.expect(1);
        assertFalse(observe(batch, batchReplies, first, 99, key -> new ContainerItemCounts(0, 64, 0)));
        assertFalse(observe(batch, batchReplies, second, 2, key -> new ContainerItemCounts(0, 64, 0)));
        assertTrue(batch.accepted().isEmpty());
    }

    @Test
    void authoritativePartialAcceptanceAndRollbackPreserveRemainingCargo() {
        Object menu = new Object();
        var partial = new DepositBatchConfirmation();
        partial.record("stone", 64, key -> new ContainerItemCounts(64, 20, 0));
        var partialReplies = new ContainerSyncTracker.Batch(menu, 1);
        partialReplies.expect(1);
        observe(partial, partialReplies, menu, 2, key -> new ContainerItemCounts(61, 23, 0));
        assertTrue(partial.settled());
        assertFalse(partial.fullyAccepted());
        assertEquals(Map.of("stone", 3), partial.accepted());
        var rejected = new DepositBatchConfirmation();
        rejected.record("stone", 64, key -> new ContainerItemCounts(64, 23, 0));
        var rejectedReplies = new ContainerSyncTracker.Batch(menu, 2);
        rejectedReplies.expect(1);
        observe(rejected, rejectedReplies, menu, 3, key -> new ContainerItemCounts(64, 23, 0));
        assertTrue(rejected.settled());
        assertTrue(rejected.accepted().isEmpty());
    }

    private static boolean observe(DepositBatchConfirmation batch, ContainerSyncTracker.Batch replies,
            Object menu, long generation, java.util.function.Function<String, ContainerItemCounts> counts) {
        if (!replies.answered(menu, generation)) return false;
        batch.observeDestination(key -> counts.apply(key).container());
        return true;
    }

    @Test
    void continuousRefillsConfirmOnlyTheOriginalBatchWithoutWaitingForAnEmptyBackpack() {
        var batch = new DepositBatchConfirmation();
        batch.record("stone", 64, key -> new ContainerItemCounts(64, 0, 0));

        batch.observe(LIVE, key -> new ContainerItemCounts(64, 64, 64));
        assertFalse(batch.settled());
        batch.observe(LIVE, key -> new ContainerItemCounts(96, 64, 96));

        assertTrue(batch.fullyAccepted());
        assertEquals(Map.of("stone", 64), batch.accepted());
        assertFalse(batch.stalled(Duration.ofSeconds(30)));
    }

    @Test
    void legacyBusinessBatchCanRequestAnAuthoritativeRereadAfterTwoSeconds() {
        var batch = new DepositBatchConfirmation();
        batch.record("stone", 64, key -> new ContainerItemCounts(64, 0, 0));
        batch.observe(LIVE, key -> new ContainerItemCounts(64, 0, 0));

        assertFalse(batch.stalled(Duration.ofMillis(1999)));
        assertTrue(batch.stalled(Duration.ofSeconds(2)));
        batch.resetUnsettled();
        batch.observe(SERVER_SNAPSHOT, key -> new ContainerItemCounts(64, 64, 64));
        batch.observe(SERVER_SNAPSHOT, key -> new ContainerItemCounts(64, 64, 64));
        assertTrue(batch.fullyAccepted());
        assertFalse(batch.stalled(Duration.ofSeconds(3)));
    }

    @Test
    void differentItemsAndExactVariantsShareTwoConfirmationPolls() {
        var batch = new DepositBatchConfirmation();
        var before = Map.of("stone", new ContainerItemCounts(128, 32, 0), "disc#a", new ContainerItemCounts(8, 0, 10),
                "disc#b", new ContainerItemCounts(3, 0, 0));
        batch.record("stone", 64, before::get);
        batch.record("disc#a", 8, before::get);
        batch.record("stone", 64, before::get);
        batch.record("disc#b", 2, before::get);
        var after = Map.of("stone", new ContainerItemCounts(0, 160, 0), "disc#a", new ContainerItemCounts(8, 8, 18),
                "disc#b", new ContainerItemCounts(1, 2, 0));

        assertFalse(batch.observe(LIVE, after::get));
        assertFalse(batch.settled());
        assertEquals(Map.of(), batch.accepted());
        assertFalse(batch.observe(LIVE, after::get));
        assertTrue(batch.settled());
        assertTrue(batch.fullyAccepted());
        assertEquals(Map.of("stone", 128, "disc#a", 8, "disc#b", 2), batch.accepted());
    }

    @Test
    void rereadPreservesAcceptedItemsAndAccountsForPartialAndRejectedMoves() {
        var batch = new DepositBatchConfirmation();
        batch.record("stone", 64, key -> new ContainerItemCounts(64, 0, 0));
        batch.record("disc", 8, key -> new ContainerItemCounts(8, 10, 4));
        batch.record("dirt", 64, key -> new ContainerItemCounts(64, 0, 0));
        var first = Map.of("stone", new ContainerItemCounts(0, 64, 0), "disc", new ContainerItemCounts(8, 10, 4),
                "dirt", new ContainerItemCounts(64, 0, 0));
        var second = Map.of("stone", new ContainerItemCounts(0, 64, 0), "disc", new ContainerItemCounts(8, 13, 4),
                "dirt", new ContainerItemCounts(64, 0, 0));

        assertFalse(batch.observe(LIVE, first::get));
        assertTrue(batch.observe(LIVE, second::get));
        assertEquals(Map.of("stone", 64), batch.accepted());
        batch.resetUnsettled();
        batch.observe(SERVER_SNAPSHOT, second::get);
        assertFalse(batch.settled());
        batch.observe(SERVER_SNAPSHOT, second::get);
        assertTrue(batch.settled());
        assertFalse(batch.fullyAccepted());
        assertEquals(Map.of("stone", 64, "disc", 3), batch.accepted());
    }

    @Test
    void invalidSnapshotDeltaDoesNotDiscardOtherConfirmedItems() {
        var batch = new DepositBatchConfirmation();
        batch.record("stone", 64, key -> new ContainerItemCounts(64, 0, 0));
        batch.record("disc", 8, key -> new ContainerItemCounts(8, 10, 4));
        var after = Map.of("stone", new ContainerItemCounts(0, 64, 0), "disc", new ContainerItemCounts(8, 19, 4));

        batch.observe(SERVER_SNAPSHOT, after::get);
        assertFalse(batch.settled());
        assertEquals(Map.of("stone", 64), batch.accepted());
    }
}
