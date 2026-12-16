package dev.stowling.v2.control;

import dev.stowling.v2.model.RegionStorageMode;

public record RegionRequest(
        String name,
        int firstX,
        int firstY,
        int firstZ,
        int secondX,
        int secondY,
        int secondZ,
        RegionStorageMode storageMode
) {
    public RegionRequest(String name, int firstX, int firstY, int firstZ,
            int secondX, int secondY, int secondZ) {
        this(name, firstX, firstY, firstZ, secondX, secondY, secondZ, null);
    }
}
