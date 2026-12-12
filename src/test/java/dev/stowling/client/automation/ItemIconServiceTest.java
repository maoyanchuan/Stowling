package dev.stowling.client.automation;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class ItemIconServiceTest {
    @Test
    void fourOverlappingRequestsShareOneGeneration() throws Exception {
        var calls = new AtomicInteger();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var service = new ItemIconService(model -> {
            calls.incrementAndGet();
            started.countDown();
            awaitRelease(release);
            return model;
        }, null, 2, () -> 0);

        try (var workers = Executors.newFixedThreadPool(4)) {
            var first = workers.submit(() -> service.request("stone"));
            try {
                assertTrue(started.await(5, SECONDS));
                var others = List.of("minecraft:stone", "stone", "minecraft:stone").stream()
                        .map(model -> workers.submit(() -> service.request(model)))
                        .toList();
                CompletableFuture<String> shared = others.getFirst().get(5, SECONDS);
                for (var other : others) {
                    assertSame(shared, other.get(5, SECONDS));
                }
                release.countDown();
                assertSame(shared, first.get(5, SECONDS));
                assertEquals("minecraft:stone", shared.join());
                assertEquals(1, calls.get());
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void capacityEvictsLeastRecentlyAccessedIcon() {
        var calls = new AtomicInteger();
        var service = new ItemIconService(model -> model + calls.incrementAndGet(),
                null, 2, () -> 0);
        assertEquals("minecraft:stone1", service.request("stone").join());
        assertEquals("minecraft:dirt2", service.request("dirt").join());
        assertEquals("minecraft:stone1", service.request("stone").join());
        assertEquals("minecraft:sand3", service.request("sand").join());
        assertEquals("minecraft:stone1", service.request("stone").join());
        assertEquals("minecraft:dirt4", service.request("dirt").join());
    }

    @Test
    void reloadClearsFinishedIconsAndRejectsLateWrites() throws Exception {
        var calls = new AtomicInteger();
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var service = new ItemIconService(model -> {
            int call = calls.incrementAndGet();
            if (call == 2) {
                started.countDown();
                awaitRelease(release);
            }
            return model + call;
        }, null, 4, () -> 0);

        assertEquals("minecraft:dirt1", service.request("dirt").join());
        try (var worker = Executors.newSingleThreadExecutor()) {
            var old = worker.submit(() -> service.request("stone").join());
            try {
                assertTrue(started.await(5, SECONDS));
                service.invalidateForReload();
                assertEquals("minecraft:dirt3", service.request("dirt").get(5, SECONDS));
                assertEquals("minecraft:stone4", service.request("stone").get(5, SECONDS));
            } finally {
                release.countDown();
            }
            assertEquals("minecraft:stone2", old.get(5, SECONDS));
            assertEquals("minecraft:stone4", service.request("stone").join());
            assertEquals(4, calls.get());
        }
    }

    @Test
    void fallbackExpiresFiveSecondsAfterGenerationEvenWhenReadAgain() {
        var now = new AtomicLong();
        var primaryCalls = new AtomicInteger();
        var fallbackCalls = new AtomicInteger();
        var service = new ItemIconService(model -> {
            if (primaryCalls.incrementAndGet() == 1) {
                throw new IllegalStateException("renderer unavailable");
            }
            return "primary";
        }, model -> "fallback" + fallbackCalls.incrementAndGet(), 2, now::get);

        assertEquals("fallback1", service.request("stone").join());
        now.set(Duration.ofSeconds(5).toNanos() - 1);
        assertEquals("fallback1", service.request("stone").join());
        now.incrementAndGet();
        assertEquals("primary", service.request("stone").join());
        now.set(Duration.ofDays(1).toNanos());
        assertEquals("primary", service.request("stone").join());
        assertEquals(2, primaryCalls.get());
        assertEquals(1, fallbackCalls.get());
    }

    @Test
    void emptyAndFailedAttemptsAreImmediatelyRetryable() {
        var primaryCalls = new AtomicInteger();
        var fallbackCalls = new AtomicInteger();
        var service = new ItemIconService(
                model -> primaryCalls.incrementAndGet() <= 2 ? "" : "ready",
                model -> {
                    if (fallbackCalls.incrementAndGet() == 1) {
                        return "";
                    }
                    throw new IllegalStateException("resources unavailable");
                }, 2, () -> 0);

        assertEquals("", service.request("stone").join());
        assertEquals("", service.request("stone").join());
        assertEquals("ready", service.request("stone").join());
        assertEquals(2, fallbackCalls.get());
    }

    private static void awaitRelease(CountDownLatch release) {
        try {
            assertTrue(release.await(10, SECONDS));
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            throw new AssertionError(exception);
        }
    }
}
