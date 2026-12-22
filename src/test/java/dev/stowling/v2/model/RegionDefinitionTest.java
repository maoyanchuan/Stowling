package dev.stowling.v2.model;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class RegionDefinitionTest {
    @Test
    void preservesLegacyConstructorsAndSeparatesEnabledFromMode() {
        UUID id = UUID.randomUUID();
        var area = new RegionDefinition(id, "Area", 0, 64, 0, 2, 64, 2);
        assertFalse(area.storageEnabled());
        assertEquals(RegionStorageMode.NORMAL, area.storageMode());
        assertEquals(area, new RegionDefinition(id, "Area", 0, 64, 0, 2, 64, 2, null));
        for (var mode : RegionStorageMode.values()) {
            var legacy = new RegionDefinition(id, "Area", 0, 64, 0, 2, 64, 2, mode);
            assertEquals(mode != RegionStorageMode.NORMAL, legacy.storageEnabled());
            var enabled = new RegionDefinition(id, "Area", 0, 64, 0, 2, 64, 2, true, mode);
            assertEquals(Optional.of(mode), enabled.effectiveStorageMode());
            var disabled = new RegionDefinition(id, "Area", 0, 64, 0, 2, 64, 2, false, mode);
            assertEquals(mode, disabled.storageMode());
            assertTrue(disabled.effectiveStorageMode().isEmpty());
        }
    }
}
