package dev.stowling.v2.control;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/** Process-local change numbers shared by the game and web readers. */
public final class SyncVersionTracker {
    public enum Domain {
        RUNTIME, ANOMALIES, DIAGNOSTICS, SCANS, BACKPACK, WAREHOUSE, CONFIG, AUTH
    }

    private final long[] versions = new long[Domain.values().length];
    private final CopyOnWriteArrayList<Runnable> listeners = new CopyOnWriteArrayList<>();
    private boolean active;

    public SyncVersionTracker() {
        for (var domain : new Domain[]{Domain.RUNTIME, Domain.BACKPACK, Domain.WAREHOUSE, Domain.CONFIG, Domain.AUTH}) {
            versions[domain.ordinal()] = 1;
        }
    }

    public void addListener(Runnable listener) {
        listeners.addIfAbsent(listener);
    }

    public void removeListener(Runnable listener) {
        listeners.remove(listener);
    }

    public void changed(Domain domain) {
        synchronized (this) {
            versions[domain.ordinal()]++;
        }
        notifyListeners();
    }

    public void configChanged() {
        synchronized (this) {
            versions[Domain.CONFIG.ordinal()]++;
            versions[Domain.WAREHOUSE.ordinal()]++;
        }
        notifyListeners();
    }

    public void setActive(boolean value) {
        synchronized (this) {
            if (active == value) return;
            active = value;
            versions[Domain.BACKPACK.ordinal()]++;
            versions[Domain.RUNTIME.ordinal()]++;
        }
        notifyListeners();
    }

    private void notifyListeners() {
        listeners.forEach(Runnable::run);
    }

    public synchronized long version(Domain domain) {
        return versions[domain.ordinal()];
    }

    public synchronized Snapshot snapshot() {
        Map<String, Long> result = new LinkedHashMap<>();
        for (Domain domain : Domain.values()) {
            result.put(domain.name().toLowerCase(java.util.Locale.ROOT), version(domain));
        }
        return new Snapshot(active, result);
    }

    public record Snapshot(boolean active, Map<String, Long> versions) {}
}
