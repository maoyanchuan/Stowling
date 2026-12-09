package dev.stowling.client.automation;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

class MinecraftPickupCapacityTest {
    @BeforeAll
    static void initializeRegistries() {
        MinecraftTestBootstrap.initialize();
    }

    @Test
    void discsNeedAnEmptySlotEvenWhenTheInventoryContainsTheSameDisc() {
        ItemStack disc = new ItemStack(Items.MUSIC_DISC_OTHERSIDE);
        String key = MinecraftItemIdentity.key(disc);

        assertFalse(MinecraftDroppedItemObserver.canPickUp(List.of(disc), key, i -> false));
        assertTrue(MinecraftDroppedItemObserver.canPickUp(List.of(disc, ItemStack.EMPTY), key, i -> false));
    }

    @Test
    void matchingPartialStacksCanReceiveItemsWithoutAnEmptySlot() {
        ItemStack stone = new ItemStack(Items.STONE, 63);
        String key = MinecraftItemIdentity.key(stone);
        assertTrue(MinecraftDroppedItemObserver.canPickUp(List.of(stone), key, i -> false));
        stone.setCount(64);
        assertFalse(MinecraftDroppedItemObserver.canPickUp(List.of(stone), key, i -> false));
    }

    @Test
    void differentlyNamedItemsCannotUseEachOthersStackSpace() {
        ItemStack stone = new ItemStack(Items.STONE, 1);
        ItemStack named = stone.copy();
        named.set(DataComponents.CUSTOM_NAME, Component.literal("保留物品"));

        assertFalse(MinecraftDroppedItemObserver.canPickUp(List.of(named),
                MinecraftItemIdentity.key(stone), i -> false));
    }

    @Test
    void twoLockedSlotsAndTwentySevenCargoStacksOnlyAllowMatchingUnlockedPartials() {
        var slots = new ArrayList<>(Collections.nCopies(36, ItemStack.EMPTY));
        slots.set(0, new ItemStack(Items.DIAMOND_PICKAXE));
        slots.set(1, new ItemStack(Items.BREAD, 12));
        for (int i = 2; i < 29; i++) slots.set(i, new ItemStack(Items.STONE, 64));
        assertFalse(MinecraftDroppedItemObserver.canPickUp(slots, "minecraft:dirt", i -> i < 2));
        assertFalse(MinecraftDroppedItemObserver.canPickUp(slots, "minecraft:bread", i -> i < 2));
        slots.get(2).shrink(1);
        assertTrue(MinecraftDroppedItemObserver.canPickUp(slots, "minecraft:stone", i -> i < 2));
        slots.set(28, ItemStack.EMPTY);
        assertTrue(MinecraftDroppedItemObserver.canPickUp(slots, "minecraft:dirt", i -> i < 2));
    }
}
