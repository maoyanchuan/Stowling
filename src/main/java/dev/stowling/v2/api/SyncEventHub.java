package dev.stowling.v2.api;

import com.sun.net.httpserver.HttpExchange;
import dev.stowling.v2.control.SyncVersionTracker;
import dev.stowling.v2.control.SyncVersionTracker.Snapshot;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

final class SyncEventHub implements AutoCloseable {
    private static final int MAX_CONNECTIONS = 16;
    private final Set<Client> clients = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("stowling-sync-scheduler").factory());
    private final ExecutorService writers = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("stowling-sync-writer-", 1).factory());
    private final AtomicBoolean pending = new AtomicBoolean();
    private final SyncVersionTracker tracker;
    private final Runnable listener = this::changed;
    private final Runnable checkConfig;
    private final long heartbeatNanos;

    SyncEventHub(SyncVersionTracker tracker, Runnable checkConfig, Duration heartbeat) {
        this.tracker = tracker;
        this.checkConfig = checkConfig;
        heartbeatNanos = heartbeat.toNanos();
        scheduler.scheduleWithFixedDelay(() -> {
            if (!clients.isEmpty()) checkConfig.run();
        }, 4, 4, TimeUnit.SECONDS);
        tracker.addListener(listener);
    }

    private void changed() {
        if (clients.isEmpty() || !pending.compareAndSet(false, true)) return;
        try {
            scheduler.schedule(() -> {
                pending.set(false);
                for (Client client : clients) client.updates.offer(true);
            }, 100, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException stopped) {
            // This notification raced with listener removal during shutdown.
        }
    }

    private synchronized void reserve(Client client) {
        if (clients.size() >= MAX_CONNECTIONS) {
            throw new V2ControlServer.RequestFailure(503, "sync_connection_limit", "同步连接数已达上限");
        }
        clients.add(client);
    }

    void open(HttpExchange exchange, Supplier<Snapshot> current) throws IOException {
        var client = new Client(exchange, current);
        reserve(client);
        try {
            var headers = exchange.getResponseHeaders();
            headers.set("Content-Type", "text/event-stream; charset=utf-8");
            headers.set("Cache-Control", "no-cache, no-store");
            headers.set("Connection", "keep-alive");
            headers.set("X-Accel-Buffering", "no");
            exchange.sendResponseHeaders(200, 0);
            writers.execute(client);
        } catch (RejectedExecutionException stopped) {
            clients.remove(client);
            exchange.close();
        } catch (IOException | RuntimeException failure) {
            clients.remove(client);
            throw failure;
        }
    }

    @Override
    public void close() {
        tracker.removeListener(listener);
        scheduler.shutdownNow();
        writers.shutdownNow();
        scheduler.close();
        writers.close();
    }

    private final class Client implements Runnable {
        private final HttpExchange exchange;
        private final Supplier<Snapshot> current;
        // One wakeup suffices: the writer always reads the latest visible snapshot.
        private final ArrayBlockingQueue<Boolean> updates = new ArrayBlockingQueue<>(1);

        Client(HttpExchange exchange, Supplier<Snapshot> current) {
            this.exchange = exchange;
            this.current = current;
        }

        @Override
        public void run() {
            try {
                checkConfig.run();
                Snapshot last = null;
                long heartbeatAt = System.nanoTime() + heartbeatNanos;
                while (!Thread.currentThread().isInterrupted()) {
                    Snapshot snapshot = current.get();
                    if (snapshot == null) {
                        write("event: auth-expired\ndata: {}\n\n");
                        return;
                    }
                    if (!snapshot.equals(last)) {
                        write("event: sync\ndata: " + V2Json.gson().toJson(snapshot) + "\n\n");
                        last = snapshot;
                    }
                    if (System.nanoTime() - heartbeatAt >= 0) {
                        write(": keepalive\n\n");
                        heartbeatAt = System.nanoTime() + heartbeatNanos;
                    }
                    updates.poll(heartbeatAt - System.nanoTime(), TimeUnit.NANOSECONDS);
                }
            } catch (IOException disconnected) {
                // Closing the exchange below also releases its connection slot.
            } catch (InterruptedException stopped) {
                Thread.currentThread().interrupt();
            } finally {
                try {
                    exchange.close();
                } finally {
                    clients.remove(this);
                }
            }
        }

        private void write(String frame) throws IOException {
            var output = exchange.getResponseBody();
            output.write(frame.getBytes(StandardCharsets.UTF_8));
            output.flush();
        }
    }
}
