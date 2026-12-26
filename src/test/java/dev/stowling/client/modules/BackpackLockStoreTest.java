package dev.stowling.client.modules;

import java.nio.file.Path;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackpackLockStoreTest {
    @Test
    void persistsAndRestoresPlayerLocksAcrossSessions(@TempDir Path tempDir) {
        Path file = tempDir.resolve("stowling-backpack-locks.json");
        var store = new BackpackLockStore(file);
        store.saveSlot("player-a", 0, "minecraft:golden_carrot",
                Set.of(AutoEatSchedulerTask.ACTOR));
        store.saveSlot("player-a", 1, "minecraft:diamond_pickaxe", Set.of());
        store.saveSlot("player-b", 0, "minecraft:bread", Set.of(AutoEatSchedulerTask.ACTOR));

        var reloaded = new BackpackLockStore(file);
        var locksA = reloaded.locksFor("player-a");
        assertEquals(2, locksA.size());
        assertEquals("minecraft:golden_carrot", locksA.get(0).itemId());
        assertEquals(Set.of(AutoEatSchedulerTask.ACTOR), locksA.get(0).allowedActors());
        assertEquals("minecraft:diamond_pickaxe", locksA.get(1).itemId());
        assertTrue(locksA.get(1).allowedActors().isEmpty());

        var locksB = reloaded.locksFor("player-b");
        assertEquals(1, locksB.size());
        assertEquals("minecraft:bread", locksB.get(0).itemId());

        reloaded.removeSlot("player-a", 0);
        var afterUnlock = new BackpackLockStore(file);
        assertEquals(1, afterUnlock.locksFor("player-a").size());
        assertTrue(afterUnlock.locksFor("player-a").containsKey(1));
    }
}
