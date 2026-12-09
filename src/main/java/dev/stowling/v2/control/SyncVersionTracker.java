package dev.stowling.v2.control;

import java.util.LinkedHashMap;
import java.util.Map;

/** Process-local change numbers shared by the game and web readers. */
public final class SyncVersionTracker {
    public enum Domain {
        RUNTIME, ANOMALIES, DIAGNOSTICS, SCANS, BACKPACK, WAREHOUSE, CONFIG, AUTH
    }

    private final long[] versions = new long[Domain.values().length];
    private boolean active;

    public SyncVersionTracker() {
        for (var domain : new Domain[]{Domain.RUNTIME, Domain.BACKPACK, Domain.WAREHOUSE, Domain.CONFIG, Domain.AUTH}) {
            versions[domain.ordinal()] = 1;
        }
    }

    public synchronized void changed(Domain domain) {
        versions[domain.ordinal()]++;
    }

    public synchronized void configChanged() {
        changed(Domain.CONFIG);
        changed(Domain.WAREHOUSE);
    }

    public synchronized void setActive(boolean value) {
        if (active != value) {
            active = value;
            changed(Domain.BACKPACK);
            changed(Domain.RUNTIME);
        }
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
