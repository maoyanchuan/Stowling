package dev.stowling.v2.control;

import dev.stowling.v2.model.RegionStorageMode;

public record RegionUpdateRequest(
        String revision,
        String name,
        int firstX,
        int firstY,
        int firstZ,
        int secondX,
        int secondY,
        int secondZ,
        RegionStorageMode storageMode
) {
    public RegionUpdateRequest(String revision, String name, int firstX, int firstY, int firstZ,
            int secondX, int secondY, int secondZ) {
        this(revision, name, firstX, firstY, firstZ, secondX, secondY, secondZ, null);
    }
}
