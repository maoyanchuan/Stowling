package dev.stowling.client.automation;

import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.function.Function;
import java.util.function.LongSupplier;
import net.minecraft.client.Minecraft;
import net.minecraft.resources.Identifier;

public final class ItemIconService {
    private static final long FALLBACK_TTL_NANOS = Duration.ofSeconds(5).toNanos();
    private static final ItemIconRenderQueue SHARED_RENDER_QUEUE =
            ItemIconRenderQueue.createDefault();
    public static final ItemIconService SHARED = new ItemIconService(
            SHARED_RENDER_QUEUE::render,
            model -> MinecraftBackpackIcon.read(
                    Minecraft.getInstance().getResourceManager(), model),
            SHARED_RENDER_QUEUE,
            512,
            System::nanoTime);

    private record RequestKey(long generation, String model) {}

    private record CachedIcon(String uri, boolean fallback, long createdAt) {}

    private final LinkedHashMap<String, CachedIcon> cache = new LinkedHashMap<>(16, 0.75f, true);
    private final Map<RequestKey, CompletableFuture<String>> inFlight = new HashMap<>();
    private final Function<String, String> primary;
    private final Function<String, String> fallback;
    private final ItemIconRenderQueue renderQueue;
    private final int capacity;
    private final LongSupplier nanoTime;
    private long resourceGeneration;

    ItemIconService(Function<String, String> primary, Function<String, String> fallback,
            int capacity, LongSupplier nanoTime) {
        this(primary, fallback, null, capacity, nanoTime);
    }

    ItemIconService(Function<String, String> primary, Function<String, String> fallback,
            ItemIconRenderQueue renderQueue, int capacity, LongSupplier nanoTime) {
        if (capacity < 1) {
            throw new IllegalArgumentException("capacity must be positive");
        }
        this.primary = Objects.requireNonNull(primary);
        this.fallback = fallback;
        this.renderQueue = renderQueue;
        this.capacity = capacity;
        this.nanoTime = Objects.requireNonNull(nanoTime);
    }

    public synchronized void invalidateForReload() {
        resourceGeneration++;
        cache.clear();
        if (renderQueue != null) {
            renderQueue.invalidateForReload();
        }
    }

    public void drainRenderQueue() {
        if (renderQueue != null) {
            renderQueue.drainFrame();
        }
    }

    public void closeRenderQueue() {
        if (renderQueue != null) {
            renderQueue.close();
        }
    }

    // The first caller generates outside the lock. Other callers can immediately join its future.
    public CompletableFuture<String> request(String model) {
        Identifier id = model == null ? null : Identifier.tryParse(model);
        if (id == null || id.getPath().isEmpty()) {
            return CompletableFuture.completedFuture("");
        }
        String normalized = id.toString();
        RequestKey key;
        CompletableFuture<String> result;
        synchronized (this) {
            CachedIcon cached = cache.get(normalized);
            if (cached != null) {
                if (!cached.fallback() || nanoTime.getAsLong() - cached.createdAt()
                        < FALLBACK_TTL_NANOS) {
                    return CompletableFuture.completedFuture(cached.uri());
                }
                cache.remove(normalized);
            }
            key = new RequestKey(resourceGeneration, normalized);
            result = inFlight.get(key);
            if (result != null) {
                return result;
            }
            result = new CompletableFuture<>();
            inFlight.put(key, result);
        }

        try {
            String uri = generate(primary, normalized);
            boolean useFallback = uri.isEmpty() && fallback != null;
            if (useFallback) {
                uri = generate(fallback, normalized);
            }
            synchronized (this) {
                if (key.generation() == resourceGeneration && !uri.isEmpty()) {
                    cache.put(normalized, new CachedIcon(uri, useFallback, nanoTime.getAsLong()));
                    if (cache.size() > capacity) {
                        cache.pollFirstEntry();
                    }
                }
                result.complete(uri);
                inFlight.remove(key, result);
            }
        } catch (RuntimeException | Error failure) {
            synchronized (this) {
                result.completeExceptionally(failure);
                inFlight.remove(key, result);
            }
            throw failure;
        }
        return result;
    }

    private static String generate(Function<String, String> generator, String model) {
        try {
            return Objects.requireNonNullElse(generator.apply(model), "");
        } catch (RuntimeException unavailable) {
            return "";
        }
    }
}
