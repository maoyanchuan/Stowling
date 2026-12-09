package dev.stowling.client.automation;

import dev.stowling.inventory.WarehouseInventory;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WarehouseSnapshotCacheTest {
    private final AtomicLong version = new AtomicLong();
    private final AtomicLong time = new AtomicLong();
    private final List<CompletableFuture<WarehouseInventory>> submissions = new ArrayList<>();
    private final WarehouseSnapshotCache cache = new WarehouseSnapshotCache(version::get, time::get, () -> {
        var submission = new CompletableFuture<WarehouseInventory>();
        submissions.add(submission);
        return submission;
    });

    private WarehouseInventory finish(int index) {
        var value = new WarehouseInventory("READY", "", "", Instant.EPOCH, List.of(), List.of());
        submissions.get(index).complete(value);
        return value;
    }

    @Test void sharesPendingRefreshAndExpiresFiveSecondsAfterCompletion() {
        var first = cache.get(false);
        assertSame(first, cache.get(true));
        assertSame(first, cache.get(false));
        time.set(TimeUnit.SECONDS.toNanos(8));
        var value = finish(0);
        time.addAndGet(TimeUnit.SECONDS.toNanos(4));
        assertSame(value, cache.get(false).join());
        var forced = cache.get(true);
        assertSame(forced, cache.get(false));
        assertSame(finish(1), forced.join());
        time.addAndGet(TimeUnit.SECONDS.toNanos(5));
        assertFalse(cache.get(false).isDone());
        assertEquals(3, submissions.size());
    }

    @Test void invalidationDuringTraversalCoalescesNewWaitersAndFailureCanRetry() {
        var obsolete = cache.get(false);
        version.incrementAndGet();
        var second = cache.get(false);
        var third = cache.get(true);
        assertEquals(1, submissions.size());
        assertSame(finish(0), obsolete.join());
        assertFalse(second.isDone());
        assertEquals(2, submissions.size());
        submissions.get(1).completeExceptionally(new IllegalStateException("offline"));
        assertTrue(second.isCompletedExceptionally());
        assertTrue(third.isCompletedExceptionally());
        var retry = cache.get(false);
        assertSame(finish(2), retry.join());
        version.incrementAndGet();
        assertFalse(cache.get(false).isDone());
        assertEquals(4, submissions.size());
    }
}
