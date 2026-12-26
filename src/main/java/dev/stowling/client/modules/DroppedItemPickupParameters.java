package dev.stowling.client.modules;

import com.stowling.modules.scan.ScanArea;
import dev.stowling.v2.model.CacheIntakePolicy;
import java.util.Objects;
import java.util.List;
import net.minecraft.resources.Identifier;

public record DroppedItemPickupParameters(
        ScanArea pickupArea,
        List<ScanArea> cacheAreas,
        List<ScanArea> emptyBoxAreas,
        boolean packingEnabled,
        int packingThresholdPercent,
        CacheIntakePolicy.PackingMode packingMode,
        String followUpTaskRef,
        int followUpDelaySeconds,
        Identifier dimension
) {
    public DroppedItemPickupParameters {
        Objects.requireNonNull(pickupArea, "pickupArea");
        cacheAreas = List.copyOf(Objects.requireNonNull(cacheAreas, "cacheAreas"));
        if (cacheAreas.isEmpty()) throw new IllegalArgumentException("cacheAreas must not be empty");
        if (emptyBoxAreas == null) emptyBoxAreas = List.of();
        else emptyBoxAreas = List.copyOf(emptyBoxAreas);
        Objects.requireNonNull(dimension, "dimension");
        packingMode = packingMode == null ? CacheIntakePolicy.PackingMode.SAME_ITEM : packingMode;
        if (packingThresholdPercent < 1 || packingThresholdPercent > 100) {
            throw new IllegalArgumentException("packingThresholdPercent must be between 1 and 100");
        }
        if (followUpDelaySeconds < 0) throw new IllegalArgumentException("followUpDelaySeconds must be non-negative");
    }

    public DroppedItemPickupParameters(ScanArea pickupArea, ScanArea cacheArea, ScanArea emptyBoxArea,
            boolean packingEnabled, int packingThresholdPercent,
            CacheIntakePolicy.PackingMode packingMode, String followUpTaskRef,
            int followUpDelaySeconds, Identifier dimension) {
        this(pickupArea, List.of(cacheArea), emptyBoxArea == null ? List.of() : List.of(emptyBoxArea),
                packingEnabled, packingThresholdPercent, packingMode, followUpTaskRef,
                followUpDelaySeconds, dimension);
    }

    public ScanArea cacheArea() {
        return cacheAreas.getFirst();
    }

    public ScanArea emptyBoxArea() {
        return emptyBoxAreas.isEmpty() ? null : emptyBoxAreas.getFirst();
    }
}
