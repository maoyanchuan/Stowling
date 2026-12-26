package dev.stowling.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

class BaritoneShutdownTest {
    private static final String TEST_PREFIX = BaritoneShutdownTest.class.getName() + "$";

    @Test
    void shutsDownStaticAndNestedExecutorsAndCancelsPathing() throws Exception {
        ThreadPoolExecutor staticPool = new ThreadPoolExecutor(
                4, Integer.MAX_VALUE, 60L, TimeUnit.SECONDS, new SynchronousQueue<>()
        );
        ExecutorService nestedPool = Executors.newSingleThreadExecutor();
        CountDownLatch workersStarted = new CountDownLatch(2);
        LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>();

        staticPool.execute(() -> {
            workersStarted.countDown();
            try {
                queue.take();
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        staticPool.execute(() -> {
            workersStarted.countDown();
            try {
                Thread.sleep(600_000L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        });
        assertTrue(workersStarted.await(2, TimeUnit.SECONDS));

        FakeBaritone.sharedPool = staticPool;
        try {
            FakePathingBehavior pathing = new FakePathingBehavior();
            FakeBaritone baritone = new FakeBaritone(pathing, new FakeElytraProcess(nestedPool));
            baritone.selfCycle = baritone;

            int stopped = BaritoneShutdown.shutdownInstances(List.of(baritone), TEST_PREFIX);

            assertEquals(2, stopped);
            assertTrue(pathing.cancelled.get());
            assertTrue(staticPool.isShutdown());
            assertTrue(staticPool.isTerminated());
            assertTrue(nestedPool.isShutdown());
            assertTrue(nestedPool.isTerminated());
        } finally {
            FakeBaritone.sharedPool = null;
            staticPool.shutdownNow();
            nestedPool.shutdownNow();
        }
    }

    @Test
    void ignoresCommonPoolAndForeignExecutors() {
        ExecutorService foreignPool = Executors.newSingleThreadExecutor(
                Thread.ofPlatform().daemon().factory()
        );
        try {
            ForeignHolder foreign = new ForeignHolder(foreignPool);
            FakeBaritoneWithForeign instance = new FakeBaritoneWithForeign(
                    ForkJoinPool.commonPool(), foreign
            );

            int stopped = BaritoneShutdown.shutdownInstances(List.of(instance), TEST_PREFIX);

            assertEquals(0, stopped);
            assertFalse(ForkJoinPool.commonPool().isShutdown());
            assertFalse(foreignPool.isShutdown());
        } finally {
            foreignPool.shutdownNow();
        }
    }

    @Test
    void handlesEmptyInputSafely() {
        assertEquals(0, BaritoneShutdown.shutdownInstances(List.of(), TEST_PREFIX));
        assertEquals(0, BaritoneShutdown.shutdownInstances(null, TEST_PREFIX));
    }

    static final class FakePathingBehavior {
        final AtomicBoolean cancelled = new AtomicBoolean();

        public void cancelEverything() {
            cancelled.set(true);
        }
    }

    static final class FakeElytraProcess {
        final ExecutorService worker;

        FakeElytraProcess(ExecutorService worker) {
            this.worker = worker;
        }
    }

    static final class FakeBaritone {
        static ThreadPoolExecutor sharedPool;
        private final FakePathingBehavior pathing;
        private final FakeElytraProcess elytra;
        FakeBaritone selfCycle;

        FakeBaritone(FakePathingBehavior pathing, FakeElytraProcess elytra) {
            this.pathing = pathing;
            this.elytra = elytra;
        }

        public FakePathingBehavior getPathingBehavior() {
            return pathing;
        }
    }

    static final class FakeBaritoneWithForeign {
        private final ExecutorService commonPool;
        private final ForeignHolder foreign;

        FakeBaritoneWithForeign(ExecutorService commonPool, ForeignHolder foreign) {
            this.commonPool = commonPool;
            this.foreign = foreign;
        }
    }
}

final class ForeignHolder {
    final ExecutorService executor;

    ForeignHolder(ExecutorService executor) {
        this.executor = executor;
    }
}
