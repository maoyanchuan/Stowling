package dev.stowling.v2.api;

import dev.stowling.Stowling;
import java.io.IOException;
import java.net.BindException;
import java.nio.file.Path;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Only the worker touches a live server. The game reads immutable status snapshots. */
public final class WebPanel implements AutoCloseable {
    public interface Factory {
        V2ControlServer create(int port, WebAuthStore auth);
    }

    public enum Phase {
        OFF, CHANGING, ON, PORT_BUSY, AUTH_ERROR, START_ERROR, SAVE_ERROR, READ_ERROR
    }

    public record Status(WebPanelSettings settings, Phase phase) {
        public boolean running() {
            return phase == Phase.ON;
        }
    }

    private final Path directory;
    private final Factory factory;
    private final ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("stowling-web-panel").factory());
    private volatile Status status;
    private V2ControlServer server;

    public WebPanel(Path directory, Factory factory) {
        this.directory = directory;
        this.factory = factory;
        try {
            var settings = WebPanelSettings.load(directory);
            status = new Status(settings, Phase.OFF);
            if (settings.enabled()) {
                submit(settings, false);
            }
        } catch (IOException | RuntimeException error) {
            // With unreadable preferences, never silently switch to anonymous access.
            var safe = new WebPanelSettings(false, true, WebPanelSettings.DEFAULT_PORT);
            failed(safe, Phase.READ_ERROR, error);
        }
    }

    public Status status() {
        return status;
    }

    public synchronized void apply(WebPanelSettings next) {
        if (worker.isShutdown() || status.phase() == Phase.CHANGING) {
            return;
        }
        submit(next, true);
    }

    private void submit(WebPanelSettings next, boolean save) {
        status = new Status(next, Phase.CHANGING);
        worker.execute(() -> change(next, save));
    }

    private void change(WebPanelSettings next, boolean save) {
        Phase failure = Phase.START_ERROR;
        try {
            stop();
            if (save) {
                failure = Phase.SAVE_ERROR;
                next.save(directory);
            }
            if (!next.enabled()) {
                status = new Status(next, Phase.OFF);
                return;
            }
            failure = Phase.AUTH_ERROR;
            var auth = next.authentication()
                    ? WebAuthStore.load(directory, true) : WebAuthStore.disabled();
            failure = Phase.START_ERROR;
            server = factory.create(next.port(), auth);
            server.start();
            status = new Status(next, Phase.ON);
        } catch (IOException | RuntimeException | LinkageError error) {
            stop();
            if (error instanceof BindException) {
                failure = Phase.PORT_BUSY;
            }
            failed(next, failure, error);
        }
    }

    private void failed(WebPanelSettings settings, Phase phase, Throwable error) {
        status = new Status(settings, phase);
        Stowling.LOGGER.warn("Stowling web panel unavailable ({})", phase, error);
    }

    private void stop() {
        if (server != null) {
            var current = server;
            server = null;
            current.stop();
        }
    }

    @Override
    public synchronized void close() {
        if (!worker.isShutdown()) {
            worker.execute(this::stop);
            worker.close();
            status = new Status(status.settings(), Phase.OFF);
        }
    }
}
