package dev.stowling.automation;

import java.util.Map;
import java.util.WeakHashMap;

/** Server generations belong to the menu object, never a reusable window number. */
public final class ContainerSyncTracker {
    private final Map<Object, Long> snapshots = new WeakHashMap<>();

    public synchronized void initialized(Object menu) {
        snapshots.merge(menu, 1L, Long::sum);
    }

    public synchronized boolean ready(Object menu) {
        return snapshots.containsKey(menu);
    }

    public synchronized long generation(Object menu) {
        return snapshots.getOrDefault(menu, 0L);
    }

    /** Window numbers can repeat. Only ordered full replies for this menu finish the wave. */
    public static final class Batch {
        private final Object menu;
        private final long initial;
        private int responses;

        public Batch(Object menu, long generation) {
            this.menu = menu;
            initial = generation;
        }

        public void expect(int snapshots) {
            if (snapshots < 1) throw new IllegalArgumentException("expected a server response");
            responses = Math.addExact(responses, snapshots);
        }

        public boolean hasResponse(Object candidate, long generation) {
            return candidate == menu && responses > 0 && generation > initial;
        }

        public boolean answered(Object candidate, long generation) {
            return candidate == menu && responses > 0 && generation >= initial + responses;
        }
    }
}
