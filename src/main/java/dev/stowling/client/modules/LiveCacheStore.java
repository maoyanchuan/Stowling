package dev.stowling.client.modules;

import com.stowling.modules.cache.CacheEntry;
import com.stowling.modules.cache.CacheStore;
import com.stowling.modules.cache.ContainerKey;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

public final class LiveCacheStore implements CacheStore {
    private final ConcurrentHashMap<ContainerKey, CacheEntry> entries = new ConcurrentHashMap<>();
    private final Runnable onChanged;

    public LiveCacheStore(Runnable onChanged) {
        this.onChanged = onChanged;
    }

    public List<CacheEntry> entries() {
        return List.copyOf(entries.values());
    }

    @Override
    public Optional<CacheEntry> load(ContainerKey key) {
        return Optional.ofNullable(entries.get(key));
    }

    @Override
    public void save(ContainerKey key, CacheEntry entry) {
        entries.put(key, entry);
        onChanged.run();
    }

    @Override
    public void remove(ContainerKey key) {
        if (entries.remove(key) != null) {
            onChanged.run();
        }
    }

    @Override
    public void clear() {
        if (!entries.isEmpty()) {
            entries.clear();
            onChanged.run();
        }
    }
}
