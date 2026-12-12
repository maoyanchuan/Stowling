package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.*;
import dev.stowling.v2.model.StorageMode;
import dev.stowling.v2.model.StoragePolicy;
import java.util.ArrayList;
import java.util.Collections;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class WarehouseQuotaTest {
    private final StoragePolicy policy = new StoragePolicy(StorageMode.MIXED, 50, true,
            null, false, 27, null, false, "compact-box");
    @BeforeAll static void init() { MinecraftTestBootstrap.initialize(); }

    @Test void fullChestCanStillTopUpLooseThenNeedsElevenBoxSlotsRestored() {
        var s = new ArrayList<>(Collections.nCopies(16, new ItemStack(Items.STICK, 64)));
        s.set(0, new ItemStack(Items.STICK, 31));
        s.addAll(Collections.nCopies(38, new ItemStack(Items.SHULKER_BOX)));
        var before = WarehouseQuota.inspect(CacheSnapshot.from(s), policy, "minecraft:stick", 64);
        assertTrue(before.needsRepair());
        assertEquals(33, before.looseSpace());
        assertEquals(0, before.boxSpace());
        s.set(0, new ItemStack(Items.STICK, 64));
        s.subList(43, 54).clear();
        var after = WarehouseQuota.inspect(CacheSnapshot.from(54, s), policy, "minecraft:stick", 64);
        assertFalse(after.needsRepair());
        assertEquals(704, after.looseSpace());
        assertEquals(0, after.boxSpace());
    }

    @Test void equivalentPartialsShareOneSlotAndOtherMaterialsConsumeTheirOwnQuota() {
        var s = java.util.List.of(new ItemStack(Items.ENDER_PEARL, 5),
                new ItemStack(Items.ENDER_PEARL, 9), new ItemStack(Items.GLASS, 1));
        var quota = WarehouseQuota.inspect(CacheSnapshot.from(54, s), policy, "minecraft:ender_pearl", 16);
        assertEquals(2, quota.looseUsed());
        assertEquals(25 * 16 + 2, quota.looseSpace());
        assertEquals(27, quota.boxSpace());
    }
}
