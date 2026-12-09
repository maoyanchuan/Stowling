package dev.stowling.client.automation;

import dev.stowling.inventory.WarehouseInventory;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/** Only the web display shares snapshots. A timed-out HTTP waiter does not cancel the game job. */
final class WarehouseSnapshotCache {
    private final LongSupplier version;
    private final LongSupplier nanoTime;
    private final Supplier<CompletableFuture<WarehouseInventory>> collect;
    private CompletableFuture<WarehouseInventory> flight;
    private long generation;
    private WarehouseInventory snapshot;
    private long completedAt;

    WarehouseSnapshotCache(LongSupplier version, LongSupplier nanoTime,
            Supplier<CompletableFuture<WarehouseInventory>> collect) {
        this.version = version;
        this.nanoTime = nanoTime;
        this.collect = collect;
    }

    synchronized CompletableFuture<WarehouseInventory> get(boolean force) {
        long current = version.getAsLong();
        if (flight != null) {
            if (generation == current) return flight;
            // Wait for the obsolete traversal before requesting the current generation.
            return flight.handle((ignored, error) -> null).thenCompose(ignored -> get(false));
        }
        if (!force && generation == current && snapshot != null
                && nanoTime.getAsLong() - completedAt < TimeUnit.SECONDS.toNanos(5)) {
            return CompletableFuture.completedFuture(snapshot);
        }
        generation = current;
        snapshot = null;
        var shared = new CompletableFuture<WarehouseInventory>();
        flight = shared;
        try {
            collect.get().whenComplete((value, error) -> finish(shared, value, error));
        } catch (RuntimeException error) {
            finish(shared, null, error);
        }
        return shared;
    }

    private synchronized void finish(CompletableFuture<WarehouseInventory> shared,
            WarehouseInventory value, Throwable error) {
        flight = null;
        if (error == null) {
            snapshot = value;
            completedAt = nanoTime.getAsLong();
            shared.complete(value);
        } else {
            shared.completeExceptionally(error);
        }
    }
}
