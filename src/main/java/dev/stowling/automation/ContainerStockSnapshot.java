package dev.stowling.automation;

import java.util.Map;

/** Contents of one fully synchronized container menu. Occupancy and size are measured in slots. */
public interface ContainerStockSnapshot {
    Map<String, Integer> counts();
    int slots();
    int occupiedSlots();
}
