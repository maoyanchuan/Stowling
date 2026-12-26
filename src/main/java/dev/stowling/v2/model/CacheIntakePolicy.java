package dev.stowling.v2.model;

/** Opt-in packing and pressure handling during dropped-item collection. */
public record CacheIntakePolicy(boolean enabled, Mode mode, int thresholdPercent,
        String emptyBoxSourceRef, PackingMode packingMode) {
    public enum Mode {
        PACK_FIRST,
        CLASSIFY_FIRST
    }

    public enum PackingMode {
        SAME_ITEM,
        MIXED_ITEM
    }

    public static final CacheIntakePolicy DEFAULT = new CacheIntakePolicy(false, Mode.PACK_FIRST, 80,
            null, PackingMode.SAME_ITEM);

    public CacheIntakePolicy(boolean enabled, Mode mode, int thresholdPercent) {
        this(enabled, mode, thresholdPercent, null, PackingMode.SAME_ITEM);
    }

    public CacheIntakePolicy(Mode mode, int thresholdPercent) {
        this(false, mode, thresholdPercent, null, PackingMode.SAME_ITEM);
    }

    public CacheIntakePolicy(boolean enabled, Mode mode, int thresholdPercent,
            String emptyBoxSourceRef) {
        this(enabled, mode, thresholdPercent, emptyBoxSourceRef, PackingMode.SAME_ITEM);
    }

    public CacheIntakePolicy {
        mode = mode == null ? Mode.PACK_FIRST : mode;
        packingMode = packingMode == null ? PackingMode.SAME_ITEM : packingMode;
        emptyBoxSourceRef = emptyBoxSourceRef == null || emptyBoxSourceRef.isBlank()
                ? null : emptyBoxSourceRef.strip();
        if (thresholdPercent < 1 || thresholdPercent > 100) {
            throw new IllegalArgumentException("thresholdPercent must be between 1 and 100");
        }
    }
}
