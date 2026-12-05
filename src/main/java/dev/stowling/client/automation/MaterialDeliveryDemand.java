package dev.stowling.client.automation;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.runtime.modules.TaskProgress;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.ObjIntConsumer;

/** A material stage starts with a fresh count of its destinations, including any prior deliveries. */
final class MaterialDeliveryDemand {
    private final Map<String, Integer> needed;
    private final TaskProgress progress;
    private final Map<BlockPosition, Map<String, Integer>> credited = new LinkedHashMap<>();

    MaterialDeliveryDemand(Map<String, Integer> requested, TaskProgress progress) {
        needed = new LinkedHashMap<>(requested);
        this.progress = progress;
    }

    Map<String, Integer> remaining() {
        return Collections.unmodifiableMap(needed);
    }

    void begin(BlockPosition position) {
        credited.put(position, progress.deliveredTo(position));
    }

    void credit(String material, int count) {
        if (count > 0) needed.computeIfPresent(material, (ignored, left) -> count < left ? left - count : null);
    }

    boolean creditNewDeliveries(ObjIntConsumer<String> creditExactItem) {
        boolean changed = false;
        for (var entry : credited.entrySet()) {
            var current = progress.deliveredTo(entry.getKey());
            var previous = entry.getValue();
            if (current.equals(previous)) continue;
            current.forEach((key, count) -> {
                int added = count - previous.getOrDefault(key, 0);
                if (added > 0) creditExactItem.accept(key, added);
            });
            entry.setValue(current);
            changed = true;
        }
        return changed;
    }
}
