package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

class ItemIconRenderQueueTest {
    private static final class FakeSubmitter implements ItemIconRenderQueue.Submitter {
        boolean ready = true;
        int closeCount;
        int maxObservedInFlight;
        int currentInFlight;
        final Deque<Runnable> pendingReadbacks = new ArrayDeque<>();
        final List<String> submittedModels = new ArrayList<>();

        @Override
        public boolean isDeviceReady() {
            return ready;
        }

        @Override
        public boolean submit(String model, Consumer<byte[]> onPixels) {
            submittedModels.add(model);
            currentInFlight++;
            maxObservedInFlight = Math.max(maxObservedInFlight, currentInFlight);
            pendingReadbacks.addLast(() -> {
                currentInFlight--;
                onPixels.accept(new byte[] {(byte) model.length()});
            });
            return true;
        }

        void completeNextReadback() {
            Runnable callback = pendingReadbacks.pollFirst();
            if (callback != null) {
                callback.run();
            }
        }

        @Override
        public void close() {
            closeCount++;
        }
    }

    @Test
    void enforcesPerFrameAndInFlightBudgetsAcrossFiftyIcons() throws Exception {
        var submitter = new FakeSubmitter();
        var encoded = new AtomicInteger();
        try (var queue = new ItemIconRenderQueue(
                submitter,
                pixels -> {
                    encoded.incrementAndGet();
                    return "data:image/png;base64,len" + (pixels[0] & 255);
                },
                Runnable::run,
                2,
                4,
                5_000L)) {
            var requests = new ArrayList<CompletableFuture<String>>();
            var pool = Executors.newFixedThreadPool(8);
            try {
                for (int i = 0; i < 50; i++) {
                    String model = "minecraft:item_" + i;
                    requests.add(CompletableFuture.supplyAsync(() -> queue.render(model), pool));
                }
                awaitQueued(queue, 8);

                // Frame 1: at most 2 submitted.
                queue.drainFrame();
                assertEquals(2, submitter.submittedModels.size());
                assertEquals(2, queue.inFlightCount());

                // Frame 2: reaches 4 in-flight cap.
                queue.drainFrame();
                assertEquals(4, submitter.submittedModels.size());
                assertEquals(4, queue.inFlightCount());

                // Frame 3 with no completed readbacks: blocked by 4 in-flight cap.
                queue.drainFrame();
                assertEquals(4, submitter.submittedModels.size());

                // Complete readbacks and drain frames until all 50 finish.
                for (int step = 0; step < 200; step++) {
                    while (!submitter.pendingReadbacks.isEmpty()) {
                        submitter.completeNextReadback();
                    }
                    queue.drainFrame();
                    if (requests.stream().allMatch(CompletableFuture::isDone)) {
                        break;
                    }
                    Thread.sleep(5);
                }

                for (CompletableFuture<String> future : requests) {
                    assertTrue(future.get(5, TimeUnit.SECONDS)
                            .startsWith("data:image/png;base64,"));
                }
                assertEquals(50, submitter.submittedModels.size());
                assertEquals(50, encoded.get());
                assertTrue(submitter.maxObservedInFlight <= 4);
                assertEquals(0, queue.inFlightCount());
            } finally {
                pool.shutdownNow();
            }
        }
        assertEquals(1, submitter.closeCount);
    }

    @Test
    void returnsEmptyImmediatelyWhenDeviceUnavailable() {
        var submitter = new FakeSubmitter();
        submitter.ready = false;
        try (var queue = new ItemIconRenderQueue(
                submitter, pixels -> "data:image/png;base64,x", Runnable::run, 2, 4, 5_000L)) {
            assertEquals("", queue.render("minecraft:stone"));
            assertEquals(0, submitter.submittedModels.size());
        }
    }

    @Test
    void timeoutSkipsLateEncodingAndReleasesReadbackSlot() throws Exception {
        var submitter = new FakeSubmitter();
        var encoded = new AtomicInteger();
        try (var queue = new ItemIconRenderQueue(
                submitter,
                pixels -> {
                    encoded.incrementAndGet();
                    return "data:image/png;base64,late";
                },
                Runnable::run,
                2,
                1,
                40L)) {
            var pool = Executors.newSingleThreadExecutor();
            try {
                CompletableFuture<String> timedOut = CompletableFuture.supplyAsync(
                        () -> queue.render("minecraft:white_stained_glass"), pool);
                awaitQueued(queue, 1);
                queue.drainFrame();
                assertEquals(1, queue.inFlightCount());

                // No readback fires before timeout -> caller gets empty for CPU fallback.
                assertEquals("", timedOut.get(2, TimeUnit.SECONDS));

                // Late GPU readback finishes afterwards -> releases slot and skips PNG encoding.
                submitter.completeNextReadback();
                assertEquals(0, queue.inFlightCount());
                assertEquals(0, encoded.get());
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void reloadAndCloseDiscardPendingAndLateResults() throws Exception {
        var submitter = new FakeSubmitter();
        var encoded = new AtomicInteger();
        var queue = new ItemIconRenderQueue(
                submitter,
                pixels -> {
                    encoded.incrementAndGet();
                    return "data:image/png;base64,ok";
                },
                Runnable::run,
                2,
                4,
                5_000L);
        var pool = Executors.newFixedThreadPool(2);
        try {
            CompletableFuture<String> first = CompletableFuture.supplyAsync(
                    () -> queue.render("minecraft:glass"), pool);
            awaitQueued(queue, 1);
            queue.drainFrame();
            assertEquals(1, queue.inFlightCount());

            // Resource pack reload invalidates in-flight generation.
            queue.invalidateForReload();
            submitter.completeNextReadback();
            assertEquals("", first.get(2, TimeUnit.SECONDS));
            assertEquals(0, queue.inFlightCount());
            assertEquals(0, encoded.get());

            // Close completes pending requests cleanly and closes submitter once.
            CompletableFuture<String> second = CompletableFuture.supplyAsync(
                    () -> queue.render("minecraft:chest"), pool);
            awaitQueued(queue, 1);
            queue.close();
            queue.close();
            assertEquals("", second.get(2, TimeUnit.SECONDS));
            assertEquals("", queue.render("minecraft:stone"));
            assertEquals(1, submitter.closeCount);
        } finally {
            pool.shutdownNow();
        }
    }

    private static void awaitQueued(ItemIconRenderQueue queue, int expected)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queue.pendingCount() < expected && System.nanoTime() < deadline) {
            Thread.sleep(5);
        }
        assertTrue(queue.pendingCount() >= expected);
    }
}
