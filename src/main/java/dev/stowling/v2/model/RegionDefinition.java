package dev.stowling.v2.model;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

public record RegionDefinition(
        UUID id,
        String name,
        int firstX,
        int firstY,
        int firstZ,
        int secondX,
        int secondY,
        int secondZ,
        boolean storageEnabled,
        RegionStorageMode storageMode
) {
    public RegionDefinition {
        id = Objects.requireNonNull(id, "id");
        name = requireName(name);
        storageMode = Objects.requireNonNullElse(storageMode, RegionStorageMode.NORMAL);
    }

    public RegionDefinition(UUID id, String name, int firstX, int firstY, int firstZ,
            int secondX, int secondY, int secondZ) {
        this(id, name, firstX, firstY, firstZ, secondX, secondY, secondZ, false, RegionStorageMode.NORMAL);
    }

    public RegionDefinition(UUID id, String name, int firstX, int firstY, int firstZ,
            int secondX, int secondY, int secondZ, RegionStorageMode storageMode) {
        this(id, name, firstX, firstY, firstZ, secondX, secondY, secondZ,
                legacyStorageEnabled(storageMode), storageMode);
    }

    public static boolean legacyStorageEnabled(RegionStorageMode mode) {
        return mode == RegionStorageMode.BOX_MIXED || mode == RegionStorageMode.BOX_PURE;
    }

    public Optional<RegionStorageMode> effectiveStorageMode() {
        return storageEnabled ? Optional.of(storageMode) : Optional.empty();
    }

    private static String requireName(String value) {
        Objects.requireNonNull(value, "name");
        String trimmed = value.trim();
        if (trimmed.isEmpty() || trimmed.length() > 80) {
            throw new IllegalArgumentException("name must contain 1 to 80 characters");
        }
        return trimmed;
    }
}
