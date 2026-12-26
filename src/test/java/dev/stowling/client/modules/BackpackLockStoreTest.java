package dev.stowling.client.modules;

import com.stowling.modules.shulker.ShulkerController;
import java.nio.file.Path;
import java.util.Set;
import net.minecraft.SharedConstants;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.server.Bootstrap;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BackpackLockStoreTest {
    @BeforeAll
    static void bootstrapRegistries() {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(VanillaRegistries.createLookup())
                .forEach(components -> components.apply());
    }

    @Test
    void defaultActorsAuthorizePickaxesForShulkerAndFoodForAutoEat() {
        assertEquals(Set.of(ShulkerController.ACTOR),
                BackpackBridge.defaultActorsFor(new ItemStack(Items.DIAMOND_PICKAXE)));
        assertEquals(Set.of(ShulkerController.ACTOR),
                BackpackBridge.defaultActorsFor(new ItemStack(Items.NETHERITE_PICKAXE)));
        assertEquals(Set.of(AutoEatSchedulerTask.ACTOR),
                BackpackBridge.defaultActorsFor(new ItemStack(Items.GOLDEN_CARROT)));
        assertTrue(BackpackBridge.defaultActorsFor(new ItemStack(Items.COBBLESTONE)).isEmpty());

        assertEquals(Set.of("玩家锁定（允许挖潜影盒）"),
                BackpackBridge.lockSourcesFor(Set.of(ShulkerController.ACTOR)));
        assertEquals(Set.of("玩家锁定（允许自动进食）"),
                BackpackBridge.lockSourcesFor(Set.of(AutoEatSchedulerTask.ACTOR)));
        assertEquals(Set.of("玩家锁定"), BackpackBridge.lockSourcesFor(Set.of()));
    }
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
