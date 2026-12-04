package dev.stowling.automation;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class ContainerSyncTrackerTest {
    @Test
    void initializationDoesNotConfirmAFutureBatchAndWindowNumbersAreNotReused() {
        var tracker = new ContainerSyncTracker();
        Object menu = new Object();
        Object replacement = new Object();
        assertFalse(tracker.ready(menu));
        tracker.initialized(menu);
        var batch = new ContainerSyncTracker.Batch(menu, tracker.generation(menu));
        batch.expect(1);
        assertTrue(tracker.ready(menu));
        assertFalse(batch.answered(menu, tracker.generation(menu)));
        tracker.initialized(menu);
        assertTrue(batch.answered(menu, tracker.generation(menu)));
        tracker.initialized(replacement);
        assertFalse(batch.answered(replacement, tracker.generation(replacement)));
    }
}
