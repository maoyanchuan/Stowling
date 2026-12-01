package dev.stowling.v2.scan;

import dev.stowling.domain.BlockPosition;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

/** A passing slice contributes bindings for its non-skipped templates. */
public record CategoryScanSlice(int index, BlockPosition origin, String reason, List<UUID> skippedTemplateIds) {
    public CategoryScanSlice(int index, BlockPosition origin, String reason) {
        this(index, origin, reason, List.of());
    }

    public CategoryScanSlice {
        Objects.requireNonNull(origin, "origin");
        reason = reason == null ? "" : reason;
        skippedTemplateIds = skippedTemplateIds == null ? List.of() : List.copyOf(skippedTemplateIds);
    }
}
