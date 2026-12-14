package dev.stowling.client.automation;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * Coordinates offscreen GUI item icon rendering across HTTP worker threads and the Minecraft
 * render thread with per-frame submission and in-flight readback budgets.
 */
public final class ItemIconRenderQueue implements AutoCloseable {
    static final int DEFAULT_MAX_SUBMITS_PER_FRAME = 2;
    static final int DEFAULT_MAX_IN_FLIGHT_READBACKS = 4;
    static final long DEFAULT_TIMEOUT_MILLIS = 1500L;

    interface Submitter extends AutoCloseable {
        boolean isDeviceReady();

        boolean submit(String model, Consumer<byte[]> onPixels);

        @Override
        void close();
    }

    @FunctionalInterface
    interface PixelEncoder {
        String encode(byte[] rgba) throws IOException;
    }

    private record PendingRequest(
            String model, long generation, CompletableFuture<String> future) {}

    private final Submitter submitter;
    private final PixelEncoder pixelEncoder;
    private final Executor encodeExecutor;
    private final ExecutorService ownedExecutor;
    private final int maxSubmitsPerFrame;
    private final int maxInFlightReadbacks;
    private final long timeoutMillis;

    private final Deque<PendingRequest> pending = new ArrayDeque<>();
    private int inFlightReadbacks;
    private long generation;
    private boolean closed;
    private boolean submitterClosed;

    public static ItemIconRenderQueue createDefault() {
        var renderer = new MinecraftGuiItemIconRenderer();
        Submitter submitter = new Submitter() {
            @Override
            public boolean isDeviceReady() {
                return renderer.isDeviceReady();
            }

            @Override
            public boolean submit(String model, Consumer<byte[]> onPixels) {
                return renderer.submit(model, onPixels);
            }

            @Override
            public void close() {
                renderer.close();
            }
        };
        ExecutorService executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "stowling-item-icon-encoder");
            thread.setDaemon(true);
            return thread;
        });
        return new ItemIconRenderQueue(
                submitter,
                pixels -> ItemIconPixels.toPngDataUri(
                        pixels,
                        MinecraftGuiItemIconRenderer.ICON_SIZE,
                        MinecraftGuiItemIconRenderer.ICON_SIZE),
                executor,
                executor,
                DEFAULT_MAX_SUBMITS_PER_FRAME,
                DEFAULT_MAX_IN_FLIGHT_READBACKS,
                DEFAULT_TIMEOUT_MILLIS);
    }

    ItemIconRenderQueue(
            Submitter submitter,
            PixelEncoder pixelEncoder,
            Executor encodeExecutor,
            int maxSubmitsPerFrame,
            int maxInFlightReadbacks,
            long timeoutMillis) {
        this(submitter, pixelEncoder, encodeExecutor, null,
                maxSubmitsPerFrame, maxInFlightReadbacks, timeoutMillis);
    }

    private ItemIconRenderQueue(
            Submitter submitter,
            PixelEncoder pixelEncoder,
            Executor encodeExecutor,
            ExecutorService ownedExecutor,
            int maxSubmitsPerFrame,
            int maxInFlightReadbacks,
            long timeoutMillis) {
        if (maxSubmitsPerFrame < 1 || maxInFlightReadbacks < 1 || timeoutMillis < 1) {
            throw new IllegalArgumentException("Render queue budgets must be positive");
        }
        this.submitter = Objects.requireNonNull(submitter, "submitter");
        this.pixelEncoder = Objects.requireNonNull(pixelEncoder, "pixelEncoder");
        this.encodeExecutor = Objects.requireNonNull(encodeExecutor, "encodeExecutor");
        this.ownedExecutor = ownedExecutor;
        this.maxSubmitsPerFrame = maxSubmitsPerFrame;
        this.maxInFlightReadbacks = maxInFlightReadbacks;
        this.timeoutMillis = timeoutMillis;
    }

    /** Queues one model for offscreen rendering and waits up to the configured timeout. */
    public String render(String model) {
        if (model == null || model.isEmpty()) {
            return "";
        }
        PendingRequest request = enqueue(model);
        if (request == null) {
            return "";
        }
        try {
            String uri = request.future().get(timeoutMillis, TimeUnit.MILLISECONDS);
            return uri == null ? "" : uri;
        } catch (TimeoutException timedOut) {
            cancelPending(request);
            return "";
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            cancelPending(request);
            return "";
        } catch (Exception failure) {
            cancelPending(request);
            return "";
        }
    }

    PendingRequest enqueue(String model) {
        synchronized (this) {
            if (closed || !submitter.isDeviceReady()) {
                return null;
            }
            var request = new PendingRequest(model, generation, new CompletableFuture<>());
            pending.addLast(request);
            return request;
        }
    }

    private void cancelPending(PendingRequest request) {
        request.future().cancel(false);
        synchronized (this) {
            pending.remove(request);
        }
    }

    /** Called on the render thread after GUI rendering finishes for the current frame. */
    public void drainFrame() {
        if (isClosed()) {
            closeSubmitterOnce();
            return;
        }
        if (!submitter.isDeviceReady()) {
            failAllPending();
            return;
        }
        int submitted = 0;
        while (submitted < maxSubmitsPerFrame) {
            PendingRequest request = pollNextForSubmission();
            if (request == null) {
                return;
            }
            boolean scheduled = false;
            try {
                scheduled = submitter.submit(
                        request.model(), pixels -> onReadbackComplete(request, pixels));
            } catch (RuntimeException failure) {
                scheduled = false;
            }
            if (scheduled) {
                submitted++;
            } else {
                releaseReadbackSlot();
                request.future().complete("");
            }
        }
    }

    private synchronized PendingRequest pollNextForSubmission() {
        if (closed || inFlightReadbacks >= maxInFlightReadbacks) {
            return null;
        }
        while (!pending.isEmpty()) {
            PendingRequest next = pending.pollFirst();
            if (next.future().isDone()) {
                continue;
            }
            if (next.generation() != generation) {
                next.future().complete("");
                continue;
            }
            inFlightReadbacks++;
            return next;
        }
        return null;
    }

    private void onReadbackComplete(PendingRequest request, byte[] pixels) {
        boolean stale;
        synchronized (this) {
            if (inFlightReadbacks > 0) {
                inFlightReadbacks--;
            }
            stale = closed || request.generation() != generation || request.future().isDone();
        }
        if (stale || pixels == null) {
            request.future().complete("");
            return;
        }
        try {
            encodeExecutor.execute(() -> encodeAndComplete(request, pixels));
        } catch (RuntimeException rejected) {
            request.future().complete("");
        }
    }

    private void encodeAndComplete(PendingRequest request, byte[] pixels) {
        synchronized (this) {
            if (closed || request.generation() != generation || request.future().isDone()) {
                request.future().complete("");
                return;
            }
        }
        try {
            String uri = pixelEncoder.encode(pixels);
            synchronized (this) {
                if (closed || request.generation() != generation) {
                    request.future().complete("");
                    return;
                }
            }
            request.future().complete(uri == null ? "" : uri);
        } catch (IOException | RuntimeException failure) {
            request.future().complete("");
        }
    }

    private synchronized void releaseReadbackSlot() {
        if (inFlightReadbacks > 0) {
            inFlightReadbacks--;
        }
    }

    public synchronized void invalidateForReload() {
        generation++;
        while (!pending.isEmpty()) {
            pending.pollFirst().future().complete("");
        }
    }

    private void failAllPending() {
        Deque<PendingRequest> drained;
        synchronized (this) {
            if (pending.isEmpty()) {
                return;
            }
            drained = new ArrayDeque<>(pending);
            pending.clear();
        }
        for (PendingRequest request : drained) {
            request.future().complete("");
        }
    }

    private synchronized boolean isClosed() {
        return closed;
    }

    synchronized int pendingCount() {
        return pending.size();
    }

    synchronized int inFlightCount() {
        return inFlightReadbacks;
    }

    private void closeSubmitterOnce() {
        boolean shouldClose;
        synchronized (this) {
            shouldClose = !submitterClosed;
            submitterClosed = true;
        }
        if (shouldClose) {
            submitter.close();
        }
    }

    @Override
    public void close() {
        Deque<PendingRequest> drained;
        synchronized (this) {
            closed = true;
            drained = new ArrayDeque<>(pending);
            pending.clear();
        }
        for (PendingRequest request : drained) {
            request.future().complete("");
        }
        if (ownedExecutor != null) {
            ownedExecutor.shutdownNow();
        }
        closeSubmitterOnce();
    }
}
