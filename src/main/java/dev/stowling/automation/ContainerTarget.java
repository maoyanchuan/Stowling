package dev.stowling.automation;

import dev.stowling.domain.BlockPosition;
import dev.stowling.v2.model.AreaBounds;
import dev.stowling.v2.model.StoragePolicy;
import java.util.List;
import java.util.Objects;

public record ContainerTarget(
        BlockPosition position,
        String type,
        AreaBounds standingArea,
        StoragePolicy storagePolicy,
        BlockPosition partner,
        boolean classificationStanding
) {
    public ContainerTarget(BlockPosition position, String type, AreaBounds standingArea,
            StoragePolicy storagePolicy, BlockPosition partner) {
        this(position, type, standingArea, storagePolicy, partner, false);
    }

    public ContainerTarget {
        storagePolicy = storagePolicy == null
                ? StoragePolicy.DEFAULT : storagePolicy;
        classificationStanding = classificationStanding && standingArea != null;
        position = Objects.requireNonNull(position, "position");
        type = requireText(type, "type");
    }

    public ContainerTarget(BlockPosition position, String type, AreaBounds standingArea,
            StoragePolicy storagePolicy) {
        this(position, type, standingArea, storagePolicy, null);
    }

    public ContainerTarget(BlockPosition position, String type, AreaBounds standingArea) {
        this(position, type, standingArea, null);
    }

    public ContainerTarget(BlockPosition position, String type) {
        this(position, type, null);
    }

    public BlockPosition physicalPosition() {
        return partner == null || POSITION_ORDER.compare(position, partner) <= 0 ? position : partner;
    }

    public static final java.util.Comparator<BlockPosition> POSITION_ORDER =
            java.util.Comparator.comparingInt(BlockPosition::x).thenComparingInt(BlockPosition::y)
                    .thenComparingInt(BlockPosition::z);

    public List<BlockPosition> entrances() {
        return partner == null ? List.of(position) : List.of(position, partner);
    }

    public static List<ContainerTarget> distinct(java.util.Collection<ContainerTarget> candidates) {
        var seen = new java.util.HashSet<BlockPosition>();
        var result = new java.util.ArrayList<ContainerTarget>();
        for (var target : candidates) {
            if (target.entrances().stream().noneMatch(seen::contains)) result.add(target);
            seen.addAll(target.entrances());
        }
        return List.copyOf(result);
    }

    public ContainerTarget withStandingArea(AreaBounds area, StoragePolicy policy) {
        return new ContainerTarget(position, type, area, policy, partner, classificationStanding);
    }

    /** Runtime scope assigned only by the independent classification pipeline. */
    public ContainerTarget forClassificationStanding() {
        return new ContainerTarget(position, type, standingArea, storagePolicy, partner, true);
    }

    private static String requireText(String value, String field) {
        Objects.requireNonNull(value, field);
        String trimmed = value.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(field + " must not be blank");
        }
        return trimmed;
    }
}
